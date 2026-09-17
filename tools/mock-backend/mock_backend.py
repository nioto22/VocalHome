"""Mock VocalHome backend implementing docs/websocket-protocol.md v1, for testing the Wear app.

It does not transcribe: the `final` text reports how much audio arrived, and every completed
recording is saved as a WAV file in ./recordings so the capture can be checked by ear.

Setup (once):
    python3 -m venv tools/mock-backend/.venv
    tools/mock-backend/.venv/bin/pip install websockets

Run:
    tools/mock-backend/.venv/bin/python tools/mock-backend/mock_backend.py [options]

Failure scenarios for the watch:
    --token SECRET        reject upgrades without "Authorization: Bearer SECRET" (HTTP 401)
    --ready-delay 3       wait before `ready` (to press Stop while the watch shows "Connecting")
    --max-duration-ms 5000  announce a short limit (the watch must auto-stop)
    --no-final            never answer `stop` (the watch must fail with a stop timeout)
    --fatal bad_format    answer `start` with a fatal error and close 1008
"""

import argparse
import asyncio
import json
import time
import wave
from datetime import datetime
from http import HTTPStatus
from pathlib import Path

from websockets.asyncio.server import serve
from websockets.exceptions import ConnectionClosed

START_TIMEOUT_S = 5.0
SUPPORTED_RATES = (16_000, 44_100, 48_000)


def log(session: str, message: str) -> None:
    print(f"{datetime.now():%H:%M:%S.%f}"[:-3] + f" [{session}] {message}", flush=True)


def build_handler(args: argparse.Namespace):
    recordings = Path(__file__).resolve().parent / "recordings"

    async def handler(ws) -> None:
        peer = f"{ws.remote_address[0]}:{ws.remote_address[1]}" if ws.remote_address else "?"
        tag = peer
        log(tag, f"connected {ws.request.path}")

        try:
            first = await asyncio.wait_for(ws.recv(), START_TIMEOUT_S)
        except asyncio.TimeoutError:
            log(tag, "no start within 5 s -> close 1008")
            await ws.send(json.dumps({"type": "error", "code": "timeout", "message": "no start", "fatal": True}))
            await ws.close(1008, "no start")
            return
        except ConnectionClosed as e:
            log(tag, f"closed before start: {e}")
            return

        start = json.loads(first) if isinstance(first, str) else {}
        if start.get("type") != "start":
            log(tag, f"first message is not start: {first!r:.200}")
            await ws.send(json.dumps({"type": "error", "code": "bad_format", "message": "start expected", "fatal": True}))
            await ws.close(1008, "start expected")
            return

        session_id = start.get("sessionId", "?")
        tag = f"{peer} {session_id[:8]}"
        fmt = start.get("format", {})
        rate = fmt.get("sampleRate")
        log(tag, f"start {json.dumps(start)}")

        def error_payload(code: str, message: str, fatal: bool) -> str:
            return json.dumps({"type": "error", "sessionId": session_id, "code": code, "message": message, "fatal": fatal})

        if start.get("protocolVersion") != 1:
            await ws.send(error_payload("unsupported_version", f"protocolVersion {start.get('protocolVersion')}", True))
            await ws.close(1008, "unsupported version")
            return
        if fmt.get("encoding") != "pcm_s16le" or fmt.get("channels") != 1 or rate not in SUPPORTED_RATES:
            await ws.send(error_payload("bad_format", f"unsupported format {fmt}", True))
            await ws.close(1008, "bad format")
            return
        if args.fatal:
            log(tag, f"sending fatal error {args.fatal}")
            await ws.send(error_payload(args.fatal, "forced by --fatal", True))
            await ws.close(1011 if args.fatal in ("transcription_failed", "internal") else 1008, args.fatal)
            return

        if args.ready_delay > 0:
            log(tag, f"waiting {args.ready_delay} s before ready")
            await asyncio.sleep(args.ready_delay)
        await ws.send(json.dumps({"type": "ready", "sessionId": session_id, "maxDurationMs": args.max_duration_ms}))
        ready_at = time.monotonic()
        log(tag, f"ready (maxDurationMs={args.max_duration_ms})")

        bytes_per_second = rate * 2
        max_bytes = args.max_duration_ms * bytes_per_second // 1000
        audio = bytearray()
        frames = 0
        too_long_sent = False
        next_partial_s = 1.0

        try:
            async for message in ws:
                if isinstance(message, bytes):
                    if len(message) == 0 or len(message) % 2:
                        log(tag, f"invalid audio frame of {len(message)} bytes -> fatal bad_format")
                        await ws.send(error_payload("bad_format", "odd or empty audio frame", True))
                        await ws.close(1008, "bad frame")
                        return
                    if too_long_sent:
                        continue
                    frames += 1
                    audio += message
                    if len(audio) >= max_bytes:
                        del audio[max_bytes:]
                        too_long_sent = True
                        log(tag, "maxDurationMs exceeded -> too_long (non fatal)")
                        await ws.send(error_payload("too_long", "maxDurationMs exceeded", False))
                    seconds = len(audio) / bytes_per_second
                    if seconds >= next_partial_s:
                        next_partial_s = int(seconds) + 1.0
                        await ws.send(json.dumps({
                            "type": "partial",
                            "sessionId": session_id,
                            "text": f"[mock] {seconds:.0f} s audio",
                        }))
                    continue

                msg = json.loads(message)
                kind = msg.get("type")
                if kind == "stop":
                    seconds = len(audio) / bytes_per_second
                    wall = time.monotonic() - ready_at
                    log(tag, f"stop: {len(audio)} bytes in {frames} frames = {seconds:.2f} s of audio ({wall:.2f} s since ready)")
                    path = save_wav(recordings, session_id, rate, audio)
                    log(tag, f"saved {path}")
                    if args.no_final:
                        log(tag, "--no-final: not answering stop")
                        continue
                    await ws.send(json.dumps({
                        "type": "final",
                        "sessionId": session_id,
                        "text": f"[mock] {seconds:.1f} s d'audio reçues à {rate} Hz",
                    }))
                    await ws.send(json.dumps({"type": "done", "sessionId": session_id}))
                    await ws.close(1000)
                    log(tag, "final + done sent, closed 1000")
                    return
                if kind == "cancel":
                    log(tag, f"cancel after {len(audio) / bytes_per_second:.2f} s of audio -> discarded, close 1000")
                    await ws.close(1000)
                    return
                log(tag, f"ignored text message {message!r:.200}")
        except ConnectionClosed as e:
            log(tag, f"connection closed by client or network: code={e.rcvd.code if e.rcvd else None} "
                     f"after {len(audio) / bytes_per_second:.2f} s of audio")

    return handler


