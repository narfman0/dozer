"""Behaviour of the segment endpoint against fake speech-to-text and Hermes servers."""
import asyncio
import json
from datetime import datetime

import aiohttp
import pytest
from aiohttp import web

from dozer_server.app import create_app
from dozer_server.config import Config

KEY = "test-key"


class Fakes:
    """One aiohttp app standing in for both speaches and Hermes."""

    def __init__(self):
        self.transcripts: list[str] = []      # popped in order, one per STT call
        self.stt_status = 200
        self.hermes_inputs: list[str] = []
        self.reply = ["The capital ", "of France is Paris. ", "It is on the Seine."]
        self.hang_after = None                # stream this many deltas, then never finish
        self.hermes_disconnected = asyncio.Event()

    async def stt(self, request):
        await request.post()
        if self.stt_status != 200:
            return web.Response(status=self.stt_status)
        return web.json_response({"text": self.transcripts.pop(0)})

    async def hermes(self, request):
        body = await request.json()
        assert request.headers["Authorization"] == "Bearer hermes-key"
        assert body["conversation"] == "dozer" and body["stream"] is True and "Dozer" in body["instructions"]
        reply, hang_after = self.reply, self.hang_after      # as set when the turn began
        self.hermes_inputs.append(body["input"])
        resp = web.StreamResponse(headers={"Content-Type": "text/event-stream"})
        await resp.prepare(request)
        try:
            for i, delta in enumerate([*reply, ""]):
                if hang_after is not None and i >= hang_after:
                    await asyncio.sleep(3600)
                await resp.write(b"data: " + json.dumps({"type": "response.output_text.delta", "delta": delta}).encode() + b"\n\n")
            await resp.write(b"data: " + json.dumps({"type": "response.completed"}).encode() + b"\n\n")
        except (asyncio.CancelledError, ConnectionError):
            self.hermes_disconnected.set()
            raise
        return resp

    async def health(self, request):
        return web.json_response({"ok": True})

    async def models(self, request):
        ok = request.headers.get("Authorization") == "Bearer hermes-key"
        return web.json_response({"data": []}, status=200 if ok else 401)

    def app(self):
        app = web.Application()
        app.add_routes([web.post("/v1/audio/transcriptions", self.stt), web.post("/v1/responses", self.hermes),
                        web.get("/health", self.health), web.get("/v1/models", self.models)])
        return app


@pytest.fixture
async def env(aiohttp_server, aiohttp_client, tmp_path):
    fakes = Fakes()
    backend = await aiohttp_server(fakes.app())
    base = str(backend.make_url("")).rstrip("/")
    cfg = Config(api_key=KEY, stt_url=base, hermes_url=base, hermes_key="hermes-key", log_dir=tmp_path / "log")
    client = await aiohttp_client(create_app(cfg))
    return fakes, client, cfg


def _form(**meta):
    form = aiohttp.FormData()
    form.add_field("meta", json.dumps(meta), content_type="application/json")
    form.add_field("audio", b"RIFFfake", filename="s.wav", content_type="audio/wav")
    return form


async def post(client, **meta):
    resp = await client.post("/v1/segments", data=_form(**meta), headers={"Authorization": f"Bearer {KEY}"})
    assert resp.status == 200, await resp.text()
    return [json.loads(line) async for line in resp.content]


def log_text(cfg):
    return (cfg.log_dir / f"{datetime.now():%Y-%m-%d}.md").read_text()


async def test_rejects_missing_or_wrong_key(env):
    _, client, _ = env
    assert (await client.post("/v1/segments", data=_form())).status == 401
    assert (await client.get("/v1/log", headers={"Authorization": "Bearer nope"})).status == 401
    assert (await client.get("/health")).status == 200


async def test_ambient_speech_is_logged_and_not_sent_to_hermes(env):
    fakes, client, cfg = env
    fakes.transcripts = ["We should move the hay."]
    events = await post(client, id="a1")
    assert events == [{"type": "transcript", "text": "We should move the hay.", "noise": False,
                       "addressed": False, "duplicate": False, "kind": "speech"}]
    assert fakes.hermes_inputs == []
    assert "[you] We should move the hay." in log_text(cfg)


async def test_noise_is_neither_logged_nor_answered(env):
    fakes, client, cfg = env
    fakes.transcripts = ["Thank you."]
    events = await post(client, id="n1", since_reply_ms=100)
    assert events[0]["noise"] is True and events[0]["addressed"] is False and len(events) == 1
    assert not cfg.log_dir.exists()


async def test_named_speech_gets_a_reply_in_sentences_and_both_sides_are_logged(env):
    fakes, client, cfg = env
    fakes.transcripts = ["Dozer, what is the capital of France?"]
    events = await post(client, id="q1")
    assert events[0]["addressed"] is True
    assert [e["text"] for e in events if e["type"] == "sentence"] == ["The capital of France is Paris.", "It is on the Seine."]
    assert events[-1] == {"type": "done"}
    assert fakes.hermes_inputs == ["Dozer, what is the capital of France?"]
    text = log_text(cfg)
    assert "[you] Dozer, what is the capital of France?" in text
    assert "[dozer] The capital of France is Paris. It is on the Seine." in text


