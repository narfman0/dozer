"""Pure text helpers: wake-name matching, noise filtering, and sentence chunking for speech."""
from __future__ import annotations

import re

# Phrases Whisper tends to produce from silence or noise. Compared after lower-casing and stripping punctuation.
_HALLUCINATIONS = frozenset({
    "", "you", "thank you", "thanks", "thanks for watching", "thank you for watching", "bye",
    "so", "uh", "um", "hmm", "mm", "oh", "the", "i", "music", "applause", "silence", "blank audio",
})
_PUNCT = re.compile(r"[^\w\s']")


def normalize(text: str) -> str:
    return " ".join(_PUNCT.sub(" ", text.lower()).split())


def is_noise(text: str) -> bool:
    """True for transcripts that carry no speech worth logging or acting on."""
    return normalize(text) in _HALLUCINATIONS


def is_echo(text: str, reply: list[str]) -> bool:
    """True when a transcript heard during playback is the phone picking up its own speaker (a heuristic)."""
    words = normalize(text).split()
    said = set(normalize(" ".join(reply)).split())
    return len(words) >= 2 and sum(w in said for w in words) >= 0.8 * len(words)


# Words that can start a request but cannot grammatically follow "those are" in ordinary speech.
_COMMAND_WORDS = frozenset({
    "count", "describe", "tell", "remind", "give", "find", "add", "show", "play", "stop", "check", "please",
    "how", "who", "can", "could", "is", "do", "does", "did", "what's", "whats",
})
_MISHEARD_NAME = frozenset({"those", "dows", "does"})
_LEAD_INS = frozenset({"hey", "okay", "ok", "so"})


def _misheard_name(words: list[str]) -> bool:
    """Whisper often writes "Dozer, count to three" as "Those are count to three". Accept that shape only."""
    start = 1 if words and words[0] in _LEAD_INS else 0
    w = words[start:start + 3]
    return len(w) == 3 and w[0] in _MISHEARD_NAME and w[1] == "are" and w[2] in _COMMAND_WORDS


def is_addressed(text: str, names: tuple[str, ...], loose: bool = False) -> bool:
    words = normalize(text).split()
    plain = [w.removesuffix("'s") for w in words]
    return any(w in names for w in plain) or (loose and _misheard_name(words))


_FENCE = "```"
_LINK = re.compile(r"\[([^\]]+)\]\([^)]+\)")
_URL = re.compile(r"https?://\S+")
_MARKUP = re.compile(r"[*_`#>|]+")
_BULLET = re.compile(r"^\s*(?:[-+*]|\d+[.)])\s+")
_BOUNDARY = re.compile(r"([.!?]+[\"')\]]*)(\s+)|\n+")


def clean_for_speech(text: str) -> str:
    text = _LINK.sub(r"\1", text)
    text = _URL.sub("a link", text)
    text = _BULLET.sub("", text)
    text = _MARKUP.sub("", text)
    return " ".join(text.split())


class SentenceChunker:
    """Turns streamed text deltas into speakable sentences. Code blocks are replaced by a short notice."""

    def __init__(self, min_chars: int = 8) -> None:
        self._buf = ""
        self._in_code = False
        self._min = min_chars

    def feed(self, delta: str) -> list[str]:
        self._buf += delta
        out: list[str] = []
        while True:
            piece = self._next()
            if piece is None:
                return out
            if piece:
                out.append(piece)

    def flush(self) -> list[str]:
        rest, self._buf = self._buf, ""
        if self._in_code:
            return []
        rest = clean_for_speech(rest.replace(_FENCE, ""))
        return [rest] if rest else []

    def _next(self) -> str | None:
        """One complete piece from the buffer, '' for a piece with nothing to say, None when more text is needed."""
        fence = self._buf.find(_FENCE)
        if self._in_code:
            if fence < 0:
                self._buf = self._buf[-2:]  # keep a possible partial fence
                return None
            self._buf = self._buf[fence + 3:]
            self._in_code = False
            return ""
        pos = 0
        while True:
            m = _BOUNDARY.search(self._buf, pos)
            if m is None or (0 <= fence < m.start()):
                break
            if len(clean_for_speech(self._buf[:m.end()])) >= self._min:
                piece, self._buf = self._buf[:m.end()], self._buf[m.end():]
                return clean_for_speech(piece)
            pos = m.end()
        if fence >= 0:
            piece, self._buf = self._buf[:fence], self._buf[fence + 3:]
            self._in_code = True
            spoken = clean_for_speech(piece)
            return (spoken + " " if spoken else "") + "Code omitted."
        return None
