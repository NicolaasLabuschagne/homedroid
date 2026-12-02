package dev.homedroid

/** Tailscale Serve and Funnel settings as CLI calls, free of Android so the JVM tests cover them. */
object TailscaleCore {
    /** Ports Funnel can publish on; the dashboard takes 443. */
    val FUNNEL_PORTS = setOf(443, 8443, 10000)

    /** Funnel ports a deployment may take, in the order the dashboard offers them. */
    val DEPLOY_FUNNEL_PORTS = listOf(10000, 8443)

    /**
     * What to publish besides the dashboard: [tailnet] maps an HTTPS port to a local port on the
     * tailnet only (catalog apps, see AppDef.tailnetHttps); [funnel] does the same on the internet
     * (deployments, see Deploy.funnel).
     */
    data class Published(val tailnet: List<Pair<Int, Int>> = emptyList(), val funnel: List<Pair<Int, Int>> = emptyList())

    /**
     * The `tailscale` calls that publish the dashboard ([mode]: "off", "tailnet" or "funnel") and
     * [published]. The first call clears what was published before, so a removed app or
     * deployment, or a changed mode, leaves nothing behind. Where two entries want the same port,
     * the first wins and catalog apps come before deployments.
     */
    fun serveCommands(mode: String, dashboardPort: Int, published: Published = Published()): List<List<String>> = buildList {
        add(listOf("serve", "reset"))
        when (mode) {
            "tailnet" -> add(listOf("serve", "--bg", "--yes", dashboardPort.toString()))
            "funnel" -> add(listOf("funnel", "--bg", "--yes", dashboardPort.toString()))
        }
        val taken = mutableSetOf(443)
        for ((https, port) in published.tailnet) {
            if (https !in 1..65535 || port !in 1..65535 || !taken.add(https)) continue
            add(listOf("serve", "--bg", "--yes", "--https=$https", port.toString()))
        }
        for ((https, port) in published.funnel) {
            if (https !in FUNNEL_PORTS || port !in 1..65535 || !taken.add(https)) continue
            add(listOf("funnel", "--bg", "--yes", "--https=$https", port.toString()))
        }
    }

    /**
     * Why a deployment can't publish on Funnel [port], or null if it can (or [port] is null: off).
     * [deploys] are the Funnel ports other deployments use, [apps] the catalog's tailnet ports.
     */
    fun funnelError(port: Int?, deploys: Set<Int>, apps: Set<Int>): String? = when {
        port == null -> null
        port !in DEPLOY_FUNNEL_PORTS -> "Tailscale Funnel publishes on ports ${DEPLOY_FUNNEL_PORTS.joinToString(" or ")} (443 is the dashboard's)"
        port in apps -> "Funnel port $port is taken by a catalog app's Tailscale HTTPS address; use another"
        port in deploys -> "another deployment already uses Funnel port $port"
        else -> null
    }

    /**
     * Reads [input] line by line into [onLine] until it ends or is closed. A stream closed from
     * another thread (a timed-out command being destroyed) ends the read instead of throwing.
     */
    fun drain(input: java.io.InputStream, onLine: (String) -> Unit) {
        try {
            input.bufferedReader().forEachLine(onLine)
        } catch (_: java.io.IOException) {
        }
    }

    /** What to tell the user when a Serve call fails: the admin link it prints, or its last line. */
    fun serveError(out: String, rc: Int, what: String): String =
        Regex("""https://login\.tailscale\.com\S*""").find(out)?.value?.let { "Needs a tailnet setting: $it" }
            ?: out.lines().lastOrNull { it.isNotBlank() } ?: "tailscale $what failed ($rc)"
}
