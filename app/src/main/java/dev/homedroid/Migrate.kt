package dev.homedroid

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.SecureRandom

/**
 * The "Move an app here" wizard on the phone. [inspect] clones the repository, reads what kind of
 * app it is (see [MigrateCore.plan]) and counts what's in its Supabase project; [run], a job,
 * moves it: a database with a copy of the data and a deployment for an app with its own server,
 * or a Supabase (lite) project with its users, data, rules and edge functions for a supabase-js
 * app, each with a public address. Supabase is only ever read. Passwords and tokens reach the
 * scripts through the environment or stdin, never their command lines.
 */
class Migrate(private val ctx: Context, private val p: Paths) {
    private val alpine = Alpine(ctx, p)
    private val cfg = Config(ctx)
    private val apps = Apps(ctx, p)
    private val deploys = Deploys(ctx, p)

    /** The access token to clone with: the connected GitHub's when the repository was picked from it. */
    private fun token(o: JSONObject): String =
        if (o.optBoolean("github")) cfg.githubToken.ifEmpty { throw IllegalArgumentException("GitHub isn't connected any more; connect it again") }
        else o.optString("token")

    /** The Supabase connection string with the password filled in, or "" without one. */
    private fun source(o: JSONObject): String {
        val pooler = o.optString("pooler").trim()
        if (pooler.isEmpty()) return ""
        return MigrateCore.withPassword(pooler, o.optString("password"))
    }

    /** Clones and reads the repository, and counts the Supabase project's users and rows. */
    fun inspect(o: JSONObject): JSONObject {
        val clone = MigrateCore.cloneUrl(o.optString("repo"), token(o))
        val src = source(o)
        if (!alpine.installed) throw IllegalStateException("Alpine isn't installed yet: install any app from Modules first")
        val lines = mutableListOf<String>()
        val rc = alpine.run(INSPECT, { synchronized(lines) { lines += it } },
            mapOf("REPO" to clone, "BRANCH" to o.optString("branch").trim(), "SRC" to src))
        val found = MigrateCore.parseInspection(synchronized(lines) { lines.toList() })
        found.error?.let { throw IllegalArgumentException(it) }
        val facts = found.facts ?: throw IllegalStateException("The inspection failed ($rc)")
        val plan = MigrateCore.plan(facts)
        val name = o.optString("name").trim().ifEmpty { o.optString("repo").trimEnd('/').substringAfterLast('/').removeSuffix(".git") }
        return JSONObject()
            .put("name", name)
            .put("project", MigrateCore.projectName(name))
            .put("publicName", MigrateCore.publicNameFrom(name))
            .put("plan", planJson(plan))
            .put("source", if (src.isEmpty()) JSONObject.NULL else JSONObject()
                .put("host", MigrateCore.hostOf(src))
                .put("error", found.dbError ?: JSONObject.NULL)
                .put("users", found.users ?: JSONObject.NULL)
                .put("tables", JSONArray(found.tables.map { (t, n) -> JSONObject().put("name", t).put("rows", n) })))
            .put("supabaseInstalled", apps.catalog.firstOrNull { it.id == "supabase" }?.let(apps::isInstalled) ?: false)
            .put("postgresInstalled", apps.catalog.firstOrNull { it.id == "postgres" }?.let(apps::isInstalled) ?: false)
            .put("supabasePublicName", cfg.publicName("supabase"))
    }

    private fun planJson(plan: MigrateCore.Plan) = JSONObject()
        .put("kind", plan.kind).put("folder", plan.folder).put("runtime", plan.runtime)
        .put("build", plan.build).put("start", plan.start)
        .put("envNeeded", JSONArray(plan.envNeeded)).put("autoEnv", JSONArray(plan.autoEnv))
        .put("functions", JSONArray(plan.functions)).put("secretsNeeded", JSONArray(plan.secretsNeeded))
        .put("notes", JSONArray(plan.notes))

