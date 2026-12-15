package dev.lework

import dev.lework.protocol.*
import dev.lework.store.*
import kotlin.test.*

class PluginActionsTest {
    @Test
    fun receiptMustResolveThroughCurrentPortalAndRole() {
        val portal = PortalItem(
            id = "thoughts", title = "思考流", url = "https://example.org:8452/",
            channel = PortalChannel.TAILNET, requireBiometric = true, roles = listOf(ViewerRole.OWNER),
        )
        val owner = ConsoleUiState(portals = listOf(portal))
        val result = QuickActionInvokeResult(
            ok = true, message = "已记录", portalId = "thoughts", portalPath = "/t/abc",
        )
        assertEquals(portal.copy(url = "https://example.org:8452/t/abc"), owner.receiptTarget(result))
        assertNull(owner.copy(viewerRole = ViewerRole.FAMILY_MEMBER).receiptTarget(result))
        assertNull(owner.receiptTarget(result.copy(portalId = "missing")))
        assertNull(owner.receiptTarget(result.copy(ok = false)))
        for (path in listOf("//host", "/%2e%2e", "/a/../b", "/t?q", "/abc#xyz", "/a\\b", "https://elsewhere")) {
            assertNull(owner.receiptTarget(result.copy(portalPath = path)))
        }
    }

    @Test
    fun grantsAndRecentAppsStayScoped() {
        val owner = ConsoleUiState(activeHostId = "first")
        assertNotEquals(owner.grantKeyFor(null), owner.copy(activeHostId = "second").grantKeyFor(null))
        assertNotEquals(owner.grantKeyFor(null), owner.copy(viewerRole = ViewerRole.FAMILY_MEMBER).grantKeyFor(null))
        assertNotEquals(owner.grantKeyFor(null), owner.grantKeyFor("sid"))
        val panel = listOf("a", "b", "c", "a", "d").fold(PluginPanel()) { p, id -> p.recordVisit(id) }
        assertEquals(listOf("d", "a", "c"), panel.recent)
        assertEquals(panel, panel.togglePin("d").togglePin("d"))
    }
}
