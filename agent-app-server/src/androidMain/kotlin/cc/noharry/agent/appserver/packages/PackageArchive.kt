package cc.noharry.agent.appserver.packages

import cc.noharry.agent.appserver.protocol.PackageProblem
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.zip.ZipException
import java.util.zip.ZipInputStream

/** The checks of a downloaded package, before anything of it is written: its zip, its signature, its manifest. */
internal fun checkPackage(bytes: ByteArray, serverVersion: String = PackageFormat.SERVER_VERSION): CheckedPackage =
    checkPackage(readPackageArchive(bytes), serverVersion)

/**
 * A package's files read from its zip, in memory and nothing written: each path checked ([checkPackagePath]), at most
 * [PackageFormat.MAX_FILES] files and [PackageFormat.MAX_BYTES] in all however the zip says it is packed (sizes are
 * counted as the bytes come), then each file's kind checked ([checkPackageFiles]).
 */
internal fun readPackageArchive(bytes: ByteArray): Map<String, ByteArray> {
    if (bytes.size > PackageFormat.MAX_BYTES) refuse(PackageProblem.TOO_LARGE, "${bytes.size} bytes")
    val files = linkedMapOf<String, ByteArray>()
    val counter = SizeCounter()
    try {
        ZipInputStream(ByteArrayInputStream(bytes)).use { zip ->
            var entries = 0
            while (true) {
                val entry = zip.nextEntry ?: break
                if (++entries > PackageFormat.MAX_ENTRIES) refuse(PackageProblem.TOO_MANY_FILES, "$entries entries")
                if (entry.isDirectory) continue
                addFile(files, entry.name, counter.read(zip))
            }
        }
    } catch (broken: ZipException) {
        refuse(PackageProblem.NOT_A_PACKAGE, broken.message.orEmpty())
    } catch (broken: IOException) {
        refuse(PackageProblem.NOT_A_PACKAGE, broken.message.orEmpty())
    } catch (badName: IllegalArgumentException) {
        // A file name that is not UTF-8.
        refuse(PackageProblem.NOT_A_PACKAGE, badName.message.orEmpty())
    }
    if (files.isEmpty()) refuse(PackageProblem.NOT_A_PACKAGE, "no files")
    return checkPackageFiles(files)
}

/**
 * An installed package's files read again from [dir], under the same rules as its zip: only plain files inside it,
 * none through a link out of it.
 */
internal fun readPackageDirectory(dir: File): Map<String, ByteArray> {
    val root = dir.canonicalFile
    val files = linkedMapOf<String, ByteArray>()
    val counter = SizeCounter()
    val inside = { file: File -> file.canonicalFile.path.let { it == root.path || it.startsWith(root.path + File.separator) } }
    root.walkTopDown().onEnter { inside(it) || refuse(PackageProblem.BAD_PATH, it.name) }.filter { it != root }.forEach { file ->
        if (!inside(file)) refuse(PackageProblem.BAD_PATH, file.name)
        if (file.isDirectory) return@forEach
        if (!file.isFile) refuse(PackageProblem.BAD_PATH, file.name)
        val path = file.relativeTo(root).invariantSeparatorsPath
        addFile(files, path, file.inputStream().use(counter::read))
    }
    return checkPackageFiles(files)
}

private fun addFile(files: MutableMap<String, ByteArray>, path: String, bytes: ByteArray) {
    checkPackagePath(path)
    if (path in files || files.keys.any { it.equals(path, ignoreCase = true) }) refuse(PackageProblem.DUPLICATE_FILE, path)
    files[path] = bytes
    if (files.size > PackageFormat.MAX_FILES) refuse(PackageProblem.TOO_MANY_FILES, "${files.size} files")
}

/** Reads streams while the bytes read so far stay within the package's limit. */
private class SizeCounter {
    private var total = 0L

    fun read(input: InputStream): ByteArray {
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(BUFFER_BYTES)
        while (true) {
            val read = input.read(buffer)
            if (read < 0) return out.toByteArray()
            total += read
            if (total > PackageFormat.MAX_BYTES) refuse(PackageProblem.TOO_LARGE, "over ${PackageFormat.MAX_BYTES} bytes unpacked")
            out.write(buffer, 0, read)
        }
    }
}

private const val BUFFER_BYTES = 8192