    /**
     * Checks the request before the job starts, so mistakes come back as form errors.
     * Returns the kind ("server" or "supabase").
     */
    fun validate(o: JSONObject): String {
        MigrateCore.cloneUrl(o.optString("repo"), token(o))
        source(o)
        val kind = o.optString("kind")
        require(kind in setOf("server", "supabase")) { "Pick what kind of app it is" }
        val project = o.optString("project")
        require(Regex("[a-z][a-z0-9_]{0,30}").matches(project)) { "The name must start with a letter and use lowercase letters, digits and _" }
        require(apps.catalog.first { it.id == "postgres" }.let(apps::isInstalled)) { "Install the PostgreSQL module first" }
        if (kind == "supabase") require(apps.catalog.first { it.id == "supabase" }.let(apps::isInstalled)) { "Install the Supabase (lite) module first" }
        val pub = TailscaleCore.publicName(o.optString("publicName"))
        val owner = if (kind == "supabase") "app:supabase" else "deploy:${project.replace('_', '-')}"
        TailscaleCore.publicNameError(pub, owner, cfg.tailscaleHostname, deploys.publicNamesInUse())?.let { throw IllegalArgumentException(it) }
        if (kind == "server") require(deploys.get(project.replace('_', '-')) == null) { "There is already a deployment called ${project.replace('_', '-')}" }
        return kind
    }

    /** The move, as a job: progress goes to [Jobs], the outcome to [result]. */
    fun run(o: JSONObject) {
        val name = o.optString("name").ifEmpty { o.optString("project") }
        Jobs.begin("Moving $name")
        result = null
        val error = try {
            val out = if (o.optString("kind") == "supabase") moveSupabase(o) else moveServer(o)
            result = out.put("ok", true)
            null
        } catch (e: Exception) {
            result = JSONObject().put("ok", false).put("error", e.message ?: e.toString())
            e.message ?: e.toString()
        }
        Jobs.finish(error)
    }

    /** Runs one step of the move, logging it; returns its output. Throws when it fails. */
    private fun step(title: String, script: String, env: Map<String, String> = emptyMap()): List<String> {
        Jobs.line("── $title")
        val out = mutableListOf<String>()
        val rc = alpine.run(script, { line -> synchronized(out) { out += line }; if (!line.startsWith("@@")) Jobs.line(line) }, env)
        if (rc != 0) throw IllegalStateException("$title failed (exit $rc); see the log above")
        return synchronized(out) { out.toList() }
    }

    /**
     * Undoes what a failed move created, so it can simply be tried again: [db]'s database, its
     * role when this attempt made it, and a Supabase (lite) project folder.
     */
    private fun undo(db: String, dropRole: Boolean, projectDir: String = "") {
        Jobs.line("── Removing what this attempt created, so you can try again")
        val rc = alpine.run(DROP_DB, Jobs::line, mapOf("DB" to db, "DROP_ROLE" to if (dropRole) "1" else "", "PROJECT_DIR" to projectDir))
        if (rc != 0) Jobs.line("Couldn't remove everything (exit $rc); remove the database $db by hand before trying again.")
    }

    private fun suffix() = MigrateCore.tailnetSuffix(runCatching { Tailscale(p, cfg).status().optString("dnsName") }.getOrDefault(""))

    private fun publicUrl(name: String): String? = suffix().takeIf { it.isNotEmpty() && name.isNotEmpty() }?.let { "https://$name.$it" }

    // --- An app with its own server ----------------------------------------------------------

    private fun moveServer(o: JSONObject): JSONObject {
        val project = o.optString("project")
        val id = project.replace('_', '-')
        val src = source(o)
        val password = randomPassword()
        val created = step("Creating the database $project", CREATE_DB, mapOf("DB" to project, "DB_PASSWORD" to password))
        val roleIsNew = "@@ROLE_CREATED" in created
        try {
            return moveServerApp(o, project, id, src, password)
        } catch (e: Exception) {
            undo(project, roleIsNew)
            throw e
        }
    }

