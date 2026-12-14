package cc.noharry.agent.platform

/** Crash-safe file and directory operations across JVM, Android, and iOS. */
expect object DurableFileOps {
    fun writeAtomically(dirPath: String, fileName: String, bytes: ByteArray)

    fun syncDirectory(dirPath: String)

    fun readBytesOrNull(path: String): ByteArray?

    fun deleteIfExists(path: String): Boolean

    fun exists(path: String): Boolean

    fun listFileNames(dirPath: String): List<String>

    fun mkdirs(dirPath: String)
}

internal expect fun platformTempDirectoryPath(): String

internal fun validateAtomicFileName(fileName: String) {
    require(fileName.isNotBlank()) { "fileName must not be blank." }
    require('/' !in fileName && '\\' !in fileName) { "fileName must not contain path separators: $fileName" }
    require(fileName != "." && fileName != "..") { "fileName must not be '.' or '..': $fileName" }
}
