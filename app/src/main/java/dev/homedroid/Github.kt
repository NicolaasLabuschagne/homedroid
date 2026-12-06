package dev.homedroid

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/**
 * GitHub, connected with the device flow of the user's own GitHub App: Homedroid shows a code,
 * the user approves it at github.com/login/device, and the phone keeps the app's read-only user
 * token (encrypted, see [Config.githubToken]) to list repositories and branches and to clone
 * private ones. GitHub is only contacted when the user connects or opens the move wizard; no
 * device or user details are sent beyond the token itself.
 */
class Github(private val ctx: Context) {
    private val cfg = Config(ctx)

    fun status(): JSONObject = JSONObject()
        .put("clientId", cfg.githubClientId)
        .put("connected", cfg.githubToken.isNotEmpty())
        .put("login", cfg.githubLogin)
        .put("pending", pending?.let { p ->
            JSONObject().put("userCode", p.userCode).put("verificationUri", p.uri).put("error", p.error ?: JSONObject.NULL)
        } ?: JSONObject.NULL)

    fun setClientId(id: String) {
        require(GithubCore.validClientId(id)) { "Copy the Client ID from the GitHub App's page (it starts with Iv)" }
        cfg.githubClientId = id.trim()
    }

    /**
     * Asks GitHub for a sign-in code and waits in the background for the user to approve it; the
     * code and any error are in [status] until it's done.
     */
    fun connect(): JSONObject {
        val clientId = cfg.githubClientId
        require(clientId.isNotEmpty()) { "Add the GitHub App's Client ID first" }
        val code = GithubCore.deviceCode(postForm("https://github.com/login/device/code", mapOf("client_id" to clientId)))
        val p = Pending(code.userCode, code.verificationUri)
        pending = p
        Thread({ waitForApproval(clientId, code, p) }, "github-connect").apply { isDaemon = true; start() }
        return JSONObject().put("userCode", code.userCode).put("verificationUri", code.verificationUri).put("expiresIn", code.expiresIn)
    }

    private fun waitForApproval(clientId: String, code: GithubCore.DeviceCode, p: Pending) {
        var interval = code.interval
        val deadline = System.currentTimeMillis() + code.expiresIn * 1000L
        while (System.currentTimeMillis() < deadline && pending === p) {
            Thread.sleep(interval * 1000L)
            val answer = try {
                GithubCore.poll(postForm("https://github.com/login/oauth/access_token", mapOf(
                    "client_id" to clientId,
                    "device_code" to code.deviceCode,
                    "grant_type" to "urn:ietf:params:oauth:grant-type:device_code",
                )))
            } catch (e: IOException) {
                continue // A dropped connection: try again at the next interval.
            }
            when (answer) {
                is GithubCore.Poll.Token -> {
                    cfg.githubToken = answer.token
                    cfg.githubLogin = runCatching { getJson("https://api.github.com/user", answer.token).optString("login") }.getOrDefault("")
                    if (pending === p) pending = null
                    return
                }
                GithubCore.Poll.Pending -> {}
                GithubCore.Poll.SlowDown -> interval += 5
                is GithubCore.Poll.Failed -> { p.error = answer.message; return }
            }
        }
        if (pending === p && p.error == null) p.error = GithubCore.message("expired_token")
    }

    /** Forgets the token on the phone (revoke the app's access on GitHub to end it there too). */
    fun disconnect() {
        cfg.githubToken = ""
        cfg.githubLogin = ""
        pending = null
    }

    /** The repositories the GitHub App can read, most recently pushed first (up to 500). */
    fun repos(): JSONArray {
        val token = requireToken()
        val all = JSONArray()
        var url: String? = "https://api.github.com/user/repos?per_page=100&sort=pushed"
        var pages = 0
        while (url != null && pages++ < 5) {
            val (body, link) = get(url, token)
            JSONArray(body).let { a -> for (i in 0 until a.length()) all.put(a.get(i)) }
            url = GithubCore.nextPage(link)
        }
        return JSONArray(GithubCore.repos(all).map { r ->
            JSONObject().put("fullName", r.fullName).put("private", r.private).put("defaultBranch", r.defaultBranch).put("url", r.url)
        })
    }

    /** [fullName]'s branches, its default branch first. */
    fun branches(fullName: String): JSONArray {
        require(GithubCore.validRepo(fullName)) { "That isn't a repository name" }
        val token = requireToken()
        val default = runCatching { getJson("https://api.github.com/repos/$fullName", token).optString("default_branch") }.getOrDefault("")
        val (body, _) = get("https://api.github.com/repos/$fullName/branches?per_page=100", token)
        return JSONArray(GithubCore.branches(JSONArray(body), default))
    }

    private fun requireToken(): String = cfg.githubToken.ifEmpty { throw IllegalStateException("GitHub isn't connected") }

    private fun open(url: String): HttpURLConnection = (URL(url).openConnection() as HttpURLConnection).apply {
        connectTimeout = 15_000
        readTimeout = 20_000
        setRequestProperty("Accept", "application/json")
        // A generic name: GitHub requires one, and it shouldn't identify the phone or its owner.
        setRequestProperty("User-Agent", "Homedroid")
    }

    private fun postForm(url: String, form: Map<String, String>): JSONObject {
        val c = open(url)
        c.requestMethod = "POST"
        c.doOutput = true
        c.setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
        c.outputStream.use { out -> out.write(form.entries.joinToString("&") { (k, v) -> "$k=${URLEncoder.encode(v, "UTF-8")}" }.toByteArray()) }
        val text = (if (c.responseCode < 400) c.inputStream else c.errorStream ?: throw IOException("GitHub answered ${c.responseCode}"))
            .bufferedReader().use { it.readText() }
        return JSONObject(text)
    }

    private fun get(url: String, token: String): Pair<String, String?> {
        val c = open(url)
        c.setRequestProperty("Accept", "application/vnd.github+json")
        c.setRequestProperty("Authorization", "Bearer $token")
        c.setRequestProperty("X-GitHub-Api-Version", "2022-11-28")
        when (c.responseCode) {
            in 200..299 -> {}
            401 -> { disconnect(); throw IllegalStateException("GitHub no longer accepts the saved sign-in; connect again") }
            403, 404 -> throw IllegalArgumentException("GitHub didn't allow that (is the GitHub App installed on this repository?)")
            else -> throw IOException("GitHub answered ${c.responseCode}")
        }
        return c.inputStream.bufferedReader().use { it.readText() } to c.getHeaderField("Link")
    }

    private fun getJson(url: String, token: String) = JSONObject(get(url, token).first)

    /** A device flow waiting for the user's approval. */
    class Pending(val userCode: String, val uri: String) {
        @Volatile var error: String? = null
    }

    companion object {
        @Volatile private var pending: Pending? = null
    }
}
