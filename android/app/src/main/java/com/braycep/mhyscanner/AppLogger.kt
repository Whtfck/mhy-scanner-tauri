package com.braycep.mhyscanner

import android.content.Context
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList

object AppLogger {
    private val listeners = CopyOnWriteArrayList<(String) -> Unit>()
    private val recent = ArrayDeque<String>()
    @Volatile private var logFile: File? = null
    @Volatile var enabled: Boolean = true

    fun init(context: Context) {
        if (logFile == null) {
            logFile = File(context.filesDir, "mhy-scanner.log")
        }
    }

    @Synchronized
    fun log(message: String) {
        if (!enabled) return
        val time = SimpleDateFormat("HH:mm:ss.SSS", Locale.CHINA).format(Date())
        val line = "[$time] $message"
        recent.addLast(line)
        while (recent.size > 300) recent.removeFirst()
        runCatching {
            logFile?.let { file ->
                if (file.length() > 2 * 1024 * 1024) {
                    val tail = file.readLines().takeLast(500)
                    file.writeText(tail.joinToString("\n") + "\n")
                }
                file.appendText(line + "\n")
            }
        }
        listeners.forEach { runCatching { it(line) } }
    }

    fun recentText(): String = synchronized(this) { recent.joinToString("\n") }

    fun file(): File? = logFile

    @Synchronized
    fun clear() {
        recent.clear()
        runCatching { logFile?.writeText("") }
        listeners.forEach { runCatching { it("") } }
    }

    fun addListener(listener: (String) -> Unit) {
        listeners += listener
    }

    fun removeListener(listener: (String) -> Unit) {
        listeners -= listener
    }
}
