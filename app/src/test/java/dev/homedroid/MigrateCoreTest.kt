package dev.homedroid

import org.junit.Assert.*
import org.junit.Test

class MigrateCoreTest {
    private val pooler = "postgresql://postgres.abcd:[YOUR-PASSWORD]@aws-0-us-east-1.pooler.supabase.com:5432/postgres"

    @Test fun fillsSupabasesPlaceholderWithTheEncodedPassword() {
        assertEquals(
            "postgresql://postgres.abcd:Zhaq%402001%40ues@aws-0-us-east-1.pooler.supabase.com:5432/postgres",
            MigrateCore.withPassword(pooler, "Zhaq@2001@ues"),
        )
        // Every character that means something in a URL is encoded.
        assertEquals(
            "postgresql://postgres.abcd:a%3Ab%2Fc%23d%25e%3Ff%20g@aws-0-us-east-1.pooler.supabase.com:5432/postgres",
            MigrateCore.withPassword(pooler, "a:b/c#d%e?f g"),
        )
        assertTrue(MigrateCore.withPassword("  $pooler\n", "plain").startsWith("postgresql://postgres.abcd:plain@"))
        assertTrue(MigrateCore.withPassword(pooler.replace("[YOUR-PASSWORD]", "[your-password]"), "x").contains(":x@"))
        // Supabase's Connect panel also writes it this way.
        assertEquals(
            "postgresql://postgres.khvralehyjfenicyvtao:p%40ss@aws-1-us-west-2.pooler.supabase.com:5432/postgres",
            MigrateCore.withPassword("postgresql://postgres.khvralehyjfenicyvtao:[YOUR-DATABASE-PASSWORD]@aws-1-us-west-2.pooler.supabase.com:5432/postgres", "p@ss"),
        )
        try {
            MigrateCore.withPassword("postgresql://u:[YOUR-DATABASE-PASSWORD]@h/db", "")
            fail("accepted a placeholder without a password")
        } catch (_: IllegalArgumentException) {}
    }

    @Test fun nonAsciiPasswordsAreUtf8Encoded() {
        assertTrue(MigrateCore.withPassword(pooler, "pässwörd").contains(":p%C3%A4ssw%C3%B6rd@"))
    }

    @Test fun repairsARawPasswordWithAtSigns() {
        // As found in a .env: the password's @ signs were never encoded.
        val raw = "postgresql://postgres:Zhaq@2001@ues@db.abcd.supabase.co:5432/postgres"
        assertEquals("postgresql://postgres:Zhaq%402001%40ues@db.abcd.supabase.co:5432/postgres", MigrateCore.withPassword(raw, ""))
        // Already encoded stays the same.
        val done = "postgresql://postgres:Zhaq%402001%40ues@db.abcd.supabase.co:5432/postgres"
        assertEquals(done, MigrateCore.withPassword(done, ""))
        // A password typed in the box replaces the one in the string.
        assertEquals("postgresql://postgres:new@db.abcd.supabase.co:5432/postgres", MigrateCore.withPassword(raw, "new"))
        // A lone % (not %XX) in a raw password is kept as a character.
        assertEquals("postgresql://u:50%25off@h/db", MigrateCore.withPassword("postgresql://u:50%off@h/db", ""))
    }

    @Test fun refusesWhatIsntAConnectionString() {
        for ((url, pass) in listOf(
            "https://abcd.supabase.co" to "x",
            pooler to "",
            "postgresql://host-only:5432/db" to "x",
            "postgresql://@host/db" to "x",
            "postgresql://user@host/db" to "",
        )) {
            try {
                MigrateCore.withPassword(url, pass)
                fail("accepted $url")
            } catch (e: IllegalArgumentException) {
                assertFalse("message names no secret", e.message.orEmpty().contains("x@"))
            }
        }
    }

    // --- Planning, against the shapes of real apps -------------------------------------------

