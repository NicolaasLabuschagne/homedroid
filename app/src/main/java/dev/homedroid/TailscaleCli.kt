package dev.homedroid

import android.net.LocalSocket
import android.net.LocalSocketAddress
import org.json.JSONObject
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * One tailscaled instance, addressed by its state folder [dir]: the phone's own (see [Tailscale])
 * or a public address's (see [PublicSites]). Runs the `tailscale` CLI against its socket and reads
 * its local API.
 */
class TailscaleCli(private val p: Paths, val dir: File) {
    val socket = File(dir, "tailscaled.sock")

    /** Runs the CLI (tailscaled answers to the name "tailscale"); returns exit code and output. */
    fun cli(args: List<String>, timeoutS: Long = 30): Pair<Int, String> {
        val proc = ProcessBuilder(listOf(File(p.bin, "tailscale").path, "--socket=${socket.path}") + args)
            .redirectErrorStream(true).apply { environment().putAll(p.env()) }.start()
        val out = StringBuilder()
        // Destroying a command that's still waiting (Funnel not allowed yet makes `tailscale funnel`
        // wait for the admin) closes its output under this thread: that must end it quietly, because
        // an exception escaping a thread takes the whole app down.
        val reader = Thread { TailscaleCore.drain(proc.inputStream) { synchronized(out) { out.appendLine(it) } } }
            .apply { isDaemon = true; start() }
        val done = proc.waitFor(timeoutS, TimeUnit.SECONDS)
        if (!done) proc.destroyForcibly()
        reader.join(1000)
        return (if (done) proc.exitValue() else -1) to synchronized(out) { out.toString().trim() }
    }

    fun waitForSocket(seconds: Int = 20): Boolean {
        repeat(seconds * 4) {
            if (socket.exists() && get("/localapi/v0/status?peers=false") != null) return true
            Thread.sleep(250)
        }
        return false
    }

    fun state() = get("/localapi/v0/status?peers=false")?.let(::JSONObject) ?: JSONObject()

    /** GET on the local API over the Unix socket; null if tailscaled isn't answering. */
    fun get(path: String): String? = try {
        LocalSocket().use { s ->
            s.connect(LocalSocketAddress(socket.path, LocalSocketAddress.Namespace.FILESYSTEM))
            s.soTimeout = 5000
            s.outputStream.write("GET $path HTTP/1.0\r\nHost: local-tailscaled.sock\r\n\r\n".toByteArray())
            val text = s.inputStream.readBytes().toString(Charsets.UTF_8)
            val status = text.substringBefore("\r\n").split(' ').getOrNull(1)
            if (status == "200") text.substringAfter("\r\n\r\n") else null
        }
    } catch (_: Exception) {
        null
    }

    /** The tailscaled process for this instance: userspace networking, its own state, socket and logs. */
    fun daemonArgs(extra: List<String> = emptyList()) = listOf(
        p.exe("tailscaled"), "--tun=userspace-networking", "--statedir=${dir.path}",
        "--socket=${socket.path}", "--port=0",
    ) + extra

    fun daemonEnv() = mapOf("TS_LOGS_DIR" to File(dir, "logs").path, "XDG_CACHE_HOME" to File(dir, "cache").path)
}
