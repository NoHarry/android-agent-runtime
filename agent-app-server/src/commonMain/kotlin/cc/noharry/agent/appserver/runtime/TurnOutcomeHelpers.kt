package cc.noharry.agent.appserver.runtime

import cc.noharry.agent.ApprovalPolicy
import cc.noharry.agent.ApprovalScope
import cc.noharry.agent.appserver.protocol.ConfirmationMode
import cc.noharry.agent.appserver.protocol.view.displayChoiceReply

/** Whether a reply asks the person something: a question in what is spoken, or choices to pick from. */
internal fun String.asksPerson(): Boolean {
    val shown = trim()
    val spoken = shown.substringBefore("\n\n")
    return spoken.contains('？') || spoken.contains('?') || shown.displayChoiceReply().choices.isNotEmpty()
}

/** In confirmed-domains mode a yes covers the rest of the conversation; otherwise it covers this call. */
internal fun ConfirmationMode.approvalScope(): ApprovalScope =
    if (this == ConfirmationMode.ALLOW_CONFIRMED_DOMAINS) ApprovalScope.THREAD else ApprovalScope.ONCE

/** What the card names: the site a web page comes from; other tools have no site to name. */
internal fun approvalSite(domain: String): String =
    domain.removePrefix(WEB_FETCH_AREA).takeIf { domain.startsWith(WEB_FETCH_AREA) }.orEmpty()

/** The runtime's policy for a turn in this mode. */
internal fun ConfirmationMode.approvalPolicy(): ApprovalPolicy = when (this) {
    ConfirmationMode.ASK_EVERY_TIME -> ApprovalPolicy.ASK
    ConfirmationMode.ALLOW_CONFIRMED_DOMAINS -> ApprovalPolicy.REMEMBER
    ConfirmationMode.ALLOW_ALL_SESSION -> ApprovalPolicy.APPROVE_ALL
    ConfirmationMode.DENY_ALL -> ApprovalPolicy.DENY_ALL
}

private const val WEB_FETCH_AREA = "web_fetch:"
