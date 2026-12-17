package cc.noharry.agent.appserver.protocol.view

import cc.noharry.agent.appserver.protocol.ExperimentalAppServerApi
import cc.noharry.agent.appserver.protocol.SessionItemDto
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive

/** The tool that draws a page in the conversation: the model writes it as HTML, CSS and script. */
const val SHOW_HTML_TOOL = "show_html"

/** Where the server keeps drawn pages, one folder per session, under its files. */
const val DRAWN_PAGES_DIR = "drawn-pages"

/** A drawn page as the conversation shows it: what to read it by ([reference]) and its [title]. */
data class ShownPage(val reference: String, val title: String)

/** A page this tool call drew, once it is completed; null for other calls, failed ones, or invalid references. */
@OptIn(ExperimentalAppServerApi::class)
fun SessionItemDto.shownPage(): ShownPage? {
    if (kind != "tool_call" || status != "COMPLETED" || !isShowHtml()) return null
    val result = output ?: return null
    val payload = parseJsonObject(result) ?: result.lineValue("result")?.let(::parseJsonObject) ?: return null
    val reference = payload["page"]?.jsonPrimitive?.contentOrNull?.takeIf { DRAWN_PAGE.matches(it) } ?: return null
    return ShownPage(reference, payload["title"]?.jsonPrimitive?.contentOrNull.orEmpty())
}

/** Whether this call is `show_html`, bare or qualified (`mcp__pages__show_html`). */
@OptIn(ExperimentalAppServerApi::class)
fun SessionItemDto.isShowHtml(): Boolean {
    val name = tool ?: return false
    return name == SHOW_HTML_TOOL || name.endsWith("__$SHOW_HTML_TOOL")
}

/** A page reference: the session's folder and the page's file, nothing that could leave the pages folder. */
val DRAWN_PAGE = Regex("$DRAWN_PAGES_DIR/[A-Za-z0-9_-]+/[A-Za-z0-9_-]+\\.html")
