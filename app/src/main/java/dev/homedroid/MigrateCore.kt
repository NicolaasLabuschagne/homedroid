package dev.homedroid

import org.json.JSONObject

/**
 * Pure helpers for moving an app onto the phone (the "Move an app here" wizard), free of Android
 * so the JVM tests cover them.
 */
object MigrateCore {
    /**
     * Where the database password goes in Supabase's connection strings: [YOUR-PASSWORD] in some
     * places, [YOUR-DATABASE-PASSWORD] in others.
     */
    private val PLACEHOLDER = Regex("""\[YOUR[-_ A-Z]*PASSWORD]""", RegexOption.IGNORE_CASE)
    private val SCHEME = Regex("""^postgres(ql)?://""", RegexOption.IGNORE_CASE)
    private val HEX2 = Regex("[0-9A-Fa-f]{2}")

    /** [s] percent-encoded for the user:password part of a URL: only unreserved characters stay. */
    fun encodeUserinfo(s: String): String = buildString {
        for (b in s.toByteArray(Charsets.UTF_8)) {
            val c = b.toInt() and 0xff
            val ch = c.toChar()
            if (c < 128 && (ch.isLetterOrDigit() || ch in "-._~")) append(ch) else append('%').append("%02X".format(c))
        }
    }

    /** Decodes %XX sequences, leaving a lone % (as in a raw, unencoded password) as it is. */
    fun decodeLenient(s: String): String {
        val out = java.io.ByteArrayOutputStream()
        var i = 0
        while (i < s.length) {
            val pair = if (s[i] == '%' && i + 2 < s.length) s.substring(i + 1, i + 3) else ""
            val hex = if (HEX2.matches(pair)) pair.toInt(16) else null
            if (hex != null) { out.write(hex); i += 3 } else { out.write(s[i].toString().toByteArray(Charsets.UTF_8)); i++ }
        }
        return out.toString("UTF-8")
    }

    /**
     * The connection string [template] (as Supabase shows it) with [password] filled in and
     * encoded, so characters like @ : / # % in a password can't break it. Without a
     * [YOUR-PASSWORD] placeholder, [password] replaces any password already there; an empty
     * [password] keeps that one, re-encoded (a raw one with @ in it is repaired).
     * Throws IllegalArgumentException with a message for the user.
     */
    fun withPassword(template: String, password: String): String {
        val s = template.trim()
        require(SCHEME.containsMatchIn(s)) { "Paste the connection string that starts with postgresql://" }
        if (PLACEHOLDER.containsMatchIn(s)) {
            require(password.isNotEmpty()) { "Enter the database password: the connection string has a placeholder for it" }
            return PLACEHOLDER.replace(s, Regex.escapeReplacement(encodeUserinfo(password)))
        }
        val scheme = s.substring(0, s.indexOf("://") + 3)
        val rest = s.substring(scheme.length)
        // The host part can't contain @, so the last @ ends the user:password part, even when a
        // raw password has @ signs of its own.
        val at = rest.lastIndexOf('@')
        require(at > 0) { "The connection string has no user name before the @" }
        val userinfo = rest.substring(0, at)
        val user = userinfo.substringBefore(':')
        require(user.isNotEmpty()) { "The connection string has no user name before the @" }
        val existing = if (':' in userinfo) decodeLenient(userinfo.substringAfter(':')) else ""
        val pass = password.ifEmpty { existing }
        require(pass.isNotEmpty()) { "Enter the database password" }
        return "$scheme$user:${encodeUserinfo(pass)}@${rest.substring(at + 1)}"
    }

    /** The host:port of a connection string, for messages (never the password). */
    fun hostOf(url: String): String = url.substringAfterLast('@').substringBefore('/').substringBefore('?')

    // --- Reading a repository and planning the move ----------------------------------------

    /**
     * What the phone found in a cloned repository: its [files] (relative paths, without
     * node_modules or .git), the text of each package.json by folder ("" is the top), the
     * process.env names its code reads ([envRefs]) and the Deno.env names its Supabase functions
     * read ([denoEnvRefs]). [supabaseJsInPages] is true when a web page loads supabase-js itself
     * (from a CDN, with no package.json).
     */
    class RepoFacts(
        val files: List<String>,
        val packages: Map<String, String>,
        val envRefs: Set<String>,
        val denoEnvRefs: Set<String>,
        val supabaseJsInPages: Boolean = false,
    )

