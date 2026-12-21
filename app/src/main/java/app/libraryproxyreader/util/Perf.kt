package app.libraryproxyreader.util

import android.util.Log

/** Debug-build timing of work done on the UI thread (`adb logcat -s ReaderPerf`). */
object Perf {
    @Volatile
    var enabled = false

    inline fun <T> time(label: String, block: () -> T): T {
        if (!enabled) return block()
        val start = System.nanoTime()
        try {
            return block()
        } finally {
            report(label, (System.nanoTime() - start) / 1_000_000)
        }
    }

    fun report(label: String, millis: Long) {
        if (enabled && millis >= 2) Log.d("ReaderPerf", "$label ${millis}ms")
    }
}
