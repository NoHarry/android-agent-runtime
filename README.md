# Android Agent Runtime

[![CI](https://github.com/NoHarry/android-agent-runtime/actions/workflows/ci.yml/badge.svg)](https://github.com/NoHarry/android-agent-runtime/actions/workflows/ci.yml)
[![Maven Central](https://img.shields.io/maven-central/v/cc.noharry/agent-runtime)](https://central.sonatype.com/namespace/cc.noharry)
[![License: MIT](https://img.shields.io/badge/license-MIT-green)](LICENSE)
[![Kotlin](https://img.shields.io/badge/kotlin-2.0%2B-7F52FF?logo=kotlin&logoColor=white)](https://kotlinlang.org)
[![Android API](https://img.shields.io/badge/API-23%2B-3DDC84?logo=android&logoColor=white)](https://developer.android.com/about/versions)

**English** | [中文](README.zh-CN.md)

**An embeddable agent runtime (an agent harness) for Android and the JVM.** It runs a full agent loop inside your
app's process: a sandboxed workspace the agent reads and writes, tools from your code and from MCP servers, skills
and subagents, hooks and policy around every tool call, and durable sessions. Bring any OpenAI- or
Anthropic-compatible model.

## What you get

- **The agent loop, on the device.** Native tool calling with streaming, thinking, prompt caching and server-side web
  search where the provider has them; retries, budgets and conversation compaction that summarizes old turns.
- **A sandboxed workspace.** A virtual file system the agent works in; mount app directories, assets, in-memory
  sources or a folder the user picks (SAF). Nothing outside what you mount is reachable.
- **Tools.** Plain Kotlin functions (`functionTools`), any `ToolProvider`, and remote MCP servers over Streamable HTTP
  (`McpHttpClient`, built in). With many tools the agent searches for the right ones instead of seeing them all.
- **Skills, AGENTS.md and subagents.** Skills load on demand; the agent can delegate to child agents and wait for them.
- **Control.** Hooks before and after tool calls, a policy engine, confirmation for network and side-effecting
  actions, and a per-provider concurrency limit.
- **Durable conversations.** One SQLite `log.db` per storage root holds each thread's append-only log, attachments
  and rebuildable projections; model history, items, usage and recovery read the same records.
- **Optional modules.** Operate other apps' screens through accessibility (Android Use), run sandboxed JavaScript
  that calls tools, or connect to other agents through A2A.

## Install

```kotlin
dependencies {
    implementation(platform("cc.noharry:agent-bom:0.6.1"))
    implementation("cc.noharry:agent-runtime-android") // an Android app
    // implementation("cc.noharry:agent-runtime")      // the JVM: a server, a desktop tool, tests
}
```

Kotlin 2.0 or later (the artifacts are built at language level 2.1), JDK 17, Android `minSdk` 23. The workspace and
the event log use `java.nio.file`, which Android has from API 26: below that, enable core library desugaring with
`com.android.tools:desugar_jdk_libs_nio` 2.1.5 or later (as `samples/quickstart-android` does).

Version 0.6.1 is available on Maven Central. Upgrading from 0.5 discards pre-0.6 conversation history. See the
[migration guide](docs/design/log-as-source-migration.md) and the changelog for [0.6.1](CHANGELOG.md#061-2026-11-30) and
[0.6.0](CHANGELOG.md#060-2026-11-28).

## Quickstart (Android)

```kotlin
val tools = functionTools("device") {
    tool("device_info", "The phone or tablet this app runs on.", readOnly = true) {
        "${Build.MANUFACTURER} ${Build.MODEL}, Android ${Build.VERSION.RELEASE}"
    }
}

scope.launch {
    // Off the main thread: the first build in a process opens the SQLite conversation store (and cleans up pre-0.6
    // files on first upgrade); build() on the main thread refuses to.
    val runtime = AndroidAgentRuntime.builder(context) // workspace and default SQLite conversation log store
        .model(OpenAiModelClient({ apiKey }, model = "gpt-4o-mini", stream = true))
        .tools(tools)
        .buildAsync()
    runtime.startThread().runStreamed("What device am I on?")
        .collect { event -> if (event is ThreadEvent.ItemDelta) answer.append(event.text) }
}
```

Use `thread.run(text)` for a complete `TurnResult`, or `runStreamed` for eight event types. Each item has a stable
id, and `ItemCompleted` includes its full content. An `Approval` item waits in the same stream until `approve()` or
`deny()`; `ask` finishes with `WAITING_FOR_ANSWER`, and the next turn supplies the answer. `thread.steer(text)` adds
input while a turn runs; `thread.interrupt()` cancels it. On the JVM, explicitly configure either `.storage(directory)`
(which requires adding `runtimeOnly("org.xerial:sqlite-jdbc:<version>")` on your classpath; `agent-runtime` does not
bundle a JDBC driver) to persist and restore model history and `thread.items()` across restarts, or `.inMemory()` for
ephemeral storage (retains up to 16 idle threads with LRU eviction). Android configures private SQLite storage
automatically (`noBackupFilesDir/agent-runtime/conversations/log.db`). Live and saved item
views hide registered credentials and credential-like values; the person's names, phone numbers and coordinates stay.

Keep API keys off the device in a real app: point `baseUrl` at your own backend.

## Quickstart (JVM, with an MCP server)

```kotlin
val deepWiki = McpToolProvider(
    McpHttpClient("https://mcp.deepwiki.com/mcp", headers = { emptyMap() }, http = OkHttpHttpTransport(),
        clientName = "my-app", clientVersion = "1.0"),
    serverId = "deepwiki",
)

val runtime = AgentRuntime.builder()
    // Explicitly choose .storage(File("agent-store")) (needs org.xerial:sqlite-jdbc) or .inMemory().
    .inMemory()
    // Any OpenAI-compatible endpoint: pass its baseUrl. AnthropicModelClient speaks the Messages API.
    .model(OpenAiModelClient({ System.getenv("API_KEY") }, model = "gpt-4o-mini", stream = true))
    .tools(deepWiki)
    .workspaceRoot(File("agent-workspace"))
    .build()
```

The same pattern connects any remote MCP server. [Floo](https://getfloo.com/docs/guides/mcp) runs production web
apps for agents: hosting, Postgres, auth, scheduled jobs and storage, managed through its remote MCP server. Swap
the DeepWiki provider for Floo and pass your Floo API key as a bearer header (the `headers` lambda is read for each
request, so a rotated key applies at once):

```kotlin
val floo = McpToolProvider(
    McpHttpClient(
        "https://api.getfloo.com/mcp",
        headers = { mapOf("Authorization" to "Bearer ${System.getenv("FLOO_KEY")}") },
        http = OkHttpHttpTransport(),
        clientName = "my-app", clientVersion = "1.0",
    ),
    serverId = "floo",
)

// Add `.tools(floo)` to the builder above, then ask the agent to deploy and manage an app, for example:
// "Create a Floo app for a signup form backed by Postgres, deploy it, and show me the latest deploy logs."
```

Set `FLOO_KEY` in the environment instead of hard-coding it, and keep it off the device in a real Android app:
point the agent at your own backend, as with model keys above. Floo also supports OAuth for its MCP server.

The [samples](samples) run as they are: `AGENT_API_KEY=… ./gradlew :samples:quickstart-jvm:run --args="…"`, and
`samples/quickstart-android` is a one-screen app. `./gradlew :samples:extensions:run` needs no key or network: a model
of your own (a scripted one standing in for an on-device model), tools from your code, and a hook that refuses a call.

## Modules

| Artifact | What it is |
|---|---|
| `agent-runtime` | The runtime and host facade (plain JVM): `AgentRuntimeBuilder`, OpenAI- and Anthropic-compatible model clients, MCP, `functionTools`, skills, subagents, sessions and memory, web search and fetch, hooks and policy, and the workspace's virtual file system |
| `agent-runtime-android` | The Android layer: `AndroidAgentRuntime.builder(context)`, the platform SQLite conversation log store, and mounting a folder the user picks through the Storage Access Framework |
| `agent-api` | Android-neutral Thread / Turn / Item contracts and stable model, tool, hook and event-log extension interfaces |
| `agent-exec-js` | Optional: `exec_js`, sandboxed JavaScript (QuickJS through Zipline) that can call tools; the app server's scripts (plugin packages' tools written in JavaScript) need it too |
| `agent-android-use` | Optional: observe and operate the screen through an accessibility service; with the app server, also its plugin (`android-use`), loaded by default |
| `agent-a2a` | Optional (plain JVM): delegate tasks to remote A2A agents, and expose the agent as a local A2A endpoint. Two clients: a direct JSON-RPC/SSE one speaking A2A 0.3, and one over the official A2A Java SDK speaking A2A 1.0, whose SDK the app adds ([below](#the-official-a2a-client)) |
| `agent-acp` | Optional (plain JVM): serve the agent's threads over the Agent Client Protocol (ACP) to editors and other ACP clients, on stdio or any stream |
| `agent-bom` | One version for all of the above and the app server's three artifacts below |

An Android app depends on `agent-runtime-android`; a server, desktop tool or test uses `agent-runtime`. Optional
modules depend at most on `agent-api`. The loop implementation is internal to `agent-runtime`; `samples/minimal`
shows a host with only a model.

**The app server** (experimental) makes an Android app an agent: one runtime behind a JSON-RPC protocol of threads,
turns and items, which every front end reaches as a client, and a plugin kernel the rest comes through. Its guide for
hosts is [agent-app-server/README.md](agent-app-server/README.md); `samples/agent-app-sample*` are four apps on it.

| Artifact | What it is |
|---|---|
| `agent-app-protocol` | The protocol (plain JVM): requests, notifications and approvals over threads, turns and items, the state a front end renders, and its client (`ServerClient`) |
| `agent-app-server` | The server (Android): sessions, models, MCP, skills, subagents and usage behind the protocol, the plugin kernel (`AppServerPlugin`, `PluginHost`) and plugin packages a person installs; a host installs it with an `AppServerConfig` |
| `agent-app-models` | Optional (Android): the model services' plugin, loaded by default once on the classpath: DeepSeek (with its balance, search and relay check), OpenAI, Anthropic, Google Gemini, xAI, OpenRouter, Groq, Moonshot (Kimi), Zhipu (GLM), Alibaba Cloud Model Studio (Qwen), Volcengine Ark (Doubao), MiniMax and SiliconFlow: where each is reached, its models' facts and prices, how its failures read |

The core speaks the wire protocols (OpenAI Chat Completions and Responses, the Anthropic Messages API) and knows no
service: with it alone a profile reaches any compatible service, with conservative defaults. The server loads
the plugins from `agent-app-models` and `agent-android-use` when the app depends on those modules. The screen
tools also work with the runtime alone. Hosts write their own plugins using `AppServerPlugin`.
Bothy's first-party plugins (cards, drawn pages, memory, pictures, plans, A2A and device tools) are source
modules of the [Bothy](https://github.com/NoHarry/bothy) app, built into it rather than published as Maven artifacts,
so they change without a release of this one; their source is published with Bothy's next release.
The core names no plugin's package and no model service, and carries none of the runtime modules only a plugin brings
(`agent-a2a`, `agent-android-use`, `agent-app-models`;
`checkAppServerLayering`, part of `ciCheck`).

### The official A2A client

`agent-a2a` is compiled against the official A2A Java SDK 1.1.0.Final without carrying it, so the direct client
(`DirectA2aClientModule`) needs nothing more. An app that uses `OfficialA2aClientModule` adds the SDK, without its
`a2a-java-sdk-common` (`agent-a2a` has its own copy, which Android accepts); on Android the SDK's jakarta jars carry the
same notice files, of which the app keeps one:

```kotlin
dependencies {
    implementation("cc.noharry:agent-a2a")
    implementation("org.a2aproject.sdk:a2a-java-sdk-client:1.1.0.Final") {
        exclude(group = "org.a2aproject.sdk", module = "a2a-java-sdk-common")
    }
    implementation("org.a2aproject.sdk:a2a-java-sdk-http-client-android:1.1.0.Final") {
        exclude(group = "org.a2aproject.sdk", module = "a2a-java-sdk-common")
    }
}

android {
    packaging { resources.pickFirsts += setOf("META-INF/LICENSE.md", "META-INF/NOTICE.md", "META-INF/beans.xml") }
}
```

Without the SDK, `OfficialA2aClientModule()` throws an `IllegalStateException` naming these artifacts, and a release
shrunk by R8 that names it does not build. The SDK's R8 rules come in `agent-a2a`'s jar. Below Android 7.0 the SDK
needs core library desugaring, as the runtime does below 8.0.

## API stability

Starting with 0.5.0, the Thread / Turn / Item API and the main extension interfaces in `cc.noharry.agent.spi` are
stable. Advanced diagnostic and tuning APIs remain experimental. The [changelog](CHANGELOG.md) records migrations.

- Declarations marked `@ExperimentalAgentRuntimeApi` or `@ExperimentalA2aClientApi` are the likeliest to change, and
  ask for an opt-in (without one, the runtime's are a compile error and the A2A client's a warning).
- The app server's artifacts (`agent-app-protocol`, `agent-app-server`, `agent-app-models`) are experimental as a whole; their entry points
  (`ServerClient`, `AppServer`, `AppServerConfig`, `AppServerPlugin`) carry `@ExperimentalAppServerApi`, whose opt-in,
  without one, is a warning.
- Declarations marked `@InternalAgentRuntimeApi` are not API: they are there for the runtime's own modules and tests,
  and may change or go in any release.
- The public API of every module is recorded in its `api/*.api`, which CI compares with the code, so no change to it
  goes unnoticed.

Security reports: see [SECURITY.md](SECURITY.md).

## Building from source

To try changes not yet released, clone this repository next to your project and let Gradle build it from source; the
same coordinates resolve to it:

```kotlin
// settings.gradle.kts of your project
includeBuild("../android-agent-runtime")
```

## Showcase

[Bothy](https://github.com/NoHarry/bothy) is a tablet-first demo built on this runtime: a floating voice assistant,
public MCP servers, plans that watch a server's state, generative UI, and a simulated car head unit to drive.

## Building

JDK 17 and the Android SDK. `./gradlew ciCheck` runs what CI runs: the source rules, the API compatibility check, the
Android API level checks and lint, every unit test and the sample builds. See [CONTRIBUTING.md](CONTRIBUTING.md).

## License

[MIT](LICENSE). Third-party code and native libraries keep their own licenses; see
[THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md).
