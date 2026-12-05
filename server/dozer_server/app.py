"""The Dozer HTTP API. The phone uploads one speech segment per request and reads back a stream of JSON lines.

POST /v1/segments   multipart: `meta` (JSON) + `audio` (16 kHz mono WAV). Response: application/x-ndjson
    {"type": "transcript", "text": str, "noise": bool, "addressed": bool, "duplicate": bool, "kind": str}
        kind: speech | noise | echo (the phone's own reply picked up by its microphone) |
              unprompted (too many answers in a row without the name) | duplicate
    {"type": "sentence", "index": int, "text": str}      zero or more, only when addressed
        with "notice": true and index -1 it is not from Hermes: "One moment." while a slow turn has said nothing.
    Blank lines are keepalives and carry nothing.
    {"type": "done"} | {"type": "cancelled"} | {"type": "error", "message": str}     only when addressed
  meta: id (unique per segment, makes retries safe), device, started_ms (epoch ms when the speech began),
        speaking (the phone was playing a reply when the speech began), heard (what had been played of it),
        since_reply_ms (ms from the end of the last reply's playback to the start of this speech; omit if none).
GET /health         no auth.
GET /v1/status      reachability of speech-to-text and Hermes.
GET /v1/log?date=YYYY-MM-DD   that day's transcript (default today).
"""
from __future__ import annotations

import asyncio
import hmac
import json
import re
from collections import OrderedDict
from dataclasses import dataclass, field
from datetime import datetime

import aiohttp
from aiohttp import web

from . import __version__
from .backends import BackendError, hermes_deltas, transcribe
from .config import Config
from .log import TranscriptLog
from .text import SentenceChunker, is_addressed, is_echo, is_noise

MAX_AUDIO_BYTES = 4 * 1024 * 1024  # about two minutes of 16 kHz 16-bit mono
KEEPALIVE_S = 15.0                 # a blank line this often keeps the phone from giving up on a slow turn
FIRST_NOTICE, LATER_NOTICE = "One moment.", "Still working on it."
SEEN_IDS = 1000
CFG = web.AppKey("cfg", Config)
HTTP = web.AppKey("http", aiohttp.ClientSession)
LOG = web.AppKey("log", TranscriptLog)
DEVICES = web.AppKey("devices", dict)
SEEN = web.AppKey("seen", OrderedDict)


@dataclass
class Device:
    """Per-phone state: segments are handled in order, and at most one reply is being generated."""
    lock: asyncio.Lock = field(default_factory=asyncio.Lock)
    pump: asyncio.Task | None = None
    asked: str = ""                                      # the user's words for the turn in `pump`
    unnamed: int = 0                                     # answers in a row to speech that lacked the name
    generated: list[str] = field(default_factory=list)   # that turn's reply so far, in sentences


@dataclass(frozen=True)
class Meta:
    id: str
    device: str
    when: datetime
    speaking: bool
    heard: str
    since_reply_ms: float | None

    @staticmethod
    def parse(raw: str) -> "Meta":
        d = json.loads(raw)
        started = d.get("started_ms")
        when = datetime.fromtimestamp(started / 1000) if started else datetime.now()
        since = d.get("since_reply_ms")
        return Meta(id=str(d.get("id") or ""), device=str(d.get("device") or "phone"), when=when,
                    speaking=bool(d.get("speaking")), heard=str(d.get("heard") or ""),
                    since_reply_ms=float(since) if since is not None else None)


def _authorized(request: web.Request) -> bool:
    given = request.headers.get("Authorization", "")
    return hmac.compare_digest(given.encode(), f"Bearer {request.app[CFG].api_key}".encode())


@web.middleware
async def auth_middleware(request: web.Request, handler):
    if request.path != "/health" and not _authorized(request):
        return web.json_response({"error": "unauthorized"}, status=401)
    return await handler(request)


async def _read_upload(request: web.Request) -> tuple[Meta, bytes]:
    meta: Meta | None = None
    audio = b""
    async for part in await request.multipart():
        if not isinstance(part, aiohttp.BodyPartReader):
            continue
        if part.name == "meta":
            meta = Meta.parse(await part.text())
        elif part.name == "audio":
            data = bytearray()
            while chunk := await part.read_chunk(65536):
                data.extend(chunk)
                if len(data) > MAX_AUDIO_BYTES:
                    raise web.HTTPRequestEntityTooLarge(max_size=MAX_AUDIO_BYTES, actual_size=len(data))
            audio = bytes(data)
    if meta is None or not audio:
        raise web.HTTPBadRequest(text="need multipart fields 'meta' and 'audio'")
    return meta, audio


