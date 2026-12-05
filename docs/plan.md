# Dozer — always-on phone assistant — investigation and plan

Name decided 2026-11-29: the app is **Dozer** (Tank's brother), and "Dozer" is also the wake word.

Date: 2026-11-29. Status: plan only, nothing built.

## 1. What exists today

**tank** (Rust, ~1.8k lines): wake word -> STT -> Matrix message -> wait for bot reply -> TTS.
It is a hotword-triggered push-to-talk, not a continuous listener. Read from source (not run):

- `main.rs::capture_short_chunk` opens a new cpal stream, sleeps 30 ms, and drops it, once per loop.
  Audio between iterations is lost and stream startup likely exceeds 30 ms. Wake word reliability is doubtful.
- `audio.rs::record_until_silence` sleeps a fixed 10 s. There is no VAD (`silence_frames` is computed and unused).
- STT is batch (POST WAV to speaches, local whisper fallback). The reply path waits for one complete Matrix
  message (30 s timeout). No streaming either way.
- Wake word is rustpotter v2 pinned to a git tag (v3 blocked by a candle-core dep conflict). Model: a custom keyword from 5 samples.
- Nothing is persisted: no notes, no transcript log.

Verdict: do not port tank. Its audio core would need a rewrite anyway, and Matrix is the wrong transport for
low latency. Reuse its ideas (speaches STT/TTS, wake word, config shape).

**hermes-wear** (Kotlin, ~850 lines) already does the hard client half:
- `HermesClient.kt`: streamed `POST /v1/responses` with a named server-side conversation, tested.
- `SpeechChunker.kt` (sentence chunking and markdown cleanup for TTS), `Speaker.kt` (Android TTS), `Prefs.kt`.
- Wear Compose UI and tile are NOT reusable on a phone. Everything else is.

**Server side (all verified live on the author's setup):**
- Hermes API server (port 8642): `/v1/responses` streaming, runs/SSE, sessions, `X-Hermes-Session-Id`.
  Capabilities report `audio_api: false` and `realtime_voice: false`, so the phone orchestrates STT -> Hermes -> TTS itself.
- speaches v0.8.2 on a home server (CPU only, no GPU): `/v1/audio/transcriptions`, `/v1/audio/speech`
  (Kokoro), and `/v1/realtime` (OpenAI-compatible websocket with server VAD, transcription-only mode).
- Tailscale: the phone, the Hermes host and the home server share a tailnet, so away-from-home works without
  new infra. LiveKit is also available on the home server.
- Toolchain here: Android SDK (platforms 34/36/37, build-tools, emulator, platform-tools). Only Wear system images are
  installed, so a phone AVD needs one more image. No phone is attached over adb right now. JDK is 25 here;
  hermes-wear's README says JDK 21, so check that Gradle config first.

## 2. Measured latency (LAN, this host)

| Stage | Measured |
|---|---|
| STT, 8.9 s clip, distil-small.en on CPU | 1.6 s warm (3.1 s cold). About 0.2x realtime, so a 3 s command is ~0.7 s |
| Hermes first token, trivial prompt | 0.8-0.9 s (total 1.15-1.3 s). Tool-using prompts will be slower |
| Kokoro TTS per sentence (non-streaming mp3) | 1.4-1.6 s |
| Android on-device TTS | ~0.2 s (not measured, typical) |

Expected end-to-end from end of speech to first spoken word: about 0.7 s endpointing + 0.7 STT + 0.9 LLM +
0.2-1.4 TTS = **~2.5-3.7 s**. That is "quasi real time" and not conversational-instant. Using Android TTS for the first sentence is the
biggest cheap win. Sub-second needs a GPU and streaming everything; not v1.

## 3. Feasibility: can a phone do it?

Yes, with real constraints. The mechanism is a **foreground service of type `microphone`** holding an
`AudioRecord`, a partial wake lock and a Wi-Fi lock. It keeps running with the screen off. Constraints, from
my knowledge of the Android docs. A web search for confirmation returned nothing, so verify against the S26's Android version:

1. Persistent notification and the green mic indicator are unavoidable.
2. The service must be started while the app is visible. Since Android 14/15 it cannot start from
   BOOT_COMPLETED or from the background. After a reboot you tap a notification, tile or the app once.
3. Android silences the mic for background apps when another app has capture priority (calls, voice
   recorder, some video apps). Capture goes quiet during phone calls. Acceptable, but it must be handled gracefully.
4. Samsung One UI battery management will kill it unless the app is set to unrestricted / never sleeping.
5. A third-party app cannot use the system "Hey Google"/Bixby hotword path. Hotword has to be our own always-on model.
   Becoming the default assistant role is possible but not worth it.
6. Speaker output feeds back into the mic. Barge-in is a v1 requirement (section 4a), so echo cancellation is
   needed from the start and is the main new risk.
7. Pocket or outdoor audio is muffled and noisy. Whisper hallucinates ("Thank you.") on noise, so VAD gating and
   a no-speech filter are mandatory for the notes feature.
8. Battery cost is unknown. Phase 0 measures it. I won't guess a number.

## 4. Recommended architecture (Option A)

```
phone (Kotlin FGS, screen off)            dozer-server (new, small)                existing
 AudioRecord 16k mono
   -> Silero VAD (on-device) -> speech
      segments (buffered if offline) ---> receive segment
                                           -> STT ---------------------------------> speaches
                                           -> append to transcript log (every utterance)
                                           -> addressed? (name, follow-up window, or
                                              phone says it was speaking = barge-in)
                                                no  -> done
                                                yes -> /v1/responses stream ------> Hermes API
   <- reply sentences (text or audio) <--- stream reply back
 speaker playback, pause/stop on barge-in
```

Revised 2026-11-29: the phone is a thin client (mic, VAD, playback, barge-in detection, offline buffer). All
logic and all transcripts live on the server. Reason: the user expects everything to go back to the server,
and the Hermes API cannot take audio or store text without running an agent turn, so something server-side has
to own STT, the log and the addressed-or-not decision. It also means behavior changes without reinstalling the app.
Cost: one new server component, where the earlier draft had none.

Key design choices:
- **Hermes API, not Matrix.** This gives streaming, session continuity and tools, and removes the
  30 s wait for a whole message. dozer-server calls it; the phone talks only to dozer-server.
  `HermesClient.kt` from hermes-wear is then a reference for the protocol, not reused code.
- **Text-side trigger first.** Everything is transcribed for notes anyway, and you must wait for end-of-speech
  either way, so matching "Dozer" in the transcript costs almost no extra latency. Add on-device keyword
  spotting in phase 2 for an instant earcon and fewer misses. Candidate: openWakeWord (ships a pretrained
  "hey jarvis" but not "Dozer", so a custom model must be trained; check the model license, I recall non-commercial)
  or Porcupine (custom keywords, needs an AccessKey; check current free-tier
  terms). The user's own `wakeword` crate has no training script yet.
- **Always record, only respond when addressed**, plus a ~8 s follow-up window after a reply so no re-trigger is needed.
  While it is speaking you are always treated as addressing it (no name needed to interrupt).
- **VAD on device, one upload per speech segment**, not a continuous audio stream. It uses less bandwidth and
  survives Wi-Fi drops (the phone queues segments and retries). `/v1/realtime` is a possible later swap.
- **Separate repo**, not inside the Rust tank repo.

Option B (fallback): LiveKit (already running at home) as the transport with a Python agent doing
VAD/STT/LLM/TTS. It gets WebRTC AEC and better turn-taking, but needs a 24/7 room per phone and a
new server component. Switch to this if the phone's built-in echo cancellation fails the Phase 0 test.
Option C: run Rust tank in Termux. Rejected: fragile audio, background-mic handling still needed, same rewrite.

## 4a. Barge-in (speak over it, it stops and follows the new instruction)

Required behavior: if the user talks while it is speaking, it stops and continues from what the user said.

Probed against the live Hermes API on 2026-11-29 (throwaway conversations named `bargein-probe-*`):
- Closing the response stream mid-reply and sending a new turn in the same conversation works. First token of
  the new turn came at 1.7-1.8 s, against 1.0 s for a normal second turn, so interrupting costs about 0.7 s.
  The server code interrupts the agent when the stream client disconnects.
- The server does NOT keep the cut-off reply in the conversation. Asked what it had said, the model answered
  that it had not written anything yet (one probe). So the phone must tell it what was actually heard.
- Sending the new turn with a prefix such as `[The user spoke over you. Heard so far: "..."]` worked: the model
  picked up from the stated point (one probe, 4.0 s first token on that one).

Design:
1. Keep the mic open while speaking, captured with `VOICE_COMMUNICATION` + `AcousticEchoCanceler`, and play
   speech on a voice-communication stream so the canceller has a reference. Not yet verified on the S26.
2. Run VAD on the echo-cancelled audio during playback. On ~300 ms of sustained speech, pause playback at once.
3. Transcribe the interrupting segment. If it is empty or noise (cough, someone else far away), resume playback.
   If it is speech, cancel the Hermes stream, drop queued sentences, and send the transcript as the next turn
   with the "heard so far" prefix.
4. Track playback position per sentence so "heard so far" is accurate (sentence-level is enough for v1).

Consequences:
- Speech output needs its own playback path with position tracking. Android TTS exposes per-utterance and
  word-range callbacks (from memory, API 26+); Kokoro audio played through our own AudioTrack gives exact position.
- If a reply is cut while Hermes is mid-tool, the tool's side effects so far are not undone. Hermes also has
  `POST /v1/runs/{id}/steer`, which injects guidance at the next tool boundary without discarding the run;
  that is a later refinement for long tool-using turns.
- Loud phone-speaker playback with the phone in a pocket is the hard case for echo cancellation. Earbuds remove
  the problem entirely and are the fallback; LiveKit/WebRTC (Option B) is the fallback after that.

## 4b. Notes: server-side, read by Hermes (revised 2026-11-29)

User decisions: notes belong to Hermes (no separate notes app), and everything is sent to the server.

Constraints checked on this host:
- Hermes built-in memory is 2,200 chars (`memory_char_limit`) and usually close to full. It is
  injected into every turn, so it holds durable facts, not a transcript log.
- The API reports `memory_write_api: false` and no memory provider is configured. Text reaches Hermes only as
  an agent turn, and a turn is an LLM call.

Design:
1. dozer-server appends every utterance to a dated transcript log on the Hermes host (for example
   `log/YYYY-MM-DD.md`), with timestamps. No LLM call per utterance.
2. Hermes reads and searches that log with its normal file tools when asked ("Dozer, what did I say about the
   plumber this morning?"). A `dozer` skill tells it where the log is.
3. Addressed speech is a normal turn in the `dozer` conversation. Hermes decides what is durable enough for memory.
4. Optional: a Hermes cron job writes a daily digest from the log.
5. The phone keeps only an offline buffer of unsent segments.

Alternative, not recommended: send every utterance as its own Hermes turn. Everything would then sit in Hermes'
own conversation history, but each ambient sentence costs an LLM call and grows the conversation.

Untested: how well Hermes answers recall questions from a large log, and how the `dozer` conversation behaves
as it grows over weeks (compression). Check both in Phase 1.

## 5. Effort (focused dev time, one person plus an agent)

| Phase | Scope | Estimate |
|---|---|---|
| 0. Spike / go-no-go | FGS + AudioRecord + Silero VAD -> speaches -> logcat (no dozer-server yet). 1 h screen-off run on the S26, measure battery, check Samsung kill behavior, a call interrupt. Echo test: play speech on the phone speaker at normal volume and check that VAD stays quiet until the user talks | 2-3 days |
| 1. MVP | Phone: setup screen (server URL and key persisted, Test connection), FGS with pause/resume in the notification, VAD segmenter, playback with position tracking, barge-in (section 4a). dozer-server (Python): segment intake, STT, transcript log, name trigger, streamed Hermes reply, sentence chunking | 7-10 days (unchanged estimate: work moves from phone to server) |
| 2. Daily-driver | `dozer` skill and daily digest (4b), offline buffer, transcript viewer, on-device wake word + earcon, follow-up window, noise/hallucination filters, battery-optimization onboarding, Tailscale/LAN failover, "pause 1 h", crash/restart resilience | 5-7 days |
| 3. Nice-to-have | Mid-tool steering via `/v1/runs/{id}/steer`, Bluetooth/headset routing, daily summaries via Hermes cron, speaker diarization, proactive prompts, optional LiveKit transport | open-ended |

MVP in about two weeks. Daily-drivable in 3-4 weeks of part-time work. Phase 0 decides everything; if the S26 kills
the service, drains too fast, or cannot cancel its own speaker echo, we find out in 2-3 days.

## 6. Open questions for the user

1. ~~Notes destination~~ Decided: Hermes only (section 4b).
2. ~~Wake name~~ Decided: "Dozer". Untested: how reliably the speaches model transcribes it (check in Phase 0,
   and accept near-misses such as "dozier" or "doser" in the matcher).
3. Retention: store raw audio, or transcripts only (recommended)?
4. Should the phone also respond through a Bluetooth earbud when connected?

## 7. Risks and cautions

- Recording other people (work, family): some US states require all-party consent. Keep audio on your own
  servers, transcripts only, with a visible pause control.
- The Hermes API key gives full agent access. Keep it on the tailnet, store it in the Android Keystore, and keep
  speaches (no auth) off the public internet.
- Hermes tool calls make replies slower and can act on mis-transcribed speech. Gate the tool-using toolset or
  require confirmation for destructive actions in this session.

## 8. Build status (2026-11-29)

`server/` is dozer-server, `android/` is the app.

Done and verified:
- dozer-server: 22 tests against fake backends, plus a live run against speaches and Hermes with synthetic
  speech clips (ambient logged only, named speech answered, follow-up window, talk-over prefix).
- App: 29 JVM tests, including the real Silero model on real clips. On an API 36 phone emulator with audio
  injected in place of the microphone: ambient, named, follow-up, talking over a long reply (playback stopped
  and the new request answered), pause releasing the microphone, and a full turn with the screen off under
  forced deep Doze.
- "Dozer" was transcribed correctly in 8 of 9 synthetic clips (one "Doza", which the name list accepts).
- Measured on the emulator: about 3.4 s from end of speech to the start of the spoken reply
  (0.8 s end-of-speech wait, 1.7 s speech-to-text, 0.9 s Hermes).

Changed from the plan while building:
- The server also drops the phone's own speech when the microphone picks it up (word-overlap heuristic), and
  the app stops pausing instantly after two false alarms in one reply. Both guard against an echo loop.
- When the user keeps talking before any reply was heard, the server merges both parts into one Hermes turn.
- Replies are spoken with the phone's built-in text-to-speech only. Kokoro audio from the server is not wired in.
- Failed uploads retry for about 45 s in memory and are then dropped. The on-disk offline buffer is Phase 2.
- The key is in app-private preferences, not the Keystore.

Added later the same day: dozer-server ran on the Hermes host as a transient systemd user unit (not enabled
at boot). Test connection now also checks the Hermes key. `android/tools/phase0.sh` runs the screen-off soak
and was dry-run for 2 minutes on the emulator.

Still Phase 0, needs the S26: real microphone pickup (pocket, outdoors), echo cancellation while speaking (the
emulator has no echo canceller), battery over an hour, Samsung killing the service, behaviour during a call,
and how well a real voice saying "Dozer" is transcribed.
Not started: dozer-server enabled at boot, the `dozer` Hermes skill and daily digest, on-device
wake word, earcons, Bluetooth routing.

## 9. First results on the Galaxy S26+ (2026-11-29, Android 17, wireless adb)

Run in the user's room with other speech audible (TV or people), scratch server, injected questions plus the live microphone.

- The service starts, holds the microphone as a foreground service, and reports echo canceller and noise
  suppressor both on. The real microphone picked up and transcribed room speech within seconds.
- **Runaway found and fixed.** With replies on the normal assistant stream the microphone heard every reply.
  One came back as "The capital of Francis Paris", landed in the follow-up window and was answered; room speech
  during and after each reply kept it going for five answers until the app was force-stopped. Fixes:
  the echo check now also covers the follow-up window, and after `max_unnamed_turns` (3) answers in a row to
  speech without the name, the name is required again.
- **Echo cancelling works only in call audio mode.** Same 23-sentence reply: on the assistant stream the phone
  interrupted itself after two words; in call audio mode (MODE_IN_COMMUNICATION, reply on the call stream)
  there was not one false segment. The app now enters call mode only while a reply is being produced and
  spoken, and leaves it afterwards (verified in `dumpsys audio`), so other apps' audio is unaffected the rest
  of the time. On by default.
- Not yet checked on the phone: whether the user's voice still gets through the echo canceller to interrupt a
  reply, how loud replies are in call mode, a phone call, Bluetooth, and the hour-long screen-off run.
- Known weak spots: the echo text match misses digits against number words ("1." for "One.") and one-word
  fragments; any voice in the room can still take up to three unnamed turns after a named one.

## 10. Hour-long screen-off run and the slow-turn bug (2026-11-29, S26+)

- 60 minutes with the screen off, off the charger, real server: the service stayed in the foreground as the
  same process with no restarts, wireless adb never dropped, and Samsung did not kill it even without the
  battery-optimization exemption. Battery 84% -> 81% for the whole phone (the user also used it); the system's
  battery model attributes 34.6 mAh to the app. 29 segments sent, 3 questions answered.
- Hermes runs Dozer's turns on the gateway default model (claude-sonnet-5-5 on this day); nothing is pinned.
- A tool-heavy turn (recursive greps over a home directory, 431 s) outlasted the phone's 180 s read timeout, so nothing was spoken.
  Hermes logged the disconnect interrupt but kept running tools, and the next question queued behind it and
  timed out too. Fixed on the server: keepalive lines, spoken "One moment." / "Still working on it." notices,
  and voice instructions telling Hermes to keep tool use short. Open: an interrupted turn that is mid-tool
  still runs to completion inside Hermes, so a question asked right after can queue.
- Wake-name misses seen with a real voice: "Dozy" (now accepted) and "Those are" (not fixable by a word list).

## 11. Wake-name reliability (2026-11-29)

- Real voice on the S26: of about 15 attempts at "Dozer ...", the speech-to-text model (distil-small.en) wrote
  "Dozer" 7 times, "Those are" 6 times, "Dozy" once and "Dowser" once.
- Reproduced with synthetic speech (4 voices, clean / far-field / fast, 48 clips): 36 of 48 with the name list.
  A Whisper prompt gave 37 and hotwords 38, so biasing the model does not fix it. Saying "Hey Dozer" gave 40.
- Added: more near-miss spellings, and `loose_names` (default on), which accepts "Those are <command word>" at
  the start of a sentence. Synthetic set: 46 of 48, with 0 false starts on 30 clips of ordinary sentences
  (a small sample). The day's real log: 11 of the 15 attempts would now be caught.
- Still missed: "Those are" followed by a non-command word ("for", "clean", a garbled verb).
- Not measured: a larger speech-to-text model. None is installed on the speech server, and a local trial on the Hermes host did not
  finish in 5 minutes for the first model, so there are no numbers. The durable fix is an on-device wake word.

## 12. Server moved to docker (2026-11-30)

- dozer-server now runs as a docker compose service on the home server (image built from a copy of
  `server/`, 140 MB, runs as uid 1000, healthcheck, `restart: unless-stopped`); `deploy/` has the files.
  Same phone key; the Hermes API key is stored in its `server.toml`.
- Checked with a scratch container before going live: speech-to-text through the host gateway, a Hermes turn
  against the Hermes host, log timestamps in local time, log file ownership, and Hermes answering a question
  from the log over ssh (new `log_hint` setting).

## 13. Silent replies after a text-to-speech engine update (2026-12-05, Pixel 8a)

- Symptom: the microphone kept transcribing and Hermes kept answering, but nothing was spoken. The phone log
  showed `TextToSpeech: speak failed: not bound to TTS engine` on every reply.
- Cause: the Google speech package (`com.google.android.tts`) updated itself, which kills its process.
  Android's `TextToSpeech` client never rebinds after its engine dies, so every reply failed until the app
  process restarted.
- Fix: `TtsSpeaker` rebuilds the `TextToSpeech` object when `speak()` fails or init fails, then replays the
  sentence, at most once every 5 s so a broken engine cannot loop.
- Verified on the Pixel 8a: force-stopped `com.google.android.tts`, then asked for a reply. The log shows
  `text-to-speech engine lost (speak failed); reconnecting`, a fresh bind, and all 25 sentences of the next
  reply spoken.
