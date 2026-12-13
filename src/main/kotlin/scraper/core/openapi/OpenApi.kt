package scraper.core.openapi

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.longOrNull
import org.snakeyaml.engine.v2.api.Load
import org.snakeyaml.engine.v2.api.LoadSettings

data class OperationDoc(val id: String, val path: String, val method: String, val text: String)

/** OpenAPI operation → document and schema → text (openapi-indexing: Operation documents, Schema text). */
object OpenApi {
    val METHODS = listOf("get", "post", "put", "patch", "delete")
    private const val MAX_DEPTH = 4

    fun isSpec(el: JsonElement?): Boolean =
        el is JsonObject && "paths" in el && ("openapi" in el || "swagger" in el)

    /** Specs found in fenced code blocks, and the text with those blocks removed (openapi-indexing: Embedded spec detection). */
    data class Embedded(val specs: List<JsonObject>, val remainder: String)

    private val FENCE = Regex("^ {0,3}(`{3,}|~{3,})")

    fun extractEmbedded(text: String): Embedded {
        if (!(text.contains("openapi") || text.contains("swagger")) || !text.contains("paths")) return Embedded(emptyList(), text)
        val lines = text.lines()
        val keep = StringBuilder()
        val specs = mutableListOf<JsonObject>()
        var i = 0
        while (i < lines.size) {
            val open = FENCE.find(lines[i])
            if (open == null) { keep.append(lines[i]).append('\n'); i++; continue }
            val fence = open.groupValues[1]
            // Closing fence: same character (` or ~, not regex-special), at least as long, nothing else on the line.
            val close = Regex("^ {0,3}${fence[0]}{${fence.length},}\\s*$")
            var j = i + 1
            while (j < lines.size && !close.matches(lines[j])) j++
            val body = lines.subList(i + 1, minOf(j, lines.size)).joinToString("\n")
            val spec = parseSpecText(body)
            if (spec != null) specs += spec
            else lines.subList(i, minOf(j + 1, lines.size)).forEach { keep.append(it).append('\n') }
            i = j + 1
        }
        return Embedded(specs, keep.toString().trimEnd())
    }

    private fun parseSpecText(body: String): JsonObject? {
        if (!(body.contains("openapi") || body.contains("swagger")) || !body.contains("paths")) return null
        val el = runCatching { kotlinx.serialization.json.Json.parseToJsonElement(body) }.getOrNull()
            ?: runCatching { yamlToJson(body) }.getOrNull()
        // A spec without operations (e.g. a schema-only document) stays in the text: removing it would lose its content.
        return (el as? JsonObject)?.takeIf { isSpec(it) && operations(it, "").isNotEmpty() }
    }

    fun operations(spec: JsonObject, sourceUrl: String, fallbackTitle: String? = null): List<OperationDoc> {
        val paths = spec["paths"] as? JsonObject ?: return emptyList()
        val title = spec.obj("info")?.str("title")?.takeIf { it.isNotBlank() } ?: fallbackTitle ?: ""
        val out = mutableListOf<OperationDoc>()
        for ((path, item) in paths) {
            val itemObj = item as? JsonObject ?: continue
            for (method in METHODS) {
                val op = itemObj[method] as? JsonObject ?: continue
                val opId = op.str("operationId")
                val id = if (!opId.isNullOrEmpty()) "$sourceUrl::$opId" else "$sourceUrl::${method}_$path"
                out += OperationDoc(id, path, method, operationText(spec, title, path, method, op, itemObj))
            }
        }
        return out
    }

