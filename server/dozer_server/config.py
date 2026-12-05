"""Server configuration, parsed once from TOML into a frozen dataclass."""
from __future__ import annotations

import os
import tomllib
from dataclasses import dataclass
from pathlib import Path

DEFAULT_NAMES = ("dozer", "doza", "doser", "dozier", "dozor", "dozy", "dozey", "dosa", "dowser", "dozar")


@dataclass(frozen=True)
class Config:
    api_key: str
    stt_url: str
    hermes_url: str
    hermes_key: str
    log_dir: Path
    host: str = "0.0.0.0"
    port: int = 8650
    stt_model: str = "Systran/faster-distil-whisper-small.en"
    conversation: str = "dozer"
    names: tuple[str, ...] = DEFAULT_NAMES
    followup_window_s: float = 8.0
    max_unnamed_turns: int = 3
    first_notice_s: float = 3.0
    notice_every_s: float = 45.0
    loose_names: bool = True
    log_hint: str = ""        # how Hermes reaches the log; empty means log_dir on Hermes' own disk


def _hermes_key_from_env_file(path: Path) -> str:
    if not path.exists():
        return ""
    for line in path.read_text().splitlines():
        if line.startswith("API_SERVER_KEY="):
            return line.split("=", 1)[1].strip().strip("\"'")
    return ""


def load(path: Path) -> Config:
    raw = tomllib.loads(path.read_text())
    stt = raw.get("stt", {})
    hermes = raw.get("hermes", {})
    key = (hermes.get("key") or os.environ.get("HERMES_API_KEY")
           or _hermes_key_from_env_file(Path.home() / ".hermes" / ".env"))
    if not key:
        raise SystemExit("No Hermes API key: set [hermes] key, HERMES_API_KEY, or API_SERVER_KEY in ~/.hermes/.env")
    api_key = raw.get("api_key", "")
    if not api_key or api_key == "CHANGE_ME":
        raise SystemExit("Set api_key in the config (the phone's bearer token)")
    return Config(
        api_key=api_key,
        stt_url=stt["url"].rstrip("/"),
        stt_model=stt.get("model", Config.stt_model),
        hermes_url=hermes["url"].rstrip("/"),
        hermes_key=key,
        conversation=hermes.get("conversation", "dozer"),
        log_dir=Path(raw.get("log_dir", "~/.local/share/dozer/log")).expanduser(),
        host=raw.get("host", "0.0.0.0"),
        port=int(raw.get("port", 8650)),
        names=tuple(n.lower() for n in raw.get("names", DEFAULT_NAMES)),
        followup_window_s=float(raw.get("followup_window_s", 8.0)),
        max_unnamed_turns=int(raw.get("max_unnamed_turns", 3)),
        first_notice_s=float(raw.get("first_notice_s", 3.0)),
        notice_every_s=float(raw.get("notice_every_s", 45.0)),
        loose_names=bool(raw.get("loose_names", True)),
        log_hint=str(raw.get("log_hint", "")),
    )
