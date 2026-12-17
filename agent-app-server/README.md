# Agent app server: a guide for hosts

> **Experimental.** The app server and its protocol are modules of Android Agent Runtime, published as
> `cc.noharry:agent-app-server` and `cc.noharry:agent-app-protocol` and marked experimental: what this guide describes
> can change in a minor release, and their entry points (`AppClient`, `AppServer`, `AppServerConfig`,
> `AndroidAppServerHost`, `AppServerPlugin`) ask for an opt-in, `@ExperimentalAppServerApi`. Plugins also opt into
> `@AppServerPluginApi` (see [Plugins](#plugins)). Built-in vendor model metadata ships in `cc.noharry:agent-models`.

## What it is

The app server turns an Android, JVM, or iOS app into an agent host: one pure-KMP runtime (`DefaultAgentRuntime` over
append-only `.flog` storage in `:agent-store`) behind canonical JSON-RPC protocol v3 (`session/create`, `turn/start`,
`approval/request`, `config/connect`). Your app is its **host**: it installs `AndroidAppServerHost` in
`Application.onCreate` without blocking the main thread, declaring its tools, completion hooks, plugins, and permission
ceiling. Every front end (an Activity, a foreground Service, a BroadcastReceiver, or a unit test) is a **client**: it
connects in-process with `AppClient`, subscribes to explicit sessions, starts turns, and handles interactive approvals.

The code below is quoted directly from four Android samples in `samples/`:

- `agent-app-sample`: the smallest bare host (verifies zero unwanted manifest permissions/components and R8 shrinking).
- `agent-app-sample-notes`: a notes assistant with an Activity, a foreground `AgentService`, a `CompletionHook`, a
  `NoteStatsPlugin`, and R8 verification of manifest-discovered `ModelsPlugin`.
- `agent-app-sample-timer`: a headless kitchen timer triggered via `BroadcastReceiver` with an offline `ModelClient`
  (`TimerScript`) and dynamic `KitchenMeasuresPlugin` install/uninstall.
- `agent-app-sample-habits`: a headless habit tracker answering `approval/request` prompts in code and toggling
  `HabitListPlugin` across sessions in Robolectric tests.

`GuideSnippetsTest` checks that every Kotlin snippet in this guide stays identical to the compiling samples and that
every named protocol method exists in `AppServerMethods.all`.

## Add it to your app

Use `agent-bom` to align `cc.noharry:agent-app-server`, `cc.noharry:agent-app-protocol`, and `cc.noharry:agent-models`.
Sessions are stored natively in `.flog` files with zero SQLite or JDBC dependency in production or Robolectric unit tests.

The repositories, in `settings.gradle.kts`:

<!-- quote: settings.gradle.kts repositories -->
```kotlin
pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
    }
}
```

A complete Android app module build file (`samples/agent-app-sample-habits`):

<!-- quote: samples/agent-app-sample-habits/build.gradle.kts build-file -->
```kotlin
plugins {
    // AGP 9 compiles Kotlin itself: no Kotlin plugin here. Its version is in the root build file.
    id("com.android.application")
}

/*
 * Tally, a habit tracker on the canonical app server with no screen and no model service: a foreground service
 * runs one turn per intent on a scripted ModelClient, answers reset approvals in code, and toggles HabitListPlugin.
 */
android {
    namespace = "cc.noharry.agent.appserver.sample.habits"
    compileSdk = 34
    defaultConfig {
        applicationId = "cc.noharry.agent.appserver.sample.habits"
        minSdk = 26
        targetSdk = 34
        versionCode = 1
        versionName = "0.1"
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    testOptions {
        unitTests.isIncludeAndroidResources = true
    }
}

kotlin {
    jvmToolchain(17)
    // The app server is experimental: its entry points ask for this opt-in.
    compilerOptions.optIn.add("cc.noharry.agent.appserver.protocol.ExperimentalAppServerApi")
    // Plugins such as HabitListPlugin implement AppServerPlugin (@AppServerPluginApi).
    compilerOptions.optIn.add("cc.noharry.agent.appserver.AppServerPluginApi")
    // Supplying a scripted WireModelClientFactory opts into experimental Ring-1 SPIs.
    compilerOptions.optIn.add("cc.noharry.agent.spi.ExperimentalAgentRuntimeApi")
}

dependencies {
    implementation(project(":agent-app-server"))
    implementation(project(":agent-app-protocol"))
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.11.0")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.robolectric:robolectric:4.12.2")
    testImplementation("androidx.test:core:1.5.0")
}
```

Root plugins (AGP 9 built-in Kotlin with Kotlin 2.4.21):

<!-- quote: build.gradle.kts root-plugins -->
```kotlin
id("com.android.application") version "9.4.1" apply false
id("com.android.library") version "9.4.1" apply false
id("org.jetbrains.kotlin.jvm") version "2.4.21" apply false
```

An app outside this repository pulls the published coordinates via `agent-bom`:

<!-- published: samples/agent-app-sample-habits/build.gradle.kts dependencies -->
```kotlin
dependencies {
    implementation(platform("cc.noharry:agent-bom:0.6.1"))
    implementation("cc.noharry:agent-app-server")
    implementation("cc.noharry:agent-app-protocol")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.11.0")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.robolectric:robolectric:4.12.2")
    testImplementation("androidx.test:core:1.5.0")
}
```

Add `cc.noharry:agent-models` for the embedded multi-vendor catalog and manifest-discovered `ModelsPlugin`:

<!-- published: samples/agent-app-sample-notes/build.gradle.kts models-dependency -->
```kotlin
// The model services (DeepSeek, OpenAI, Anthropic and more): loaded by default, named nowhere in the app's code.
implementation("cc.noharry:agent-models")
```

Your manifest declares `INTERNET` and your own `Application`, `Activity`, or `Service`. `agent-app-server` merges only
one disabled-by-default `BootReceiver` (enabled solely when a host passes `startOnBoot = true`):

<!-- quote: samples/agent-app-sample-notes/src/main/AndroidManifest.xml manifest -->
```xml
<uses-permission android:name="android.permission.INTERNET" />
<uses-permission android:name="android.permission.FOREGROUND_SERVICE" />
<uses-permission android:name="android.permission.FOREGROUND_SERVICE_DATA_SYNC" />
<uses-permission android:name="android.permission.POST_NOTIFICATIONS" />

<application
    android:name=".NotesApplication"
    android:allowBackup="false"
    android:label="@string/app_name"
    android:theme="@style/NotesTheme">
    <activity
        android:name=".MainActivity"
        android:exported="true"
        android:windowSoftInputMode="adjustResize">
        <intent-filter>
            <action android:name="android.intent.action.MAIN" />
            <category android:name="android.intent.category.LAUNCHER" />
        </intent-filter>
    </activity>
    <!-- Takes a request with no screen. Only a caller holding DUMP (adb's shell) may start it. -->
    <service
        android:name=".AgentService"
        android:exported="true"
        android:foregroundServiceType="dataSync"
        android:permission="android.permission.DUMP" />
</application>
```

### Release builds and R8

Release builds shrink cleanly with R8 using consumer keep rules shipped in `agent-app-server`, preserving every
manifest-declared `AppServerPlugin` (including `cc.noharry.agent.appserver.models.ModelsPlugin` and its embedded
`services.json` catalog):

<!-- quote: samples/agent-app-sample/build.gradle.kts release -->
```kotlin
buildTypes {
    // R8 with no rules of the app's own: what the server and its libraries need comes in their artifacts. CI runs it.
    release {
        isMinifyEnabled = true
        proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"))
    }
}
```

## Where things live

| Package | Module | Key Types |
|---|---|---|
| `cc.noharry.agent.appserver` | `agent-app-server` | `AndroidAppServerHost`, `JvmAppServerHost`, `IosAppServerHost`, `BootReceiver`, `PluginDiscovery`, `AppServerPluginApi`, `AppServerTesting` |
| `cc.noharry.agent.appserver.core` | `agent-app-server` | `AppServer`, `AppServerConfig`, `ProfilePermissionPolicy`, `SandboxMode`, `OfficialProviderEndpoint`, `ConnectionCeiling` |
| `cc.noharry.agent.appserver.plugin` | `agent-app-server` | `AppServerPlugin`, `PluginRegistrar`, `PluginRuntimeBridge`, `HostTurnLifecycleHook` |
| `cc.noharry.agent.appserver.rpc` | `agent-app-server` | `ExtensionRoute`, `ExtensionRpcHandler`, `ExtensionRpcContext` |
| `cc.noharry.agent.appserver.android` | `agent-app-server` | `TurnForegroundController`, `WorkManagerWakeup`, `AndroidKeystoreKek`, `SafWorkspaceBridge`, `DebugLocalSocketServer` |
| `cc.noharry.agent.appserver.models` | `agent-app-server` | `CoreModelsPlugin`, `ModelsPlugin` |
| `cc.noharry.agent.appserver.protocol` | `agent-app-protocol` | `ExperimentalAppServerApi`, `ClientRequests`, `ServerRequests`, `ServerNotifications`, `AppServerMethods`, `InitializeParams`, `SessionCreateParams`, `TurnStartParams`, `ApprovalRequestParams`, `ApprovalRespondParams`, `ConfigConnectParams` |
| `cc.noharry.agent.appserver.protocol.client` | `agent-app-protocol` | `AppClient` |
| `cc.noharry.agent.spi` | `agent-api` | `ToolProvider`, `ToolDescriptor`, `ToolCallResult`, `ToolCallContext`, `ProviderConcurrencyDeclaration` |
| `cc.noharry.agent.spi.model` | `agent-api` | `ModelClient`, `ModelRequest`, `ModelEvent`, `ModelMessage` |

## A first agent in one file

Install `AndroidAppServerHost` in `Application.onCreate` without blocking the main thread (the server initializes lazily
on `initialize` or an explicit suspend `host.start()`):

<!-- quote: samples/agent-app-sample-notes/src/main/java/cc/noharry/agent/appserver/sample/notes/NotesApplication.kt first-agent -->
```kotlin
import android.app.Application
import cc.noharry.agent.ApprovalPolicy
import cc.noharry.agent.appserver.AndroidAppServerHost
import cc.noharry.agent.appserver.core.AppServerConfig
import cc.noharry.agent.appserver.core.ProfilePermissionPolicy

/** Starts the canonical app server as a notes assistant when the process starts, before any screen or service. */
class NotesApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        AndroidAppServerHost.install(
            context = this,
            serverName = "agent-app-sample-notes",
            profilePolicy = ProfilePermissionPolicy(maxApprovalPolicy = ApprovalPolicy.ASK),
            toolProviders = listOf(NotesTools(this)),
            plugins = listOf(NoteStatsPlugin(this)),
            configure = { base -> applyBuiltModel(base) },
        )
    }
}

private fun applyBuiltModel(base: AppServerConfig): AppServerConfig = AppServerConfig(
    store = base.store,
    clientFactory = base.clientFactory,
    serverName = base.serverName,
    profilePolicy = base.profilePolicy,
    initialProviderId = if (BuildConfig.MODEL_BASE_URL.isNotBlank()) "notes-built" else base.initialProviderId,
    initialBaseUrl = BuildConfig.MODEL_BASE_URL.ifBlank { base.initialBaseUrl },
    initialModel = BuildConfig.MODEL_NAME.ifBlank { base.initialModel },
    initialApiKey = BuildConfig.MODEL_KEY.ifBlank { base.initialApiKey },
    officialEndpoints = base.officialEndpoints,
    systemInstructions = NOTES_INSTRUCTIONS,
    toolProviders = base.toolProviders,
    completionHooks = listOf(AskBeforeSavingSecrets),
    plugins = base.plugins,
)

private const val NOTES_INSTRUCTIONS =
    "You are Notes, an assistant that keeps the user's notes on this device. " +
        "Save notes with add_note, read notes before answering, and never invent notes."
```

Build-time model properties in `samples/agent-app-sample-notes/build.gradle.kts`:

<!-- quote: samples/agent-app-sample-notes/build.gradle.kts build-model-property -->
```kotlin
/** Gradle property [name] as a Java string literal for buildConfigField; empty when it is not set. */
fun gradleString(name: String): String =
    "\"" + (findProperty(name) as String?).orEmpty().replace("\\", "\\\\").replace("\"", "\\\"") + "\""
```

<!-- quote: samples/agent-app-sample-notes/build.gradle.kts build-model -->
```kotlin
// The model service the build carries (NotesApplication's builtModel); with buildFeatures.buildConfig on.
buildConfigField("String", "MODEL_BASE_URL", gradleString("notesModelBaseUrl"))
buildConfigField("String", "MODEL_NAME", gradleString("notesModel"))
buildConfigField("String", "MODEL_KEY", gradleString("notesModelKey"))
```

A thread-safe `ToolProvider` declaring explicit `providerConcurrency` and `effectKind`:

<!-- quote: samples/agent-app-sample-notes/src/main/java/cc/noharry/agent/appserver/sample/notes/NotesTools.kt tools -->
```kotlin
import android.content.Context
import cc.noharry.agent.spi.ProviderConcurrencyDeclaration
import cc.noharry.agent.spi.ToolCallContext
import cc.noharry.agent.spi.ToolCallResult
import cc.noharry.agent.spi.ToolDescriptor
import cc.noharry.agent.spi.ToolProvider
import java.io.File
import org.json.JSONArray
import org.json.JSONObject

/**
 * The assistant's own tools: notes kept as lines of a file in the app's storage. The model reaches them as
 * `add_note`, `list_notes` and `clear_notes`. The two that change the notes say so (`MUTATING`) and ask under
 * `ApprovalPolicy.ASK`; the one that only reads says so (`READ_ONLY`) and never asks.
 */
class NotesTools(context: Context) : ToolProvider {
    private val file = File(context.filesDir, "notes.txt")

    override val providerId: String = "notes"
    override val providerConcurrency = ProviderConcurrencyDeclaration.threadSafe()

    override suspend fun listTools(): List<ToolDescriptor> = listOf(
        ToolDescriptor(
            name = "add_note",
            description = "Save one note for the user.",
            inputSchemaJson = """{"type":"object","properties":{"text":{"type":"string","description":"The note."}},"required":["text"]}""",
            effectKind = "MUTATING",
        ),
        ToolDescriptor(
            name = "list_notes",
            description = "List every saved note, oldest first.",
            inputSchemaJson = """{"type":"object","properties":{}}""",
            effectKind = "READ_ONLY",
        ),
        ToolDescriptor(
            name = "clear_notes",
            description = "Delete every saved note. The user is asked first.",
            inputSchemaJson = """{"type":"object","properties":{}}""",
            effectKind = "MUTATING",
        ),
    )

    override suspend fun callTool(toolName: String, argumentsJson: String, context: ToolCallContext): ToolCallResult = when (toolName) {
        "add_note" -> {
            val text = JSONObject(argumentsJson).optString("text").trim()
            if (text.isEmpty()) {
                failed("text is required")
            } else {
                synchronized(file) { file.appendText(text.replace('\n', ' ') + "\n") }
                ToolCallResult(success = true, resultJson = JSONObject().put("saved", text).toString())
            }
        }
        "list_notes" -> ToolCallResult(success = true, resultJson = JSONObject().put("notes", JSONArray(notes())).toString())
        "clear_notes" -> {
            val cleared = synchronized(file) { notes().size.also { file.delete() } }
            ToolCallResult(success = true, resultJson = JSONObject().put("cleared", cleared).toString())
        }
        else -> failed("unknown tool $toolName")
    }

    private fun notes(): List<String> = synchronized(file) { if (file.exists()) file.readLines().filter { it.isNotBlank() } else emptyList() }

    private fun failed(message: String) = ToolCallResult(success = false, resultJson = JSONObject().put("error", message).toString())
}
```

## Connecting a screen with `AppClient`

An Activity opens an in-process channel via `AndroidAppServerHost.connect(this)`, initializes `AppClient`, creates and
subscribes to an explicit session, and handles server-to-client `approval/request` prompts:

<!-- quote: samples/agent-app-sample-notes/src/main/java/cc/noharry/agent/appserver/sample/notes/MainActivity.kt client -->
```kotlin
client = AppClient(
    channel = AndroidAppServerHost.connect(this),
    scope = scope,
    onApprovalRequest = { req -> askPerson(req) },
)
scope.launch { connectAndListen(transcript, status) }
send.setOnClickListener {
    val text = input.text.toString().trim()
    val sid = sessionId ?: return@setOnClickListener
    if (text.isEmpty()) return@setOnClickListener
    input.text.clear()
    status.text = getString(R.string.running)
    scope.launch { runCatching { client.startTurn(TurnStartParams(sid, text)) }.onFailure { status.text = it.message } }
}
```

Interactive approval dialog (`approval/request`):

<!-- quote: samples/agent-app-sample-notes/src/main/java/cc/noharry/agent/appserver/sample/notes/MainActivity.kt approval -->
```kotlin
/** Asks the user interactively for a pending tool approval request. */
private suspend fun askPerson(request: ApprovalRequestParams): ApprovalRespondParams = suspendCancellableCoroutine { cont ->
    val dialog = AlertDialog.Builder(this)
        .setMessage(getString(R.string.approve_tool, request.tool.substringAfterLast("__")))
        .setPositiveButton(R.string.allow) { _, _ ->
            cont.resume(ApprovalRespondParams(request.sessionId, request.approvalId, ApprovalDecision.APPROVE_ONCE))
        }
        .setNegativeButton(R.string.deny) { _, _ ->
            cont.resume(ApprovalRespondParams(request.sessionId, request.approvalId, ApprovalDecision.DENY))
        }
        .setCancelable(false)
        .show()
    cont.invokeOnCancellation { dialog.dismiss() }
}
```

Formatting transcript items returned by `session/read`:

<!-- quote: samples/agent-app-sample-notes/src/main/java/cc/noharry/agent/appserver/sample/notes/Agent.kt transcript -->
```kotlin
/** Formats canonical session items as readable conversation lines. */
fun formatTranscript(items: List<SessionItemDto>): String = items.mapNotNull { item ->
    when (item.kind) {
        "user_message", "user_steer" -> item.text?.let { "> $it" }
        "agent_message" -> item.text?.takeIf { it.isNotBlank() }
        "error" -> item.text?.let { "! $it" }
        else -> null
    }
}.joinToString("\n\n")
```

Switching the active model endpoint atomically via `config/connect`:

<!-- quote: samples/agent-app-sample-notes/src/main/java/cc/noharry/agent/appserver/sample/notes/Agent.kt use-model -->
```kotlin
/** Connects the server to [choice] atomically via `config/connect` without restarting active storage. */
suspend fun AppClient.use(choice: ModelChoice) {
    connectModel(
        ConfigConnectParams(
            providerId = "notes-custom",
            baseUrl = choice.baseUrl,
            wire = "chat_completions",
            model = choice.model,
            apiKey = choice.apiKey.ifBlank { null },
            setActive = true,
        ),
    )
}
```

### Core JSON-RPC protocol v3 methods

Every session and turn call names its `sessionId` explicitly; there is no global active-thread cursor:

| Method | Direction | Purpose |
|---|---|---|
| `session/create` | Client -> Server | Create a new durable session |
| `session/open` | Client -> Server | Open an existing session by id or alias |
| `session/list` | Client -> Server | Paginate sessions |
| `session/read` | Client -> Server | Read durable transcript items by cursor |
| `session/fork` | Client -> Server | Fork a session at a turn boundary |
| `session/delete` | Client -> Server | Cancel any active turn and delete a session |
| `session/subscribe` | Client -> Server | Subscribe connection to durable and streaming notifications |
| `session/unsubscribe` | Client -> Server | Stop streaming notifications for a session |
| `session/exportMetrics` | Client -> Server | Export `metrics-export.v1` JSON for a session |
| `turn/start` | Client -> Server | Admit and run a turn; completion emits `turn/completed` |
| `turn/steer` | Client -> Server | Steer an active turn mid-flight |
| `turn/interrupt` | Client -> Server | Cooperatively interrupt an active turn |
| `approval/request` | Server -> Client | Request interactive approval on subscribed interactive connections |
| `approval/respond` | Client -> Server | Resolve a pending approval explicitly |
| `config/get` | Client -> Server | Inspect the redacted active configuration snapshot |
| `config/connect` | Client -> Server | Atomically switch endpoint, model, and credentials |
| `config/setOption` | Client -> Server | Update profile approval/sandbox/capability options within ceiling |
| `config/setModel` | Client -> Server | Switch the active model id |
| `config/reload` | Client -> Server | Reload persisted configuration and refresh secret redaction |

## Hooks and headless services

A Ring-1 `CompletionHook` validates draft responses before a turn finishes:

<!-- quote: samples/agent-app-sample-notes/src/main/java/cc/noharry/agent/appserver/sample/notes/AskBeforeSavingSecrets.kt hook -->
```kotlin
import cc.noharry.agent.session.CompletionCheckContext
import cc.noharry.agent.session.CompletionDecision
import cc.noharry.agent.session.CompletionHook

/** Canonical [CompletionHook] ensuring final replies never leak password-like secrets. */
object AskBeforeSavingSecrets : CompletionHook {
    override suspend fun check(context: CompletionCheckContext): CompletionDecision =
        if (SECRET.containsMatchIn(context.proposedResponse)) {
            CompletionDecision.Challenge(
                reason = "Secret-like token detected in response.",
                promptHint = "Avoid echoing password or passcode values verbatim in the final response.",
            )
        } else {
            CompletionDecision.Allow
        }

    private val SECRET = Regex("""password|passcode|\bpin\b|\b\d{6,}\b""", RegexOption.IGNORE_CASE)
}
```

A headless foreground `Service` uses `TurnForegroundController` and a non-interactive `AppClient`:

<!-- quote: samples/agent-app-sample-notes/src/main/java/cc/noharry/agent/appserver/sample/notes/AgentService.kt service -->
```kotlin
/** Headless foreground service running one notes turn per start intent over canonical [AppClient]. */
class AgentService : Service() {
    private val scope = MainScope()
    private var client: AppClient? = null
    private var sessionId: String? = null
    private val foreground by lazy { TurnForegroundController(this, CHANNEL, getString(R.string.service_channel), NOTIFICATION) }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        foreground.promoteService(this, getString(R.string.service_working))
        val prompt = intent?.getStringExtra("prompt")?.trim().orEmpty()
        scope.launch {
            val answer = runCatching { answer(prompt) }.getOrElse { "failed: ${it.message}" }
            Log.i(TAG, "answer: $answer")
            stopSelfResult(startId)
        }
        return START_NOT_STICKY
    }

    private suspend fun answer(prompt: String): String {
        if (prompt.isEmpty()) return "no prompt"
        val activeClient = client ?: AppClient(AndroidAppServerHost.connect(this), scope = scope).also {
            it.initialize(InitializeParams("notes-service", "1.0", ceiling = ConnectionCeilingDto(interactive = false)))
            client = it
        }
        val sid = sessionId ?: activeClient.createSession(SessionCreateParams(title = "Notes service")).sessionId.also {
            activeClient.subscribe(it)
            sessionId = it
        }
        val ended = scope.async(start = CoroutineStart.UNDISPATCHED) {
            activeClient.notificationsOf(ServerNotifications.TURN_COMPLETED).first { it.sessionId == sid }
        }
        activeClient.startTurn(TurnStartParams(sid, prompt))
        return ended.await().finalResponse.ifBlank { "no answer" }
    }

    override fun onDestroy() {
        client?.close()
        scope.cancel()
        super.onDestroy()
    }

    private companion object {
        const val TAG = "NotesAgent"
        const val CHANNEL = "requests"
        const val NOTIFICATION = 1
    }
}
```

A headless `BroadcastReceiver` running one turn per broadcast intent:

<!-- quote: samples/agent-app-sample-timer/src/main/java/cc/noharry/agent/appserver/sample/timer/TimerRequestReceiver.kt receiver -->
```kotlin
/**
 * The app's only way in:
 * `adb shell am broadcast --include-stopped-packages -n cc.noharry.agent.appserver.sample.timer/.TimerRequestReceiver -e text "…"`
 * Runs one turn per broadcast intent over canonical [AppClient] and logs the answer under tag `TimerAgent`.
 */
class TimerRequestReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val text = intent.getStringExtra("text")?.trim().orEmpty()
        if (text.isEmpty()) {
            Log.w(TAG, "no 'text' extra; nothing to do")
            return
        }
        val pending = goAsync()
        TimerAgent.scope.launch {
            try {
                Log.i(TAG, "answer: ${TimerAgent.ask(context.applicationContext, text)}")
            } finally {
                pending.finish()
            }
        }
    }
}
```

## Answering approvals in code and toggling plugins

`HabitsAgent` connects once per process, answers `approval/request` programmatically, starts fresh sessions with
`session/create`, and toggles `HabitListPlugin` dynamically:

<!-- quote: samples/agent-app-sample-habits/src/main/java/cc/noharry/agent/appserver/sample/habits/HabitsAgent.kt agent -->
```kotlin
import android.content.Context
import android.util.Log
import cc.noharry.agent.appserver.AndroidAppServerHost
import cc.noharry.agent.appserver.protocol.ApprovalDecision
import cc.noharry.agent.appserver.protocol.ApprovalRequestParams
import cc.noharry.agent.appserver.protocol.ApprovalRespondParams
import cc.noharry.agent.appserver.protocol.InitializeParams
import cc.noharry.agent.appserver.protocol.ServerNotifications
import cc.noharry.agent.appserver.protocol.SessionCreateParams
import cc.noharry.agent.appserver.protocol.TurnStartParams
import cc.noharry.agent.appserver.protocol.client.AppClient
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Tally's single protocol client for the service and tests: serializes turns, answers tool approvals in code
 * (allowing `log_habit` always and `reset_habit` only when `allowReset = true`), starts fresh sessions,
 * and toggles [HabitListPlugin] on the active [AndroidAppServerHost].
 */
object HabitsAgent {
    const val TAG = "HabitsAgent"

    val scope = MainScope()
    private val requests = Mutex()
    private var client: AppClient? = null
    private var sessionId: String? = null
    private var resetAllowed = false

    /** Runs one turn for [text] and returns its final response. Resets are allowed only when [allowReset] is true. */
    suspend fun ask(context: Context, text: String, allowReset: Boolean = false): String = requests.withLock {
        val (activeClient, sid) = ensureSession(context)
        resetAllowed = allowReset
        val ended = scope.async(start = CoroutineStart.UNDISPATCHED) {
            activeClient.notificationsOf(ServerNotifications.TURN_COMPLETED).first { it.sessionId == sid }
        }
        activeClient.startTurn(TurnStartParams(sid, text))
        val done = withTimeoutOrNull(TURN_MS) { ended.await() }
        if (done == null) {
            ended.cancel()
            return@withLock "no answer within ${TURN_MS / 1000} s"
        }
        done.finalResponse.ifBlank { "no answer" }
    }

    /** Creates and subscribes to a fresh canonical session via `session/create`. */
    suspend fun newConversation(context: Context) {
        requests.withLock {
            val activeClient = ensureClient(context)
            val created = activeClient.createSession(SessionCreateParams(title = "Habits"))
            activeClient.subscribe(created.sessionId, focus = true)
            sessionId = created.sessionId
        }
    }

    /** Installs or uninstalls [HabitListPlugin] dynamically while the server runs. */
    suspend fun setPlugin(context: Context, id: String, on: Boolean) {
        requests.withLock {
            val host = AndroidAppServerHost.activeOrNull() ?: installHabitsHost(context)
            host.start()
            if (on) {
                if (id == HabitListPlugin.PLUGIN_ID) host.server.installPlugin(HabitListPlugin(context.applicationContext ?: context))
            } else {
                host.server.uninstallPlugin(id)
            }
        }
    }

    internal fun resetForTests() {
        client?.close()
        client = null
        sessionId = null
        resetAllowed = false
    }

    private suspend fun ensureClient(context: Context): AppClient = client ?: AppClient(
        channel = AndroidAppServerHost.connect(context.applicationContext ?: context),
        scope = scope,
        onApprovalRequest = { request -> decide(request) },
    ).also {
        it.initialize(InitializeParams("habits", "1.0"))
        client = it
    }

    private suspend fun ensureSession(context: Context): Pair<AppClient, String> {
        val activeClient = ensureClient(context)
        val sid = sessionId ?: activeClient.createSession(SessionCreateParams(title = "Habits")).sessionId.also {
            activeClient.subscribe(it, focus = true)
            sessionId = it
        }
        return activeClient to sid
    }

    private fun decide(request: ApprovalRequestParams): ApprovalRespondParams {
        val allowed = when (request.tool) {
            LOG_TOOL -> true
            RESET_TOOL -> resetAllowed
            else -> false
        }
        Log.i(TAG, "approval: ${request.tool} ${if (allowed) "allowed" else "refused"}")
        val decision = if (allowed) ApprovalDecision.APPROVE_ONCE else ApprovalDecision.DENY
        return ApprovalRespondParams(request.sessionId, request.approvalId, decision)
    }

    private const val TURN_MS = 50_000L
}
```

## Plugins

Plugins implement `AppServerPlugin` (`@AppServerPluginApi`) and compose Ring-1 `ToolProvider`, `ContextContributor`,
`CompletionHook`, `CompactionStrategy`, `HostTurnLifecycleHook`, and dynamic `ExtensionRoute` entries onto `AppServer`:

<!-- quote: samples/agent-app-sample-notes/src/main/java/cc/noharry/agent/appserver/sample/notes/NoteStatsPlugin.kt plugin -->
```kotlin
import android.content.Context
import cc.noharry.agent.appserver.plugin.AppServerPlugin
import cc.noharry.agent.appserver.plugin.PluginRegistrar
import cc.noharry.agent.appserver.plugin.PluginRuntimeBridge
import cc.noharry.agent.session.ContextContribution
import cc.noharry.agent.session.ContextContributor
import cc.noharry.agent.spi.ProviderConcurrencyDeclaration
import cc.noharry.agent.spi.ToolCallContext
import cc.noharry.agent.spi.ToolCallResult
import cc.noharry.agent.spi.ToolDescriptor
import cc.noharry.agent.spi.ToolProvider
import java.io.File
import org.json.JSONObject

/** Canonical [AppServerPlugin] counting note words and contributing a rule block. */
class NoteStatsPlugin(private val context: Context) : AppServerPlugin {
    override val pluginId: String = "note-stats"

    override suspend fun register(registrar: PluginRegistrar, runtimeBridge: PluginRuntimeBridge) {
        registrar.addToolProvider(NoteStats(context))
        registrar.addContextContributor(
            ContextContributor {
                ContextContribution("note-stats", listOf("When asked how much is noted, count words with count_words."))
            },
        )
        registrar.addFeatureFlag("note-stats")
    }
}

private class NoteStats(context: Context) : ToolProvider {
    private val file = File(context.filesDir, "notes.txt")

    override val providerId: String = "note_stats"
    override val providerConcurrency = ProviderConcurrencyDeclaration.threadSafe()

    override suspend fun listTools(): List<ToolDescriptor> = listOf(
        ToolDescriptor("count_words", "Count the words in all saved notes.", """{"type":"object","properties":{}}""", effectKind = "READ_ONLY"),
    )

    override suspend fun callTool(toolName: String, argumentsJson: String, context: ToolCallContext): ToolCallResult {
        val words = if (file.exists()) file.readText().split(Regex("""\s+""")).count { it.isNotBlank() } else 0
        return ToolCallResult(success = true, resultJson = JSONObject().put("words", words).toString())
    }
}
```

A dynamically toggleable plugin with live per-turn context (`HabitListPlugin`):

<!-- quote: samples/agent-app-sample-habits/src/main/java/cc/noharry/agent/appserver/sample/habits/HabitListPlugin.kt plugin -->
```kotlin
/**
 * Listing every habit, as a canonical [AppServerPlugin] that can be installed or uninstalled while the host runs.
 * Provides the `list_habits` tool and contributes a live tracked-habit count to each turn's context.
 */
class HabitListPlugin(private val context: Context) : AppServerPlugin {
    override val pluginId: String = PLUGIN_ID

    override suspend fun register(registrar: PluginRegistrar, runtimeBridge: PluginRuntimeBridge) {
        registrar.addToolProvider(HabitList(context))
        registrar.addContextContributor(
            ContextContributor {
                val count = HabitStore(context).names().size
                ContextContribution(
                    namespace = PLUGIN_ID,
                    systemBlocks = listOf(
                        "When asked which habits are tracked, list them with list_habits.",
                        "Habits tracked: $count.",
                    ),
                )
            },
        )
        registrar.addFeatureFlag(PLUGIN_ID)
    }

    companion object {
        const val PLUGIN_ID: String = "habit-list"
    }
}
```

Installing and removing a plugin at runtime (`TimerAgent`):

<!-- quote: samples/agent-app-sample-timer/src/main/java/cc/noharry/agent/appserver/sample/timer/TimerRequestReceiver.kt install -->
```kotlin
/** Dynamically installs [KitchenMeasuresPlugin] onto the active [AndroidAppServerHost]. */
suspend fun installMeasures(app: Context): String = turns.withLock {
    val host = AndroidAppServerHost.activeOrNull() ?: installTimerHost(app)
    host.start()
    val ok = host.server.installPlugin(KitchenMeasuresPlugin)
    if (ok) "installed ${KitchenMeasuresPlugin.pluginId}" else "not installed"
}

/** Dynamically uninstalls [KitchenMeasuresPlugin] from the active [AndroidAppServerHost]. */
suspend fun removeMeasures(): Boolean = turns.withLock {
    AndroidAppServerHost.activeOrNull()?.server?.uninstallPlugin(KitchenMeasuresPlugin.pluginId) ?: false
}
```

## Testing offline with a scripted `ModelClient`

Supply a deterministic `WireModelClientFactory` returning an offline `ModelClient` so every turn executes through
the full Ring-1 runtime, JSON-RPC router, approval path, and `.flog` persistence under Robolectric:

<!-- quote: samples/agent-app-sample-timer/src/main/java/cc/noharry/agent/appserver/sample/timer/TimerScript.kt script -->
```kotlin
import cc.noharry.agent.spi.ProviderConcurrencyDeclaration
import cc.noharry.agent.spi.model.ModelClient
import cc.noharry.agent.spi.model.ModelEvent
import cc.noharry.agent.spi.model.ModelRequest
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import org.json.JSONObject

/**
 * Deterministic offline [ModelClient] for Pip: matches timer and cup-conversion prompts on round 1,
 * then turns the tool result on round 2 into a single sentence.
 */
object TimerScript : ModelClient {
    override val providerConcurrency = ProviderConcurrencyDeclaration.threadSafe()
    private val callSeq = AtomicLong(0L)

    override fun complete(request: ModelRequest): Flow<ModelEvent> = flow {
        val last = request.messages.lastOrNull()
        if (last?.role == "tool") {
            emit(ModelEvent.TextDelta(sentence(last.content)))
            emit(ModelEvent.Completed)
            return@flow
        }
        val prompt = request.messages.lastOrNull { it.role == "user" }?.content.orEmpty()
        val call = matchToolCall(prompt)
        if (call != null) {
            emit(ModelEvent.ToolCall("call-${callSeq.incrementAndGet()}", call.first, call.second))
        } else {
            emit(ModelEvent.TextDelta("I'm Pip, the kitchen timer. Ask me to start, list or cancel a timer."))
        }
        emit(ModelEvent.Completed)
    }
}
```

Handling Ring-1 tool rejection codes (`APPROVAL_DENIED`, `TOOL_NOT_FOUND`) in a scripted model:

<!-- quote: samples/agent-app-sample-habits/src/main/java/cc/noharry/agent/appserver/sample/habits/HabitsScript.kt results -->
```kotlin
/** Formats canonical Ring-1 tool outcomes, approval denials, and missing-tool rejections into one sentence. */
private fun sentence(given: String): String {
    val result = runCatching { JSONObject(given) }.getOrNull() ?: return "Done: $given"
    if (result.optBoolean("ok", true)) return done(result)
    return when (result.optString("code")) {
        "APPROVAL_DENIED" -> "Not done: forgetting a habit was not allowed."
        "TOOL_NOT_FOUND" -> "Not done: that is turned off right now."
        else -> "Not done: ${result.optString("code")}."
    }
}
```

Installing the offline host in `TimerApplication`:

<!-- quote: samples/agent-app-sample-timer/src/main/java/cc/noharry/agent/appserver/sample/timer/TimerApplication.kt config -->
```kotlin
/** Installs Pip, a headless offline kitchen timer host backed by `.flog` storage and [TimerScript]. */
fun installTimerHost(context: Context): AndroidAppServerHost = AndroidAppServerHost.install(
    context = context,
    clientFactory = WireModelClientFactory { TimerScript },
    serverName = "agent-app-sample-timer",
    profilePolicy = ProfilePermissionPolicy(maxApprovalPolicy = ApprovalPolicy.APPROVE_ALL),
    toolProviders = listOf(TimerTools()),
    discoverManifestPlugins = false,
    configure = { base ->
        AppServerConfig(
            store = base.store,
            clientFactory = base.clientFactory,
            serverName = base.serverName,
            profilePolicy = base.profilePolicy,
            systemInstructions = TIMER_INSTRUCTIONS,
            toolProviders = base.toolProviders,
            plugins = base.plugins,
        )
    },
)

class TimerApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        installTimerHost(this)
    }
}
```

Dynamic plugin verification in `TimerAgentTest`:

<!-- quote: samples/agent-app-sample-timer/src/test/java/cc/noharry/agent/appserver/sample/timer/TimerAgentTest.kt install-test -->
```kotlin
assertEquals("installed com.example.kitchen.measures", onMain { TimerAgent.installMeasures(app) })
assertEquals("That is 473 ml.", ask(app, "how many ml in 2 cups"))
assertTrue(onMain { TimerAgent.removeMeasures() })
```

Full Robolectric protocol test pumping the paused main looper and cleaning up with `AppServerTesting.reset()`:

<!-- quote: samples/agent-app-sample-habits/src/test/java/cc/noharry/agent/appserver/sample/habits/HabitsAgentTest.kt test -->
```kotlin
import android.app.Application
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import cc.noharry.agent.appserver.AppServerTesting
import cc.noharry.agent.appserver.InternalAppServerApi
import java.time.Duration
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * Tally's turns offline over canonical [AndroidAppServerHost] and `.flog` storage. All shared-server
 * scenarios run in one test method with [AppServerTesting.reset] before and after.
 */
@OptIn(InternalAppServerApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class HabitsAgentTest {
    @Test
    fun habitsAndPluginChangesInOneApplicationProcess() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        onMain {
            HabitsAgent.resetForTests()
            AppServerTesting.reset()
        }
        val host = installHabitsHost(app)
        try {
            val scenarios: List<(Application) -> Unit> = listOf(
                ::aResetNobodyAllowedChangesNothing,
                ::aConversationThatNeverFoundThePluginsToolFindsItOnceThePluginIsOn,
                ::aPluginsToolWorksAgainInTheConversationThatCalledItWhileItWasOff,
                ::loggingTwiceOnOneDayCountsOneDay,
            )
            scenarios.forEach { scenario ->
                onMain {
                    HabitsAgent.newConversation(app)
                    HabitsAgent.setPlugin(app, HabitListPlugin.PLUGIN_ID, true)
                }
                scenario(app)
            }
        } finally {
            onMain {
                HabitsAgent.resetForTests()
                AppServerTesting.reset()
                host.profileDir.deleteRecursively()
            }
        }
    }

    private fun loggingTwiceOnOneDayCountsOneDay(app: Application) {
        assertEquals("Logged running; streak 1.", ask(app, "log running"))
        assertEquals("Logged running; streak 1.", ask(app, "log running"))
        assertEquals("Streak for running: 1.", ask(app, "streak for running"))
    }

    private fun aResetNobodyAllowedChangesNothing(app: Application) {
        ask(app, "log swimming")
        assertEquals("Not done: forgetting a habit was not allowed.", ask(app, "reset swimming"))
        assertEquals("Streak for swimming: 1.", ask(app, "streak for swimming"))
        assertEquals("Reset swimming.", ask(app, "reset swimming", allowReset = true))
        assertEquals("Streak for swimming: 0.", ask(app, "streak for swimming"))
    }

    private fun aPluginsToolWorksAgainInTheConversationThatCalledItWhileItWasOff(app: Application) {
        ask(app, "log reading")
        assertTrue(ask(app, "list my habits").contains("reading"))
        onMain { HabitsAgent.setPlugin(app, HabitListPlugin.PLUGIN_ID, false) }
        assertEquals("Not done: that is turned off right now.", ask(app, "list my habits"))
        onMain { HabitsAgent.setPlugin(app, HabitListPlugin.PLUGIN_ID, true) }
        assertTrue(ask(app, "list my habits").contains("reading"))
    }

    private fun aConversationThatNeverFoundThePluginsToolFindsItOnceThePluginIsOn(app: Application) {
        onMain { HabitsAgent.setPlugin(app, HabitListPlugin.PLUGIN_ID, false) }
        ask(app, "log cycling")
        assertEquals("Not done: that is turned off right now.", ask(app, "list my habits"))
        onMain { HabitsAgent.setPlugin(app, HabitListPlugin.PLUGIN_ID, true) }
        assertTrue(ask(app, "list my habits").contains("cycling"))
    }

    private fun ask(app: Application, text: String, allowReset: Boolean = false): String =
        onMain { HabitsAgent.ask(app, text, allowReset) }

    @OptIn(ExperimentalCoroutinesApi::class)
    private fun <T> onMain(block: suspend () -> T): T {
        val running = CoroutineScope(Dispatchers.Main).async { block() }
        val until = System.currentTimeMillis() + WAIT_MS
        while (!running.isCompleted && System.currentTimeMillis() < until) {
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(IDLE_MS))
            Thread.sleep(IDLE_MS)
        }
        return running.getCompleted()
    }

    private companion object {
        const val WAIT_MS = 20_000L
        const val IDLE_MS = 5L
    }
}
```
