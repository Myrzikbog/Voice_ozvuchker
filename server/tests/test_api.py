import json
import math
import struct
import subprocess
import time
import wave
from pathlib import Path

import pytest
from fastapi.testclient import TestClient

from app.config import Settings
from app.main import create_app
from app.ml import Word, words_to_lines
from app.pipeline import build_render_command


def make_video(path: Path, seconds: float = 6.0) -> None:
    subprocess.run(
        [
            "ffmpeg", "-y", "-hide_banner", "-loglevel", "error",
            "-f", "lavfi", "-i", f"testsrc=size=320x240:rate=25:duration={seconds}",
            "-f", "lavfi", "-i", f"sine=frequency=440:sample_rate=44100:duration={seconds}",
            "-c:v", "libx264", "-preset", "ultrafast", "-c:a", "aac", "-shortest", str(path),
        ],
        check=True,
    )


def make_wav(path: Path, seconds: float = 1.5, freq: float = 300.0, rate: int = 44100) -> bytes:
    frames = bytearray()
    for i in range(int(seconds * rate)):
        frames += struct.pack("<h", int(8000 * math.sin(2 * math.pi * freq * i / rate)))
    with wave.open(str(path), "wb") as w:
        w.setnchannels(1)
        w.setsampwidth(2)
        w.setframerate(rate)
        w.writeframes(bytes(frames))
    return path.read_bytes()


def audio_streams(path: Path) -> int:
    out = subprocess.run(
        ["ffprobe", "-v", "error", "-select_streams", "a", "-show_entries", "stream=index", "-of", "json", str(path)],
        capture_output=True, text=True, check=True,
    ).stdout
    return len(json.loads(out)["streams"])


@pytest.fixture()
def client(tmp_path):
    settings = Settings(data_dir=tmp_path / "data", voice_removal="none", transcribe="none")
    app = create_app(settings)
    with TestClient(app) as c:
        yield c


def wait_status(client, code, token, status, timeout=60):
    deadline = time.time() + timeout
    while time.time() < deadline:
        room = client.get(f"/api/rooms/{code}", headers={"X-Player-Token": token}).json()
        if room["status"] == status:
            return room
        if room.get("error"):
            raise AssertionError(room["error"])
        time.sleep(0.2)
    raise AssertionError(f"status {status} not reached, last={room['status']}")


def test_full_round(client, tmp_path):
    # Хост создаёт комнату, друг заходит
    r = client.post("/api/rooms", json={"name": "Хост"})
    assert r.status_code == 200, r.text
    host = r.json()
    code, host_h = host["code"], {"X-Player-Token": host["token"]}
    friend = client.post(f"/api/rooms/{code.lower()}/join", json={"name": "Вася"}).json()
    friend_h = {"X-Player-Token": friend["token"]}
    same_name = client.post(f"/api/rooms/{code}/join", json={"name": "вася"}).json()
    assert same_name["room"]["players"][-1]["name"] == "вася 2"

    room = client.get(f"/api/rooms/{code}", headers=friend_h).json()
    assert "token" not in room["players"][0]
    assert room["me"] == friend["playerId"]
    assert client.get(f"/api/rooms/{code}").status_code == 401

    # Только хост загружает видео
    video = tmp_path / "clip.mp4"
    make_video(video)
    assert client.post(f"/api/rooms/{code}/video", content=b"x", headers=friend_h).status_code == 403
    r = client.post(f"/api/rooms/{code}/video?language=ru", content=video.read_bytes(), headers=host_h)
    assert r.status_code == 200, r.text
    assert r.json()["language"] == "ru"
    room = wait_status(client, code, host["token"], "markup")
    assert room["video"]["durationMs"] > 5000
    assert room["video"]["voicesRemoved"] is False
    assert "practiceFile" not in room["video"]

    practice = client.get(f"/api/rooms/{code}/practice.mp4", headers=friend_h)
    assert practice.status_code == 200
    (tmp_path / "practice.mp4").write_bytes(practice.content)
    assert audio_streams(tmp_path / "practice.mp4") == 2

    # Разметка: две реплики другу, одна хосту, одна никому
    lines = [
        {"startMs": 500, "endMs": 1800, "text": "Привет!", "playerId": friend["playerId"]},
        {"startMs": 2000, "endMs": 3000, "text": "Как дела?", "playerId": host["playerId"]},
        {"startMs": 3200, "endMs": 4400, "text": "Норм", "playerId": friend["playerId"]},
        {"startMs": 4600, "endMs": 5200, "text": "Оригинал", "playerId": None},
    ]
    r = client.put(f"/api/rooms/{code}/lines", json={"lines": lines}, headers=host_h)
    assert r.status_code == 200, r.text
    room = r.json()
    ids = [line["id"] for line in room["lines"]]
    assert len(ids) == 4

    assert client.post(f"/api/rooms/{code}/start", headers=friend_h).status_code == 403
    assert client.post(f"/api/rooms/{code}/start", headers=host_h).json()["status"] == "recording"

    # Чужую реплику записать нельзя
    wav = make_wav(tmp_path / "take.wav")
    assert client.post(f"/api/rooms/{code}/takes/{ids[1]}?offsetMs=1900", content=wav, headers=friend_h).status_code == 403
    assert client.post(f"/api/rooms/{code}/ready", headers=friend_h).status_code == 400

    for line_id, offset in ((ids[0], 300), (ids[2], 3000)):
        r = client.post(f"/api/rooms/{code}/takes/{line_id}?offsetMs={offset}", content=wav, headers=friend_h)
        assert r.status_code == 200, r.text
    r = client.post(f"/api/rooms/{code}/takes/{ids[1]}?offsetMs=-200", content=wav, headers=host_h)
    assert r.status_code == 200, r.text
    room = r.json()
    assert room["takes"][ids[0]]["durationMs"] == 1500
    assert "file" not in room["takes"][ids[0]]

    assert client.post(f"/api/rooms/{code}/ready", headers=friend_h).json()["status"] == "recording"
    client.post(f"/api/rooms/{code}/ready", headers=host_h)
    room = wait_status(client, code, host["token"], "done")
    assert room["result"]["takesUsed"] == 3

    final = client.get(f"/api/rooms/{code}/final.mp4", headers=friend_h)
    assert final.status_code == 200
    (tmp_path / "final.mp4").write_bytes(final.content)
    assert audio_streams(tmp_path / "final.mp4") == 1

    # Премьера и новый раунд с тем же видео
    room = client.post(f"/api/rooms/{code}/premiere", headers=host_h).json()
    assert room["premiereAt"] > room["serverTime"]
    room = client.post(f"/api/rooms/{code}/reset", json={"keepVideo": True}, headers=host_h).json()
    assert room["status"] == "markup"
    assert room["takes"] == {}
    assert len(room["lines"]) == 4
    assert room["round"] == host["room"]["round"] + 2


