"""TV smoke test. Run only on a clean disposable emulator. All media and identities are synthetic."""
import asyncio
import json
from pathlib import Path
import re
import subprocess
import sys
import time
import xml.etree.ElementTree as ET

from aiohttp import web
import imageio_ffmpeg

OUT = Path("tv-results")
PKG = "uk.co.tsasystems.tvhub"
TOKEN = "fixture-only"
NAMES = ["Porch", "Garden", "Drive", "Hall"]
CALLS = []
FEEDS = [dict(entity_id="camera." + n.lower(), state="idle",
              attributes=dict(client_id="frigate", camera_name=n.lower(), friendly_name=n)) for n in NAMES]
LIGHTS = ["Pendant", "Reading lamp", "Fireplace", "Wall lights", "Blinds"]


def record(value):
    print("Fixture received", value, flush=True)
    CALLS.append(value)


def result(cmd):
    kind = cmd["type"]
    record(kind)
    now = int(time.time())
    if kind == "config_entries/get" and cmd.get("domain") == "music_assistant":
        return [dict(state="loaded", entry_id="sample")]
    if kind == "camera/stream":
        record("stream:" + cmd["entity_id"])
        return {"url": "/live.m3u8"}
    if kind == "frigate/events/get":
        return json.dumps([dict(id="001-event", label="person", camera="porch", start_time=now-60,
                                end_time=now-35, has_clip=True, has_snapshot=True)])
    if kind == "frigate/recordings/get":
        t = cmd["after"]
        return json.dumps([dict(start_time=t, end_time=min(t+240, cmd["before"]))])
    return {}


async def serve(request):
    path = request.path
    if path == "/api/websocket":
        socket = web.WebSocketResponse()
        await socket.prepare(request)
        await socket.send_json({"type": "auth_required"})
        auth = await socket.receive_json()
        assert auth["access_token"] == TOKEN
        await socket.send_json({"type": "auth_ok"})
        async for packet in socket:
            cmd = packet.json()
            await socket.send_json(dict(id=cmd["id"], type="result", success=True, result=result(cmd)))
            if cmd["type"] == "subscribe_entities":
                states = {"light.item" + str(i): {"s": "on" if i % 2 == 0 else "off",
                          "a": {"friendly_name": name, "brightness": 180}} for i, name in enumerate(LIGHTS)}
                await socket.send_json(dict(id=cmd["id"], type="event", event={"a": states}))
        return socket
    if path.startswith("/api/") or path == "/layout":
        if request.headers.get("Authorization") != "Bearer " + TOKEN:
            raise web.HTTPUnauthorized()
    elif request.headers.get("Authorization"):
        record("unexpected credentials")
        raise web.HTTPForbidden()
    record(path)
    if path == "/api/template":
        return web.json_response([["media_player.one", "First speaker"], ["media_player.two", "Second speaker"]])
    if path == "/api/services/music_assistant/get_library":
        data = await request.json()
        items = [dict(uri="sample://album", name="Fixture album")] if data["media_type"] == "album" else []
        return web.json_response(dict(service_response=dict(items=items)))
    if path == "/api/services/music_assistant/play_media":
        record("played:" + (await request.json())["entity_id"])
        return web.json_response([])
    if path == "/api/states":
        return web.json_response(FEEDS)
    if path == "/lovelace":
        return web.FileResponse(Path(__file__).with_name("dashboard-fixture.html"))
    if path.startswith("/verified/"):
        return web.Response()
    if path == "/layout":
        return web.json_response(dict(theme="dusk", title="Living room", sections=["tiles", "music", "dashboards", "apps"],
            dashboards=[dict(name="Overview", path="/lovelace")], music_player="media_player.one",
            tiles=[{"entity": "light.item"+str(i), "name": n} for i, n in enumerate(LIGHTS)]))
    if path.startswith("/api/frigate/frigate/recording/"):
        return web.FileResponse("test.mp4")
    if path.startswith(("/api/frigate/frigate/thumbnail/", "/api/camera_proxy/")):
        return web.FileResponse("poster.jpg")
    if path in ("/live.m3u8", "/live0.ts"):
        return web.FileResponse(path[1:])
    raise web.HTTPNotFound()


def adb(*args):
    return subprocess.check_output(["adb", *args], timeout=40)


def capture(name):
    (OUT / (name + ".png")).write_bytes(adb("exec-out", "screencap", "-p"))