def hermes_input(text: str, meta: Meta, cut_question: str | None) -> tuple[str, str]:
    """(what to send Hermes, the user's words for this turn) for an addressed segment.

    `cut_question` is set when this segment stopped a turn that was still being generated. Hermes keeps
    nothing of such a turn, so its question is carried into this one.
    """
    if cut_question is not None and not meta.heard:
        asked = f"{cut_question} {text}"       # the user simply kept talking
        return asked, asked
    if cut_question is not None:
        return (f'[Voice: you were answering "{cut_question}" and had said "{meta.heard}" when the user '
                f"spoke over you. What they said replaces or redirects it.]\n{text}"), text
    if meta.speaking:
        heard = f'They heard only this much of it: "{meta.heard}".' if meta.heard else "They had heard none of it yet."
        return (f"[Voice: the user spoke over your previous reply and it was stopped. {heard} "
                f"What they said replaces or redirects it.]\n{text}"), text
    return text, text


async def _stop_reply(dev: Device, log: TranscriptLog, heard: str | None) -> bool:
    """Stop the turn being generated, if any, and log what the user got of it. True if one was stopped."""
    pump, dev.pump = dev.pump, None
    if pump is None or pump.done():
        return False
    pump.cancel()
    await asyncio.gather(pump, return_exceptions=True)
    got = heard if heard is not None else " ".join(dev.generated)
    log.append(datetime.now(), "dozer, cut off after", got or "(nothing)")
    return True


async def _pump(app: web.Application, dev: Device, text: str, queue: asyncio.Queue) -> None:
    """Stream one Hermes turn into `queue` as sentences. Cancelling this task interrupts the turn."""
    chunker = SentenceChunker()
    dev.generated = []

    def emit(sentences: list[str]) -> None:
        for s in sentences:
            queue.put_nowait({"type": "sentence", "index": len(dev.generated), "text": s})
            dev.generated.append(s)

    try:
        async for delta in hermes_deltas(app[HTTP], app[CFG], text):
            emit(chunker.feed(delta))
        emit(chunker.flush())
        app[LOG].append(datetime.now(), "dozer", " ".join(dev.generated) or "(no reply)")
        queue.put_nowait({"type": "done"})
    except asyncio.CancelledError:
        queue.put_nowait({"type": "cancelled"})
        raise
    except BackendError as e:
        queue.put_nowait({"type": "error", "message": str(e)})


