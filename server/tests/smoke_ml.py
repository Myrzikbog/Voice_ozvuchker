"""Проверка настоящего сервера (с Demucs и Whisper) от начала до конца.

    python3 server/tests/smoke_ml.py http://localhost:8000 clip.mp4

Только стандартная библиотека — запускается где угодно.
"""

import json
import math
import struct
import sys
import time
import urllib.error
import urllib.request
import wave
from io import BytesIO

BASE, VIDEO = sys.argv[1].rstrip("/"), sys.argv[2]


def call(method, path, token=None, data=None, ctype="application/json", raw=False):
    req = urllib.request.Request(BASE + path, data=data, method=method)
    if data is not None:
        req.add_header("Content-Type", ctype)
    if token:
        req.add_header("X-Player-Token", token)
    try:
        with urllib.request.urlopen(req, timeout=600) as resp:
            body = resp.read()
    except urllib.error.HTTPError as exc:
        raise SystemExit(f"{method} {path} -> {exc.code}: {exc.read().decode()}")
    return body if raw else json.loads(body)


def wav_bytes(seconds=1.0, freq=300.0, rate=44100):
    buf = BytesIO()
    with wave.open(buf, "wb") as w:
        w.setnchannels(1)
        w.setsampwidth(2)
        w.setframerate(rate)
        w.writeframes(b"".join(
            struct.pack("<h", int(7000 * math.sin(2 * math.pi * freq * i / rate))) for i in range(int(seconds * rate))
        ))
    return buf.getvalue()


def wait(code, token, statuses, timeout=900):
    deadline = time.time() + timeout
    while time.time() < deadline:
        room = call("GET", f"/api/rooms/{code}", token)
        if room["status"] not in statuses:
            return room
        p = room.get("processing") or {}
        print(f"  {room['status']}: {p.get('message', '')} {p.get('progress', 0):.0%}", flush=True)
        time.sleep(3)
    raise SystemExit("timeout")


health = call("GET", "/api/health")
print("health:", health)
assert health["voiceRemoval"] and health["transcription"], "в образе нет Demucs/Whisper"

host = call("POST", "/api/rooms", data=json.dumps({"name": "CI"}).encode())
code, token = host["code"], host["token"]
with open(VIDEO, "rb") as fh:
    call("POST", f"/api/rooms/{code}/video?language=ru", token, data=fh.read(), ctype="video/mp4")

started = time.time()
room = wait(code, token, {"processing"})
print(f"обработка заняла {time.time() - started:.0f} с")
assert room["status"] == "markup", room.get("error")
assert room["video"]["voicesRemoved"] is True, "голоса не убрались"
lines = room["lines"]
print("реплики:", json.dumps(lines, ensure_ascii=False, indent=1))
assert lines, "Whisper не нашёл ни одной реплики"

practice = call("GET", f"/api/rooms/{code}/practice.mp4", token, raw=True)
assert len(practice) > 10_000

for line in lines:
    line["playerId"] = host["playerId"]
call("PUT", f"/api/rooms/{code}/lines", token, data=json.dumps({"lines": lines}).encode())
call("POST", f"/api/rooms/{code}/start", token, data=b"")
for line in lines:
    seconds = max(0.5, (line["endMs"] - line["startMs"]) / 1000)
    call("POST", f"/api/rooms/{code}/takes/{line['id']}?offsetMs={line['startMs']}", token,
         data=wav_bytes(seconds), ctype="audio/wav")
call("POST", f"/api/rooms/{code}/ready", token, data=b"")
room = wait(code, token, {"recording", "rendering"})
assert room["status"] == "done", room.get("error")
final = call("GET", f"/api/rooms/{code}/final.mp4", token, raw=True)
assert len(final) > 10_000
print(f"OK: финальный ролик {len(final) // 1024} КБ, реплик озвучено: {room['result']['takesUsed']}")
