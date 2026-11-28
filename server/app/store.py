"""Хранение комнат: один JSON-файл на комнату + файлы рядом.

Для компании друзей этого достаточно: никаких баз данных, всё переживает
перезапуск сервера, а бэкап — это просто папка data/.
"""

from __future__ import annotations

import json
import os
import re
import secrets
import shutil
import threading
import time
from contextlib import contextmanager
from pathlib import Path
from typing import Iterator

CODE_ALPHABET = "ABCDEFGHJKLMNPQRSTUVWXYZ"  # без I и O, чтобы не путать с 1 и 0
CODE_LENGTH = 4
CODE_RE = re.compile(r"^[A-Z]{4}$")


def now_ms() -> int:
    return int(time.time() * 1000)


def new_id(prefix: str) -> str:
    return f"{prefix}{secrets.token_hex(4)}"


class RoomStore:
    def __init__(self, data_dir: Path):
        self.root = data_dir / "rooms"
        self.root.mkdir(parents=True, exist_ok=True)
        self._locks: dict[str, threading.RLock] = {}
        self._locks_guard = threading.Lock()

    # --- пути -------------------------------------------------------------
    def room_dir(self, code: str) -> Path:
        return self.root / code

    def media_dir(self, code: str) -> Path:
        path = self.room_dir(code) / "media"
        path.mkdir(parents=True, exist_ok=True)
        return path

    def takes_dir(self, code: str) -> Path:
        path = self.room_dir(code) / "takes"
        path.mkdir(parents=True, exist_ok=True)
        return path

    def _room_file(self, code: str) -> Path:
        return self.room_dir(code) / "room.json"

    # --- блокировки -------------------------------------------------------
    def lock(self, code: str) -> threading.RLock:
        with self._locks_guard:
            lock = self._locks.get(code)
            if lock is None:
                lock = threading.RLock()
                self._locks[code] = lock
            return lock

    # --- CRUD -------------------------------------------------------------
    def load(self, code: str) -> dict | None:
        code = code.upper()
        if not CODE_RE.match(code):
            return None
        path = self._room_file(code)
        if not path.exists():
            return None
        with self.lock(code):
            try:
                return json.loads(path.read_text("utf-8"))
            except (OSError, json.JSONDecodeError):
                return None

    def save(self, room: dict, bump: bool = True) -> None:
        code = room["code"]
        with self.lock(code):
            if bump:
                room["version"] = int(room.get("version", 0)) + 1
                room["updatedAt"] = now_ms()
            path = self._room_file(code)
            path.parent.mkdir(parents=True, exist_ok=True)
            tmp = path.with_suffix(".tmp")
            tmp.write_text(json.dumps(room, ensure_ascii=False), "utf-8")
            os.replace(tmp, path)

    @contextmanager
    def edit(self, code: str) -> Iterator[dict | None]:
        """Загрузить комнату под блокировкой и сохранить после изменений.

        Если внутри блока выброшено исключение — изменения не сохраняются.
        """
        code = code.upper()
        with self.lock(code):
            room = self.load(code)
            if room is not None:
                # Версию поднимаем заранее, чтобы ответ, собранный внутри блока,
                # уже содержал новую версию.
                room["version"] = int(room.get("version", 0)) + 1
                room["updatedAt"] = now_ms()
            yield room
            if room is not None:
                self.save(room, bump=False)

    def create_room(self, host_name: str) -> tuple[dict, dict]:
        with self._locks_guard:
            for _ in range(200):
                code = "".join(secrets.choice(CODE_ALPHABET) for _ in range(CODE_LENGTH))
                if not self.room_dir(code).exists():
                    self.room_dir(code).mkdir(parents=True)
                    break
            else:  # pragma: no cover - 330k кодов, практически недостижимо
                raise RuntimeError("Не удалось подобрать код комнаты")
        host = new_player(host_name)
        room = {
            "code": code,
            "version": 0,
            "createdAt": now_ms(),
            "updatedAt": now_ms(),
            "hostId": host["id"],
            "status": "lobby",
            "round": 1,
            "players": [host],
            "video": None,
            "processing": None,
            "lines": [],
            "takes": {},
            "result": None,
            "premiereAt": None,
            "error": None,
        }
        self.save(room)
        return room, host

    def codes(self) -> list[str]:
        return [p.name for p in self.root.iterdir() if p.is_dir()]

    def delete(self, code: str) -> None:
        with self.lock(code):
            shutil.rmtree(self.room_dir(code), ignore_errors=True)
        with self._locks_guard:
            self._locks.pop(code, None)

    def cleanup(self, ttl_hours: float) -> list[str]:
        """Удалить комнаты, в которых давно ничего не происходило."""
        deadline = now_ms() - int(ttl_hours * 3600 * 1000)
        removed = []
        for code in self.codes():
            room = self.load(code)
            updated = room.get("updatedAt", 0) if room else 0
            if updated < deadline:
                self.delete(code)
                removed.append(code)
        return removed


def new_player(name: str) -> dict:
    return {
        "id": new_id("p"),
        "name": name,
        "token": secrets.token_urlsafe(24),
        "ready": False,
        "joinedAt": now_ms(),
    }


def find_player_by_token(room: dict, token: str | None) -> dict | None:
    if not token:
        return None
    for player in room["players"]:
        if secrets.compare_digest(player["token"], token):
            return player
    return None


def public_room(room: dict) -> dict:
    """То, что видят клиенты: без токенов и без путей к файлам."""
    data = dict(room)
    data["players"] = [{k: v for k, v in p.items() if k != "token"} for p in room["players"]]
    data["takes"] = {
        line_id: {k: v for k, v in take.items() if k != "file"} for line_id, take in room["takes"].items()
    }
    if room.get("video"):
        data["video"] = {k: v for k, v in room["video"].items() if not k.endswith("File")}
    if room.get("result"):
        data["result"] = {k: v for k, v in room["result"].items() if not k.endswith("File")}
    return data