def dump():
    adb("shell", "uiautomator", "dump", "/sdcard/test.xml")
    xml = adb("exec-out", "cat", "/sdcard/test.xml")
    (OUT / "last-ui.xml").write_bytes(xml)
    root = ET.fromstring(xml)
    cells = []
    for node in root.iter("node"):
        if node.get("focusable") != "true":
            continue
        text = " ".join(c.get("text") or c.get("content-desc") or "" for c in node.iter("node")).strip()
        a,b,c,d = map(int, re.findall(r"-?\d+", node.get("bounds")))
        cells.append((text,(a+c)//2,(b+d)//2,node.get("focused") == "true"))
    return cells


def key(name):
    adb("shell", "input", "keyevent", "KEYCODE_" + name)
    time.sleep(.55)


def activate(label, *, exact=False):
    for _ in range(10):
        nodes = dump()
        print("Controls", nodes, flush=True)
        target = next((n for n in nodes if (n[0] == label if exact else label in n[0])), None)
        focus = next((n for n in nodes if n[3]), None)
        if not target:
            time.sleep(1)
            continue
        if target[3]:
            key("DPAD_CENTER")
            return
        if not focus:
            key("DPAD_DOWN")
        elif abs(target[2] - focus[2]) > 45:
            key("DPAD_DOWN" if target[2] > focus[2] else "DPAD_UP")
        else:
            key("DPAD_RIGHT" if target[1] > focus[1] else "DPAD_LEFT")
    raise AssertionError("D-pad could not reach " + label)


def expect(prefix, count=1):
    for _ in range(40):
        if sum(call.startswith(prefix) for call in CALLS) >= count:
            return
        time.sleep(.5)
    raise AssertionError("Missing " + prefix)


def check_speakers():
    expect("/api/services/music_assistant/get_library")
    for _ in range(5):
        nodes = dump()
        if any("Open Music Assistant" in n[0] and n[3] for n in nodes):
            break
        key("DPAD_DOWN")
    else:
        raise AssertionError(f"Cannot reach Music Assistant: {nodes}")
    key("DPAD_RIGHT")
    adb("shell", "input", "keyevent", "--longpress", "KEYCODE_DPAD_CENTER")
    time.sleep(2)
    capture("speakers")
    assert any("Second speaker" in n[0] for n in dump())
    assert not any(x.startswith("played:") for x in CALLS)
    activate("Second speaker")
    expect("played:media_player.two")
    assert [x for x in CALLS if x.startswith("played:")] == ["played:media_player.two"]


def check_dashboard():
    key("DPAD_LEFT")
    key("DPAD_DOWN")
    activate("Overview")
    expect("/verified/legacy")
    expect("/verified/current")
    key("BACK")
    for _ in range(3):
        key("DPAD_UP")


def check_permissions():
    activate("Settings")
    activate("Permissions", exact=True)
    found = set()
    for _ in range(13):
        nodes = dump()
        focused = next((n[0] for n in nodes if n[3]), "")
        print("Permission focus", focused, flush=True)
        for label in ("Accessibility service", "Home button", "Notification access", "App notifications", "Turn the TV on"):
            if label in focused:
                found.add(label)
        if "App notifications" in focused:
            capture("notifications")
        if "Turn the TV on" in focused:
            break
        key("DPAD_DOWN")
    assert len(found) == 5, found
    key("BACK")
    key("BACK")


def exercise(apk):
    try:
        adb("shell", "input", "keyevent", "82")
        adb("shell", "wm", "size", "1280x720")
        adb("shell", "wm", "density", "213")
        adb("shell", "settings", "put", "secure", "show_ime_with_hard_keyboard", "0")
        adb("reverse", "tcp:8123", "tcp:8123")
        adb("install", "-r", apk)
        launch = ("shell", "am", "start", "-W", "-n", PKG + "/.launcher.LauncherActivity")
        adb(*launch)
        time.sleep(4)
        capture("setup")
        assert any("Pair with phone" in n[0] for n in dump())
        adb("shell", "am", "broadcast", "-n", PKG + "/.service.ProvisionReceiver", "-a", PKG + ".PROVISION",
            "--es", "ha_url", "http://127.0.0.1:8123", "--es", "ha_token", TOKEN, "--es", "integration", "none",
            "--es", "launcher_config_url", "/layout", "--es", "admin_port", "0")
        adb("shell", "am", "force-stop", PKG)
        adb(*launch)
        expect("/layout")
        expect("subscribe_entities")
        time.sleep(3)
        capture("launcher")
        check_speakers()
        check_dashboard()
        activate("Cameras")
        expect("/live0.ts", 2)
        activate("4 views")
        # The first two players stay attached when the second row appears.
        for name in NAMES:
            expect("stream:camera." + name.lower())
        expect("/live0.ts", 4)
        activate("Events")
        expect("/api/frigate/frigate/thumbnail/")
        activate("Person")
        expect("/api/frigate/frigate/recording/")
        time.sleep(2)
        key("BACK")
        time.sleep(1)
        activate("Recordings")
        expect("frigate/recordings/get")
        activate("Until")
        expect("/api/frigate/frigate/recording/", 2)
        time.sleep(2)
        key("BACK")
        time.sleep(1)
        key("BACK")
        time.sleep(1)
        assert any("Cameras" in n[0] for n in dump())
        check_permissions()
        assert "unexpected credentials" not in CALLS
        print("TV smoke test passed", flush=True)
    finally:
        capture("last")
        (OUT / "app.log").write_bytes(adb("logcat", "-d", "-t", "700"))


async def main():
    ffmpeg = imageio_ffmpeg.get_ffmpeg_exe()
    def encode(*args):
        subprocess.run([ffmpeg, "-loglevel", "error", "-y", *args], check=True)
    encode("-f", "lavfi", "-i", "testsrc2=size=320x180:rate=12", "-t", "8", "-vcodec", "libx264",
           "-preset", "ultrafast", "-movflags", "+faststart", "test.mp4")
    encode("-i", "test.mp4", "-c", "copy", "-f", "hls", "-hls_time", "10", "live.m3u8")
    encode("-i", "test.mp4", "-frames:v", "1", "poster.jpg")
    app = web.Application()
    app.router.add_route("*", "/{path:.*}", serve)
    runner = web.AppRunner(app)
    await runner.setup()
    await web.TCPSite(runner, "127.0.0.1", 8123).start()
    try:
        await asyncio.to_thread(exercise, sys.argv[1])
    finally:
        await runner.cleanup()


if __name__ == "__main__":
    asyncio.run(main())
