package cc.noharry.agent.migrator

import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * Helper entrypoint spawned by [Format4MigratorTest] to exercise real `Process.destroyForcibly()` (`SIGKILL`) right
 * between `root -> backup` and `staging -> root`.
 */
fun main(args: Array<String>) {
    require(args.size == 2) { "Expected <rootPath> <readyFilePath>" }
    val root = File(args[0])
    val readyFile = File(args[1])
    Format4Migrator.migrateInPlaceInternal(root) { point, staging ->
        if (point == MigrationFaultPoint.AFTER_BACKUP_MOVE_BEFORE_PROMOTE) {
            val tmp = File(readyFile.parentFile, "${readyFile.name}.tmp")
            FileOutputStream(tmp).use { out ->
                out.write(staging.name.toByteArray(Charsets.UTF_8))
                out.fd.sync()
            }
            Files.move(tmp.toPath(), readyFile.toPath(), StandardCopyOption.REPLACE_EXISTING)
            while (true) {
                Thread.sleep(60_000L)
            }
        }
    }
}
