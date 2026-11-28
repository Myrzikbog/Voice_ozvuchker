"""HTTP API сервера «Озвучкер».

Клиенты опрашивают состояние комнаты раз в ~1.5 с (GET /api/rooms/{code}),
так проще, чем WebSocket, и нормально переживает плохую мобильную сеть.
"""

from __future__ import annotations

import logging
import threading
from contextlib import asynccontextmanager
from pathlib import Path

from fastapi import FastAPI, Header, HTTPException, Query, Request
from fastapi.responses import FileResponse
from pydantic import BaseModel, Field

from . import media, ml
from .config import Settings
from .pipeline import Pipeline
from .store import RoomStore, find_player_by_token, new_id, new_player, now_ms, public_room

log = logging.getLogger("ozvuchker")

MAX_PLAYERS = 12
MAX_LINES = 400
MAX_TAKE_BYTES = 30 * 1024 * 1024
PREMIERE_DELAY_MS = 5000
# Языки реплик, которые можно выбрать при загрузке (None = определить автоматически).
LANGUAGES = {"ru", "en", "uk", "be", "kk", "de", "fr", "es", "it", "ja", "ko", "zh"}


class NameBody(BaseModel):
    name: str = Field(min_length=1, max_length=24)


class LineBody(BaseModel):
    id: str | None = Field(default=None, max_length=40, pattern=r"^[A-Za-z0-9_-]+$")
    startMs: int = Field(ge=0)
    endMs: int = Field(ge=0)
    text: str = Field(default="", max_length=500)
    playerId: str | None = None


class LinesBody(BaseModel):
    lines: list[LineBody]


class ResetBody(BaseModel):
    keepVideo: bool = True


