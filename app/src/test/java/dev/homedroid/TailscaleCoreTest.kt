package dev.homedroid

import dev.homedroid.TailscaleCore.Published
import org.junit.Assert.*
import org.junit.Test

class TailscaleCoreTest {
    private val reset = listOf("serve", "reset")

    @Test fun offClearsServeAndPublishesNothing() {
        assertEquals(listOf(reset), TailscaleCore.serveCommands("off", 8800))
    }

    @Test fun tailnetAndFunnelPublishTheDashboardAfterAReset() {
        assertEquals(listOf(reset, listOf("serve", "--bg", "--yes", "8800")), TailscaleCore.serveCommands("tailnet", 8800))
        assertEquals(listOf(reset, listOf("funnel", "--bg", "--yes", "8800")), TailscaleCore.serveCommands("funnel", 8800))
    }

    @Test fun appPortsArePublishedOnTheTailnetInEveryMode() {
        val app = listOf("serve", "--bg", "--yes", "--https=8443", "54321")
        for (mode in listOf("off", "tailnet", "funnel")) {
            val cmds = TailscaleCore.serveCommands(mode, 8800, Published(tailnet = listOf(8443 to 54321)))
            assertEquals(reset, cmds.first())
            assertEquals(app, cmds.last())
            // App ports never go on the internet.
            assertTrue(cmds.none { it.first() == "funnel" && "--https=8443" in it })
        }
    }

    @Test fun skipsPortsThatClashWithTheDashboardOrAreInvalid() {
        val cmds = TailscaleCore.serveCommands("tailnet", 8800, Published(tailnet = listOf(443 to 9000, 8443 to 54321, 8443 to 9999, 0 to 1, 70000 to 1, 10000 to 0)))
        assertEquals(listOf(reset, listOf("serve", "--bg", "--yes", "8800"), listOf("serve", "--bg", "--yes", "--https=8443", "54321")), cmds)
    }

    @Test fun deploymentsGoOnFunnelAfterTheAppsWhoseTailnetPortsWin() {
        val cmds = TailscaleCore.serveCommands("tailnet", 8800, Published(
            tailnet = listOf(8443 to 54321),
            // 8443 is the app's, 443 the dashboard's and 9000 isn't a Funnel port.
            funnel = listOf(8443 to 4001, 10000 to 4000, 443 to 4002, 9000 to 4003, 10000 to 4004),
        ))
        assertEquals(listOf(
            reset,
            listOf("serve", "--bg", "--yes", "8800"),
            listOf("serve", "--bg", "--yes", "--https=8443", "54321"),
            listOf("funnel", "--bg", "--yes", "--https=10000", "4000"),
        ), cmds)
    }

    @Test fun funnelErrorExplainsEachRefusal() {
        assertNull(TailscaleCore.funnelError(null, setOf(10000), setOf(8443)))
        assertNull(TailscaleCore.funnelError(10000, emptySet(), setOf(8443)))
        assertNull(TailscaleCore.funnelError(8443, emptySet(), emptySet()))
        assertTrue(TailscaleCore.funnelError(443, emptySet(), emptySet())!!.contains("10000 or 8443"))
        assertTrue(TailscaleCore.funnelError(9000, emptySet(), emptySet())!!.contains("10000 or 8443"))
        assertTrue(TailscaleCore.funnelError(8443, emptySet(), setOf(8443))!!.contains("catalog app"))
        assertTrue(TailscaleCore.funnelError(10000, setOf(10000), emptySet())!!.contains("another deployment"))
    }

    @Test fun drainReadsEveryLine() {
        val lines = mutableListOf<String>()
        TailscaleCore.drain("one\ntwo\n".byteInputStream()) { lines += it }
        assertEquals(listOf("one", "two"), lines)
    }

    @Test fun drainEndsQuietlyWhenTheStreamIsClosedUnderIt() {
        // A command still waiting (like `tailscale funnel` before Funnel is allowed): its output is
        // closed while the reader is blocked. The reader must stop, not throw (that killed the app).
        val failing = object : java.io.InputStream() {
            private var sent = false
            override fun read(): Int = throw java.io.InterruptedIOException("read interrupted by close() on another thread")
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (!sent) { sent = true; val s = "Funnel is not enabled. Visit https://login.tailscale.com/f/funnel?node=x\n".toByteArray(); s.copyInto(b, off); return s.size }
                throw java.io.InterruptedIOException("read interrupted by close() on another thread")
            }
        }
        val lines = mutableListOf<String>()
        var error: Throwable? = null
        val t = Thread { TailscaleCore.drain(failing) { lines += it } }
        t.setUncaughtExceptionHandler { _, e -> error = e }
        t.start(); t.join(5000)
        assertNull(error)
        assertEquals(1, lines.size)
        assertEquals("Needs a tailnet setting: https://login.tailscale.com/f/funnel?node=x", TailscaleCore.serveError(lines.joinToString("\n"), -1, "funnel"))
    }

    @Test fun serveErrorPrefersTheAdminLink() {
        val out = "Serve is not enabled on your tailnet.\nTo enable, visit:\n\n         https://login.tailscale.com/f/serve?node=abc\n"
        assertEquals("Needs a tailnet setting: https://login.tailscale.com/f/serve?node=abc", TailscaleCore.serveError(out, 1, "serve"))
        assertEquals("port in use", TailscaleCore.serveError("warning\nport in use\n", 1, "serve"))
        assertEquals("tailscale serve failed (2)", TailscaleCore.serveError("", 2, "serve"))
    }
}
