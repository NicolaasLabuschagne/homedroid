package dev.homedroid

import org.json.JSONObject
import java.io.File

/**
 * Tailscale in userspace mode: joins the phone to a tailnet without root or a VPN slot.
 *
 * tailscaled forwards connections to the phone's Tailscale address to 127.0.0.1 on the same
 * port, so every module is reachable at 100.x.y.z:<port> (or <hostname>:<port> with MagicDNS).
 * DNS is the exception: an app can't listen on 53, so our tailscaled (patched, see
 * native/patches/tailscale-local-port-map.patch) sends port 53 to [DNS_PORT], where AdGuard
 * Home answers. Tailnet devices can then use the phone as their DNS server.
 * Settings are applied with `tailscale up --reset`, so the dashboard is the source of truth;
 * status is read straight from tailscaled's local API over its Unix socket.
 */
class Tailscale(
    private val p: Paths,
    private val c: Config,
    /** Apps' tailnet HTTPS ports and deployments' Funnel ports; read only when settings are applied. */
    private val published: () -> TailscaleCore.Published = { TailscaleCore.Published() },
) {
    val dir = File(p.root, "tailscale")
    private val ts = TailscaleCli(p, dir)
    private val authKeyFile = File(dir, "authkey")

    fun spec(): Spec {
        dir.mkdirs()
        val proxy = if (c.tailscaleProxy) listOf(
            "--socks5-server=127.0.0.1:$PROXY_PORT", "--outbound-http-proxy-listen=127.0.0.1:$PROXY_PORT",
        ) else emptyList()
        return Spec("tailscaled", ts.daemonArgs(proxy), ts.daemonEnv() + ("TS_LOCAL_PORT_MAP" to "53=$DNS_PORT"))
    }

    private fun cli(args: List<String>, timeoutS: Long = 30) = ts.cli(args, timeoutS)
    private fun waitForSocket(seconds: Int = 20) = ts.waitForSocket(seconds)
    private fun state() = ts.state()
    private fun get(path: String) = ts.get(path)

    /**
     * Applies the saved settings. Without an auth key this starts an interactive login: the
     * URL shows up in [status] for the user to open. Returns an error message, or null.
     */
    fun apply(): String? = synchronized(LOCK) {
        if (!waitForSocket()) return remember("tailscaled isn't running")
        val key = c.tailscaleAuthKey
        if (key.isNotEmpty()) {
            authKeyFile.writeText(key)
            authKeyFile.setReadable(false, false); authKeyFile.setReadable(true, true)
        } else authKeyFile.delete()
        val args = mutableListOf("up", "--reset", "--timeout=${if (key.isEmpty()) 5 else 45}s", "--hostname=${c.tailscaleHostname}")
        if (key.isNotEmpty()) args += "--auth-key=file:${authKeyFile.path}"
        if (c.tailscaleExitNode) args += "--advertise-exit-node"
        c.tailscaleRoutes.takeIf { it.isNotEmpty() }?.let { args += "--advertise-routes=$it" }
        c.tailscaleTags.takeIf { it.isNotEmpty() }?.let { args += "--advertise-tags=$it" }
        val (rc, out) = cli(args, 60)
        // A timeout while waiting for the user to log in is expected.
        val loginPending = "To authenticate" in out || "timeout waiting" in out
        if (rc != 0 && !loginPending) return remember(out.lines().lastOrNull { it.isNotBlank() } ?: "tailscale up failed ($rc)")
        return remember(applyServe())
    }

    /**
     * Publishes the dashboard over HTTPS on the tailnet (Serve) or the internet (Funnel), and
     * apps' and deployments' ports from [published]. Returns the first error, or null.
     */
    private fun applyServe(): String? {
        if (state().optString("BackendState") != "Running") return null
        var error: String? = null
        val extra = runCatching(published).getOrDefault(TailscaleCore.Published())
        for (cmd in TailscaleCore.serveCommands(c.tailscaleServe, c.dashboardPort, extra)) {
            val reset = cmd.last() == "reset"
            val (rc, out) = cli(cmd, if (reset) 15 else 20)
            // The CLI asks the admin to turn on HTTPS or Funnel for the tailnet and prints where.
            if (rc != 0 && !reset && error == null) error = TailscaleCore.serveError(out, rc, cmd.first())
        }
        return error
    }

    fun logout(): String? = synchronized(LOCK) {
        if (!waitForSocket(2)) return "tailscaled isn't running"
        val (rc, out) = cli(listOf("logout"), 20)
        return remember(if (rc == 0) null else out.ifEmpty { "logout failed ($rc)" })
    }

    /** What the dashboard shows: login state, addresses, peers and the Serve address. */
    fun status(): JSONObject {
        val o = JSONObject().put("error", lastError ?: JSONObject.NULL)
        val raw = get("/localapi/v0/status") ?: return o.put("state", "Stopped")
        val s = JSONObject(raw)
        val self = s.optJSONObject("Self")
        val dns = self?.optString("DNSName").orEmpty().trimEnd('.')
        val peers = s.optJSONObject("Peer")
        val online = peers?.keys()?.asSequence()?.count { peers.getJSONObject(it).optBoolean("Online") } ?: 0
        o.put("state", s.optString("BackendState"))
            .put("authUrl", s.optString("AuthURL"))
            .put("ips", s.optJSONArray("TailscaleIPs") ?: org.json.JSONArray())
            .put("dnsName", dns)
            .put("tailnet", s.optJSONObject("CurrentTailnet")?.optString("Name").orEmpty())
            .put("peers", peers?.length() ?: 0)
            .put("peersOnline", online)
            .put("version", s.optString("Version"))
        if (dns.isNotEmpty() && c.tailscaleServe != "off" && s.optString("BackendState") == "Running") o.put("serveUrl", "https://$dns")
        s.optJSONArray("Health")?.let { o.put("health", it) }
        return o
    }

    companion object {
        /** This phone's Tailscale, publishing its installed apps' and deployments' ports. */
        fun forPhone(ctx: android.content.Context, p: Paths, c: Config) = Tailscale(p, c) {
            TailscaleCore.Published(Apps(ctx, p).tailnetHttps(c), Deploys(ctx, p).funnels())
        }

        const val PROXY_PORT = 1055
        /** Where AdGuard Home serves plain DNS; see apps.json. */
        const val DNS_PORT = 1053
        private val LOCK = Any()

        /** The last error from applying settings, until the next successful apply. */
        @Volatile
        private var lastError: String? = null

        private fun remember(error: String?) = error.also { lastError = it }
    }
}