async def handle_segment(request: web.Request) -> web.StreamResponse:
    app = request.app
    cfg, log = app[CFG], app[LOG]
    meta, audio = await _read_upload(request)
    dev: Device = app[DEVICES].setdefault(meta.device, Device())
    queue: asyncio.Queue = asyncio.Queue()
    pump: asyncio.Task | None = None

    async with dev.lock:
        duplicate = bool(meta.id) and meta.id in app[SEEN]
        if duplicate:
            text, noise, addressed, kind = "", False, False, "duplicate"
        else:
            try:
                text = await transcribe(app[HTTP], cfg, audio)
            except BackendError as e:
                return web.json_response({"error": str(e)}, status=502)  # nothing recorded: the phone retries
            followup = meta.since_reply_ms is not None and meta.since_reply_ms <= cfg.followup_window_s * 1000
            carried = meta.speaking or followup         # no name needed: talking over a reply, or just after one
            named = is_addressed(text, cfg.names, cfg.loose_names)
            echo = carried and is_echo(text, dev.generated)
            noise = is_noise(text) or echo
            if not noise:
                log.append(meta.when, "you", text)
            addressed = not noise and (named or (carried and dev.unnamed < cfg.max_unnamed_turns))
            if addressed:
                dev.unnamed = 0 if named else dev.unnamed + 1
            kind = ("echo" if echo else "noise" if noise else "speech" if addressed or not carried else "unprompted")
            if meta.id:
                app[SEEN][meta.id] = True
                while len(app[SEEN]) > SEEN_IDS:
                    app[SEEN].popitem(last=False)
            if addressed:
                cut = await _stop_reply(dev, log, meta.heard if meta.speaking else None)
                if meta.speaking and not cut:
                    # The reply was fully generated (and logged in full) but the user stopped its playback.
                    log.append(meta.when, "dozer, cut off after", meta.heard or "(nothing)")
                prompt, dev.asked = hermes_input(text, meta, dev.asked if cut else None)
                pump = dev.pump = asyncio.create_task(_pump(app, dev, prompt, queue))

    resp = web.StreamResponse(headers={"Content-Type": "application/x-ndjson", "Cache-Control": "no-store"})
    await resp.prepare(request)

    async def send(event: dict) -> None:
        await resp.write(json.dumps(event).encode() + b"\n")

    try:
        await send({"type": "transcript", "text": text, "noise": noise, "addressed": addressed,
                    "duplicate": duplicate, "kind": kind})
        loop = asyncio.get_running_loop()
        last_sound, notices = loop.time(), 0
        while pump is not None:
            due = last_sound + (cfg.first_notice_s if notices == 0 else cfg.notice_every_s)
            try:
                event = await asyncio.wait_for(queue.get(), min(KEEPALIVE_S, max(0.01, due - loop.time())))
            except asyncio.TimeoutError:
                if loop.time() < due:
                    await resp.write(b"\n")
                    continue
                # Hermes is busy with tools (or queued behind an earlier turn): say so, or the user hears nothing.
                event = {"type": "sentence", "index": -1, "text": FIRST_NOTICE if notices == 0 else LATER_NOTICE,
                         "notice": True}
            await send(event)
            if event["type"] != "sentence":
                break
            last_sound, notices = loop.time(), notices + 1
        await resp.write_eof()
    except (asyncio.CancelledError, ConnectionError):
        # The phone went away mid-reply. Stop generating unless a newer segment already took over.
        if pump is not None and dev.pump is pump:
            await asyncio.shield(_stop_reply(dev, log, None))
        raise
    return resp


async def handle_health(request: web.Request) -> web.Response:
    return web.json_response({"ok": True, "service": "dozer-server", "version": __version__})


async def handle_status(request: web.Request) -> web.Response:
    cfg, http = request.app[CFG], request.app[HTTP]

    async def up(url: str, key: str = "") -> bool:
        headers = {"Authorization": f"Bearer {key}"} if key else {}
        try:
            async with http.get(url, headers=headers, timeout=aiohttp.ClientTimeout(total=5)) as r:
                return r.status == 200
        except (aiohttp.ClientError, asyncio.TimeoutError):
            return False

    # /v1/models needs the key, so a wrong Hermes key shows up here and not on the first spoken request.
    stt, hermes = await asyncio.gather(up(f"{cfg.stt_url}/health"), up(f"{cfg.hermes_url}/v1/models", cfg.hermes_key))
    return web.json_response({"ok": stt and hermes, "stt": stt, "hermes": hermes, "version": __version__})


async def handle_log(request: web.Request) -> web.Response:
    date = request.query.get("date") or f"{datetime.now():%Y-%m-%d}"
    if not re.fullmatch(r"\d{4}-\d{2}-\d{2}", date):
        raise web.HTTPBadRequest(text="date must be YYYY-MM-DD")
    path = request.app[LOG].directory / f"{date}.md"
    return web.Response(text=path.read_text(encoding="utf-8") if path.exists() else "",
                        content_type="text/markdown")


async def _http_session(app: web.Application):
    app[HTTP] = aiohttp.ClientSession()
    yield
    for dev in app[DEVICES].values():
        if dev.pump is not None:
            dev.pump.cancel()
    await app[HTTP].close()


def create_app(cfg: Config) -> web.Application:
    app = web.Application(middlewares=[auth_middleware])
    app[CFG] = cfg
    app[LOG] = TranscriptLog(cfg.log_dir)
    app[DEVICES] = {}
    app[SEEN] = OrderedDict()
    app.cleanup_ctx.append(_http_session)
    app.add_routes([
        web.get("/health", handle_health),
        web.get("/v1/status", handle_status),
        web.get("/v1/log", handle_log),
        web.post("/v1/segments", handle_segment),
    ])
    return app
