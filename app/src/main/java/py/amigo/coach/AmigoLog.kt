package py.amigo.coach

import android.content.Context
import android.util.Log
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * A small diary of the lesson kept on the phone (files/amigo.log, about 2 × 256 KB at most).
 * When something goes wrong in a pocket, with the screen off, this is the only witness:
 *
 *     adb exec-out run-as py.amigo.coach cat files/amigo.log
 *
 * It stays on the phone; the app has no Internet permission.
 */
object AmigoLog {
    private const val TAG = "Amigo"
    private const val MAX_BYTES = 256 * 1024L
    private var file: File? = null
    private val time = SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US)
    private var crashHandlerInstalled = false

    @Synchronized
    fun init(context: Context) {
        if (file == null) file = File(context.applicationContext.filesDir, "amigo.log")
        if (!crashHandlerInstalled) {
            crashHandlerInstalled = true
            val previous = Thread.getDefaultUncaughtExceptionHandler()
            Thread.setDefaultUncaughtExceptionHandler { thread, error ->
                write("F", "crash in thread ${thread.name}", error)
                previous?.uncaughtException(thread, error)
            }
        }
    }

    fun i(message: String) {
        Log.i(TAG, message)
        write("I", message, null)
    }

    fun w(message: String, error: Throwable? = null) {
        Log.w(TAG, message, error)
        write("W", message, error)
    }

    fun e(message: String, error: Throwable? = null) {
        Log.e(TAG, message, error)
        write("E", message, error)
    }

    @Synchronized
    private fun write(level: String, message: String, error: Throwable?) {
        val f = file ?: return
        try {
            if (f.length() > MAX_BYTES) {
                val old = File(f.parentFile, f.name + ".1")
                old.delete()
                f.renameTo(old)
            }
            val trace = error?.let { "\n" + Log.getStackTraceString(it).trimEnd() } ?: ""
            f.appendText("${time.format(Date())} $level $message$trace\n")
        } catch (_: Exception) {
            // A diary must never break the lesson.
        }
    }
}
