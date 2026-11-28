"""Работа с ffmpeg/ffprobe и простой анализ WAV."""

from __future__ import annotations

import json
import logging
import math
import subprocess
import wave
from array import array
from pathlib import Path
from typing import Callable

log = logging.getLogger("ozvuchker.media")


class MediaError(Exception):
    """Ошибка, которую можно показать пользователю."""


def run(cmd: list[str], timeout: float | None = None) -> subprocess.CompletedProcess:
    log.info("run: %s", " ".join(cmd[:12]) + (" ..." if len(cmd) > 12 else ""))
    proc = subprocess.run(cmd, capture_output=True, text=True, timeout=timeout)
    if proc.returncode != 0:
        log.error("command failed (%s): %s", proc.returncode, proc.stderr[-3000:])
        raise subprocess.CalledProcessError(proc.returncode, cmd, proc.stdout, proc.stderr)
    return proc


def run_ffmpeg_with_progress(
    cmd: list[str], duration_s: float, on_progress: Callable[[float], None] | None = None
) -> None:
    """Запустить ffmpeg с -progress pipe:1 и сообщать прогресс 0..1."""
    full = cmd[:1] + ["-progress", "pipe:1", "-nostats"] + cmd[1:]
    log.info("ffmpeg: %s", " ".join(full[:14]) + " ...")
    proc = subprocess.Popen(full, stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True)
    stderr_tail: list[str] = []

    import threading

    def drain_stderr() -> None:
        assert proc.stderr is not None
        for line in proc.stderr:
            stderr_tail.append(line)
            if len(stderr_tail) > 80:
                del stderr_tail[:40]

    t = threading.Thread(target=drain_stderr, daemon=True)
    t.start()
    assert proc.stdout is not None
    for line in proc.stdout:
        key, _, value = line.strip().partition("=")
        if key in ("out_time_us", "out_time_ms") and on_progress and duration_s > 0:
            try:
                seconds = int(value) / 1_000_000
            except ValueError:
                continue
            on_progress(max(0.0, min(1.0, seconds / duration_s)))
    code = proc.wait()
    t.join(timeout=5)
    if code != 0:
        log.error("ffmpeg failed: %s", "".join(stderr_tail)[-3000:])
        raise subprocess.CalledProcessError(code, full, None, "".join(stderr_tail))


def probe(ffprobe: str, path: Path) -> dict:
    try:
        proc = run([ffprobe, "-v", "error", "-print_format", "json", "-show_format", "-show_streams", str(path)])
    except subprocess.CalledProcessError as exc:
        raise MediaError("Не получилось прочитать видео. Попробуй другой файл (mp4, mkv, mov).") from exc
    data = json.loads(proc.stdout or "{}")
    streams = data.get("streams", [])
    video = next((s for s in streams if s.get("codec_type") == "video"), None)
    audio = next((s for s in streams if s.get("codec_type") == "audio"), None)
    if video is None:
        raise MediaError("В файле нет видеодорожки.")
    duration = 0.0
    for candidate in (data.get("format", {}).get("duration"), video.get("duration")):
        try:
            duration = float(candidate)
            if duration > 0:
                break
        except (TypeError, ValueError):
            continue
    if duration <= 0:
        raise MediaError("Не удалось определить длину видео.")
    return {
        "duration": duration,
        "hasAudio": audio is not None,
        "width": int(video.get("width") or 0),
        "height": int(video.get("height") or 0),
    }


def transcode_video(ffmpeg: str, src: Path, dst: Path, max_height: int, duration: float,
                    on_progress: Callable[[float], None] | None = None) -> None:
    """Видео без звука, H.264, не выше max_height, чётные размеры."""
    vf = f"scale=-2:'min({max_height},ih)':flags=bicubic,format=yuv420p"
    cmd = [
        ffmpeg, "-y", "-hide_banner", "-i", str(src),
        "-map", "0:v:0", "-vf", vf,
        "-c:v", "libx264", "-preset", "veryfast", "-crf", "24",
        "-g", "48", "-an", "-movflags", "+faststart", str(dst),
    ]
    try:
        run_ffmpeg_with_progress(cmd, duration, on_progress)
    except subprocess.CalledProcessError as exc:
        raise MediaError("Не получилось сконвертировать видео.") from exc


def extract_audio(ffmpeg: str, src: Path, dst: Path, has_audio: bool, duration: float) -> None:
    """Звук в WAV 44.1 кГц стерео. Если звука нет — тишина той же длины."""
    if has_audio:
        cmd = [ffmpeg, "-y", "-hide_banner", "-i", str(src), "-map", "0:a:0",
               "-ac", "2", "-ar", "44100", "-c:a", "pcm_s16le", str(dst)]
    else:
        cmd = [ffmpeg, "-y", "-hide_banner", "-f", "lavfi", "-i",
               "anullsrc=channel_layout=stereo:sample_rate=44100",
               "-t", f"{duration:.3f}", "-c:a", "pcm_s16le", str(dst)]
    run(cmd)


def build_practice(ffmpeg: str, video: Path, background: Path, original: Path, dst: Path) -> None:
    """Файл для игроков: видео + 2 звуковые дорожки.

    Дорожка 0 — фон (без голосов, если их удалось убрать), дорожка 1 — оригинал.
    """
    cmd = [
        ffmpeg, "-y", "-hide_banner",
        "-i", str(video), "-i", str(background), "-i", str(original),
        "-map", "0:v:0", "-map", "1:a:0", "-map", "2:a:0",
        "-c:v", "copy", "-c:a", "aac", "-b:a", "128k",
        "-metadata:s:a:0", "title=Background", "-metadata:s:a:1", "title=Original",
        "-disposition:a:0", "default", "-disposition:a:1", "0",
        "-shortest", "-movflags", "+faststart", str(dst),
    ]
    run(cmd)


def wav_info(path: Path) -> tuple[int, int, float]:
    """(частота, каналы, длительность в секундах). MediaError если это не WAV PCM16."""
    try:
        with wave.open(str(path), "rb") as w:
            if w.getsampwidth() != 2:
                raise MediaError("Нужен WAV 16 бит")
            return w.getframerate(), w.getnchannels(), w.getnframes() / float(w.getframerate())
    except (wave.Error, EOFError) as exc:
        raise MediaError("Файл записи повреждён") from exc


def voice_gain_db(path: Path, target_db: float = -20.0) -> float:
    """Насколько усилить запись, чтобы голоса всех игроков звучали ровно.

    Берём 90-й перцентиль громкости блоков по ~46 мс — это «уровень речи»,
    тишина и редкие пики на него почти не влияют.
    """
    try:
        with wave.open(str(path), "rb") as w:
            channels = w.getnchannels()
            frames = w.readframes(w.getnframes())
    except (wave.Error, EOFError, OSError):
        return 0.0
    samples = array("h")
    samples.frombytes(frames[: len(frames) // 2 * 2])
    if channels > 1:
        samples = samples[::channels]
    block = 2048
    levels = []
    for i in range(0, len(samples) - block + 1, block):
        chunk = samples[i : i + block]
        energy = sum(s * s for s in chunk) / block
        if energy > 0:
            levels.append(10 * math.log10(energy / (32768.0 ** 2)))
    if not levels:
        return 0.0
    levels.sort()
    speech = levels[min(len(levels) - 1, int(len(levels) * 0.9))]
    if speech < -55:  # там почти тишина — не раздуваем шум
        return 0.0
    return max(-6.0, min(24.0, target_db - speech))