    private fun facts(files: List<String>, packages: Map<String, String> = emptyMap(), env: Set<String> = emptySet(), deno: Set<String> = emptySet(), pages: Boolean = false) =
        MigrateCore.RepoFacts(files, packages, env, deno, pages)

    @Test fun linenTagIsAServerInItsServerFolder() {
        // Express + pg in server/, a top package.json that only forwards scripts, an Expo app beside it.
        val p = MigrateCore.plan(facts(
            files = listOf("package.json", "server/package.json", "server/package-lock.json", "server/src/index.ts", "server/migrations/001_init.sql", "mobile/package.json"),
            packages = mapOf(
                "" to """{"scripts":{"build":"cd server && npm ci && npm run build","start":"cd server && npm start"}}""",
                "server" to """{"scripts":{"build":"tsc","start":"node dist/index.js","migrate:prod":"node dist/migrate.js","migrate":"tsx src/migrate.ts"},"dependencies":{"express":"5","pg":"8"},"devDependencies":{"typescript":"7"}}""",
                "mobile" to """{"dependencies":{"expo":"58"}}""",
            ),
            env = setOf("DATABASE_URL", "JWT_SECRET", "GOOGLE_CLIENT_IDS", "PORT", "VERCEL"),
        ))
        assertEquals("server", p.kind)
        assertEquals("server", p.folder)
        assertEquals("node", p.runtime)
        assertEquals("npm run build", p.build)
        assertEquals("${MigrateCore.WAIT_FOR_DB}; npm run migrate:prod && npm start", p.start)
        assertEquals(listOf("GOOGLE_CLIENT_IDS", "JWT_SECRET"), p.envNeeded)
        assertEquals(listOf("DATABASE_URL"), p.autoEnv)
    }

    @Test fun tailorIsANextAppWithPrismaAndNoMigrations() {
        val p = MigrateCore.plan(facts(
            files = listOf("package.json", "prisma/schema.prisma", "app/api/health/route.ts", "next.config.js"),
            packages = mapOf("" to """{"scripts":{"build":"next build","start":"next start"},"dependencies":{"next":"14","@prisma/client":"6","prisma":"6","next-auth":"4","groq-sdk":"1"}}"""),
            env = setOf("DATABASE_URL", "NEXTAUTH_URL", "NEXTAUTH_SECRET", "GROQ_API_KEY", "CRON_SECRET", "NODE_ENV"),
        ))
        assertEquals("server", p.kind)
        assertEquals("", p.folder)
        assertEquals("npx prisma generate && npm run build", p.build)
        assertEquals("${MigrateCore.WAIT_FOR_DB}; npx prisma db push --skip-generate && npm start", p.start)
        // A Next.js build on the phone gets a capped heap (it was killed for memory) and no telemetry.
        assertEquals(listOf("DATABASE_URL", "NEXTAUTH_URL", "NODE_OPTIONS", "NEXT_TELEMETRY_DISABLED"), p.autoEnv)
        assertTrue(p.notes.any { "memory" in it })
        assertEquals(listOf("CRON_SECRET", "GROQ_API_KEY", "NEXTAUTH_SECRET"), p.envNeeded)
        assertTrue(p.notes.any { "db push" in it })
    }

    @Test fun prismaMigrationsAreDeployed() {
        val p = MigrateCore.plan(facts(
            files = listOf("package.json", "prisma/schema.prisma", "prisma/migrations/0001_init/migration.sql"),
            packages = mapOf("" to """{"scripts":{"start":"node server.js"},"dependencies":{"@prisma/client":"6"}}"""),
        ))
        assertEquals("npx prisma generate", p.build)
        assertEquals("${MigrateCore.WAIT_FOR_DB}; npx prisma migrate deploy && npm start", p.start)
    }

