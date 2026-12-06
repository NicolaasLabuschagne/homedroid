package dev.homedroid

import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** The move wizard's shell scripts (see [Migrate]): valid sh, and secrets only from the environment. */
class MigrateScriptsTest {
    @get:Rule val tmp = TemporaryFolder()

    private val scripts = mapOf("inspect" to Migrate.INSPECT, "create-db" to Migrate.CREATE_DB, "copy-data" to Migrate.COPY_DATA, "drop-db" to Migrate.DROP_DB)

    private fun shAvailable() = runCatching { ProcessBuilder("sh", "-c", "exit 0").start().waitFor() == 0 }.getOrDefault(false)

    @Test fun scriptsAreValidShell() {
        assumeTrue("sh isn't available here", shAvailable())
        for ((name, script) in scripts) {
            val f = File(tmp.root, "$name.sh").apply { writeText(script) }
            val p = ProcessBuilder("sh", "-n", f.path).redirectErrorStream(true).start()
            val out = p.inputStream.bufferedReader().readText()
            assertEquals("$name: $out", 0, p.waitFor())
        }
    }

    /** Runs [script] as Alpine.run does (sh -euc) with fake Postgres programs in a PGBIN folder. */
    private fun runWithFakes(script: String, restoreLog: String, restoreRc: Int): Pair<Int, String> {
        val bin = File(tmp.root, "bin").apply { mkdirs() }
        fun fake(name: String, body: String) = File(bin, name).apply { writeText("#!/bin/sh\n$body\n"); setExecutable(true) }
        // pg_dump writes the file named after -f.
        fake("pg_dump", "while [ \$# -gt 0 ]; do [ \"\$1\" = -f ] && { echo dump > \"\$2\"; }; shift; done; exit 0")
        fake("pg_restore", "printf '%s\\n' \"$restoreLog\" >&2; exit $restoreRc")
        fake("psql", "echo 'items  42'")
        // From a file with the same -e -u flags: Windows would mangle a multi-line script passed as an argument.
        val file = File(tmp.root, "script.sh").apply { writeText(script) }
        val p = ProcessBuilder("sh", "-eu", file.path).redirectErrorStream(true).apply {
            environment().putAll(mapOf("PGBIN" to bin.path, "DB" to "tailor_ai", "SRC" to "postgresql://u:p@h/db", "TMPDIR" to tmp.root.path))
        }.start()
        val out = p.inputStream.bufferedReader().readText()
        return p.waitFor() to out
    }

    @Test fun copyingSurvivesPgRestoresHarmlessErrors() {
        assumeTrue("sh isn't available here", shAvailable())
        // What a Supabase dump always produces: pg_restore exits 1, but nothing that matters failed.
        val (rc, out) = runWithFakes(Migrate.COPY_DATA,
            "pg_restore: error: schema \\\"public\\\" already exists\npg_restore: warning: errors ignored on restore: 1", 1)
        assertEquals(out, 0, rc)
        assertTrue(out, out.contains("Rows per table:"))
        assertFalse(out, out.contains("Some parts didn't copy"))
    }

    @Test fun copyingReportsRealRestoreProblems() {
        assumeTrue("sh isn't available here", shAvailable())
        val (rc, out) = runWithFakes(Migrate.COPY_DATA, "pg_restore: error: could not execute query: ERROR:  type \\\"vector\\\" does not exist", 1)
        assertEquals(out, 0, rc)
        assertTrue(out, out.contains("Some parts didn't copy"))
        assertTrue(out, out.contains("vector"))
    }

    @Test fun undoingAFailedMoveKeepsAnOlderRole() {
        assumeTrue("sh isn't available here", shAvailable())
        val bin = File(tmp.root, "bin").apply { mkdirs() }
        val calls = File(tmp.root, "calls.txt")
        File(bin, "psql").apply { writeText("#!/bin/sh\nprintf '%s\\n' \"\$*\" >> '${calls.path.replace('\\', '/')}'\n"); setExecutable(true) }
        val dir = File(tmp.root, "project").apply { mkdirs() }
        fun run(dropRole: String, projectDir: String): Int {
            val file = File(tmp.root, "drop.sh").apply { writeText(Migrate.DROP_DB) }
            return ProcessBuilder("sh", "-eu", file.path).redirectErrorStream(true).apply {
                environment().putAll(mapOf("PGBIN" to bin.path, "DB" to "tailor_ai", "DROP_ROLE" to dropRole, "PROJECT_DIR" to projectDir))
            }.start().also { it.inputStream.readBytes() }.waitFor()
        }
        assertEquals(0, run("", ""))
        assertTrue(calls.readText().contains("DROP DATABASE IF EXISTS \"tailor_ai\" WITH (FORCE)"))
        assertFalse("an older role is kept", calls.readText().contains("DROP ROLE"))
        calls.delete()
        assertEquals(0, run("1", dir.path))
        assertTrue(calls.readText().contains("DROP ROLE IF EXISTS \"tailor_ai\""))
        assertFalse("the half-made project folder is removed", dir.exists())
    }

    @Test fun creatingTheDatabaseSaysWhenItMadeTheRole() {
        assertTrue(Migrate.CREATE_DB.contains("echo \"@@ROLE_CREATED\""))
    }

    @Test fun secretsComeFromTheEnvironment() {
        // The connection string (with the password) and the clone URL (with a token) are read from
        // $SRC and $REPO, so they never appear in a script's text.
        assertTrue(Migrate.INSPECT.contains("\"\$REPO\"") && Migrate.INSPECT.contains("\"\$SRC\""))
        assertTrue(Migrate.COPY_DATA.contains("\"\$SRC\""))
        assertTrue(Migrate.CREATE_DB.contains("PASSWORD '\$DB_PASSWORD'"))
        // Clone errors never show a token.
        assertTrue(Migrate.INSPECT.contains("sed 's#://[^@/]*@#://***@#g'"))
    }

    @Test fun theDoBlockSurvivesTheHeredoc() {
        // An unquoted heredoc would turn $$ into the shell's PID; it must reach psql as $$.
        assertTrue(Migrate.CREATE_DB.contains("DO \\\$\\\$ BEGIN"))
        assertTrue(Migrate.CREATE_DB.contains("END \\\$\\\$;"))
    }

    @Test fun theInspectionReportsWhatParseInspectionReads() {
        for (marker in listOf("@@FILES", "@@PKG", "@@END", "@@ENV", "@@DENO", "@@PAGES", "@@USERS", "@@TABLES", "@@ERROR", "@@DBERROR")) {
            assertTrue(marker, Migrate.INSPECT.contains(marker))
        }
    }
}
