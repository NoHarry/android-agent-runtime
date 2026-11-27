package cc.noharry.agent.appserver.runtime

/** Latest stored turn used to bind options and host confirmation checks. */
@cc.noharry.agent.appserver.AppServerPluginApi
data class PreviousExchange(
    val sessionId: String,
    val turnId: String,
    val userText: String,
    val assistantText: String,
    val status: String,
    val completion: String,
    val scene: String = "",
)
