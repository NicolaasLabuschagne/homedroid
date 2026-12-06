package dev.homedroid

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class GithubCoreTest {
    @Test fun clientIdsAndRepoNames() {
        assertTrue(GithubCore.validClientId("Iv23liAbCdEf123456"))
        assertTrue(GithubCore.validClientId(" Iv1.0123456789abcdef "))
        assertFalse(GithubCore.validClientId("short"))
        assertFalse(GithubCore.validClientId("has space inside it"))
        assertTrue(GithubCore.validRepo("NicolaasLabuschagne/Tailor.ai"))
        assertFalse(GithubCore.validRepo("../etc"))
        assertFalse(GithubCore.validRepo("owner/repo/extra"))
        assertFalse(GithubCore.validRepo("owner/re po"))
    }

    @Test fun readsTheDeviceCode() {
        val c = GithubCore.deviceCode(JSONObject("""{"device_code":"dc","user_code":"WDJB-MJHT","verification_uri":"https://github.com/login/device","expires_in":899,"interval":5}"""))
        assertEquals("WDJB-MJHT", c.userCode)
        assertEquals(5, c.interval)
        assertEquals(899, c.expiresIn)
        try {
            GithubCore.deviceCode(JSONObject("""{"error":"device_flow_disabled"}"""))
            fail()
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!.contains("Enable Device Flow"))
        }
    }

    @Test fun readsEachPollAnswer() {
        assertEquals("ghu_x", (GithubCore.poll(JSONObject("""{"access_token":"ghu_x","token_type":"bearer"}""")) as GithubCore.Poll.Token).token)
        assertSame(GithubCore.Poll.Pending, GithubCore.poll(JSONObject("""{"error":"authorization_pending"}""")))
        assertSame(GithubCore.Poll.SlowDown, GithubCore.poll(JSONObject("""{"error":"slow_down","interval":10}""")))
        assertTrue((GithubCore.poll(JSONObject("""{"error":"expired_token"}""")) as GithubCore.Poll.Failed).message.contains("expired"))
        assertTrue((GithubCore.poll(JSONObject("""{"error":"access_denied"}""")) as GithubCore.Poll.Failed).message.contains("cancelled"))
        assertTrue((GithubCore.poll(JSONObject("{}")) as GithubCore.Poll.Failed).message.isNotEmpty())
        assertEquals("custom words", GithubCore.message("weird", "custom words"))
    }

    @Test fun reposMostRecentFirstAndBadNamesDropped() {
        val repos = GithubCore.repos(JSONArray("""[
            {"full_name":"me/old","private":false,"default_branch":"main","html_url":"https://github.com/me/old","pushed_at":"2026-01-01T00:00:00Z"},
            {"full_name":"me/bloom","private":true,"default_branch":"master","pushed_at":"2026-11-20T00:00:00Z"},
            {"full_name":"../evil","pushed_at":"2026-12-01T00:00:00Z"},
            "not an object"
        ]"""))
        assertEquals(listOf("me/bloom", "me/old"), repos.map { it.fullName })
        assertTrue(repos[0].private)
        assertEquals("master", repos[0].defaultBranch)
        assertEquals("https://github.com/me/bloom", repos[0].url)
    }

    @Test fun branchesDefaultFirst() {
        val b = GithubCore.branches(JSONArray("""[{"name":"zeta"},{"name":"feature/x"},{"name":"main"},{"name":"main"}]"""), "main")
        assertEquals(listOf("main", "feature/x", "zeta"), b)
    }

    @Test fun followsOnlyGithubsNextLinks() {
        val link = """<https://api.github.com/user/repos?page=2>; rel="next", <https://api.github.com/user/repos?page=5>; rel="last""""
        assertEquals("https://api.github.com/user/repos?page=2", GithubCore.nextPage(link))
        assertNull(GithubCore.nextPage("""<https://api.github.com/user/repos?page=4>; rel="prev""""))
        assertNull(GithubCore.nextPage("""<https://evil.example/x>; rel="next""""))
        assertNull(GithubCore.nextPage(null))
    }
}
