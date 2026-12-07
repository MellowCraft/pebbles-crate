package tech.sethi.pebbles.crates.config

import com.google.gson.Gson
import com.google.gson.GsonBuilder
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import org.slf4j.LoggerFactory
import java.io.File

/**
 * The text of the in-game editor, in `config/pebbles-crate/editor.json`.
 *
 * The English line is its own key: the file maps it to whatever the admin wants shown instead, and
 * a line that is missing or left blank stays English. `{0}`, `{1}`... stand for the values the
 * editor fills in. The build bundles the list of every line the editor has, so the file is written
 * complete and topped up when a version adds lines.
 */
object EditorLang {
    private val logger = LoggerFactory.getLogger("pebbles-crates")
    private val gson: Gson = GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create()
    private val file = File("config/pebbles-crate/editor.json")
    private val placeholder = Regex("\\{(\\d+)}")

    @Volatile
    private var translations: Map<String, String> = emptyMap()

    fun reload() {
        val read = read()
        translations = read ?: emptyMap()
        // A file that does not parse is left for the admin to fix: rewriting it would wipe their translations
        if (read == null) return

        val complete = LinkedHashMap(read)
        for (template in bundled()) complete.putIfAbsent(template, template)

        val json = gson.toJson(complete)
        try {
            if (file.exists() && file.readText().trim() == json.trim()) return
            file.parentFile?.mkdirs()
            file.writeText(json)
        } catch (e: Exception) {
            logger.warn("[Pebbles-Crates] Could not write editor.json: ${e.message}")
        }
    }

    /** The configured line for an English [template], with `{n}` replaced by `args[n]`. */
    fun t(template: String, vararg args: Any?): String {
        val text = translations[template]?.takeUnless { it.isBlank() } ?: template
        if (args.isEmpty()) return text
        // One pass, so a value that itself contains {1} is not filled in a second time
        return placeholder.replace(text) { match ->
            match.groupValues[1].toIntOrNull()?.takeIf { it < args.size }?.let { args[it].toString() } ?: match.value
        }
    }

    /** What the file holds; empty when there is none, null when it cannot be read as translations. */
    private fun read(): Map<String, String>? {
        if (!file.exists()) return emptyMap()

        val root = try {
            JsonParser.parseString(file.readText()) as? JsonObject
        } catch (e: Exception) {
            logger.warn("[Pebbles-Crates] editor.json is not valid JSON, using the English editor text: ${e.message}")
            return null
        }
        if (root == null) {
            logger.warn("[Pebbles-Crates] editor.json is not a JSON object, using the English editor text")
            return null
        }

        val parsed = LinkedHashMap<String, String>()
        for ((key, element) in root.entrySet()) {
            if (element.isJsonPrimitive) parsed[key] = element.asString
            else logger.warn("[Pebbles-Crates] editor.json: '$key' is not text, ignoring it")
        }
        return parsed
    }

    /** Every template the editor uses, as the build's generateEditorLang task collected them. */
    private fun bundled(): List<String> = try {
        EditorLang::class.java.getResourceAsStream("/pebbles-crates-editor-lang.json")?.use { stream ->
            JsonParser.parseString(stream.reader(Charsets.UTF_8).readText()).asJsonArray.map { it.asString }
        } ?: emptyList()
    } catch (e: Exception) {
        logger.warn("[Pebbles-Crates] Could not read the bundled editor text list: ${e.message}")
        emptyList()
    }
}

fun t(template: String, vararg args: Any?): String = EditorLang.t(template, *args)
