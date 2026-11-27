package cc.noharry.agent.appserver.session

import android.content.Context
import java.io.File

/** Every conversation, sub-agent and the host stream shares this one no-backup store. */
internal const val APP_CONVERSATIONS_DIR = "app-server"
internal const val APP_CONVERSATIONS_CLEAR_STAGING_DIR = "app-server.clear-staging"

internal fun appConversationRoot(context: Context): File =
    File(context.applicationContext.noBackupFilesDir, APP_CONVERSATIONS_DIR).let { runCatching { it.canonicalFile }.getOrDefault(it.absoluteFile) }

internal fun appConversationClearStagingRoot(context: Context): File =
    File(context.applicationContext.noBackupFilesDir, APP_CONVERSATIONS_CLEAR_STAGING_DIR)
        .let { runCatching { it.canonicalFile }.getOrDefault(it.absoluteFile) }
