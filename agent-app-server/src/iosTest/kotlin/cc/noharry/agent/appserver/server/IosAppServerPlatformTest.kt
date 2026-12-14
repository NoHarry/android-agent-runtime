package cc.noharry.agent.appserver.server

import cc.noharry.agent.appserver.protocol.ClientRequests
import cc.noharry.agent.appserver.protocol.Empty
import cc.noharry.agent.platform.DurableFileOps
import cc.noharry.agent.platform.IosKeychainStore
import cc.noharry.agent.platform.PlatformClock
import cc.noharry.agent.platform.PlatformSha256
import cc.noharry.agent.runtime.log.store.IosBlobPut
import cc.noharry.agent.runtime.log.store.IosCommitBatch
import cc.noharry.agent.runtime.log.store.IosLogRow
import cc.noharry.agent.runtime.log.store.IosLogStorage
import cc.noharry.agent.runtime.log.store.IosLogStorageFactory
import cc.noharry.agent.runtime.log.store.IosRecordRow
import cc.noharry.agent.runtime.log.store.IosSqliteException
import cc.noharry.agent.runtime.log.store.IosStorageCorruptException
import cc.noharry.agent.runtime.log.store.IosStorageMode
import cc.noharry.agent.transport.DarwinHttpTransport
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import platform.Foundation.NSTemporaryDirectory

class IosAppServerPlatformTest {
    @Test
    fun iosPlatformStartsScopedServerAndReadsAssetsSafely() = runBlocking(Dispatchers.Default) {
        val root = newTestRoot("server")
        val assets = "$root/assets"
        DurableFileOps.writeAtomically(assets, "guide.txt", "ios-asset".encodeToByteArray())
        val platform = IosAppServerPlatform(
            storageRootPath = "$root/storage",
            workspaceRootPath = "$root/workspace",
            appVersion = "1.0.0-ios",
            assetBasePath = assets,
        )
        assertEquals("ios-asset", platform.readAssetOrNull("guide.txt")?.decodeToString())
        assertNull(platform.readAssetOrNull("../guide.txt"))

        val server = AppServer.start(platform, CoreAppServerConfig(name = "ios-server"))
        try {
            val client = server.connect()
            val init = withTimeout(5_000L) { client.connect() }
            assertEquals("ios-server", init.serverInfo.name)
            assertEquals("1.0.0-ios", init.serverInfo.version)
            val started = withTimeout(5_000L) { client.request(ClientRequests.THREAD_START, Empty) }
            assertTrue(started.threadId.isNotBlank())
            client.close()
        } finally {
            server.close()
        }
    }

    @Test
    fun opensAndPersistsFormat4LogStorageViaPlatformFactoryHook() {
        val root = newTestRoot("storage")
        var factoryInvocations = 0
        val trackingFactory = IosLogStorageFactory { storageRoot, readOnly, init ->
            factoryInvocations++
            IosLogStorage.open(storageRoot, readOnly, init)
        }
        val platform = IosAppServerPlatform(
            storageRootPath = "$root/storage",
            workspaceRootPath = "$root/workspace",
            logStorageFactory = trackingFactory,
            keychainStore = IosKeychainStore(
                service = "cc.noharry.agent.appserver.test.${PlatformClock.monotonicNanos()}",
                allowMissingEntitlementFallback = true,
            ),
        )
        platform.ensureDirectories()
        assertTrue(DurableFileOps.exists(platform.storageRootPath))
        assertTrue(DurableFileOps.exists(platform.workspaceRootPath))
        assertTrue(platform.databasePath().endsWith("/log.db"))
        assertTrue(platform.blobsDirectoryPath().endsWith("/blobs"))
        assertTrue(platform.createHttpTransport() is DarwinHttpTransport)

        val payload = "app-server-ios-blob".encodeToByteArray()
        val sha = PlatformSha256.hex(payload)
        platform.openLogStorage().use { storage ->
            assertEquals(IosStorageMode.WRITER, storage.mode)
            storage.commit(
                IosCommitBatch(
                    newLogs = listOf(IosLogRow(1L, "t-ios", 100L)),
                    blobs = listOf(IosBlobPut(1L, sha, payload)),
                    rows = listOf(IosRecordRow(1L, 0L, 101L, "thread.started", data = "{}")),
                ),
            )
        }
        platform.openLogStorage(readOnly = true).use { reader ->
            assertEquals(IosStorageMode.LOCKED, reader.mode)
            assertEquals(0L, reader.lastSeq(1L))
            assertContentEquals(payload, reader.blob(1L, sha))
        }
        assertEquals(2, factoryInvocations)
    }

    @Test
    fun supportsAuthSessionLauncherHookAndSafeDefaultFailure() = runBlocking(Dispatchers.Default) {
        val root = newTestRoot("auth")
        val defaultPlatform = IosAppServerPlatform(
            storageRootPath = "$root/storage",
            workspaceRootPath = "$root/workspace",
        )
        val noContextResult = defaultPlatform.authSessionLauncher.authenticate(
            IosAuthSessionRequest(
                authorizationUrl = "https://auth.example.test/authorize",
                callbackUrlScheme = "agentapp",
                prefersEphemeralWebBrowserSession = true,
            ),
        )
        assertTrue(noContextResult is IosAuthSessionResult.Failed)

        val invalidUrlResult = defaultPlatform.authSessionLauncher.authenticate(
            IosAuthSessionRequest(authorizationUrl = "ht tp://bad url", callbackUrlScheme = "agentapp"),
        )
        assertTrue(invalidUrlResult is IosAuthSessionResult.Failed)

        val captured = mutableListOf<IosAuthSessionRequest>()
        val customPlatform = IosAppServerPlatform(
            storageRootPath = "$root/storage2",
            workspaceRootPath = "$root/workspace2",
            authSessionLauncher = IosAuthSessionLauncher { request ->
                captured += request
                IosAuthSessionResult.Callback("${request.callbackUrlScheme}://cb?code=abc123")
            },
        )
        val callback = customPlatform.authSessionLauncher.authenticate(
            IosAuthSessionRequest(authorizationUrl = "https://auth.example.test/authorize", callbackUrlScheme = "bothy"),
        )
        assertEquals(1, captured.size)
        assertEquals(IosAuthSessionResult.Callback("bothy://cb?code=abc123"), callback)
    }

    @Test
    fun classifiesIosSqliteAndCorruptStorageFailures() {
        assertTrue(IosPlatformHooks.isStorageFailure(IosStorageCorruptException("corrupt")))
        assertTrue(IosPlatformHooks.isStorageFailure(IosSqliteException(13, "SQLITE_FULL")))
        assertTrue(IosPlatformHooks.isStorageFailure(IosSqliteException(10, "SQLITE_IOERR")))
        assertTrue(IosPlatformHooks.isStorageFailure(RuntimeException("ENOSPC: disk full")))
        assertFalse(IosPlatformHooks.isStorageFailure(IosSqliteException(19, "SQLITE_CONSTRAINT")))
        assertFalse(IosPlatformHooks.isStorageFailure(IllegalArgumentException("bad argument")))
    }

    private fun newTestRoot(name: String): String {
        val base = NSTemporaryDirectory().trimEnd('/').ifEmpty { "/tmp" }
        return "$base/ios-app-server-$name-${PlatformClock.monotonicNanos()}"
    }
}
