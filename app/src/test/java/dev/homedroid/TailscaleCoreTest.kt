package dev.homedroid

import org.junit.Assert.*
import org.junit.Test

class TailscaleCoreTest {
    private val reset = listOf("serve", "reset")

    @Test fun offClearsServeAndPublishesNothing() {
        assertEquals(listOf(reset), TailscaleCore.serveCommands("off", 8800, emptyList()))
    }

    @Test fun tailnetAndFunnelPublishTheDashboardAfterAReset() {
        assertEquals(listOf(reset, listOf("serve", "--bg", "--yes", "8800")), TailscaleCore.serveCommands("tailnet", 8800, emptyList()))
        assertEquals(listOf(reset, listOf("funnel", "--bg", "--yes", "8800")), TailscaleCore.serveCommands("funnel", 8800, emptyList()))
    }

    @Test fun appPortsArePublishedOnTheTailnetInEveryMode() {
        val app = listOf("serve", "--bg", "--yes", "--https=8443", "54321")
        for (mode in listOf("off", "tailnet", "funnel")) {
            val cmds = TailscaleCore.serveCommands(mode, 8800, listOf(8443 to 54321))
            assertEquals(reset, cmds.first())
            assertEquals(app, cmds.last())
            // App ports never go on the internet.
            assertTrue(cmds.drop(1).dropLast(1).none { "--https=8443" in it })
        }
    }

    @Test fun skipsPortsThatClashWithTheDashboardOrAreInvalid() {
        val cmds = TailscaleCore.serveCommands("tailnet", 8800, listOf(443 to 9000, 8443 to 54321, 8443 to 9999, 0 to 1, 70000 to 1, 10000 to 0))
        assertEquals(listOf(reset, listOf("serve", "--bg", "--yes", "8800"), listOf("serve", "--bg", "--yes", "--https=8443", "54321")), cmds)
    }

    @Test fun serveErrorPrefersTheAdminLink() {
        val out = "Serve is not enabled on your tailnet.\nTo enable, visit:\n\n         https://login.tailscale.com/f/serve?node=abc\n"
        assertEquals("Needs a tailnet setting: https://login.tailscale.com/f/serve?node=abc", TailscaleCore.serveError(out, 1, "serve"))
        assertEquals("port in use", TailscaleCore.serveError("warning\nport in use\n", 1, "serve"))
        assertEquals("tailscale serve failed (2)", TailscaleCore.serveError("", 2, "serve"))
    }
}