    /**
     * How to move the app. "server": it runs its own server on a Postgres database (LinenTag,
     * Tailor.ai), so it gets a database, a copy of the data and a deployment. "supabase": it talks
     * to Supabase itself (Job-Logger, Bloom), so it gets a Supabase (lite) project with its users,
     * tables, rules and edge functions.
     */
    data class Plan(
        val kind: String,
        val folder: String,
        val runtime: String,
        val build: String,
        val start: String,
        /** Variables the code reads that the user must provide (Homedroid fills in [autoEnv]). */
        val envNeeded: List<String>,
        /** Variables Homedroid sets itself: DATABASE_URL, NEXTAUTH_URL… */
        val autoEnv: List<String>,
        val functions: List<String>,
        /** Secrets the edge functions read that Supabase doesn't provide. */
        val secretsNeeded: List<String>,
        val notes: List<String>,
    )

    /**
     * Waits for the PostgreSQL module (pg_isready, from its client tools) before an app starts,
     * giving up after 2 minutes so a missing tool can never hang the start.
     */
    const val WAIT_FOR_DB = "for i in \$(seq 60); do \"\$(command -v pg_isready || echo /usr/libexec/postgresql18/pg_isready)\" -q -h 127.0.0.1 -p 5433 2>/dev/null && break; sleep 2; done"

    private val DB_PACKAGES = setOf("pg", "postgres", "@prisma/client", "prisma", "drizzle-orm", "knex", "sequelize", "typeorm", "kysely", "@neondatabase/serverless")
    private val SERVER_FOLDERS = listOf("server", "api", "backend", "app", "apps/api", "apps/server", "apps/web", "web")
    /** Set by Homedroid or the platform, never asked for. */
    private val PLATFORM_ENV = setOf("PORT", "HOST", "NODE_ENV", "NEXT_RUNTIME", "CI", "VERCEL", "VERCEL_ENV", "VERCEL_URL", "TZ", "HOME", "PATH", "PWD", "npm_package_version")

    private fun json(text: String?) = try { text?.let(::JSONObject) } catch (_: Exception) { null }

    private fun deps(pkg: JSONObject?): Set<String> = buildSet {
        for (k in listOf("dependencies", "devDependencies")) pkg?.optJSONObject(k)?.keys()?.forEach { add(it) }
    }

    private fun scripts(pkg: JSONObject?): Map<String, String> =
        pkg?.optJSONObject("scripts")?.let { s -> s.keys().asSequence().associateWith { s.optString(it) } }.orEmpty()

    private fun hasProject(facts: RepoFacts, folder: String): Boolean {
        val p = if (folder.isEmpty()) "" else "$folder/"
        return facts.packages.containsKey(folder) ||
            listOf("requirements.txt", "pyproject.toml", "go.mod", "deno.json", "deno.jsonc").any { "$p$it" in facts.files }
    }

    /**
     * The folder the app lives in: the top when it's a project with dependencies of its own,
     * otherwise the first usual subfolder that is one (a top package.json with no dependencies,
     * like a small script runner, doesn't count over a real server/ project).
     */
    fun appFolder(facts: RepoFacts): String {
        val top = json(facts.packages[""])
        val topIsReal = hasProject(facts, "") && (top == null || deps(top).isNotEmpty())
        if (topIsReal) return ""
        return SERVER_FOLDERS.firstOrNull { hasProject(facts, it) && deps(json(facts.packages[it])).any { d -> d in DB_PACKAGES || d in setOf("express", "fastify", "next", "hono", "koa") } }
            ?: SERVER_FOLDERS.firstOrNull { hasProject(facts, it) }
            ?: ""
    }

