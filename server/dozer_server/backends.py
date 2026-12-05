"""HTTP clients for the two services behind Dozer: speaches (speech-to-text) and Hermes (the agent)."""
from __future__ import annotations

import json
from collections.abc import AsyncIterator

import aiohttp

from .config import Config


class BackendError(Exception):
    pass


async def transcribe(http: aiohttp.ClientSession, cfg: Config, wav: bytes) -> str:
    form = aiohttp.FormData()
    form.add_field("file", wav, filename="segment.wav", content_type="audio/wav")
    form.add_field("model", cfg.stt_model)
    try:
        async with http.post(f"{cfg.stt_url}/v1/audio/transcriptions", data=form,
                             timeout=aiohttp.ClientTimeout(total=60)) as resp:
            if resp.status != 200:
                raise BackendError(f"speech-to-text returned HTTP {resp.status}")
            return ((await resp.json()).get("text") or "").strip()
    except aiohttp.ClientError as e:
        raise BackendError(f"speech-to-text unreachable: {e}") from e


def voice_instructions(cfg: Config) -> str:
    return (
        "You are Dozer, a voice assistant on the user's phone. Your reply is read aloud by a speech engine, "
        "so answer in one to three short plain sentences unless asked for more, with no markdown, lists, "
        "URLs or emoji. The input is speech-to-text and may contain transcription errors; if a request is "
        "unclear, ask. Ask for spoken confirmation before any destructive or irreversible action. "
        "The user is waiting in silence, so be quick: look in the most likely place first, give terminal "
        "commands a timeout of 20 seconds or less, and never search a whole home directory or disk. If the "
        "answer would take more than about half a minute of work, say what you found so far and ask whether "
        "to keep going. "
        f"Everything the phone hears is logged with timestamps, one file per day named YYYY-MM-DD.md, "
        f"{cfg.log_hint or f'in {cfg.log_dir}'}; search those files when asked what was said or noted earlier."
    )


async def hermes_deltas(http: aiohttp.ClientSession, cfg: Config, text: str) -> AsyncIterator[str]:
    """Text deltas of one Hermes turn. Closing the generator closes the stream, which interrupts the turn."""
    body = {"model": "hermes-agent", "input": text, "stream": True,
            "conversation": cfg.conversation, "instructions": voice_instructions(cfg)}
    headers = {"Authorization": f"Bearer {cfg.hermes_key}"}
    try:
        async with http.post(f"{cfg.hermes_url}/v1/responses", json=body, headers=headers,
                             timeout=aiohttp.ClientTimeout(total=None, sock_read=180)) as resp:
            if resp.status != 200:
                raise BackendError(f"Hermes returned HTTP {resp.status}")
            async for raw in resp.content:
                if not raw.startswith(b"data:"):
                    continue
                try:
                    event = json.loads(raw[5:])
                except ValueError:
                    continue
                kind = event.get("type")
                if kind == "response.output_text.delta":
                    yield event.get("delta", "")
                elif kind in ("response.failed", "error"):
                    raise BackendError("Hermes reported a failed turn")
    except aiohttp.ClientError as e:
        raise BackendError(f"Hermes unreachable: {e}") from e
