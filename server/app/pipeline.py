"""Фоновые задачи: подготовка видео и сборка финального ролика."""

from __future__ import annotations

import logging
import queue
import shutil
import subprocess
import threading
import time
from pathlib import Path

from . import media, ml
from .config import Settings
from .store import RoomStore, new_id

log = logging.getLogger("ozvuchker.pipeline")

# Сколько секунд вокруг реплики глушить оригинальный голос в финале.
DUB_PAD_BEFORE = 0.08
DUB_PAD_AFTER = 0.25
# Громкость оригинала во время реплики, если голоса отделить не удалось.
DUCK_LEVEL_NO_SEPARATION = 0.12


class Cancelled(Exception):
    """Комнату сбросили или удалили, пока шла задача."""


class Pipeline:
    def __init__(self, settings: Settings, store: RoomStore):
        self.settings = settings
        self.store = store
        self.jobs: queue.Queue[tuple[str, str, int]] = queue.Queue()
        self._thread: threading.Thread | None = None
        self._stop = threading.Event()

    # --- очередь ------------------------------------------------------------
    def start(self) -> None:
        if self._thread and self._thread.is_alive():
            return
        self._stop.clear()
        self._thread = threading.Thread(target=self._loop, name="pipeline", daemon=True)
        self._thread.start()
        self._requeue_unfinished()

    def stop(self) -> None:
        self._stop.set()
        self.jobs.put(("stop", "", 0))

    def submit(self, kind: str, code: str, round_: int) -> None:
        self.jobs.put((kind, code, round_))

    def _requeue_unfinished(self) -> None:
        """После перезапуска сервера продолжить незаконченные задачи."""
        for code in self.store.codes():
            room = self.store.load(code)
            if not room:
                continue
            if room["status"] == "processing":
                self.submit("process", code, room["round"])
            elif room["status"] == "rendering":
                self.submit("render", code, room["round"])

    def _loop(self) -> None:
        while not self._stop.is_set():
            kind, code, round_ = self.jobs.get()
            if kind == "stop":
                break
            try:
                if kind == "process":
                    self.process_video(code, round_)
                elif kind == "render":
                    self.render(code, round_)
            except Cancelled:
                log.info("job %s for %s cancelled", kind, code)
            except media.MediaError as exc:
                self._fail(code, round_, kind, str(exc))
            except Exception:  # noqa: BLE001
                log.exception("job %s for %s failed", kind, code)
                self._fail(code, round_, kind, "Что-то пошло не так на сервере. Попробуй ещё раз.")
            finally:
                self.jobs.task_done()

    def _fail(self, code: str, round_: int, kind: str, message: str) -> None:
        with self.store.edit(code) as room:
            if room is None or room["round"] != round_:
                return
            room["error"] = message
            room["processing"] = None
            if kind == "process":
                room["status"] = "lobby"
                room["video"] = None
            else:
                room["status"] = "recording"

    def _progress(self, code: str, round_: int, status: str, step: str, progress: float, message: str) -> None:
        with self.store.edit(code) as room:
            if room is None or room["round"] != round_ or room["status"] != status:
                raise Cancelled()
            room["processing"] = {"step": step, "progress": round(progress, 3), "message": message}

    # --- подготовка видео ------------------------------------------------------
    def process_video(self, code: str, round_: int) -> None:
        s = self.settings
        media_dir = self.store.media_dir(code)
        src = media_dir / "upload.bin"
        if not src.exists():
            raise media.MediaError("Файл видео потерялся, загрузи ещё раз.")

        def progress(step: str, value: float, message: str) -> None:
            self._progress(code, round_, "processing", step, value, message)

        room = self.store.load(code) or {}
        language = room.get("language") or s.whisper_language

        progress("probe", 0.02, "Смотрю, что за видео")
        info = media.probe(s.ffprobe, src)
        duration = info["duration"]
        if duration > s.max_video_seconds:
            minutes = s.max_video_seconds // 60
            raise media.MediaError(f"Видео слишком длинное. Максимум {minutes} мин — обрежь самый сок.")

        video = media_dir / "video.mp4"
        original = media_dir / "original.wav"
        last = [0.0]

        def convert_progress(p: float) -> None:
            if p - last[0] >= 0.05:
                last[0] = p
                progress("convert", 0.05 + 0.25 * p, "Конвертирую видео")

        progress("convert", 0.05, "Конвертирую видео")
        media.transcode_video(s.ffmpeg, src, video, s.video_max_height, duration, convert_progress)
        media.extract_audio(s.ffmpeg, src, original, info["hasAudio"], duration)

        # Удаление голосов
        separated = False
        background, vocals = original, original
        use_demucs = s.voice_removal == "demucs" or (s.voice_removal == "auto" and ml.demucs_available())
        if use_demucs and info["hasAudio"]:
            progress("separate", 0.32, "Убираю голоса (это самое долгое)")
            try:
                sep_dir = media_dir / "separated"
                shutil.rmtree(sep_dir, ignore_errors=True)
                vocals_raw, rest_raw = ml.separate_voices(s.demucs_model, original, sep_dir)
                vocals, background = media_dir / "vocals.wav", media_dir / "background.wav"
                shutil.move(str(vocals_raw), vocals)
                shutil.move(str(rest_raw), background)
                shutil.rmtree(sep_dir, ignore_errors=True)
                separated = True
            except Exception:  # noqa: BLE001
                log.exception("voice separation failed, using ducking")
                background, vocals = original, original

        # Поиск реплик
        lines: list[dict] = []
        use_whisper = s.transcribe == "whisper" or (s.transcribe == "auto" and ml.whisper_available())
        if use_whisper and info["hasAudio"]:
            progress("transcribe", 0.7, "Ищу реплики и текст")
            try:
                raw = ml.transcribe(s.whisper_model, language, vocals, s.ffmpeg)
                lines = [
                    {
                        "id": new_id("l"),
                        "startMs": int(item["start"] * 1000),
                        "endMs": int(min(item["end"], duration) * 1000),
                        "text": item["text"],
                        "playerId": None,
                    }
                    for item in raw
                    if item["start"] < duration
                ]
            except Exception:  # noqa: BLE001
                log.exception("transcription failed, host will mark lines manually")

        progress("package", 0.92, "Почти готово")
        practice = media_dir / "practice.mp4"
        media.build_practice(s.ffmpeg, video, background, original, practice)
        src.unlink(missing_ok=True)

        with self.store.edit(code) as room:
            if room is None or room["round"] != round_ or room["status"] != "processing":
                raise Cancelled()
            room["status"] = "markup"
            room["processing"] = None
            room["error"] = None
            room["lines"] = lines
            room["takes"] = {}
            room["video"] = {
                "durationMs": int(duration * 1000),
                "width": info["width"],
                "height": info["height"],
                "voicesRemoved": separated,
                "linesDetected": bool(lines),
                "practiceVersion": int(time.time()),
                "videoFile": str(video),
                "practiceFile": str(practice),
                "backgroundFile": str(background),
                "voiceFile": str(vocals),
            }

    # --- финальная сборка -------------------------------------------------------
    def render(self, code: str, round_: int) -> None:
        s = self.settings
        room = self.store.load(code)
        if room is None or room["round"] != round_ or room["status"] != "rendering":
            raise Cancelled()
        info = room["video"]
        duration = info["durationMs"] / 1000.0
        lines = {line["id"]: line for line in room["lines"]}

        takes = []
        for line_id, take in room["takes"].items():
            path = Path(take["file"])
            if line_id in lines and path.exists():
                takes.append((lines[line_id], take, path))
        takes.sort(key=lambda item: item[1]["offsetMs"])

        self._progress(code, round_, "rendering", "mix", 0.02, "Собираю озвучку")
        out = self.store.media_dir(code) / f"final_{round_}_{new_id('')}.mp4"
        cmd = build_render_command(
            ffmpeg=s.ffmpeg,
            video=Path(info["videoFile"]),
            background=Path(info["backgroundFile"]) if info["voicesRemoved"] else None,
            voice=Path(info["voiceFile"]),
            voices_removed=info["voicesRemoved"],
            takes=[
                (path, take["offsetMs"], take["durationMs"], media.voice_gain_db(path), line)
                for line, take, path in takes
            ],
            out=out,
        )
        last = [0.0]

        def on_progress(p: float) -> None:
            if p - last[0] >= 0.05:
                last[0] = p
                self._progress(code, round_, "rendering", "mix", 0.05 + 0.9 * p, "Собираю озвучку")

        try:
            media.run_ffmpeg_with_progress(cmd, duration, on_progress)
        except subprocess.CalledProcessError as exc:
            raise media.MediaError("Не получилось собрать видео. Попробуй ещё раз.") from exc

        with self.store.edit(code) as room:
            if room is None or room["round"] != round_ or room["status"] != "rendering":
                out.unlink(missing_ok=True)
                raise Cancelled()
            old = (room.get("result") or {}).get("finalFile")
            if old and old != str(out):
                Path(old).unlink(missing_ok=True)
            room["status"] = "done"
            room["processing"] = None
            room["error"] = None
            room["premiereAt"] = None
            room["result"] = {
                "version": int(time.time() * 1000),
                "durationMs": info["durationMs"],
                "takesUsed": len(takes),
                "finalFile": str(out),
            }