    private fun moveServerApp(o: JSONObject, project: String, id: String, src: String, password: String): JSONObject {
        if (src.isNotEmpty()) step("Copying the tables and data from Supabase (${MigrateCore.hostOf(src)})", COPY_DATA, mapOf("DB" to project, "SRC" to src))
        else Jobs.line("No Supabase connection string: the app starts with an empty database.")

        val publicName = TailscaleCore.publicName(o.optString("publicName"))
        val auto = linkedMapOf("DATABASE_URL" to "postgres://$project:$password@127.0.0.1:5433/$project")
        val url = publicUrl(publicName)
        val autoEnv = o.optJSONArray("autoEnv")?.let { a -> (0 until a.length()).map(a::getString) }.orEmpty()
        if ("NEXTAUTH_URL" in autoEnv && url != null) auto["NEXTAUTH_URL"] = url
        if ("NODE_OPTIONS" in autoEnv) auto["NODE_OPTIONS"] = "--max-old-space-size=1024"
        if ("NEXT_TELEMETRY_DISABLED" in autoEnv) auto["NEXT_TELEMETRY_DISABLED"] = "1"
        val env = MigrateCore.mergeEnv(MigrateCore.parseDotenv(o.optString("env")) + extraEnv(o), auto)

        Jobs.line("── Creating the deployment $id")
        val port = deploys.freePort()
        val d = deploys.create(JSONObject()
            .put("name", id).put("port", port).put("source", "git")
            .put("repo", MigrateCore.cloneUrl(o.optString("repo"), token(o)))
            .put("branch", o.optString("branch").trim().ifEmpty { "main" })
            .put("runtime", o.optString("runtime").ifEmpty { "auto" })
            .put("build", o.optString("build")).put("start", o.optString("start"))
            .put("folder", o.optString("folder"))
            .put("env", JSONObject(env as Map<*, *>))
            .put("publicName", publicName))
        Jobs.line("Deployment ${d.id} on port $port; it builds and starts as the next job.")
        ServerService.deploy(ctx, d.id)
        return JSONObject().put("kind", "server").put("deploy", d.id).put("port", port)
            .put("url", url ?: JSONObject.NULL)
            .put("database", project)
            .put("change", JSONArray().apply {
                if (url != null) put(JSONObject().put("what", "Your app's address (API URL, links, OAuth redirects)").put("value", url))
            })
    }

    /** Variables typed into the plan's form (the ones the code reads and the .env didn't have). */
    private fun extraEnv(o: JSONObject): Map<String, String> =
        o.optJSONObject("vars")?.let { v -> v.keys().asSequence().filter { v.optString(it).isNotEmpty() }.associateWith { v.optString(it) } }.orEmpty()

    // --- A supabase-js app ---------------------------------------------------------------------

    private fun moveSupabase(o: JSONObject): JSONObject {
        val project = o.optString("project")
        val src = source(o)
        step("Creating the Supabase (lite) project $project", "supa new \"\$PROJECT\" \"\$SITE\"",
            mapOf("PROJECT" to project, "SITE" to o.optString("siteUrl").trim()))
        val functions = o.optJSONArray("functions")?.length() ?: 0
        try {
            fillSupabaseProject(o, project, src, functions)
        } catch (e: Exception) {
            undo(project, dropRole = false, projectDir = "/var/lib/supabase-lite/projects/$project")
            // It stops serving the half-made project once it no longer finds its folder.
            ServerService.supervisor?.daemons?.firstOrNull { it.spec.name == "supabase" }?.restart()
            throw e
        }
        return finishSupabase(o, project, functions)
    }