    fun plan(facts: RepoFacts): Plan {
        val folder = appFolder(facts)
        val pkg = json(facts.packages[folder])
        val d = deps(pkg)
        val allDeps = facts.packages.values.flatMap { deps(json(it)) }.toSet()
        val usesDb = d.any { it in DB_PACKAGES } || "DATABASE_URL" in facts.envRefs
        val supabaseDir = facts.files.any { it.startsWith("supabase/") }
        val usesSupabaseJs = "@supabase/supabase-js" in allDeps || facts.supabaseJsInPages
        val kind = if (usesDb) "server" else if (supabaseDir || usesSupabaseJs) "supabase" else "server"
        val notes = mutableListOf<String>()

        val functions = facts.files.mapNotNull { Regex("^supabase/functions/([A-Za-z0-9][A-Za-z0-9_-]*)/index\\.(ts|js|mts|mjs)$").find(it)?.groupValues?.get(1) }.distinct().sorted()
        val secrets = facts.denoEnvRefs.filterNot { it.startsWith("SUPABASE_") }.sorted()

        if (kind == "supabase") {
            if (usesDb) notes += "It also has a server of its own; only the Supabase side is moved."
            return Plan(kind, "", "", "", "", emptyList(), emptyList(), functions, secrets, notes)
        }

        val p = if (folder.isEmpty()) "" else "$folder/"
        val node = pkg != null
        val runtime = when {
            node -> "node"
            "${p}requirements.txt" in facts.files || "${p}pyproject.toml" in facts.files -> "python"
            "${p}go.mod" in facts.files -> "go"
            else -> "auto"
        }
        var build = ""
        var start = ""
        val auto = mutableListOf("DATABASE_URL")
        if (node) {
            val s = scripts(pkg)
            val prisma = "prisma" in d || "@prisma/client" in d
            // Homedroid installs the dependencies itself (npm ci) before the build command runs.
            build = listOfNotNull(if (prisma) "npx prisma generate" else null, if ("build" in s) "npm run build" else null).joinToString(" && ")
            val migrate = when {
                prisma && facts.files.any { it.startsWith("${p}prisma/migrations/") } -> "npx prisma migrate deploy"
                prisma -> "npx prisma db push --skip-generate"
                "migrate:prod" in s -> "npm run migrate:prod"
                "migrate" in s -> "npm run migrate"
                else -> null
            }
            val run = if ("start" in s) "npm start" else { notes += "package.json has no start script: set the start command."; "" }
            start = listOfNotNull(migrate, run.ifEmpty { null }).joinToString(" && ")
            // After Homedroid restarts, the app can start before PostgreSQL does; wait for it (2 minutes at most).
            if (start.isNotEmpty()) start = "$WAIT_FOR_DB; $start"
            if (prisma && migrate?.contains("db push") == true) notes += "Prisma has no migrations folder, so the start command syncs the schema with prisma db push."
            if ("next" in d && "NEXTAUTH_URL" in facts.envRefs) auto += "NEXTAUTH_URL"
            if ("next" in d) {
                // next build on a phone: a capped heap so it isn't killed for memory, and no telemetry.
                auto += listOf("NODE_OPTIONS", "NEXT_TELEMETRY_DISABLED")
                notes += "Next.js builds on the phone with a 1 GB memory cap; if it's killed for memory, add a next.config.js with experimental: { cpus: 1 }."
            }
        }
        val needed = facts.envRefs.filterNot { it in PLATFORM_ENV || it in auto || it.startsWith("NEXT_PUBLIC_VERCEL") }.sorted()
        return Plan(kind, folder, runtime, build, start, needed, auto, functions, secrets, notes)
    }

    // --- Cloning and reading the phone's inspection ------------------------------------------

    /**
     * The URL to clone [repo] with: https:// with [token] (a read-only access token for a private
     * repository) put in front of the host, or a git@ address as it is.
     */
    fun cloneUrl(repo: String, token: String): String {
        val r = repo.trim().removeSuffix("/")
        require(r.startsWith("https://") || r.startsWith("git@")) { "Enter the repository's https:// address, e.g. https://github.com/you/app" }
        require(!r.any { it.isWhitespace() }) { "The repository address can't contain spaces" }
        val t = token.trim()
        if (t.isEmpty() || !r.startsWith("https://")) return r
        require(Regex("[A-Za-z0-9_.-]+").matches(t)) { "That doesn't look like an access token" }
        // GitHub takes the token as the password, with any user name; x-access-token is the one it documents.
        return "https://x-access-token:$t@" + r.removePrefix("https://").substringAfter('@')
    }

    /** Hides a token in a clone URL for messages and the dashboard. */
    fun maskUrl(url: String): String = url.replace(Regex("://[^/@]+@"), "://***@")

    /** What the inspection script printed: the repository's facts, and what it found in Supabase. */
    class Inspection(val facts: RepoFacts?, val error: String?, val users: Int?, val tables: List<Pair<String, Long>>, val dbError: String?)