def _dub_gain_expression(windows: list[tuple[float, float]], duck: float, ramp: float = 0.06) -> str:
    """Выражение громкости оригинального голоса: duck внутри окон, 1 снаружи, с плавными краями."""
    if not windows:
        return "1"
    parts = []
    for start, end in windows:
        a, b = max(0.0, start - DUB_PAD_BEFORE), end + DUB_PAD_AFTER
        parts.append(f"clip((t-{a - ramp:.3f})/{ramp},0,1)*clip(({b + ramp:.3f}-t)/{ramp},0,1)")
    inside = "min(1," + "+".join(parts) + ")"
    return f"1-{1 - duck:.3f}*{inside}"


def build_render_command(
    ffmpeg: str,
    video: Path,
    background: Path | None,
    voice: Path,
    voices_removed: bool,
    takes: list[tuple[Path, int, int, float, dict]],
    out: Path,
) -> list[str]:
    """Команда ffmpeg для финального ролика.

    Входы: видео, фон (если голоса отделены), голоса/оригинал, записи игроков.
    Оригинальный голос глушится там, где реплику озвучил игрок, и остаётся
    везде, где никто не записывал.
    """
    cmd = [ffmpeg, "-y", "-hide_banner", "-i", str(video)]
    filters: list[str] = []
    mix: list[str] = []
    idx = 1
    fmt = "aformat=sample_fmts=fltp:sample_rates=44100:channel_layouts=stereo"

    if background is not None:
        cmd += ["-i", str(background)]
        filters.append(f"[{idx}:a]{fmt}[bg]")
        mix.append("[bg]")
        idx += 1

    windows = [(line["startMs"] / 1000.0, line["endMs"] / 1000.0) for _, _, _, _, line in takes]
    duck = 0.0 if voices_removed else DUCK_LEVEL_NO_SEPARATION
    expr = _dub_gain_expression(windows, duck)
    cmd += ["-i", str(voice)]
    filters.append(f"[{idx}:a]{fmt},volume=volume='{expr}':eval=frame[orig]")
    mix.append("[orig]")
    idx += 1

    for n, (path, offset_ms, duration_ms, gain_db, _line) in enumerate(takes):
        cmd += ["-i", str(path)]
        chain = [f"[{idx}:a]aformat=sample_fmts=fltp:sample_rates=44100:channel_layouts=mono"]
        offset = int(offset_ms)
        length = duration_ms / 1000.0
        if offset < 0:  # запись началась раньше нуля — отрезаем лишнее
            chain.append(f"atrim=start={-offset / 1000.0:.3f},asetpts=PTS-STARTPTS")
            length = max(0.05, length + offset / 1000.0)
            offset = 0
        chain += [
            "highpass=f=70",
            f"volume={gain_db:.2f}dB",
            "acompressor=threshold=0.125:ratio=3:attack=5:release=150",
            "afade=t=in:d=0.03",
            f"afade=t=out:st={max(0.0, length - 0.08):.3f}:d=0.08",
            "pan=stereo|c0=c0|c1=c0",
            f"adelay={offset}|{offset}",
        ]
        filters.append(",".join(chain) + f"[t{n}]")
        mix.append(f"[t{n}]")
        idx += 1

    filters.append(
        "".join(mix)
        + f"amix=inputs={len(mix)}:duration=first:dropout_transition=0:normalize=0,"
        + "alimiter=limit=0.95:level=0[mix]"
    )
    cmd += [
        "-filter_complex", ";".join(filters),
        "-map", "0:v:0", "-map", "[mix]",
        "-c:v", "copy", "-c:a", "aac", "-b:a", "160k",
        "-movflags", "+faststart", str(out),
    ]
    return cmd
