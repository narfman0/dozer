package dev.narfman0.dozer

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import java.io.File
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Executors

/**
 * The always-on part: a foreground service that keeps the microphone open with the screen off, cuts the audio
 * into speech segments on the phone, and hands them to [TurnController]. Pausing releases the microphone.
 */
class ListenService : Service() {
    private var worker: Thread? = null
    @Volatile private var running = false
    private var wakeLock: PowerManager.WakeLock? = null
    private var speaker: TtsSpeaker? = null
    private var controller: TurnController? = null
    private val uploads = Executors.newCachedThreadPool()
    private val injected = ConcurrentLinkedQueue<ShortArray>()
    private lateinit var prefs: Prefs

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        prefs = Prefs(this)
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL, "Listening", NotificationManager.IMPORTANCE_LOW)
        )
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_PAUSE -> {
                if (running) pause() else resume()
                return START_NOT_STICKY
            }
            ACTION_INJECT -> {
                if (BuildConfig.DEBUG) inject(intent.getStringExtra("path") ?: "")
                return START_NOT_STICKY
            }
        }
        try {
            startForeground(NOTIFICATION, notification(paused = false), ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
        } catch (e: RuntimeException) {
            // Android refuses a microphone service started from the background (after a reboot or a kill).
            DozerState.log("! could not start listening: ${e.message}")
            stopSelf()
            return START_NOT_STICKY
        }
        if (controller == null) setUp()
        resume()
        return START_NOT_STICKY
    }

    private fun setUp() {
        wakeLock = getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "dozer:listen").apply { acquire() }
        val tts = TtsSpeaker(this, prefs.callMode) { reply, index -> controller?.onSpoken(reply, index) }
        speaker = tts
        controller = TurnController(
            speaker = tts,
            uploader = RetryingUploader(DozerClient(prefs::serverConfig), uploads),
            device = prefs.device,
            bargeIn = { prefs.bargeIn },
            onReplying = { replying -> if (prefs.callMode) { if (replying) enterCallMode() else leaveCallMode() } },
            ui = { event ->
                when (event) {
                    is UiEvent.Heard -> DozerState.log((if (event.addressed) "you > " else "heard: ") + event.text)
                    is UiEvent.Said -> DozerState.log("dozer > " + event.text)
                    is UiEvent.Problem -> DozerState.log("! " + event.message)
                    is UiEvent.Ignored -> Log.d("Dozer", "ignored (${event.kind}): ${event.text}")
                }
            },
        )
    }

    /** Debug builds only: play a WAV file into the pipeline in place of the microphone, at real-time pace. */
    private fun inject(path: String) {
        if (!running) return
        val pcm = runCatching { Wav.decode(File(path).readBytes()) }.getOrElse {
            DozerState.log("! inject failed: ${it.message}")
            return
        }
        for (i in 0 until pcm.size / Vad.FRAME) injected.add(pcm.copyOfRange(i * Vad.FRAME, (i + 1) * Vad.FRAME))
        DozerState.log("injecting ${pcm.size * 1000L / Vad.SAMPLE_RATE} ms from ${File(path).name}")
    }

    private fun resume() {
        if (running) return
        running = true
        worker = Thread(::listenLoop, "dozer-listen").apply { start() }
        DozerState.mode.value = DozerState.Mode.LISTENING
        notify(paused = false)
    }

    private fun pause() {
        stopWorker()
        controller?.reset()
        DozerState.mode.value = DozerState.Mode.PAUSED
        notify(paused = true)
        DozerState.log("paused, microphone released")
    }

    private fun stopWorker() {
        running = false
        worker?.join(2000)
        worker = null
        injected.clear()
    }

    override fun onDestroy() {
        stopWorker()
        controller?.reset()
        speaker?.shutdown()
        uploads.shutdownNow()
        if (prefs.callMode) leaveCallMode()   // also covers being stopped mid-reply
        wakeLock?.takeIf { it.isHeld }?.release()
        DozerState.mode.value = DozerState.Mode.STOPPED
        DozerState.log("stopped")
        super.onDestroy()
    }

    private fun listenLoop() {
        val source = if (prefs.voiceCallMic) MediaRecorder.AudioSource.VOICE_COMMUNICATION
        else MediaRecorder.AudioSource.VOICE_RECOGNITION
        val minBuffer = AudioRecord.getMinBufferSize(Vad.SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val record = try {
            AudioRecord(source, Vad.SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT,
                maxOf(minBuffer, Vad.FRAME * 2 * 16))
        } catch (e: SecurityException) {
            DozerState.log("! microphone permission missing")
            return
        }
        if (record.state != AudioRecord.STATE_INITIALIZED) {
            DozerState.log("! microphone could not be opened")
            record.release()
            return
        }
        val echo = if (AcousticEchoCanceler.isAvailable()) AcousticEchoCanceler.create(record.audioSessionId) else null
        val noise = if (NoiseSuppressor.isAvailable()) NoiseSuppressor.create(record.audioSessionId) else null
        echo?.enabled = true
        noise?.enabled = true
        val info = "mic=${if (prefs.voiceCallMic) "voice-call" else "recognition"}, echo canceller=" +
            "${if (echo?.enabled == true) "on" else "unavailable"}, noise suppressor=${if (noise?.enabled == true) "on" else "unavailable"}"
        DozerState.audioInfo.value = info
        DozerState.log("listening ($info)")
        val turns = controller
        try {
            SileroVad(assets.open("silero_vad.onnx").use { it.readBytes() }).use { vad ->
                val segmenter = Segmenter()
                record.startRecording()
                while (running) {
                    val mic = ShortArray(Vad.FRAME)
                    var filled = 0
                    while (filled < mic.size) {
                        val n = record.read(mic, filled, mic.size - filled)
                        if (n <= 0) {
                            DozerState.log("! microphone read failed ($n)")
                            return
                        }
                        filled += n
                    }
                    val frame = injected.poll() ?: mic
                    when (val event = segmenter.push(frame, vad.probability(frame), System.currentTimeMillis())) {
                        is Segmenter.Event.SpeechStarted -> turns?.onSpeechStarted()
                        is Segmenter.Event.Segment -> {
                            DozerState.log("segment ${event.pcm.size * 1000L / Vad.SAMPLE_RATE} ms")
                            turns?.onSegment(event.pcm, event.startedMs)
                        }
                        null -> Unit
                    }
                }
            }
        } finally {
            echo?.release()
            noise?.release()
            runCatching { record.stop() }
            record.release()
        }
    }

    /**
     * The platform echo canceller only removes sound played on the call stream while the phone is in call audio
     * mode (measured on a Galaxy S26: without it the microphone hears every reply). Call mode changes how other
     * apps' audio behaves, so it is held only while a reply is being spoken.
     */
    private fun enterCallMode() {
        val audio = getSystemService(AudioManager::class.java)
        audio.mode = AudioManager.MODE_IN_COMMUNICATION
        // Stay on a headset if one is connected; otherwise the loudspeaker, not the earpiece.
        val headset = audio.communicationDevice?.type?.let { it != AudioDeviceInfo.TYPE_BUILTIN_EARPIECE } == true
        if (!headset) {
            audio.availableCommunicationDevices.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
                ?.let { audio.setCommunicationDevice(it) }
        }
        Log.d("Dozer", "call audio mode on")
    }

    private fun leaveCallMode() {
        val audio = getSystemService(AudioManager::class.java)
        audio.clearCommunicationDevice()
        audio.mode = AudioManager.MODE_NORMAL
        Log.d("Dozer", "call audio mode off")
    }

    private fun notify(paused: Boolean) =
        getSystemService(NotificationManager::class.java).notify(NOTIFICATION, notification(paused))

    private fun notification(paused: Boolean): Notification {
        fun action(name: String) = PendingIntent.getService(
            this, name.hashCode(), Intent(this, ListenService::class.java).setAction(name), PendingIntent.FLAG_IMMUTABLE)
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat_dozer)
            .setContentTitle(if (paused) "Dozer is paused" else "Dozer is listening")
            .setContentText(if (paused) "The microphone is off" else "Say \"Dozer\" to get an answer")
            .setContentIntent(open)
            .setOngoing(true)
            .addAction(Notification.Action.Builder(null, if (paused) "Resume" else "Pause", action(ACTION_PAUSE)).build())
            .addAction(Notification.Action.Builder(null, "Stop", action(ACTION_STOP)).build())
            .build()
    }

    companion object {
        const val ACTION_PAUSE = "dev.narfman0.dozer.PAUSE"
        const val ACTION_STOP = "dev.narfman0.dozer.STOP"
        const val ACTION_INJECT = "dev.narfman0.dozer.INJECT"
        private const val CHANNEL = "listening"
        private const val NOTIFICATION = 1

        fun start(context: Context) = context.startForegroundService(Intent(context, ListenService::class.java))
        fun send(context: Context, action: String) =
            context.startService(Intent(context, ListenService::class.java).setAction(action))
    }
}