    @Test fun jobLoggerIsASupabaseAppLoadedFromACdn() {
        val p = MigrateCore.plan(facts(
            files = listOf("index.html", "supabase/config.toml", "supabase/migrations/20260903000000_init.sql", ".github/workflows/deploy.yml"),
            pages = true,
        ))
        assertEquals("supabase", p.kind)
        assertTrue(p.functions.isEmpty())
    }

    @Test fun bloomIsASupabaseAppWithEdgeFunctions() {
        val p = MigrateCore.plan(facts(
            files = listOf("package.json", "app.json", "supabase/functions/read-document/index.ts", "supabase/functions/review-month/index.ts", "supabase/functions/_shared/util.ts", "supabase/migrations/0001_init.sql"),
            packages = mapOf("" to """{"dependencies":{"expo":"55","@supabase/supabase-js":"2","react-native":"0.80"}}"""),
            deno = setOf("GROQ_API_KEY", "GROQ_MODEL", "GROQ_TEXT_MODEL", "SUPABASE_URL"),
        ))
        assertEquals("supabase", p.kind)
        assertEquals(listOf("read-document", "review-month"), p.functions)
        assertEquals(listOf("GROQ_API_KEY", "GROQ_MODEL", "GROQ_TEXT_MODEL"), p.secretsNeeded)
    }

    @Test fun anAppWithoutAStartScriptSaysSo() {
        val p = MigrateCore.plan(facts(listOf("package.json"), mapOf("" to """{"dependencies":{"pg":"8"}}""")))
        assertEquals("", p.start) // nothing to start, so no wait either
        assertTrue(p.notes.any { "start" in it })
        val py = MigrateCore.plan(facts(listOf("requirements.txt", "app.py"), env = setOf("DATABASE_URL")))
        assertEquals("python", py.runtime)
    }

    @Test fun theWaitForPostgresIsBoundedAndNeedsNoNetcat() {
        // pg_isready comes with the PostgreSQL module's client tools; nc -z isn't in every BusyBox.
        assertTrue(MigrateCore.WAIT_FOR_DB.contains("pg_isready"))
        assertTrue(MigrateCore.WAIT_FOR_DB.contains("-p 5433"))
        assertFalse(MigrateCore.WAIT_FOR_DB.contains("nc "))
        // At most 60 tries 2 s apart, then the app starts anyway: it can never hang.
        assertTrue(MigrateCore.WAIT_FOR_DB.startsWith("for i in $(seq 60); do"))
        assertTrue(MigrateCore.WAIT_FOR_DB.contains("&& break; sleep 2; done"))
    }

    @Test fun parsesAPastedDotenv() {
        val env = MigrateCore.parseDotenv("""
            # comment
            PORT=4000
            export JWT_SECRET=abc123
            DATABASE_URL=postgresql://postgres:Zhaq@2001@ues@db.x.supabase.co:5432/postgres
            QUOTED="hello world"
            SINGLE='it''s'
            TRAILING=value # note
            NOT A LINE
            =nokey
            EMPTY=
        """.trimIndent())
        assertEquals("4000", env["PORT"])
        assertEquals("abc123", env["JWT_SECRET"])
        assertEquals("postgresql://postgres:Zhaq@2001@ues@db.x.supabase.co:5432/postgres", env["DATABASE_URL"])
        assertEquals("hello world", env["QUOTED"])
        assertEquals("value", env["TRAILING"])
        assertEquals("", env["EMPTY"])
        assertFalse(env.containsKey("NOT A LINE"))
        assertEquals(listOf("PORT", "JWT_SECRET", "DATABASE_URL", "QUOTED", "SINGLE", "TRAILING", "EMPTY"), env.keys.toList())
    }

    @Test fun namesFromTheAppName() {
        assertEquals("job_logger", MigrateCore.projectName("Job-Logger"))
        assertEquals("tailor_ai", MigrateCore.projectName("Tailor.ai"))
        assertEquals("app", MigrateCore.projectName("2 app"))
        assertEquals("job-logger", MigrateCore.publicNameFrom("Job Logger!"))
        assertEquals("tailor-ai", MigrateCore.publicNameFrom("Tailor.ai"))
    }

