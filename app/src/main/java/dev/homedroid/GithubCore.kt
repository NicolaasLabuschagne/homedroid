package dev.homedroid

import org.json.JSONArray
import org.json.JSONObject

/**
 * Connecting GitHub with the device flow of the user's own GitHub App (read-only Contents), and
 * reading their repositories and branches: GitHub's answers as plain data, free of Android so
 * the JVM tests cover them. See [Github] for the calls.
 */
object GithubCore {
    private val CLIENT_ID = Regex("[A-Za-z0-9._-]{8,80}")
    private val REPO = Regex("[A-Za-z0-9_.-]{1,100}/[A-Za-z0-9_.-]{1,100}")

    fun validClientId(id: String) = CLIENT_ID.matches(id.trim())

    fun validRepo(fullName: String) = REPO.matches(fullName) && ".." !in fullName

    /** What the device code request returned: the code to show and how often to ask for the token. */
    class DeviceCode(val deviceCode: String, val userCode: String, val verificationUri: String, val interval: Int, val expiresIn: Int)

    fun deviceCode(o: JSONObject): DeviceCode {
        o.optString("error").takeIf { it.isNotEmpty() }?.let { throw IllegalArgumentException(message(it, o.optString("error_description"))) }
        val code = o.optString("device_code")
        val user = o.optString("user_code")
        require(code.isNotEmpty() && user.isNotEmpty()) { "GitHub didn't send a sign-in code" }
        return DeviceCode(code, user, o.optString("verification_uri").ifEmpty { "https://github.com/login/device" },
            o.optInt("interval", 5).coerceIn(1, 60), o.optInt("expires_in", 900))
    }

    /** One answer while waiting for the user to approve: the token, keep waiting (slower), or stop with a message. */
    sealed class Poll {
        class Token(val token: String) : Poll()
        object Pending : Poll()
        object SlowDown : Poll()
        class Failed(val message: String) : Poll()
    }

    fun poll(o: JSONObject): Poll {
        o.optString("access_token").takeIf { it.isNotEmpty() }?.let { return Poll.Token(it) }
        return when (val e = o.optString("error")) {
            "authorization_pending" -> Poll.Pending
            "slow_down" -> Poll.SlowDown
            "" -> Poll.Failed("GitHub sent an answer Homedroid doesn't understand")
            else -> Poll.Failed(message(e, o.optString("error_description")))
        }
    }

    /** GitHub's device flow errors, in plain words. */
    fun message(error: String, description: String = ""): String = when (error) {
        "expired_token" -> "The code expired before it was approved. Start again."
        "access_denied" -> "The sign-in was cancelled on GitHub."
        "device_flow_disabled" -> "Device Flow is off for the GitHub App: tick Enable Device Flow in its settings."
        "incorrect_client_credentials", "unauthorized_client" -> "GitHub doesn't know that Client ID. Copy it again from the GitHub App's page."
        "incorrect_device_code" -> "GitHub didn't recognise the sign-in code. Start again."
        "unsupported_grant_type" -> "GitHub refused the sign-in request."
        else -> description.ifEmpty { "GitHub said: $error" }
    }

    class Repo(val fullName: String, val private: Boolean, val defaultBranch: String, val url: String, val pushedAt: String)

    /** Repositories from /user/repos, most recently pushed first. */
    fun repos(a: JSONArray): List<Repo> = (0 until a.length()).mapNotNull { i ->
        val o = a.optJSONObject(i) ?: return@mapNotNull null
        val name = o.optString("full_name")
        if (!validRepo(name)) return@mapNotNull null
        Repo(name, o.optBoolean("private"), o.optString("default_branch").ifEmpty { "main" },
            o.optString("html_url").ifEmpty { "https://github.com/$name" }, o.optString("pushed_at"))
    }.sortedByDescending { it.pushedAt }

    /** Branch names from /repos/…/branches, [defaultBranch] first, then the rest by name. */
    fun branches(a: JSONArray, defaultBranch: String): List<String> {
        val names = (0 until a.length()).mapNotNull { a.optJSONObject(it)?.optString("name")?.takeIf(String::isNotEmpty) }.distinct()
        return names.filter { it == defaultBranch } + names.filter { it != defaultBranch }.sorted()
    }

    /** The URL of the next page from GitHub's Link header, or null. */
    fun nextPage(link: String?): String? =
        link?.split(',')?.map { it.trim() }?.firstOrNull { it.endsWith("rel=\"next\"") }?.substringAfter('<')?.substringBefore('>')
            ?.takeIf { it.startsWith("https://api.github.com/") }
}
