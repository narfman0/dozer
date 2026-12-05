package dev.narfman0.dozer

import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import java.time.LocalTime
import java.time.format.DateTimeFormatter

/** What the service is doing, for the screen to show. Also mirrored to logcat under the tag "Dozer". */
object DozerState {
    enum class Mode { STOPPED, LISTENING, PAUSED }

    val mode = MutableStateFlow(Mode.STOPPED)
    val lines = MutableStateFlow<List<String>>(emptyList())
    val audioInfo = MutableStateFlow("")

    private val clock = DateTimeFormatter.ofPattern("HH:mm:ss")

    fun log(line: String) {
        Log.i("Dozer", line)
        lines.update { (it + "${LocalTime.now().format(clock)}  $line").takeLast(200) }
    }
}
