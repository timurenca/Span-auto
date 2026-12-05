package py.amigo.coach.audio

import android.content.Context
import java.io.File

/**
 * The speech models ship inside the APK (assets/models/<name>) but the recogniser needs real files,
 * so each model is copied to app storage the first time it is used and after every app update.
 */
object ModelStore {
    private val lock = Any()

    fun isReady(context: Context, name: String): Boolean = marker(context, name).let {
        it.exists() && it.readText() == stamp(context)
    }

    fun ensure(context: Context, name: String): File = synchronized(lock) {
        val target = File(context.noBackupFilesDir, "models/$name")
        val marker = marker(context, name)
        val stamp = stamp(context)
        if (marker.exists() && marker.readText() == stamp) return target
        target.deleteRecursively()
        copy(context, "models/$name", target)
        if (!File(target, "ivector").exists()) error("Speech model '$name' is missing from the app")
        marker.writeText(stamp)
        target
    }

    private fun marker(context: Context, name: String) = File(context.noBackupFilesDir, "models/$name.ready")

    private fun stamp(context: Context): String =
        context.packageManager.getPackageInfo(context.packageName, 0).lastUpdateTime.toString()

    private fun copy(context: Context, path: String, target: File) {
        val children = context.assets.list(path).orEmpty()
        if (children.isEmpty()) {
            target.parentFile?.mkdirs()
            context.assets.open(path).use { input -> target.outputStream().use { input.copyTo(it, 1 shl 16) } }
        } else {
            target.mkdirs()
            for (child in children) copy(context, "$path/$child", File(target, child))
        }
    }
}