    /**
     * Reads the inspection script's report: @@FILES then paths, @@PKG <folder> … @@END around each
     * package.json, @@ENV and @@DENO then names, @@PAGES yes|no, @@USERS <n>, @@TABLES then
     * name|rows lines, @@ERROR / @@DBERROR <message>.
     */
    fun parseInspection(lines: List<String>): Inspection {
        val files = mutableListOf<String>()
        val packages = LinkedHashMap<String, String>()
        val env = sortedSetOf<String>()
        val deno = sortedSetOf<String>()
        val tables = mutableListOf<Pair<String, Long>>()
        var section = ""
        var pkgDir: String? = null
        val pkgText = StringBuilder()
        var pages = false
        var error: String? = null
        var dbError: String? = null
        var users: Int? = null
        val name = Regex("[A-Za-z_][A-Za-z0-9_]*")
        for (line in lines) {
            if (pkgDir != null) {
                if (line == "@@END") { packages[pkgDir!!] = pkgText.toString(); pkgDir = null; pkgText.clear() } else pkgText.append(line).append('\n')
                continue
            }
            when {
                line.startsWith("@@PKG") -> pkgDir = line.removePrefix("@@PKG").trim()
                line.startsWith("@@ERROR") -> error = line.removePrefix("@@ERROR").trim()
                line.startsWith("@@DBERROR") -> dbError = line.removePrefix("@@DBERROR").trim()
                line.startsWith("@@PAGES") -> pages = line.removePrefix("@@PAGES").trim() == "yes"
                line.startsWith("@@USERS") -> users = line.removePrefix("@@USERS").trim().toIntOrNull()
                line.startsWith("@@") -> section = line.removePrefix("@@").trim()
                line.isBlank() -> {}
                section == "FILES" -> files += line.trim()
                section == "ENV" -> if (name.matches(line.trim())) env += line.trim()
                section == "DENO" -> if (name.matches(line.trim())) deno += line.trim()
                section == "TABLES" -> line.split('|').takeIf { it.size == 2 }?.let { (t, n) -> tables += t to (n.trim().toLongOrNull() ?: 0) }
            }
        }
        val facts = if (error == null) RepoFacts(files, packages, env, deno, pages) else null
        return Inspection(facts, error, users, tables, dbError)
    }

    /** The tailnet's DNS suffix (tail1234.ts.net) from the phone's MagicDNS name, or "" before Tailscale is up. */
    fun tailnetSuffix(dnsName: String): String = dnsName.trimEnd('.').substringAfter('.', "")

    /**
     * The deployment's environment: the pasted [user] variables, then Homedroid's own, which win
     * (DATABASE_URL points at the phone's database; PORT and HOST are Homedroid's to set).
     */
    fun mergeEnv(user: Map<String, String>, auto: Map<String, String>): Map<String, String> =
        user.filterKeys { it !in setOf("PORT", "HOST") && it !in auto } + auto

    // --- .env and names ----------------------------------------------------------------------

    /** KEY=value lines of a pasted .env: comments, blank lines and `export ` are skipped; one layer of quotes is removed. */
    fun parseDotenv(text: String): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        for (raw in text.lines()) {
            val line = raw.trim().removePrefix("export ").trim()
            if (line.isEmpty() || line.startsWith("#") || '=' !in line) continue
            val key = line.substringBefore('=').trim()
            if (!Regex("[A-Za-z_][A-Za-z0-9_]*").matches(key)) continue
            var v = line.substringAfter('=').trim()
            v = when {
                v.length >= 2 && v.first() == '"' && v.last() == '"' -> v.substring(1, v.length - 1).replace("\\n", "\n").replace("\\\"", "\"")
                v.length >= 2 && v.first() == '\'' && v.last() == '\'' -> v.substring(1, v.length - 1)
                else -> v.substringBefore(" #").trim()
            }
            out[key] = v
        }
        return out
    }

    /** A database or Supabase project name from the app's name: lowercase letters, digits and _, starting with a letter. */
    fun projectName(name: String): String {
        val s = name.trim().lowercase().replace(Regex("[^a-z0-9]+"), "_").trim('_').trimStart { it.isDigit() || it == '_' }
        return s.take(31).trimEnd('_')
    }

    /** A public address name from the app's name: lowercase letters, digits and dashes. */
    fun publicNameFrom(name: String): String =
        name.trim().lowercase().replace(Regex("[^a-z0-9]+"), "-").trim('-').take(63).trimEnd('-')
}
