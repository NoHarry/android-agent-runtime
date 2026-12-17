@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.samples.quickstart.android

import android.app.Activity
import android.os.Build
import android.os.Bundle
import android.text.InputType
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import cc.noharry.agent.AgentRuntime
import cc.noharry.agent.TurnInput
import cc.noharry.agent.model.OpenAiModelClient
import cc.noharry.agent.runtime.DefaultAgentRuntime
import cc.noharry.agent.runtime.RuntimeConfig
import cc.noharry.agent.session.AgentSession
import cc.noharry.agent.session.SessionId
import cc.noharry.agent.session.SessionItem
import cc.noharry.agent.session.SessionOptions
import cc.noharry.agent.session.TurnEvent
import cc.noharry.agent.spi.ProviderConcurrencyDeclaration
import cc.noharry.agent.spi.RuntimeEffectKind
import cc.noharry.agent.spi.ToolCallContext
import cc.noharry.agent.spi.ToolCallResult
import cc.noharry.agent.spi.ToolDescriptor
import cc.noharry.agent.spi.ToolProvider
import cc.noharry.agent.store.SessionStore
import cc.noharry.agent.store.file.engine.FlogSessionStore
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * One screen around the runtime: an OpenAI-compatible endpoint you type in (the key is kept only while the screen is
 * open), a tool of the app's own, durable `.flog` storage under `filesDir`, and the answer as it streams.
 */
class QuickstartActivity : Activity() {
    private val scope = MainScope()
    private val shutdownScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var store: SessionStore? = null
    private var runtime: AgentRuntime? = null
    private var running: Job? = null

    private lateinit var baseUrl: EditText
    private lateinit var model: EditText
    private lateinit var apiKey: EditText
    private lateinit var input: EditText
    private lateinit var output: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        baseUrl = field("Base URL", "https://api.openai.com/v1")
        model = field("Model", "gpt-4o-mini")
        apiKey = field("API key", "").apply { inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD }
        input = field("Ask the agent", "What device am I on, and what time is it?")
        output = TextView(this).apply { setTextIsSelectable(true) }
        val send = Button(this).apply {
            text = "Send"
            setOnClickListener { send() }
        }
        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(PADDING, PADDING, PADDING, PADDING)
            listOf(baseUrl, model, apiKey, input, send, output).forEach(::addView)
        }
        setContentView(ScrollView(this).apply { addView(column) })
    }

    private fun field(hint: String, value: String) = EditText(this).apply {
        this.hint = hint
        setText(value)
        setSingleLine()
    }

    private fun send() {
        val question = input.text.toString().trim()
        if (question.isEmpty() || running?.isActive == true) return
        output.append("\n> $question\n")
        running = scope.launch {
            val agent = runtime ?: buildRuntime().also { runtime = it }
            val session = openOrCreateQuickstartSession(agent)
            session.startTurn(TurnInput.text(question)).events.collect { event ->
                when (event) {
                    is TurnEvent.ItemDelta -> output.append(event.text)
                    is TurnEvent.ItemStarted -> (event.item as? SessionItem.ToolCall)?.let { output.append("[tool] ${it.tool}\n") }
                    is TurnEvent.TurnFailed -> output.append("\n[failed] ${event.error.code}: ${event.error.message}\n")
                    else -> Unit
                }
            }
            output.append("\n")
        }
    }

    private suspend fun openOrCreateQuickstartSession(agent: AgentRuntime): AgentSession {
        val id = SessionId("quickstart")
        return try {
            agent.openSession(id)
        } catch (_: NoSuchElementException) {
            agent.createSession(SessionOptions(sessionId = id, title = "Quickstart"))
        }
    }

    private fun buildRuntime(): AgentRuntime {
        val key = apiKey.text.toString()
        val flogStore = FlogSessionStore(File(filesDir, "agent-flog").absolutePath)
        store = flogStore
        return DefaultAgentRuntime(
            store = flogStore,
            config = RuntimeConfig(
                modelClient = OpenAiModelClient({ key }, model = model.text.toString(), baseUrl = baseUrl.text.toString(), stream = true),
                toolProviders = listOf(DeviceToolProvider()),
            ),
        )
    }

    override fun onDestroy() {
        scope.cancel()
        val closingRuntime = runtime
        val closingStore = store
        runtime = null
        store = null
        shutdownScope.launch {
            try {
                closingRuntime?.shutdown()
            } finally {
                closingStore?.close()
                shutdownScope.cancel()
            }
        }
        super.onDestroy()
    }

    private companion object {
        const val PADDING = 32
    }
}

private class DeviceToolProvider : ToolProvider {
    override val providerId: String = "device"
    override val providerConcurrency = ProviderConcurrencyDeclaration.threadSafe()

    override suspend fun listTools(): List<ToolDescriptor> = listOf(
        ToolDescriptor(
            name = "device_info",
            description = "The phone or tablet this app runs on.",
            inputSchemaJson = """{"type":"object","properties":{}}""",
            effectKind = RuntimeEffectKind.READ_ONLY.name,
        ),
        ToolDescriptor(
            name = "now",
            description = "The current local date and time.",
            inputSchemaJson = """{"type":"object","properties":{}}""",
            effectKind = RuntimeEffectKind.READ_ONLY.name,
        ),
    )

    override suspend fun callTool(toolName: String, argumentsJson: String, context: ToolCallContext): ToolCallResult =
        when (toolName) {
            "device_info" -> ToolCallResult(true, "${Build.MANUFACTURER} ${Build.MODEL}, Android ${Build.VERSION.RELEASE}")
            else -> ToolCallResult(true, java.util.Date().toString())
        }
}
