"""Настройки сервера. Всё читается из переменных окружения."""

from __future__ import annotations

import os
from dataclasses import dataclass, field
from pathlib import Path


def _env_bool(name: str, default: bool) -> bool:
    value = os.environ.get(name)
    if value is None or value == "":
        return default
    return value.strip().lower() in {"1", "true", "yes", "on"}


@dataclass
class Settings:
    # Где хранятся комнаты, видео и записи.
    data_dir: Path = field(default_factory=lambda: Path(os.environ.get("DATA_DIR", "./data")).resolve())
    # Максимальная длина загружаемого видео (секунды) и размер файла (МБ).
    max_video_seconds: int = field(default_factory=lambda: int(os.environ.get("MAX_VIDEO_SECONDS", "600")))
    max_upload_mb: int = field(default_factory=lambda: int(os.environ.get("MAX_UPLOAD_MB", "500")))
    # Удаление голосов: auto (если установлен demucs), demucs, none.
    voice_removal: str = field(default_factory=lambda: os.environ.get("VOICE_REMOVAL", "auto").lower())
    # Поиск реплик: auto (если установлен faster-whisper), whisper, none.
    transcribe: str = field(default_factory=lambda: os.environ.get("TRANSCRIBE", "auto").lower())
    whisper_model: str = field(default_factory=lambda: os.environ.get("WHISPER_MODEL", "small"))
    # Пусто = определить язык автоматически.
    whisper_language: str | None = field(default_factory=lambda: os.environ.get("WHISPER_LANGUAGE") or None)
    demucs_model: str = field(default_factory=lambda: os.environ.get("DEMUCS_MODEL", "htdemucs"))
    # Через сколько часов неактивности комната удаляется.
    room_ttl_hours: float = field(default_factory=lambda: float(os.environ.get("ROOM_TTL_HOURS", "72")))
    # Видео приводится к этой высоте (меньше трафика и быстрее рендер).
    video_max_height: int = field(default_factory=lambda: int(os.environ.get("VIDEO_MAX_HEIGHT", "720")))
    ffmpeg: str = field(default_factory=lambda: os.environ.get("FFMPEG", "ffmpeg"))
    ffprobe: str = field(default_factory=lambda: os.environ.get("FFPROBE", "ffprobe"))
    start_worker: bool = field(default_factory=lambda: _env_bool("START_WORKER", True))
