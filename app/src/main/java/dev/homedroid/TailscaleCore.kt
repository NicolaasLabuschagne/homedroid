package dev.homedroid

/** Tailscale Serve settings as CLI calls, free of Android so the JVM tests cover them. */
object TailscaleCore {
    /** Ports Funnel can publish on; the dashboard takes 443. */
    val FUNNEL_PORTS = setOf(443, 8443, 10000)

    /**
     * The `tailscale` calls that publish the dashboard ([mode]: "off", "tailnet" or "funnel") and
     * each app's extra HTTPS port ([apps]: HTTPS port to local port), tailnet only. The first call
     * clears what was published before, so a removed app or a changed mode leaves nothing behind.
     */
    fun serveCommands(mode: String, dashboardPort: Int, apps: List<Pair<Int, Int>>): List<List<String>> = buildList {
        add(listOf("serve", "reset"))
        when (mode) {
            "tailnet" -> add(listOf("serve", "--bg", "--yes", dashboardPort.toString()))
            "funnel" -> add(listOf("funnel", "--bg", "--yes", dashboardPort.toString()))
        }
        for ((https, port) in apps.distinctBy { it.first }) {
            if (https == 443 || https !in 1..65535 || port !in 1..65535) continue
            add(listOf("serve", "--bg", "--yes", "--https=$https", port.toString()))
        }
    }

    /** What to tell the user when a Serve call fails: the admin link it prints, or its last line. */
    fun serveError(out: String, rc: Int, what: String): String =
        out.lines().firstOrNull { "https://login.tailscale.com" in it }?.trim()?.let { "Needs a tailnet setting: $it" }
            ?: out.lines().lastOrNull { it.isNotBlank() } ?: "tailscale $what failed ($rc)"
}
