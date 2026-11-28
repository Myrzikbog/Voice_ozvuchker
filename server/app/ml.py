"""Удаление голосов (Demucs) и поиск реплик (faster-whisper).

Обе библиотеки необязательные: если их нет, сервер работает в «лёгком режиме»
— оригинальный звук приглушается на время реплик, а реплики хост
размечает вручную.
"""

from __future__ import annotations

import gc
import importlib.util
import logging
import subprocess
import sys
from dataclasses import dataclass
from pathlib import Path

log = logging.getLogger("ozvuchker.ml")

SENTENCE_END = (".", "!", "?", "…")


def demucs_available() -> bool:
    return importlib.util.find_spec("demucs") is not None


def whisper_available() -> bool:
    return importlib.util.find_spec("faster_whisper") is not None


def separate_voices(model: str, src: Path, out_dir: Path) -> tuple[Path, Path]:
    """Разделить звук на голоса и всё остальное. Возвращает (vocals, no_vocals)."""
    cmd = [
        sys.executable, "-m", "demucs.separate",
        "-n", model, "--two-stems", "vocals", "-d", "cpu", "-j", "1", "--overlap", "0.1",
        "-o", str(out_dir), str(src),
    ]
    log.info("demucs: %s", " ".join(cmd))
    proc = subprocess.run(cmd, capture_output=True, text=True)
    if proc.returncode != 0:
        log.error("demucs failed: %s", proc.stderr[-3000:])
        raise RuntimeError("demucs failed")
    stem_dir = out_dir / model / src.stem
    vocals, rest = stem_dir / "vocals.wav", stem_dir / "no_vocals.wav"
    if not vocals.exists() or not rest.exists():
        raise RuntimeError(f"demucs output not found in {stem_dir}")
    return vocals, rest


@dataclass
class Word:
    start: float
    end: float
    text: str


def words_to_lines(words: list[Word], max_gap: float = 0.7, max_len: float = 8.0) -> list[dict]:
    """Склеить слова в реплики.

    Новая реплика начинается после паузы, после конца предложения
    (если пауза хоть немного заметна) или если реплика стала слишком длинной.
    """
    groups: list[list[Word]] = []
    current: list[Word] = []
    for word in words:
        if not word.text.strip():
            continue
        if current:
            gap = word.start - current[-1].end
            length = word.end - current[0].start
            prev = current[-1].text.strip()
            sentence_done = prev.endswith(SENTENCE_END) and gap > 0.15
            if gap > max_gap or sentence_done or length > max_len:
                groups.append(current)
                current = []
        current.append(word)
    if current:
        groups.append(current)

    lines: list[dict] = []
    for group in groups:
        text = "".join(w.text for w in group).strip()
        start = max(0.0, group[0].start - 0.1)
        end = group[-1].end + 0.15
        if lines and start < lines[-1]["end"]:
            start = lines[-1]["end"]
        if end - start < 0.3:
            end = start + 0.3
        lines.append({"start": start, "end": end, "text": text})
    return lines


def load_audio_16k(path: Path, ffmpeg: str = "ffmpeg"):
    """Звук моно 16 кГц float32 — так его ждёт Whisper. Декодируем сами через ffmpeg,
    чтобы не зависеть от версии PyAV."""
    import numpy as np

    proc = subprocess.run(
        [ffmpeg, "-nostdin", "-v", "error", "-i", str(path), "-f", "s16le", "-ac", "1", "-ar", "16000", "-"],
        capture_output=True,
        check=True,
    )
    return np.frombuffer(proc.stdout, np.int16).astype(np.float32) / 32768.0


def transcribe(model_name: str, language: str | None, audio: Path, ffmpeg: str = "ffmpeg") -> list[dict]:
    """Найти реплики с таймкодами. Возвращает [{start, end, text}] в секундах."""
    from faster_whisper import WhisperModel  # тяжёлый импорт — только когда нужно

    samples = load_audio_16k(audio, ffmpeg)
    model = WhisperModel(model_name, device="cpu", compute_type="int8")
    try:
        segments, info = model.transcribe(
            samples,
            language=language,
            word_timestamps=True,
            vad_filter=True,
            beam_size=5,
        )
        words: list[Word] = []
        for segment in segments:
            if segment.words:
                words.extend(Word(w.start, w.end, w.word) for w in segment.words)
            else:
                words.append(Word(segment.start, segment.end, " " + segment.text.strip()))
        log.info("whisper: language=%s words=%d", getattr(info, "language", "?"), len(words))
        return words_to_lines(words)
    finally:
        del model
        gc.collect()