async def test_follow_up_inside_the_window_needs_no_name(env):
    fakes, client, _ = env
    fakes.transcripts = ["And of Spain?", "And of Italy?"]
    assert (await post(client, id="f1", since_reply_ms=3000))[0]["addressed"] is True
    assert (await post(client, id="f2", since_reply_ms=20000))[0]["addressed"] is False
    assert fakes.hermes_inputs == ["And of Spain?"]


async def test_retried_segment_is_not_logged_or_answered_twice(env):
    fakes, client, cfg = env
    fakes.transcripts = ["Dozer, hello."]
    await post(client, id="same")
    events = await post(client, id="same")
    assert events == [{"type": "transcript", "text": "", "noise": False, "addressed": False, "duplicate": True,
                       "kind": "duplicate"}]
    assert len(fakes.hermes_inputs) == 1 and log_text(cfg).count("[you]") == 1


async def test_stt_failure_returns_502_and_a_retry_then_succeeds(env):
    fakes, client, cfg = env
    fakes.stt_status = 500
    resp = await client.post("/v1/segments", data=_form(id="r1"), headers={"Authorization": f"Bearer {KEY}"})
    assert resp.status == 502
    fakes.stt_status, fakes.transcripts = 200, ["Move the hay."]
    assert (await post(client, id="r1"))[0]["text"] == "Move the hay."


async def _start_hanging_reply(fakes, client):
    """Begin a reply that streams one sentence and then stalls. Returns the open response."""
    fakes.transcripts.append("Dozer, count to forty.")
    fakes.reply, fakes.hang_after = ["One. ", "Two. ", "Three."], 2
    resp = await client.post("/v1/segments", data=_form(id="long"), headers={"Authorization": f"Bearer {KEY}"})
    assert json.loads(await resp.content.readline())["addressed"] is True
    assert json.loads(await resp.content.readline())["text"] == "One. Two."
    return resp


async def test_speaking_over_a_reply_stops_it_and_tells_hermes_what_was_heard(env):
    fakes, client, cfg = env
    first = await _start_hanging_reply(fakes, client)
    fakes.transcripts.append("No, tell me about Spain.")
    fakes.reply, fakes.hang_after = ["Madrid."], None
    events = await post(client, id="barge", speaking=True, heard="One.")
    assert events[0]["addressed"] is True and events[-1] == {"type": "done"}
    assert json.loads(await first.content.readline()) == {"type": "cancelled"}
    await asyncio.wait_for(fakes.hermes_disconnected.wait(), 2)   # the first Hermes turn was really interrupted
    assert 'you were answering "Dozer, count to forty." and had said "One."' in fakes.hermes_inputs[1]
    assert fakes.hermes_inputs[1].endswith("\nNo, tell me about Spain.")
    text = log_text(cfg)
    assert "[dozer, cut off after] One." in text and "[dozer] Madrid." in text


async def test_speaking_over_a_fully_generated_reply_reports_what_was_heard(env):
    fakes, client, _ = env
    fakes.transcripts = ["Dozer, what is the capital of France?", "No, Spain."]
    await post(client, id="q")                       # generation finished; the phone is still playing it
    await post(client, id="b", speaking=True, heard="The capital of France is Paris.")
    assert fakes.hermes_inputs[1] == (
        "[Voice: the user spoke over your previous reply and it was stopped. They heard only this much of it: "
        '"The capital of France is Paris.". What they said replaces or redirects it.]\nNo, Spain.')
    assert "[dozer, cut off after] The capital of France is Paris." in log_text(env[2])


async def test_user_who_keeps_talking_before_any_reply_gets_one_merged_turn(env):
    fakes, client, cfg = env
    fakes.transcripts.append("Dozer, remind me")
    fakes.reply, fakes.hang_after = ["Sure."], 0     # the first turn never produces anything
    first = await client.post("/v1/segments", data=_form(id="p1"), headers={"Authorization": f"Bearer {KEY}"})
    await first.content.readline()
    while not fakes.hermes_inputs:
        await asyncio.sleep(0.01)
    fakes.transcripts.append("to call the farrier.")
    fakes.reply, fakes.hang_after = ["Okay."], None
    await post(client, id="p2", speaking=True, heard="")
    assert fakes.hermes_inputs == ["Dozer, remind me", "Dozer, remind me to call the farrier."]


async def test_the_phones_own_speech_picked_up_by_the_mic_is_ignored(env):
    fakes, client, cfg = env
    first = await _start_hanging_reply(fakes, client)
    fakes.transcripts.append("one two")
    events = await post(client, id="echo", speaking=True, heard="")
    assert events[0]["noise"] is True and events[0]["addressed"] is False and events[0]["kind"] == "echo"
    assert len(fakes.hermes_inputs) == 1 and "one two" not in log_text(cfg)
    first.close()


