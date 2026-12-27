package com.github.gblgo.goland

import com.google.gson.Gson
import com.google.gson.JsonParser
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.Base64

// GoLand may snapshot Go tool arguments before running preparation tasks.
// Give each configuration a stable manifest and only refresh the files it points to.
internal class GblOverlay(
    private val directory: Path,
    private val testing: Boolean,
    key: String,
    root: Path = Path.of(System.getProperty("user.home"), ".gbl", "overlays", "goland-plugin")
) {
    private val cache = root.resolve(hash("$directory\u0000$testing\u0000$key"))
    val manifest: Path = cache.resolve("overlay.json")
    val option = "-overlay=" + manifest.toString().replace('\\', '/')

    fun buildFlags(params: List<String>): List<String> {
        val overlays = params.filter { it == "-overlay" || it.startsWith("-overlay=") }
        require(overlays.size == 1 && overlays.single().replace('\\', '/') == option &&
            params.none { it == "-C" || it.startsWith("-C=") }) {
            "Keep the generated GBL overlay in Go tool arguments. Use Tools > GBL > Create Run Configurations to set up a new configuration."
        }
        return params - overlays.single()
    }

    fun publish(source: String) {
        val main = directory.resolve("zz_gbl_routes.go")
        val target = if (testing) directory.resolve("zz_gbl_routes_test.go") else main
        for (file in setOf(main, target)) {
            require(!Files.exists(file, LinkOption.NOFOLLOW_LINKS)) { "Cannot add generated routes. $file already exists." }
        }
        Files.createDirectories(cache)
        val mapping = mutableMapOf<String, String>()
        val marker = "// gbl:scopes "
        var routes = source
        if (source.startsWith(marker)) {
            val files = JsonParser.parseString(source.substringBefore('\n').removePrefix(marker)).asJsonObject
            routes = source.substringAfter('\n')
            for ((name, encoded) in files.entrySet()) {
                val file = Path.of(name).normalize()
                require(file.isAbsolute && file.startsWith(directory.toAbsolutePath().normalize()) &&
                    file.toString().endsWith(".go") && Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
                    "Invalid source path in GBL overlay: $file"
                }
                val copy = Base64.getDecoder().decode(encoded.asString).toString(Charsets.UTF_8)
                val generated = cache.resolve("scope-${hash(copy)}.go")
                val separator = "\n// gbl:launch-helpers\n"
                val at = copy.lastIndexOf(separator)
                publishFile(generated, if (at < 0) copy else debugLocation(copy, at + separator.length))
                mapping[file.toString()] = generated.toString()
            }
        }
        if (routes.isNotEmpty()) {
            val generated = cache.resolve("routes-${hash(routes)}.go")
            publishFile(generated, debugLocation(routes, 0))
            mapping[target.toString()] = generated.toString()
        }
        publishFile(manifest, Gson().toJson(mapOf("Replace" to mapping)))
    }

    // Keep breakpoints in the original application files. Only generated
    // frames should lead the debugger into the immutable overlay cache.
    private fun debugLocation(source: String, at: Int): String {
        val code = source.substring(at)
        val path = cache.resolve("generated-${hash(code)}.go")
        publishFile(path, code)
        val file = path.toAbsolutePath().toString().replace('\\', '/')
        return source.substring(0, at) + "//line $file:1:1\n" + code
    }

    private fun publishFile(path: Path, content: String) {
        if (Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) && Files.readString(path) == content) return
        val staged = Files.createTempFile(cache, "gbl-", ".tmp")
        try {
            Files.writeString(staged, content)
            Files.move(staged, path, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } finally {
            Files.deleteIfExists(staged)
        }
    }

    private fun hash(text: String) = MessageDigest.getInstance("SHA-256").digest(text.toByteArray())
        .joinToString("") { "%02x".format(it) }
}
