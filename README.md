# Dozer

An always-listening voice assistant for [Hermes Agent](https://github.com/NousResearch/hermes-agent). An
Android phone keeps its microphone open with the screen off, everything it hears is transcribed and logged
on a small server, and saying "Dozer" gets a spoken answer from Hermes. Talking over an answer stops it and
continues from what you said. Named after Tank's brother; [tank](https://github.com/narfman0/tank) is the
older desktop version.

    phone (android/)                  dozer-server (server/)            existing services
    mic -> Silero VAD -> segment ---> speech-to-text ----------------> speaches
                                      transcript log (every utterance)
                                      addressed? -> streamed turn ---> Hermes API (/v1/responses)
    text-to-speech <-- sentences <--- sentence stream

The phone is a thin client: microphone, voice activity detection, playback and talk-over detection. The
server owns transcription, the transcript log and the addressed-or-not decision. Design notes, measurements
and findings: `docs/plan.md`.

Requirements: a Hermes Agent with its API server enabled, a [speaches](https://github.com/speaches-ai/speaches)
instance for speech-to-text, and an Android phone (tested on Android 16 and 17).

## Server

    cd server
    cp server.example.toml server.toml      # set api_key; git-ignored
    uv run dozer-server --config server.toml
    uv run pytest

The Hermes key is read from `[hermes] key`, `HERMES_API_KEY`, or `API_SERVER_KEY` in `~/.hermes/.env`.
The transcript log is one markdown file per day in `log_dir`. Anyone holding `api_key` can make Hermes act by
voice, so keep the port on your LAN or a private VPN. API: see the docstring in `dozer_server/app.py`.

### Docker

`deploy/` has a compose file and a config template. On the docker host, make a directory holding
`docker-compose.yml`, `src/` (a copy of `server/`), `server.toml` (from `deploy/server.docker.example.toml`,
mode 600) and `log/`, then:

    rsync -a --delete --exclude .venv --exclude tests --exclude tools --exclude server.toml \
        --exclude __pycache__ --exclude .pytest_cache --exclude uv.lock server/ HOST:/path/to/dozer/src/
    ssh HOST 'cd /path/to/dozer && docker compose up -d --build'

If Hermes runs on a different machine from dozer-server, set `log_hint` so Hermes knows how to read the
transcript log (for example over ssh).

Send a WAV the way the phone does:

    uv run python tools/send_wav.py --key KEY tests/fixtures/capital-am_michael.wav

## Phone app

Needs JDK 21 and the Android SDK (platform 37, build-tools 36). The commands below expect
`android/.toolchain/jdk21` (git-ignored; a symlink to any JDK 21 works).

    cd android
    export JAVA_HOME=$PWD/.toolchain/jdk21 ANDROID_HOME=$HOME/Android/Sdk
    ./gradlew --no-daemon :app:testDebugUnitTest :app:assembleDebug
    adb install -r app/build/outputs/apk/debug/app-debug.apk

In the app: enter the server address and key, Test connection, Start listening. Pause releases the microphone.
The unit tests run the bundled Silero model on the server's fixture clips, so they need `server/tests/fixtures`.

Debug builds can be driven over adb:

    adb shell am start -n dev.narfman0.dozer/.MainActivity --es url http://HOST:8650 --es key KEY --ez start true
    adb shell am start -n dev.narfman0.dozer/.MainActivity --es inject /data/data/dev.narfman0.dozer/files/x.wav

`inject` plays a 16 kHz mono WAV into the running service in place of the microphone (copy it in with
`adb push` to `/data/local/tmp` and `adb shell run-as dev.narfman0.dozer cp ... files/`). Watch `adb logcat -s Dozer:D`.

Soak test (installs, starts listening, turns the screen off, samples battery and service state):

    tools/phase0.sh <adb-serial> http://HOST:8650 ../server/server.toml 60

Use wireless debugging for it: on USB the phone charges and the battery number means nothing.

Keep the app alive: set its battery use to unrestricted (Samsung: Unrestricted). After a reboot, open the
app once; Android does not let a microphone service start from boot.

## Status

Runs end to end on a Galaxy S26+ (Android 17) and a Pixel 8a (Android 16). Checked on the S26+: an hour with
the screen off on battery without being killed, echo cancelling while it speaks (replies play in call audio
mode), talking over a reply, and slow tool-using turns. The app reconnects to the text-to-speech engine when
the engine is updated or killed. Known weak spots: the speech-to-text model often writes "Dozer" as
"Those are" (partly handled by a near-miss list), any voice in the room can take up to three follow-up turns,
and there is no on-device wake word yet. See `docs/plan.md` sections 8 onward.

## License

MIT, see `LICENSE`. `android/app/src/main/assets/silero_vad.onnx` is the
[Silero VAD](https://github.com/snakers4/silero-vad) model (MIT). The test clips in `server/tests/fixtures`
were generated with Kokoro text-to-speech.