def save_wav(directory: Path, session_id: str, rate: int, pcm: bytes) -> Path:
    directory.mkdir(parents=True, exist_ok=True)
    path = directory / f"{datetime.now():%Y%m%d-%H%M%S}-{session_id[:8]}.wav"
    with wave.open(str(path), "wb") as out:
        out.setnchannels(1)
        out.setsampwidth(2)
        out.setframerate(rate)
        out.writeframes(pcm)
    return path


async def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--host", default="0.0.0.0")
    parser.add_argument("--port", type=int, default=8080)
    parser.add_argument("--path", default="/ws/audio")
    parser.add_argument("--token", default="", help="require this Bearer token (HTTP 401 otherwise)")
    parser.add_argument("--max-duration-ms", type=int, default=60_000)
    parser.add_argument("--ready-delay", type=float, default=0.0)
    parser.add_argument("--no-final", action="store_true")
    parser.add_argument("--fatal", default="", help="error code to answer start with (fatal)")
    args = parser.parse_args()

    def process_request(connection, request):
        if request.path.split("?")[0] != args.path:
            return connection.respond(HTTPStatus.NOT_FOUND, "Not found\n")
        if args.token and request.headers.get("Authorization") != f"Bearer {args.token}":
            print(f"{datetime.now():%H:%M:%S} upgrade rejected: bad or missing token -> 401", flush=True)
            return connection.respond(HTTPStatus.UNAUTHORIZED, "Unauthorized\n")
        return None

    async with serve(build_handler(args), args.host, args.port, process_request=process_request, max_size=None) as server:
        print(f"Mock VocalHome backend on ws://{args.host}:{args.port}{args.path}"
              f"{' (token required)' if args.token else ''}", flush=True)
        await server.serve_forever()


if __name__ == "__main__":
    try:
        asyncio.run(main())
    except KeyboardInterrupt:
        pass