async def test_the_phones_own_reply_heard_just_after_it_finished_is_not_a_follow_up(env):
    fakes, client, cfg = env
    fakes.transcripts = ["Dozer, what is the capital of France?", "The capital of Francis Paris"]
    await post(client, id="q")
    events = await post(client, id="e", since_reply_ms=0)     # as heard on a real phone
    assert events[0]["kind"] == "echo" and events[0]["addressed"] is False
    assert len(fakes.hermes_inputs) == 1 and "Francis" not in log_text(cfg)


async def test_a_conversation_without_the_name_stops_after_three_answers(env):
    fakes, client, cfg = env
    fakes.reply = ["Fine."]
    fakes.transcripts = ["Dozer, hello.", "Why?", "Sorry.", "Quite a bit.", "And another thing.", "Dozer, still there?",
                         "Good."]
    await post(client, id="n0")
    answered = [(await post(client, id=f"n{i}", since_reply_ms=500))[0] for i in range(1, 5)]
    assert [e["addressed"] for e in answered] == [True, True, True, False]
    assert answered[3]["kind"] == "unprompted" and "[you] And another thing." in log_text(cfg)
    assert (await post(client, id="n5"))[0]["addressed"] is True          # the name starts it again
    assert (await post(client, id="n6", since_reply_ms=500))[0]["addressed"] is True
    assert len(fakes.hermes_inputs) == 6


async def test_noise_while_speaking_does_not_stop_the_reply(env):
    fakes, client, _ = env
    first = await _start_hanging_reply(fakes, client)
    fakes.transcripts.append("")
    events = await post(client, id="cough", speaking=True, heard="One.")
    assert events == [{"type": "transcript", "text": "", "noise": True, "addressed": False, "duplicate": False,
                       "kind": "noise"}]
    assert not fakes.hermes_disconnected.is_set() and len(fakes.hermes_inputs) == 1
    first.close()


async def test_phone_disconnect_mid_reply_interrupts_hermes(env):
    fakes, client, cfg = env
    first = await _start_hanging_reply(fakes, client)
    first.close()
    await asyncio.wait_for(fakes.hermes_disconnected.wait(), 2)
    for _ in range(50):
        if "cut off" in log_text(cfg):
            break
        await asyncio.sleep(0.02)
    assert "[dozer, cut off after] One. Two." in log_text(cfg)


async def test_status_reports_backends_and_catches_a_wrong_hermes_key(env, aiohttp_client):
    fakes, client, cfg = env
    auth = {"Authorization": f"Bearer {KEY}"}
    assert await (await client.get("/v1/status", headers=auth)).json() == {
        "ok": True, "stt": True, "hermes": True, "version": "0.1.0"}
    from dataclasses import replace
    bad = await aiohttp_client(create_app(replace(cfg, hermes_key="wrong")))
    body = await (await bad.get("/v1/status", headers=auth)).json()
    assert body["ok"] is False and body["stt"] is True and body["hermes"] is False


async def test_a_slow_turn_says_one_moment_then_still_working_and_then_answers(env, aiohttp_client):
    from dataclasses import replace
    fakes, _, cfg = env
    client = await aiohttp_client(create_app(replace(cfg, first_notice_s=0.05, notice_every_s=0.05)))
    fakes.transcripts = ["Dozer, describe the party's barbarian."]
    fakes.reply, fakes.hang_after = ["She is a barbarian."], 0
    resp = await client.post("/v1/segments", data=_form(id="slow"), headers={"Authorization": f"Bearer {KEY}"})
    lines = [json.loads(await resp.content.readline()) for _ in range(3)]
    assert [(e["type"], e.get("text"), e.get("notice")) for e in lines[1:]] == [
        ("sentence", "One moment.", True), ("sentence", "Still working on it.", True)]
    assert "One moment" not in log_text(cfg).split("[you]")[-1]      # notices are not part of the reply
    resp.close()


def test_hermes_is_told_where_the_log_is():
    from dataclasses import replace
    from pathlib import Path
    from dozer_server.backends import voice_instructions
    cfg = Config(api_key=KEY, stt_url="x", hermes_url="x", hermes_key="k", log_dir=Path("/log"))
    assert "in /log;" in voice_instructions(cfg)
    remote = voice_instructions(replace(cfg, log_hint="on the host nas in /data/dozer/log (read them with ssh nas)"))
    assert "ssh nas" in remote and "in /log;" not in remote


async def test_a_quick_answer_gets_no_notice(env):
    fakes, client, _ = env
    fakes.transcripts = ["Dozer, what is the capital of France?"]
    events = await post(client, id="quick")
    assert not any(e.get("notice") for e in events)


async def test_log_endpoint_returns_todays_transcript(env):
    fakes, client, _ = env
    fakes.transcripts = ["Move the hay."]
    await post(client, id="l1")
    resp = await client.get("/v1/log", headers={"Authorization": f"Bearer {KEY}"})
    assert "[you] Move the hay." in await resp.text()
    assert (await client.get("/v1/log?date=../etc", headers={"Authorization": f"Bearer {KEY}"})).status == 400
