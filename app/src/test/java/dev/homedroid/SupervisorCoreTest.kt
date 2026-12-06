package dev.homedroid

import org.junit.Assert.assertEquals
import org.junit.Test

class SupervisorCoreTest {
    @Test fun startsOnlyWhatIsNewAndStopsOnlyWhatIsGone() {
        val running = listOf("sshd", "postgres-db", "postgres-web", "deploy-linentag", "tailscaled-public-mysupabase")
        // A new deployment and its public address: just those two start; the database keeps running.
        val (start, stop) = SupervisorCore.diff(running, running + listOf("deploy-tailor-ai", "tailscaled-public-tailor-ai"))
        assertEquals(listOf("deploy-tailor-ai", "tailscaled-public-tailor-ai"), start)
        assertEquals(emptyList<String>(), stop)
    }

    @Test fun aRemovedDeploymentStopsAloneAndNothingChangesWhenNothingDid() {
        val running = listOf("sshd", "postgres-db", "deploy-old", "tailscaled-public-old")
        assertEquals(emptyList<String>() to listOf("deploy-old", "tailscaled-public-old"),
            SupervisorCore.diff(running, listOf("sshd", "postgres-db")))
        assertEquals(emptyList<String>() to emptyList<String>(), SupervisorCore.diff(running, running))
        assertEquals(listOf("a") to emptyList<String>(), SupervisorCore.diff(emptyList(), listOf("a", "a")))
    }
}
