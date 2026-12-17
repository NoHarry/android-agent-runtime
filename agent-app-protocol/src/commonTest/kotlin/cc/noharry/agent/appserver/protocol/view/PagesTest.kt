package cc.noharry.agent.appserver.protocol.view

import cc.noharry.agent.appserver.protocol.SessionItemDto
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class PagesTest {
    @Test
    fun aDoneDrawingNamesItsPageAndTitle() {
        val result = """{"ok":true,"page":"drawn-pages/c2Vzcw/page-mh3k-abcd.html","title":"三款对比","message":"已显示"}"""
        assertEquals(ShownPage("drawn-pages/c2Vzcw/page-mh3k-abcd.html", "三款对比"), call("mcp__pages__show_html", result).shownPage())
        assertEquals("drawn-pages/c2Vzcw/page-mh3k-abcd.html", call("show_html", "ok=true\nresult=$result").shownPage()?.reference)
    }

    @Test
    fun otherCallsAndReferencesOutsideThePagesShowNoPage() {
        assertNull(call("mcp__pages__show_html", """{"ok":false,"code":"PAGE_INVALID"}""").shownPage())
        assertNull(call("mcp__pages__show_html", """{"ok":true,"page":"drawn-pages/../secrets.html"}""").shownPage())
        assertNull(call("show_card", """{"ok":true,"page":"drawn-pages/a/b.html"}""").shownPage())
        assertNull(call("show_html", """{"ok":true,"page":"drawn-pages/a/b.html"}""", "RUNNING").shownPage())
    }

    private fun call(name: String, result: String, status: String = "COMPLETED") =
        SessionItemDto(itemId = "1", turnId = "t-1", kind = "tool_call", status = status, tool = name, output = result)
}
