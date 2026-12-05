"""Append-only daily transcript log, one markdown file per local day."""
from __future__ import annotations

from datetime import datetime
from pathlib import Path


class TranscriptLog:
    def __init__(self, directory: Path) -> None:
        self.directory = directory

    def path_for(self, when: datetime) -> Path:
        return self.directory / f"{when:%Y-%m-%d}.md"

    def append(self, when: datetime, speaker: str, text: str) -> None:
        """`when` is local time. `speaker` is 'you', 'dozer' or 'dozer, cut off after'."""
        self.directory.mkdir(parents=True, exist_ok=True)
        path = self.path_for(when)
        line = f"- {when:%H:%M:%S} [{speaker}] {' '.join(text.split())}\n"
        with path.open("a", encoding="utf-8") as f:
            if f.tell() == 0:
                f.write(f"# Dozer transcript {when:%Y-%m-%d}\n\n")
            f.write(line)
