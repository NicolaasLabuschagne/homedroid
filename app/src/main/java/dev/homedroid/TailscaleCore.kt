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
     * A public address: an extra Tailscale identity called [name] (https://<name>.<tailnet>.ts.net)
     * that publishes local [port] on the internet with Funnel. [owner] is "deploy:<id>" or "app:<id>".
     */
    data class PublicSite(val name: String, val port: Int, val owner: String)

    private val NAME = Regex("[a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?")

    /** Lowercased, trimmed; empty means off. */
    fun publicName(raw: String?): String = raw.orEmpty().trim().lowercase()

    /**
     * Why [name] can't be [owner]'s public address, or null if it can. [main] is the phone's own
     * Tailscale name and [taken] maps names already in use to their owners.
     */
    fun publicNameError(name: String, owner: String, main: String, taken: Map<String, String>): String? = when {
        name.isEmpty() -> null
        !NAME.matches(name) -> "Use lowercase letters, digits and dashes for the public name (it becomes https://$name.<tailnet>.ts.net)"
        name == main.lowercase() -> "$name is the phone's own Tailscale name; pick another"
        taken[name]?.let { it != owner } == true -> "Another app or deployment already has the public name $name"
        else -> null
    }

    /** The sites to run, one per name: the first owner of a name wins, and bad names or ports are left out. */
    fun publicSites(candidates: List<PublicSite>, main: String): List<PublicSite> {
        val seen = mutableSetOf<String>()
        return candidates.filter { s -> s.port in 1..65535 && publicNameError(s.name, s.owner, main, emptyMap()) == null && s.name.isNotEmpty() && seen.add(s.name) }
    }

    /** Backend states a tailscaled passes through while it starts or reconnects with saved keys. */
    val SETTLING = setOf("", "NoState", "Starting")

    /**
     * What to do with a public identity whose tailscaled reports [state] (after waiting out [SETTLING]):
     * "ok" when it's on the tailnet; "login" only when it has never signed in, because signing in
     * again with the auth key registers a new device (name-1, name-2…); "resume" when it was
     * stopped; "wait" while it's still starting; "approve" when the admin must approve it.
     */
    fun publicAction(state: String): String = when (state) {
        "Running" -> "ok"
        "NeedsLogin" -> "login"
        "Stopped" -> "resume"
        "NeedsMachineAuth" -> "approve"
        in SETTLING -> "wait"
        else -> "wait"
    }

    /** Signs a public identity in as [name] with the reusable key in [keyFile] (never on the command line). */
    fun publicUpArgs(name: String, keyFile: String) =
        listOf("up", "--reset", "--timeout=45s", "--hostname=$name", "--auth-key=file:$keyFile")

    /** Publishes [port] on the identity's Funnel port 443, after clearing anything published before. */
    fun publicServeCommands(port: Int) = listOf(listOf("serve", "reset"), listOf("funnel", "--bg", "--yes", port.toString()))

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