    private fun fillSupabaseProject(o: JSONObject, project: String, src: String, functions: Int) {
        if (src.isNotEmpty()) {
            // supa import reads the connection string from stdin, so it's never on a command line.
            step("Copying users, tables, data and security rules from Supabase (${MigrateCore.hostOf(src)})",
                "printf '%s\\n' \"\$SRC\" | supa import \"\$PROJECT\"", mapOf("PROJECT" to project, "SRC" to src))
        } else Jobs.line("No Supabase connection string: the project starts empty.")

        if (functions > 0) {
            step("Deploying the edge functions", "supa functions deploy \"\$PROJECT\" \"\$REPO\" \"\$BRANCH\"", mapOf(
                "PROJECT" to project,
                "REPO" to MigrateCore.cloneUrl(o.optString("repo"), token(o)),
                "BRANCH" to o.optString("branch").trim(),
            ))
            val secrets = o.optJSONObject("secrets")?.let { s -> s.keys().asSequence().filter { s.optString(it).isNotEmpty() }.associateWith { s.optString(it) } }.orEmpty()
            if (secrets.isNotEmpty()) {
                val env = mutableMapOf("PROJECT" to project, "N" to secrets.size.toString())
                secrets.entries.forEachIndexed { i, (k, v) -> env["SECRET_$i"] = "$k=$v" }
                step("Saving ${secrets.size} secrets for the functions",
                    "i=0; while [ \$i -lt \$N ]; do eval \"kv=\\\$SECRET_\$i\"; supa secrets set \"\$PROJECT\" \"\$kv\" >/dev/null || exit 1; i=\$((i + 1)); done; echo saved", env)
            }
        }
    }

    private fun finishSupabase(o: JSONObject, project: String, functions: Int): JSONObject {
        // The module's public address serves every project; give it one if it has none yet.
        var pub = cfg.publicName("supabase")
        val wanted = TailscaleCore.publicName(o.optString("publicName"))
        var restartAll = false
        if (pub.isEmpty() && wanted.isNotEmpty()) {
            cfg.setPublicName("supabase", wanted)
            pub = wanted
            restartAll = true
            Jobs.line("Supabase (lite) gets the public address $wanted.")
        }
        // Only what changed restarts: Supabase (lite) to load new functions, a new public address's identity.
        if (functions > 0) {
            Jobs.line("Restarting Supabase (lite) to load the functions…")
            ServerService.supervisor?.daemons?.firstOrNull { it.spec.name == "supabase" }?.restart()
        }
        if (restartAll) {
            Jobs.line("Starting the new public address…")
            ServerService.syncServices(ctx)
        }

        val keys = File(alpine.root, "var/lib/supabase-lite/projects/$project/env").takeIf { it.isFile }?.readLines().orEmpty()
            .associate { it.substringBefore('=') to it.substringAfter('=', "") }
        val base = publicUrl(pub)?.let { "$it/$project" }
        return JSONObject().put("kind", "supabase").put("project", project)
            .put("url", base ?: JSONObject.NULL)
            .put("change", JSONArray().apply {
                put(JSONObject().put("what", "SUPABASE_URL").put("value", base ?: "https://<phone>.ts.net:8443/$project (tailnet only: give Supabase (lite) a public address)"))
                put(JSONObject().put("what", "SUPABASE_ANON_KEY (publishable key)").put("value", keys["ANON_KEY"].orEmpty()))
                put(JSONObject().put("what", "In createClient, give the app its own auth.storageKey").put("value", "{ auth: { storageKey: \"$project-auth\" } }"))
            })
    }

    private fun randomPassword(): String {
        val rnd = SecureRandom()
        val alphabet = "abcdefghijkmnopqrstuvwxyzABCDEFGHJKLMNPQRSTUVWXYZ23456789"
        return (1..24).map { alphabet[rnd.nextInt(alphabet.length)] }.joinToString("")
    }

