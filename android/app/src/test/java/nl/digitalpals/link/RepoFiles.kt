package nl.digitalpals.link

import java.io.File

/** Files shared with the Go call service: fixtures and test vectors. */
object RepoFiles {
    val root: File by lazy {
        val prop = System.getProperty("link.repoRoot")
        val start = if (prop.isNullOrBlank()) File("").absoluteFile else File(prop)
        generateSequence(start) { it.parentFile }.firstOrNull { File(it, "server/callsvc/api/fixtures").isDirectory }
            ?: error("repository root not found from $start")
    }

    val fixtures: File get() = File(root, "server/callsvc/api/fixtures")

    fun fixture(name: String): String = File(fixtures, name).readText()

    fun text(path: String): String = File(root, path).readText()
}
