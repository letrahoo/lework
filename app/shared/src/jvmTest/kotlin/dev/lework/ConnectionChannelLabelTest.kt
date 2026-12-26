package dev.lework

import dev.lework.platform.JvmPlatformTestHooks
import dev.lework.platform.MobileTsnetPeer
import dev.lework.platform.MobileTsnetStatus
import dev.lework.ui.connectionChannelLabel
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals

class ConnectionChannelLabelTest {

    @BeforeTest
    fun setUp() {
        JvmPlatformTestHooks.reset()
    }

    @AfterTest
    fun tearDown() {
        JvmPlatformTestHooks.reset()
    }

    @Test
    fun `saved fallback relay urls never misclassify LAN or external endpoints as remote relay`() {
        JvmPlatformTestHooks.savedRelayUrls = listOf(
            "https://192.168.10.20:64450",
            "https://mac-mini.local:64450",
            "https://hub.example.com:64450",
            "https://203.0.113.10:64450",
        )

        val lanLabel = connectionChannelLabel("https://192.168.10.20:64450")
        val mdnsLabel = connectionChannelLabel("https://mac-mini.local:64450")
        val domainLabel = connectionChannelLabel("https://hub.example.com:64450")
        val publicIpLabel = connectionChannelLabel("https://203.0.113.10:64450")

        assertEquals("局域网直连", lanLabel)
        assertEquals("局域网直连", mdnsLabel)
        assertEquals("远程连接", domainLabel)
        assertEquals("远程连接", publicIpLabel)
        assertNotEquals("远程中继", lanLabel)
        assertNotEquals("远程中继", domainLabel)
    }

    @Test
    fun `tsnet proxy port matching does not collide with longer ports sharing the same prefix`() {
        val tsnet = MobileTsnetStatus(
            available = true,
            backendState = "Running",
            peers = listOf(
                MobileTsnetPeer(
                    hostName = "remote-devbox",
                    tailscaleIp = "100.88.10.20",
                    online = true,
                    isLeworkNode = true,
                    localProxyUrl = "https://127.0.0.1:5432",
                ),
            ),
        )

        assertEquals("Tailscale 内网", connectionChannelLabel("https://127.0.0.1:5432", tsnet))
        assertEquals("Tailscale 内网", connectionChannelLabel("https://127.0.0.1:5432/", tsnet))
        assertEquals("本机直连", connectionChannelLabel("https://127.0.0.1:54321", tsnet))
    }
}