def create_app(settings: Settings | None = None) -> FastAPI:
    settings = settings or Settings()
    store = RoomStore(settings.data_dir)
    pipeline = Pipeline(settings, store)

    stop_cleanup = threading.Event()

    def cleanup_loop() -> None:
        while not stop_cleanup.wait(1800):
            try:
                removed = store.cleanup(settings.room_ttl_hours)
                if removed:
                    log.info("removed old rooms: %s", removed)
            except Exception:  # noqa: BLE001
                log.exception("cleanup failed")

    @asynccontextmanager
    async def lifespan(_app: FastAPI):
        if settings.start_worker:
            pipeline.start()
            threading.Thread(target=cleanup_loop, name="cleanup", daemon=True).start()
        yield
        stop_cleanup.set()
        pipeline.stop()

    app = FastAPI(title="Ozvuchker", lifespan=lifespan)
    app.state.settings = settings
    app.state.store = store
    app.state.pipeline = pipeline

    # --- помощники -----------------------------------------------------------
    def get_room(code: str) -> dict:
        room = store.load(code.upper())
        if room is None:
            raise HTTPException(404, "Комната не найдена. Проверь код.")
        return room

    def auth(room: dict, token: str | None) -> dict:
        player = find_player_by_token(room, token)
        if player is None:
            raise HTTPException(401, "Ты не в этой комнате. Зайди заново по коду.")
        return player

    def require_host(room: dict, player: dict) -> None:
        if room["hostId"] != player["id"]:
            raise HTTPException(403, "Это может сделать только хост.")

    def require_status(room: dict, *statuses: str) -> None:
        if room["status"] not in statuses:
            raise HTTPException(409, "Сейчас этого сделать нельзя — обнови экран.")

    def maybe_start_render(room: dict) -> bool:
        """Если все записали свои реплики и нажали «готово» — собираем ролик."""
        if room["status"] != "recording":
            return False
        assigned = [line for line in room["lines"] if line.get("playerId")]
        if not assigned:
            return False
        if any(line["id"] not in room["takes"] for line in assigned):
            return False
        with_lines = {line["playerId"] for line in assigned}
        players = {p["id"]: p for p in room["players"]}
        if any(not players.get(pid, {}).get("ready") for pid in with_lines):
            return False
        start_render(room)
        return True

    def start_render(room: dict) -> None:
        room["status"] = "rendering"
        room["error"] = None
        room["processing"] = {"step": "mix", "progress": 0.0, "message": "Собираю озвучку"}
        pipeline.submit("render", room["code"], room["round"])

    def room_response(room: dict, player: dict | None = None) -> dict:
        data = public_room(room)
        data["serverTime"] = now_ms()
        if player is not None:
            data["me"] = player["id"]
        return data

    # --- служебное ----------------------------------------------------------
    @app.get("/api/health")
    def health() -> dict:
        return {
            "ok": True,
            "voiceRemoval": settings.voice_removal == "demucs"
            or (settings.voice_removal == "auto" and ml.demucs_available()),
            "transcription": settings.transcribe == "whisper"
            or (settings.transcribe == "auto" and ml.whisper_available()),
            "maxVideoSeconds": settings.max_video_seconds,
            "maxUploadMb": settings.max_upload_mb,
        }

    @app.get("/api/time")
    def server_time() -> dict:
        return {"now": now_ms()}

    # --- комнаты ------------------------------------------------------------
    @app.post("/api/rooms")
    def create_room(body: NameBody) -> dict:
        room, host = store.create_room(body.name.strip())
        return {"code": room["code"], "playerId": host["id"], "token": host["token"], "room": room_response(room, host)}

    @app.post("/api/rooms/{code}/join")
    def join_room(code: str, body: NameBody) -> dict:
        with store.edit(code) as room:
            if room is None:
                raise HTTPException(404, "Комната не найдена. Проверь код.")
            if len(room["players"]) >= MAX_PLAYERS:
                raise HTTPException(409, f"В комнате уже {MAX_PLAYERS} игроков.")
            name = body.name.strip()
            taken = {p["name"].lower() for p in room["players"]}
            base, n = name, 2
            while name.lower() in taken:
                name = f"{base} {n}"
                n += 1
            player = new_player(name)
            room["players"].append(player)
        return {"code": room["code"], "playerId": player["id"], "token": player["token"], "room": room_response(room, player)}

    @app.get("/api/rooms/{code}")
    def room_state(code: str, x_player_token: str | None = Header(default=None)) -> dict:
        room = get_room(code)
        player = auth(room, x_player_token)
        return room_response(room, player)

    @app.post("/api/rooms/{code}/leave")
    def leave_room(code: str, x_player_token: str | None = Header(default=None)) -> dict:
        with store.edit(code) as room:
            if room is None:
                return {"ok": True}
            player = auth(room, x_player_token)
            # Хост и игроки с репликами остаются, чтобы не ломать раунд.
            has_lines = any(line.get("playerId") == player["id"] for line in room["lines"])
            if room["hostId"] != player["id"] and not has_lines:
                room["players"] = [p for p in room["players"] if p["id"] != player["id"]]
        return {"ok": True}

    # --- видео --------------------------------------------------------------
    @app.post("/api/rooms/{code}/video")
    async def upload_video(
        code: str,
        request: Request,
        language: str | None = Query(default=None),
        x_player_token: str | None = Header(default=None),
    ) -> dict:
        room = get_room(code)
        player = auth(room, x_player_token)
        require_host(room, player)
        require_status(room, "lobby", "markup", "done")
        limit = settings.max_upload_mb * 1024 * 1024
        declared = request.headers.get("content-length")
        if declared and declared.isdigit() and int(declared) > limit:
            raise HTTPException(413, f"Файл больше {settings.max_upload_mb} МБ.")

        media_dir = store.media_dir(room["code"])
        tmp = media_dir / f"upload_{new_id('')}.part"
        size = 0
        try:
            with tmp.open("wb") as fh:
                async for chunk in request.stream():
                    size += len(chunk)
                    if size > limit:
                        raise HTTPException(413, f"Файл больше {settings.max_upload_mb} МБ.")
                    fh.write(chunk)
            if size == 0:
                raise HTTPException(400, "Пустой файл.")
            with store.edit(code) as fresh:
                require_status(fresh, "lobby", "markup", "done")
                tmp.replace(media_dir / "upload.bin")
                fresh["round"] += 1
                fresh["language"] = language if language in LANGUAGES else None
                fresh["status"] = "processing"
                fresh["processing"] = {"step": "queued", "progress": 0.0, "message": "В очереди"}
                fresh["video"] = None
                fresh["lines"] = []
                fresh["takes"] = {}
                fresh["result"] = None
                fresh["premiereAt"] = None
                fresh["error"] = None
                for p in fresh["players"]:
                    p["ready"] = False
                for f in store.takes_dir(fresh["code"]).glob("*"):
                    f.unlink(missing_ok=True)
                pipeline.submit("process", fresh["code"], fresh["round"])
                return room_response(fresh, player)
        finally:
            tmp.unlink(missing_ok=True)

    def media_file(code: str, token: str | None, key: str, holder: str) -> Path:
        room = get_room(code)
        auth(room, token)
        info = room.get(holder) or {}
        path = info.get(key)
        if not path or not Path(path).exists():
            raise HTTPException(404, "Файл ещё не готов.")
        return Path(path)

    @app.get("/api/rooms/{code}/practice.mp4")
    def practice_video(code: str, x_player_token: str | None = Header(default=None), t: str | None = Query(default=None)):
        path = media_file(code, x_player_token or t, "practiceFile", "video")
        return FileResponse(path, media_type="video/mp4")

    @app.get("/api/rooms/{code}/final.mp4")
    def final_video(code: str, x_player_token: str | None = Header(default=None), t: str | None = Query(default=None)):
        path = media_file(code, x_player_token or t, "finalFile", "result")
        return FileResponse(path, media_type="video/mp4", filename=f"ozvuchka_{code.upper()}.mp4")

    # --- разметка -----------------------------------------------------------
    @app.put("/api/rooms/{code}/lines")
    def put_lines(code: str, body: LinesBody, x_player_token: str | None = Header(default=None)) -> dict:
        if len(body.lines) > MAX_LINES:
            raise HTTPException(400, "Слишком много реплик.")
        with store.edit(code) as room:
            if room is None:
                raise HTTPException(404, "Комната не найдена.")
            player = auth(room, x_player_token)
            require_host(room, player)
            require_status(room, "markup", "recording")
            duration = room["video"]["durationMs"]
            player_ids = {p["id"] for p in room["players"]}
            old = {line["id"]: line for line in room["lines"]}
            lines = []
            seen = set()
            for item in sorted(body.lines, key=lambda line: line.startMs):
                line_id = item.id if item.id and item.id not in seen else new_id("l")
                seen.add(line_id)
                start = min(item.startMs, duration)
                end = min(max(item.endMs, start + 300), duration)
                if end <= start:
                    continue
                lines.append({
                    "id": line_id,
                    "startMs": start,
                    "endMs": end,
                    "text": item.text.strip(),
                    "playerId": item.playerId if item.playerId in player_ids else None,
                })
            # Запись остаётся валидной, только если реплика не поменялась.
            new_by_id = {line["id"]: line for line in lines}
            for line_id in list(room["takes"]):
                before, after = old.get(line_id), new_by_id.get(line_id)
                changed = (
                    after is None
                    or before is None
                    or (before["startMs"], before["endMs"], before.get("playerId"))
                    != (after["startMs"], after["endMs"], after["playerId"])
                )
                if changed:
                    take = room["takes"].pop(line_id)
                    Path(take["file"]).unlink(missing_ok=True)
            room["lines"] = lines
            for p in room["players"]:
                if any(line["playerId"] == p["id"] and line["id"] not in room["takes"] for line in lines):
                    p["ready"] = False
            return room_response(room, player)

    @app.post("/api/rooms/{code}/start")
    def start_recording(code: str, x_player_token: str | None = Header(default=None)) -> dict:
        with store.edit(code) as room:
            if room is None:
                raise HTTPException(404, "Комната не найдена.")
            player = auth(room, x_player_token)
            require_host(room, player)
            require_status(room, "markup")
            if not any(line.get("playerId") for line in room["lines"]):
                raise HTTPException(400, "Раздай хотя бы одну реплику.")
            room["status"] = "recording"
            room["error"] = None
            return room_response(room, player)

    @app.post("/api/rooms/{code}/back-to-markup")
    def back_to_markup(code: str, x_player_token: str | None = Header(default=None)) -> dict:
        with store.edit(code) as room:
            if room is None:
                raise HTTPException(404, "Комната не найдена.")
            player = auth(room, x_player_token)
            require_host(room, player)
            require_status(room, "recording")
            room["status"] = "markup"
            for p in room["players"]:
                p["ready"] = False
            return room_response(room, player)

    # --- запись -------------------------------------------------------------
    @app.post("/api/rooms/{code}/takes/{line_id}")
    async def upload_take(
        code: str,
        line_id: str,
        request: Request,
        offsetMs: int = Query(...),
        x_player_token: str | None = Header(default=None),
    ) -> dict:
        room = get_room(code)
        player = auth(room, x_player_token)
        require_status(room, "recording")
        line = next((item for item in room["lines"] if item["id"] == line_id), None)
        if line is None:
            raise HTTPException(404, "Такой реплики больше нет — обнови экран.")
        if line.get("playerId") != player["id"]:
            raise HTTPException(403, "Эта реплика не твоя.")
        body = await request.body()
        if not body or len(body) > MAX_TAKE_BYTES:
            raise HTTPException(400, "Запись пустая или слишком большая.")
        takes_dir = store.takes_dir(room["code"])
        tmp = takes_dir / f"{line_id}_{new_id('')}.wav"
        tmp.write_bytes(body)
        try:
            _rate, _channels, seconds = media.wav_info(tmp)
        except media.MediaError as exc:
            tmp.unlink(missing_ok=True)
            raise HTTPException(400, str(exc)) from exc
        with store.edit(code) as fresh:
            if fresh is None or fresh["round"] != room["round"] or fresh["status"] != "recording":
                tmp.unlink(missing_ok=True)
                raise HTTPException(409, "Раунд уже закончился.")
            current = next((item for item in fresh["lines"] if item["id"] == line_id), None)
            if current is None or current.get("playerId") != player["id"]:
                tmp.unlink(missing_ok=True)
                raise HTTPException(409, "Реплику поменяли — обнови экран.")
            previous = fresh["takes"].get(line_id)
            if previous:
                Path(previous["file"]).unlink(missing_ok=True)
            fresh["takes"][line_id] = {
                "playerId": player["id"],
                "offsetMs": int(offsetMs),
                "durationMs": int(seconds * 1000),
                "uploadedAt": now_ms(),
                "file": str(tmp),
            }
            maybe_start_render(fresh)
            me = next(p for p in fresh["players"] if p["id"] == player["id"])
            return room_response(fresh, me)

    @app.post("/api/rooms/{code}/ready")
    def set_ready(code: str, x_player_token: str | None = Header(default=None), ready: bool = Query(default=True)) -> dict:
        with store.edit(code) as room:
            if room is None:
                raise HTTPException(404, "Комната не найдена.")
            player = auth(room, x_player_token)
            require_status(room, "recording")
            me = next(p for p in room["players"] if p["id"] == player["id"])
            if ready:
                missing = [
                    line for line in room["lines"]
                    if line.get("playerId") == me["id"] and line["id"] not in room["takes"]
                ]
                if missing:
                    raise HTTPException(400, f"Ещё не записано реплик: {len(missing)}.")
            me["ready"] = ready
            maybe_start_render(room)
            return room_response(room, me)

    @app.post("/api/rooms/{code}/render")
    def force_render(code: str, x_player_token: str | None = Header(default=None)) -> dict:
        with store.edit(code) as room:
            if room is None:
                raise HTTPException(404, "Комната не найдена.")
            player = auth(room, x_player_token)
            require_host(room, player)
            require_status(room, "recording")
            if not room["takes"]:
                raise HTTPException(400, "Пока никто ничего не записал.")
            start_render(room)
            return room_response(room, player)

    # --- результат ----------------------------------------------------------
    @app.post("/api/rooms/{code}/premiere")
    def premiere(code: str, x_player_token: str | None = Header(default=None)) -> dict:
        with store.edit(code) as room:
            if room is None:
                raise HTTPException(404, "Комната не найдена.")
            player = auth(room, x_player_token)
            require_host(room, player)
            require_status(room, "done")
            room["premiereAt"] = now_ms() + PREMIERE_DELAY_MS
            return room_response(room, player)

    @app.post("/api/rooms/{code}/reset")
    def reset(code: str, body: ResetBody, x_player_token: str | None = Header(default=None)) -> dict:
        with store.edit(code) as room:
            if room is None:
                raise HTTPException(404, "Комната не найдена.")
            player = auth(room, x_player_token)
            require_host(room, player)
            if room["status"] == "processing":
                raise HTTPException(409, "Подожди, видео ещё готовится.")
            room["round"] += 1
            room["takes"] = {}
            room["result"] = None
            room["premiereAt"] = None
            room["processing"] = None
            room["error"] = None
            for p in room["players"]:
                p["ready"] = False
            for f in store.takes_dir(room["code"]).glob("*"):
                f.unlink(missing_ok=True)
            if body.keepVideo and room.get("video"):
                room["status"] = "markup"
            else:
                room["status"] = "lobby"
                room["video"] = None
                room["lines"] = []
                for f in store.media_dir(room["code"]).glob("*"):
                    if f.is_file():
                        f.unlink(missing_ok=True)
            return room_response(room, player)

    return app


logging.basicConfig(level=logging.INFO, format="%(asctime)s %(levelname)s %(name)s: %(message)s")
app = create_app()
