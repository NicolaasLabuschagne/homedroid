package dev.homedroid

import android.content.Context
import java.io.File

/**
 * Public addresses without a domain: each public app or deployment gets its own Tailscale identity
 * (an extra userspace tailscaled with its own state, socket and name) that publishes the app on the
 * internet with Funnel at https://<name>.<tailnet>.ts.net. Funnel only offers three ports per
 * device, so one device per app removes the limit. Identities sign in with the reusable key in
 * [Config.tailscalePublicKey], since nobody can open a login link for them.
 */
class PublicSites(private val ctx: Context, private val p: Paths, private val c: Config) {
    private val root = File(p.root, "tailscale-public")

    fun dir(name: String) = File(root, name)

    /** The public addresses to run: installed, enabled apps' and this phone's deployments'. */
    fun all(): List<TailscaleCore.PublicSite> {
        val apps = Apps(ctx, p).installed().filterNot { c.isDisabled(it.id) }.mapNotNull { a ->
            c.publicName(a.id).takeIf { it.isNotEmpty() }?.let { TailscaleCore.PublicSite(it, a.port, "app:${a.id}") }
        }
        val deploys = Deploys(ctx, p).all().filter { !it.replica && it.publicName.isNotEmpty() }
            .map { TailscaleCore.PublicSite(it.publicName, it.port, "deploy:${it.id}") }
        return TailscaleCore.publicSites(apps + deploys, c.tailscaleHostname)
    }

    /** One tailscaled per public address, supervised with the other services. */
    fun specs(): List<Spec> = all().map { s ->
        val ts = TailscaleCli(p, dir(s.name).also { it.mkdirs() })
        Spec("tailscaled-public-${s.name}", ts.daemonArgs(), ts.daemonEnv())
    }

    /**
     * Signs every public address in (if it isn't yet) and publishes it, then deletes the state of
     * addresses that are gone (their tailscaled no longer runs). Results are in [status].
     */
    fun applyAll() = synchronized(LOCK) {
        val sites = all()
        for (s in sites) runCatching { apply(s) }.onFailure { results[s.name] = Status(null, it.message ?: it.toString()) }
        val keep = sites.map { it.name }.toSet()
        root.listFiles()?.filter { it.isDirectory && it.name !in keep }?.forEach { it.deleteRecursively(); results.remove(it.name) }
        results.keys.retainAll(keep)
    }

    private fun apply(s: TailscaleCore.PublicSite) {
        val ts = TailscaleCli(p, dir(s.name))
        if (!ts.waitForSocket()) return record(s, null, "Its Tailscale process isn't running")
        // After a restart it reconnects with its saved keys: wait for that before deciding anything.
        var state = ts.state().optString("BackendState")
        repeat(120) {
            if (state !in TailscaleCore.SETTLING) return@repeat
            Thread.sleep(250)
            state = ts.state().optString("BackendState")
        }
        when (TailscaleCore.publicAction(state)) {
            "ok" -> {}
            "login" -> {
                val key = c.tailscalePublicKey
                if (key.isEmpty()) return record(s, null, "Add a reusable auth key for public addresses in the Tailscale settings")
                val keyFile = File(ts.dir, "authkey")
                keyFile.writeText(key)
                keyFile.setReadable(false, false); keyFile.setReadable(true, true)
                val (rc, out) = try { ts.cli(TailscaleCore.publicUpArgs(s.name, keyFile.path), 60) } finally { keyFile.delete() }
                if (rc != 0) return record(s, null, out.lines().lastOrNull { it.isNotBlank() } ?: "tailscale up failed ($rc)")
            }
            "resume" -> {
                val (rc, out) = ts.cli(listOf("up", "--hostname=${s.name}"), 60)
                if (rc != 0) return record(s, null, out.lines().lastOrNull { it.isNotBlank() } ?: "tailscale up failed ($rc)")
            }
            "approve" -> return record(s, null, "Approve the device ${s.name} in the Tailscale admin console")
            else -> return record(s, null, "Its Tailscale identity is still starting ($state); it's published once it connects")
        }
        var error: String? = null
        for (cmd in TailscaleCore.publicServeCommands(s.port)) {
            val reset = cmd.last() == "reset"
            val (rc, out) = ts.cli(cmd, if (reset) 15 else 20)
            if (rc != 0 && !reset && error == null) error = TailscaleCore.serveError(out, rc, cmd.first())
        }
        // Tailscale may add a suffix (name-1) if another device has the name, so read what it got.
        val dns = ts.state().optJSONObject("Self")?.optString("DNSName").orEmpty().trimEnd('.')
        record(s, dns.takeIf { it.isNotEmpty() }?.let { "https://$it" }, error)
    }

    /** Takes [name] off the tailnet while its tailscaled still runs (before it's removed from the settings). */
    fun signOut(name: String) = synchronized(LOCK) {
        val ts = TailscaleCli(p, dir(name))
        if (ts.waitForSocket(2)) ts.cli(listOf("logout"), 20)
        results.remove(name)
    }

    private fun record(s: TailscaleCore.PublicSite, url: String?, error: String?) {
        results[s.name] = Status(url, error)
    }

    /** The last result of publishing a public address: its URL once signed in, and any error. */
    class Status(val url: String?, val error: String?)

    companion object {
        private val LOCK = Any()
        private val results = java.util.concurrent.ConcurrentHashMap<String, Status>()

        /** What the dashboard shows for [name], without touching tailscaled (status polls must not block). */
        fun status(name: String): Status? = results[name]
    }
}
