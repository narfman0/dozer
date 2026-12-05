"""Send WAV files to a running dozer-server the way the phone does, and print the event stream with timings.

    uv run python tools/send_wav.py --url http://localhost:8650 --key KEY tests/fixtures/capital-am_michael.wav
    ... --followup-ms 2000 FILE        speech 2 s after the last reply finished
    ... --barge FILE2 FILE1            send FILE1, and after its first sentence arrives send FILE2 as a barge-in
"""
import argparse
import asyncio
import json
import time
import uuid

import aiohttp


async def send(http, args, path, tag, **meta):
    form = aiohttp.FormData()
    meta = {"id": uuid.uuid4().hex, "device": args.device, "started_ms": int(time.time() * 1000), **meta}
    form.add_field("meta", json.dumps(meta), content_type="application/json")
    form.add_field("audio", open(path, "rb").read(), filename="s.wav", content_type="audio/wav")
    t0 = time.monotonic()
    events = []
    async with http.post(f"{args.url}/v1/segments", data=form,
                         headers={"Authorization": f"Bearer {args.key}"}) as resp:
        if resp.status != 200:
            print(f"[{tag}] HTTP {resp.status}: {await resp.text()}")
            return events
        async for line in resp.content:
            event = json.loads(line)
            events.append(event)
            print(f"[{tag}] +{time.monotonic() - t0:5.2f}s {json.dumps(event)}", flush=True)
            if args.barge and tag == "first" and event["type"] == "sentence" and event["index"] == 0:
                asyncio.get_running_loop().create_task(
                    send(http, args, args.barge, "barge", speaking=True, heard=event["text"]))
    return events


async def main():
    p = argparse.ArgumentParser()
    p.add_argument("--url", default="http://localhost:8650")
    p.add_argument("--key", required=True)
    p.add_argument("--device", default="cli")
    p.add_argument("--followup-ms", type=int)
    p.add_argument("--barge")
    p.add_argument("wav")
    args = p.parse_args()
    meta = {"since_reply_ms": args.followup_ms} if args.followup_ms is not None else {}
    async with aiohttp.ClientSession() as http:
        await send(http, args, args.wav, "first", **meta)
        await asyncio.sleep(0)
        pending = [t for t in asyncio.all_tasks() if t is not asyncio.current_task()]
        await asyncio.gather(*pending)


asyncio.run(main())
