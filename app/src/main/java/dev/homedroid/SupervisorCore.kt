package dev.homedroid

/** What the supervisor changes to match a new set of services, free of Android so the JVM tests cover it. */
object SupervisorCore {
    /**
     * Which services to start (wanted but not running) and which to stop (running but no longer
     * wanted). Everything else keeps running untouched: adding a deployment or a public address
     * mustn't restart the database under the other apps.
     */
    fun diff(running: List<String>, wanted: List<String>): Pair<List<String>, List<String>> =
        wanted.filter { it !in running }.distinct() to running.filter { it !in wanted }.distinct()
}