    @Test fun cloneUrlPutsTheTokenInFrontOfTheHost() {
        assertEquals("https://github.com/you/app", MigrateCore.cloneUrl(" https://github.com/you/app/ ", ""))
        assertEquals("https://x-access-token:ghp_abc123@github.com/you/app", MigrateCore.cloneUrl("https://github.com/you/app", "ghp_abc123"))
        // A token already in the URL is replaced, not doubled.
        assertEquals("https://x-access-token:new@github.com/you/app", MigrateCore.cloneUrl("https://old@github.com/you/app", "new"))
        assertEquals("git@github.com:you/app.git", MigrateCore.cloneUrl("git@github.com:you/app.git", "ignored"))
        for ((repo, token) in listOf("github.com/you/app" to "", "file:///etc" to "", "https://github.com/you/my app" to "", "https://github.com/you/app" to "bad token")) {
            try { MigrateCore.cloneUrl(repo, token); fail("accepted $repo / $token") } catch (_: IllegalArgumentException) {}
        }
        assertEquals("https://***@github.com/you/app", MigrateCore.maskUrl("https://x-access-token:ghp_abc123@github.com/you/app"))
    }

    @Test fun readsTheInspectionReport() {
        val report = """
            Cloning…
            @@FILES
            package.json
            server/package.json
            supabase/functions/read-document/index.ts
            @@PKG
            {"dependencies":{"pg":"8"}}
            @@END
            @@PKG server
            {"scripts":{"start":"node x"},
             "dependencies":{"express":"5"}}
            @@END
            @@ENV
            DATABASE_URL
            JWT_SECRET
            not a name!
            @@DENO
            GROQ_API_KEY
            @@PAGES no
            @@USERS 3
            @@TABLES
            items|42
            sets|7
            broken line
        """.trimIndent().lines()
        val i = MigrateCore.parseInspection(report)
        assertNull(i.error)
        val f = i.facts!!
        assertEquals(listOf("package.json", "server/package.json", "supabase/functions/read-document/index.ts"), f.files)
        assertEquals(setOf("", "server"), f.packages.keys)
        assertTrue(f.packages["server"]!!.contains("\"express\""))
        assertEquals(setOf("DATABASE_URL", "JWT_SECRET"), f.envRefs)
        assertEquals(setOf("GROQ_API_KEY"), f.denoEnvRefs)
        assertFalse(f.supabaseJsInPages)
        assertEquals(3, i.users)
        assertEquals(listOf("items" to 42L, "sets" to 7L), i.tables)
        val failed = MigrateCore.parseInspection(listOf("@@ERROR Couldn't clone the repository", "@@DBERROR password authentication failed"))
        assertNull(failed.facts)
        assertEquals("Couldn't clone the repository", failed.error)
        assertEquals("password authentication failed", failed.dbError)
    }

    @Test fun tailnetSuffixAndEnvMerge() {
        assertEquals("tailea7d07.ts.net", MigrateCore.tailnetSuffix("homedroid.tailea7d07.ts.net."))
        assertEquals("", MigrateCore.tailnetSuffix(""))
        val env = MigrateCore.mergeEnv(
            mapOf("PORT" to "4000", "DATABASE_URL" to "postgres://supabase", "JWT_SECRET" to "s", "HOST" to "x"),
            mapOf("DATABASE_URL" to "postgres://phone"),
        )
        assertEquals(mapOf("JWT_SECRET" to "s", "DATABASE_URL" to "postgres://phone"), env)
    }

    @Test fun hostOfNeverIncludesThePassword() {
        assertEquals("aws-0-us-east-1.pooler.supabase.com:5432", MigrateCore.hostOf(MigrateCore.withPassword(pooler, "p@ss")))
    }
}