    companion object {
        /** The last move's outcome for the wizard's final screen. */
        @Volatile var result: JSONObject? = null

        private const val PG = """PGBIN=${'$'}{PGBIN:-/usr/libexec/postgresql18}; [ -x "${'$'}PGBIN/psql" ] || PGBIN=/usr/bin
psql() { "${'$'}PGBIN/psql" -h /run/postgresql -p 5433 -U postgres -v ON_ERROR_STOP=1 -qAtX "${'$'}@"; }
"""

        /** Clones $REPO ($BRANCH) and reports on it; with $SRC, counts the Supabase project's users and rows. */
        internal val INSPECT = """
            |command -v git >/dev/null || apk add --no-cache git ca-certificates >/dev/null
            |git config --global core.createObject rename
            |d=/srv/.homedroid/migrate-inspect
            |rm -rf "${'$'}d"; mkdir -p /srv/.homedroid
            |echo "Cloning…"
            |git clone -q --depth 1 ${'$'}{BRANCH:+--branch "${'$'}BRANCH"} "${'$'}REPO" "${'$'}d" 2>&1 | sed 's#://[^@/]*@#://***@#g'
            |[ -d "${'$'}d/.git" ] || { echo "@@ERROR Couldn't clone the repository. Check the address, the branch and, for a private repository, the token."; exit 1; }
            |cd "${'$'}d"
            |skip='-name node_modules -o -name .git -o -name .next -o -name dist -o -name build -o -name .expo'
            |echo "@@FILES"
            |eval "find . \( ${'$'}skip \) -prune -o -type f -print" 2>/dev/null | sed 's#^\./##' | head -4000
            |eval "find . -maxdepth 4 \( ${'$'}skip \) -prune -o -name package.json -type f -print" 2>/dev/null | while IFS= read -r f; do
            |  dir=${'$'}(dirname "${'$'}f" | sed 's#^\./##; s#^\.${'$'}##')
            |  echo "@@PKG ${'$'}dir"; head -c 200000 "${'$'}f"; echo; echo "@@END"
            |done
            |names='s/.*[^A-Za-z0-9_]([A-Za-z_][A-Za-z0-9_]*)${'$'}/\1/'
            |echo "@@ENV"
            |eval "find . \( ${'$'}skip -o -name supabase \) -prune -o -type f \( -name '*.js' -o -name '*.ts' -o -name '*.tsx' -o -name '*.jsx' -o -name '*.mjs' -o -name '*.cjs' -o -name '*.py' \) -print" 2>/dev/null | head -5000 | tr '\n' '\0' |
            |  xargs -0 grep -hoE "process\.env\.[A-Za-z_][A-Za-z0-9_]*|process\.env\[['\"][A-Za-z_][A-Za-z0-9_]*|os\.environ(\.get)?[\[(]['\"][A-Za-z_][A-Za-z0-9_]*|os\.getenv\(['\"][A-Za-z_][A-Za-z0-9_]*" 2>/dev/null |
            |  sed -E "${'$'}names" | sort -u
            |echo "@@DENO"
            |[ -d supabase/functions ] && find supabase/functions -type f \( -name '*.ts' -o -name '*.js' -o -name '*.mts' -o -name '*.mjs' \) | tr '\n' '\0' |
            |  xargs -0 grep -hoE "Deno\.env\.get\(['\"][A-Za-z_][A-Za-z0-9_]*" 2>/dev/null | sed -E "${'$'}names" | sort -u
            |if find . -maxdepth 3 -name '*.html' -not -path './node_modules/*' 2>/dev/null | head -50 | xargs grep -lsE "supabase-js|supabase\.createClient" >/dev/null 2>&1; then echo "@@PAGES yes"; else echo "@@PAGES no"; fi
            |if [ -n "${'$'}SRC" ]; then
            |  PGBIN=/usr/libexec/postgresql18; [ -x "${'$'}PGBIN/psql" ] || PGBIN=/usr/bin
            |  if ! err=${'$'}("${'$'}PGBIN/psql" -d "${'$'}SRC" -qAtX -c 'select 1' 2>&1 >/dev/null); then
            |    echo "@@DBERROR ${'$'}(printf '%s' "${'$'}err" | head -n 1)"
            |  else
            |    echo "@@USERS ${'$'}("${'$'}PGBIN/psql" -d "${'$'}SRC" -qAtX -c 'select count(*) from auth.users' 2>/dev/null)"
            |    echo "@@TABLES"
            |    "${'$'}PGBIN/psql" -d "${'$'}SRC" -qAtX -F '|' -c "select table_name, (xpath('/row/c/text()', query_to_xml(format('select count(*) as c from public.%I', table_name), false, true, '')))[1]::text from information_schema.tables where table_schema = 'public' and table_type = 'BASE TABLE' order by 1" 2>/dev/null
            |  fi
            |fi
            |rm -rf "${'$'}d"
            """.trimMargin()

        /** A role and database $DB with password $DB_PASSWORD (a role left by pg-newdb gets the new password). */
        internal val CREATE_DB = PG + """
            |[ -z "${'$'}(psql -d postgres -c "select 1 from pg_database where datname = '${'$'}DB'")" ] || { echo "PostgreSQL already has a database called ${'$'}DB. Pick another name, or delete it first."; exit 1; }
            |# Tells the job whether this attempt makes the role, so undoing a failed move keeps an older one.
            |if [ -z "${'$'}(psql -d postgres -c "select 1 from pg_roles where rolname = '${'$'}DB'")" ]; then echo "@@ROLE_CREATED"; fi
            |psql -d postgres <<SQL
            |DO \${'$'}\${'$'} BEGIN
            |  IF NOT EXISTS (SELECT FROM pg_roles WHERE rolname = '${'$'}DB') THEN CREATE ROLE "${'$'}DB" LOGIN; END IF;
            |END \${'$'}\${'$'};
            |ALTER ROLE "${'$'}DB" WITH LOGIN PASSWORD '${'$'}DB_PASSWORD';
            |CREATE DATABASE "${'$'}DB" OWNER "${'$'}DB";
            |SQL
            |echo "Database ${'$'}DB is ready."
            """.trimMargin()

        /** Undoes a failed move: database $DB, its role when $DROP_ROLE is 1, and folder $PROJECT_DIR. */
        internal val DROP_DB = PG + """
            |psql -d postgres -c "DROP DATABASE IF EXISTS \"${'$'}DB\" WITH (FORCE)"
            |if [ "${'$'}DROP_ROLE" = 1 ]; then psql -d postgres -c "DROP ROLE IF EXISTS \"${'$'}DB\""; fi
            |if [ -n "${'$'}PROJECT_DIR" ]; then rm -rf "${'$'}PROJECT_DIR"; fi
            |echo "Removed. Fix what went wrong and run the wizard again."
            """.trimMargin()

        /** Copies Supabase's public schema ($SRC) into $DB, owned by its role. */
        internal val COPY_DATA = PG + """
            |tmp=${'$'}(mktemp -d) || exit 1
            |trap 'rm -rf "${'$'}tmp"' EXIT INT TERM
            |"${'$'}PGBIN/pg_dump" "${'$'}SRC" --schema=public --no-owner --no-privileges -Fc -f "${'$'}tmp/public.dump" || { echo "Couldn't read from Supabase. Check the connection string and the password."; exit 1; }
            |# pg_restore exits 1 over anything it couldn't recreate, and a Supabase dump always has some of
            |# that (the public schema itself, Supabase's own roles). Scripts run with sh -e, so its exit code
            |# mustn't end the script: the real problems are picked out of its messages below.
            |"${'$'}PGBIN/pg_restore" -h /run/postgresql -p 5433 -U postgres -d "${'$'}DB" --no-owner --role="${'$'}DB" "${'$'}tmp/public.dump" 2> "${'$'}tmp/restore.log" || true
            |problems=${'$'}(grep -E '^pg_restore: (error|warning)' "${'$'}tmp/restore.log" | grep -v -E 'schema "public" already exists|supabase_realtime|errors ignored on restore|role "(anon|authenticated|service_role|supabase_[a-z_]+)" does not exist' || true)
            |[ -z "${'$'}problems" ] || { echo "Some parts didn't copy:"; echo "${'$'}problems" | sed 's/^/  /'; }
            |echo "Rows per table:"
            |psql -d "${'$'}DB" -F '  ' -c "select table_name, (xpath('/row/c/text()', query_to_xml(format('select count(*) as c from public.%I', table_name), false, true, '')))[1]::text from information_schema.tables where table_schema = 'public' and table_type = 'BASE TABLE' order by 1" | sed 's/^/  /'
            """.trimMargin()
    }
}