def test_changing_line_drops_take(client, tmp_path):
    host = client.post("/api/rooms", json={"name": "Хост"}).json()
    code, h = host["code"], {"X-Player-Token": host["token"]}
    video = tmp_path / "clip.mp4"
    make_video(video, 3)
    client.post(f"/api/rooms/{code}/video", content=video.read_bytes(), headers=h)
    wait_status(client, code, host["token"], "markup")
    room = client.put(
        f"/api/rooms/{code}/lines",
        json={"lines": [{"startMs": 100, "endMs": 900, "text": "a", "playerId": host["playerId"]}]},
        headers=h,
    ).json()
    line = room["lines"][0]
    client.post(f"/api/rooms/{code}/start", headers=h)
    wav = make_wav(tmp_path / "t.wav", 0.5)
    client.post(f"/api/rooms/{code}/takes/{line['id']}?offsetMs=0", content=wav, headers=h)
    # Текст поменяли — запись остаётся
    line["text"] = "b"
    room = client.put(f"/api/rooms/{code}/lines", json={"lines": [line]}, headers=h).json()
    assert line["id"] in room["takes"]
    # Сдвинули время — запись выкидывается
    line["endMs"] = 1200
    room = client.put(f"/api/rooms/{code}/lines", json={"lines": [line]}, headers=h).json()
    assert room["takes"] == {}


def test_unknown_room(client):
    assert client.get("/api/rooms/ZZZZ", headers={"X-Player-Token": "x"}).status_code == 404
    assert client.post("/api/rooms/ZZZZ/join", json={"name": "a"}).status_code == 404
    assert client.get("/api/health").json()["ok"] is True


def test_words_to_lines():
    words = [
        Word(0.5, 0.8, " Привет,"), Word(0.85, 1.2, " друг."),
        Word(1.6, 2.0, " Ты"), Word(2.05, 2.4, " кто?"),
        Word(4.0, 4.5, " Я"), Word(4.55, 5.0, " Шрек"),
    ]
    lines = words_to_lines(words)
    assert [line["text"] for line in lines] == ["Привет, друг.", "Ты кто?", "Я Шрек"]
    assert lines[0]["start"] == pytest.approx(0.4)
    assert all(a["end"] <= b["start"] for a, b in zip(lines, lines[1:]))


def test_render_with_separated_voices(tmp_path):
    """Проверяем, что ffmpeg принимает граф фильтров в режиме с отделёнными голосами."""
    video = tmp_path / "v.mp4"
    make_video(video, 4)
    silent_video = tmp_path / "video_only.mp4"
    subprocess.run(["ffmpeg", "-y", "-loglevel", "error", "-i", str(video), "-an", "-c:v", "copy", str(silent_video)], check=True)
    bg = tmp_path / "bg.wav"
    vocals = tmp_path / "vocals.wav"
    for p in (bg, vocals):
        subprocess.run(["ffmpeg", "-y", "-loglevel", "error", "-f", "lavfi", "-i",
                        "sine=frequency=200:sample_rate=44100:duration=4", "-ac", "2", str(p)], check=True)
    take = tmp_path / "take.wav"
    make_wav(take, 1.0)
    line = {"startMs": 1000, "endMs": 1800}
    out = tmp_path / "out.mp4"
    cmd = build_render_command("ffmpeg", silent_video, bg, vocals, True, [(take, 900, 1000, 6.0, line)], out)
    subprocess.run(cmd, check=True, capture_output=True)
    assert audio_streams(out) == 1