    private fun operationText(
        spec: JsonObject, title: String, path: String, method: String, op: JsonObject, item: JsonObject,
    ): String {
        val lines = mutableListOf("# ${method.uppercase()} $path", "**API:** $title")
        val tags = (op["tags"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }.orEmpty()
        if (tags.isNotEmpty()) lines += "**Tags:** ${tags.joinToString(", ")}"
        op.str("summary")?.takeIf { it.isNotBlank() }?.let { lines += "**Summary:** $it" }
        op.str("description")?.takeIf { it.isNotBlank() }?.let { lines += it }
        val params = ((item["parameters"] as? JsonArray).orEmpty() + (op["parameters"] as? JsonArray).orEmpty())
            .mapNotNull { resolve(spec, it) as? JsonObject }
        if (params.isNotEmpty()) {
            lines += "**Parameters:**"
            for (p in params) {
                val desc = p.str("description")?.takeIf { it.isNotBlank() }
                lines += "- ${p.str("name") ?: ""} (${p.str("in") ?: ""})" + (desc?.let { ": $it" } ?: "")
            }
        }
        (resolve(spec, op["requestBody"]) as? JsonObject)?.let { body ->
            contentSchema(body)?.let { lines += "**Request Body:**"; lines += schemaText(spec, it) }
        }
        (op["responses"] as? JsonObject)?.entries
            ?.filter { it.key.length == 3 && it.key.startsWith("2") }
            ?.firstNotNullOfOrNull { (_, r) -> (resolve(spec, r) as? JsonObject)?.let { contentSchema(it) } }
            ?.let { lines += "**Response:**"; lines += schemaText(spec, it) }
        return lines.filter { it.isNotEmpty() }.joinToString("\n")
    }

    private fun contentSchema(obj: JsonObject): JsonElement? {
        val content = obj["content"] as? JsonObject
        if (content != null) {
            return content.values.firstNotNullOfOrNull { (it as? JsonObject)?.get("schema") }
        }
        return obj["schema"] // Swagger 2 style
    }

    private fun resolve(spec: JsonObject, el: JsonElement?): JsonElement? {
        val obj = el as? JsonObject ?: return el
        val ref = obj.str("\$ref") ?: return obj
        if (!ref.startsWith("#/")) return obj
        var cur: JsonElement? = spec
        for (seg in ref.removePrefix("#/").split("/")) cur = (cur as? JsonObject)?.get(seg.replace("~1", "/").replace("~0", "~"))
        return cur ?: obj
    }

    /** Renders a schema as an indented property list. */
    fun schemaText(spec: JsonObject, schema: JsonElement): String {
        val lines = mutableListOf<String>()
        render(spec, schema, 0, lines, mutableSetOf())
        if (lines.isEmpty()) lines += typeOf(spec, schema)
        return lines.joinToString("\n")
    }

    private fun refName(el: JsonElement?): String? =
        (el as? JsonObject)?.str("\$ref")?.takeIf { it.startsWith("#/components/schemas/") }
            ?.removePrefix("#/components/schemas/")

    private fun resolveSchema(spec: JsonObject, el: JsonElement?): JsonObject? {
        val name = refName(el) ?: return el as? JsonObject
        return spec.obj("components")?.obj("schemas")?.get(name) as? JsonObject
    }

    private fun render(spec: JsonObject, el: JsonElement, depth: Int, lines: MutableList<String>, visited: MutableSet<Any>) {
        if (depth >= MAX_DEPTH) return
        val ref = refName(el)
        val key: Any = ref ?: el
        if (key in visited) return
        visited += key
        try {
            val schema = resolveSchema(spec, el) ?: return
            for (combo in listOf("allOf", "anyOf", "oneOf")) {
                (schema[combo] as? JsonArray)?.forEach { render(spec, it, depth, lines, visited) }
            }
            val required = (schema["required"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }?.toSet().orEmpty()
            (schema["properties"] as? JsonObject)?.forEach { (name, prop) ->
                val resolved = resolveSchema(spec, prop)
                val desc = resolved?.str("description")?.takeIf { it.isNotBlank() }
                lines += "  ".repeat(depth) + "- $name${if (name in required) "*" else ""} (${typeOf(spec, prop)})" +
                    (desc?.let { ": $it" } ?: "")
                if (resolved != null) {
                    val nested = if (resolved.str("type") == "array") resolved["items"] else prop
                    if (nested != null && hasStructure(spec, nested)) render(spec, nested, depth + 1, lines, visited)
                }
            }
            if (schema.str("type") == "array" && schema["properties"] == null) {
                schema["items"]?.let { render(spec, it, depth, lines, visited) }
            }
        } finally {
            visited -= key
        }
    }

    private fun hasStructure(spec: JsonObject, el: JsonElement): Boolean {
        val s = resolveSchema(spec, el) ?: return false
        return "properties" in s || "allOf" in s || "anyOf" in s || "oneOf" in s ||
            (s.str("type") == "array" && s["items"]?.let { hasStructure(spec, it) } == true)
    }

    private fun typeOf(spec: JsonObject, el: JsonElement, guard: Int = 0): String {
        refName(el)?.let { name ->
            val target = resolveSchema(spec, el)
            return target?.str("type")?.takeIf { it != "object" } ?: name
        }
        val s = el as? JsonObject ?: return "any"
        val type = s.str("type")
        return when {
            type == "array" -> "array[${s["items"]?.takeIf { guard < MAX_DEPTH }?.let { typeOf(spec, it, guard + 1) } ?: "any"}]"
            type != null -> type
            "properties" in s -> "object"
            else -> listOf("allOf", "anyOf", "oneOf").firstNotNullOfOrNull { c ->
                (s[c] as? JsonArray)?.firstOrNull()?.let { typeOf(spec, it, guard + 1) }
            } ?: "any"
        }
    }

    private fun JsonObject.str(key: String): String? = (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content
    private fun JsonObject.obj(key: String): JsonObject? = this[key] as? JsonObject

    /** Parses YAML text into a JSON element tree. */
    fun yamlToJson(text: String): JsonElement {
        val load = Load(LoadSettings.builder().setAllowDuplicateKeys(true).build())
        return toJson(load.loadFromString(text))
    }

    private fun toJson(v: Any?): JsonElement = when (v) {
        null -> JsonNull
        is Map<*, *> -> JsonObject(v.entries.associate { (k, x) -> k.toString() to toJson(x) })
        is List<*> -> JsonArray(v.map { toJson(it) })
        is Boolean -> JsonPrimitive(v)
        is Number -> JsonPrimitive(v)
        is String -> JsonPrimitive(v)
        else -> JsonPrimitive(v.toString())
    }

    @Suppress("unused")
    private fun JsonPrimitive.anyContent(): Any? = booleanOrNull ?: longOrNull ?: doubleOrNull ?: contentOrNull
}
