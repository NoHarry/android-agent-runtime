package cc.noharry.agent.appserver.console
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import cc.noharry.agent.appserver.AppServerPluginApi
import java.io.File
import java.io.FileOutputStream
import java.io.IOException

/**
 * Writes [text] to [file] whole, syncing the temp file before the rename and its parent directory afterward when
 * the directory can be opened for sync. Throws [IOException] on save failure. Plans and the memory plugin keep
 * their books this way.
 */
@AppServerPluginApi
fun saveFileAtomically(file: File, text: String) {
    val dir = file.parentFile ?: throw IOException("no folder for ${file.name}")
    if (!dir.isDirectory && !dir.mkdirs()) throw IOException("could not make ${dir.name}")
    val temp = File(dir, "${file.name}.tmp")
    FileOutputStream(temp).use { out ->
        out.write(text.toByteArray(Charsets.UTF_8))
        out.fd.sync()
    }
    if (!temp.renameTo(file)) {
        file.delete()
        if (!temp.renameTo(file)) throw IOException("could not save ${file.name}")
    }
    syncParentDirectory(dir)
}

private fun syncParentDirectory(dir: File) {
    val fd = try {
        Os.open(dir.path, OsConstants.O_RDONLY, 0)
    } catch (_: ErrnoException) {
        return
    }
    try {
        try {
            Os.fsync(fd)
        } finally {
            Os.close(fd)
        }
    } catch (e: ErrnoException) {
        throw IOException("could not sync ${dir.name}", e)
    }
}

/** Moves a [file] that could not be read to `<name>.corrupt`, so the next save does not write over it. */
@AppServerPluginApi
fun setAsideUnreadable(file: File) {
    file.renameTo(File(file.parentFile, "${file.name}.corrupt"))
}

/** [text] on one line: a line break or other control character becomes a space (the runtime drops facts with them). */
@AppServerPluginApi
fun singleLine(text: String): String = text.replace(CONTROL_CHARS, " ").trim()

private val CONTROL_CHARS = Regex("[\\u0000-\\u001F\\u007F]+")
