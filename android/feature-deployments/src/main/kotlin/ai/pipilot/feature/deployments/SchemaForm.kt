package ai.pipilot.feature.deployments

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull

/** One form field derived from the template's JSON Schema (draft 2020-12 subset used by the agent). */
data class FieldSpec(
    val key: String,
    val type: String, // string | integer | number | boolean | enum
    val required: Boolean,
    val default: String?,
    val description: String?,
    val pattern: String? = null,
    val minLength: Int? = null,
    val maxLength: Int? = null,
    val minimum: Double? = null,
    val maximum: Double? = null,
    val options: List<String> = emptyList(),
    /** `const: true` booleans (e.g. accepting a licence) must be ticked. */
    val mustBeTrue: Boolean = false,
) {
    val label: String get() = LABELS[key] ?: key.replace(Regex("([a-z])([A-Z])"), "$1 $2").replaceFirstChar { it.uppercase() }

    companion object {
        private val LABELS = mapOf("memoryMb" to "Memory (MiB)", "acceptEula" to "Accept the Minecraft EULA", "cpus" to "CPU cores", "maxPlayers" to "Max players")
    }
}

private fun JsonElement?.prim(): JsonPrimitive? = this as? JsonPrimitive

/** Turns the template parameter schema into ordered form fields. */
fun parseSchema(schema: JsonObject): List<FieldSpec> {
    val props = schema["properties"] as? JsonObject ?: return emptyList()
    val required = (schema["required"] as? JsonArray)?.mapNotNull { it.prim()?.content }?.toSet() ?: emptySet()
    return props.mapNotNull { (key, el) ->
        val p = el as? JsonObject ?: return@mapNotNull null
        val enum = (p["enum"] as? JsonArray)?.mapNotNull { it.prim()?.content }
        val type = when {
            enum != null -> "enum"
            else -> p["type"].prim()?.content ?: "string"
        }
        FieldSpec(
            key = key, type = type, required = key in required,
            default = p["default"].prim()?.content,
            description = p["description"].prim()?.content,
            pattern = p["pattern"].prim()?.content,
            minLength = p["minLength"].prim()?.content?.toIntOrNull(),
            maxLength = p["maxLength"].prim()?.content?.toIntOrNull(),
            minimum = p["minimum"].prim()?.doubleOrNull,
            maximum = p["maximum"].prim()?.doubleOrNull,
            options = enum ?: emptyList(),
            mustBeTrue = type == "boolean" && p["const"].prim()?.booleanOrNull == true,
        )
    }
}

/** Initial raw form values: defaults, or empty. */
fun initialValues(fields: List<FieldSpec>): Map<String, String> = fields.associate { f ->
    f.key to (f.default ?: if (f.type == "boolean") "false" else if (f.type == "enum") f.options.firstOrNull() ?: "" else "")
}

/** Returns an error message for one raw value, or null when valid. Mirrors the agent's validation. */
fun validateField(f: FieldSpec, raw: String): String? {
    val v = raw.trim()
    if (v.isEmpty()) return if (f.required && f.default == null) "Required" else null
    return when (f.type) {
        "integer" -> {
            val n = v.toLongOrNull() ?: return "Whole number required"
            rangeError(f, n.toDouble())
        }
        "number" -> {
            val n = v.toDoubleOrNull() ?: return "Number required"
            rangeError(f, n)
        }
        "boolean" -> if (f.mustBeTrue && v != "true") "Must be accepted" else null
        "enum" -> if (v !in f.options) "Choose one of ${f.options.joinToString()}" else null
        else -> when {
            f.minLength != null && v.length < f.minLength -> "At least ${f.minLength} characters"
            f.maxLength != null && v.length > f.maxLength -> "At most ${f.maxLength} characters"
            f.pattern != null && !Regex(f.pattern).containsMatchIn(v) -> patternHint(f)
            else -> null
        }
    }
}

private fun rangeError(f: FieldSpec, n: Double): String? = when {
    f.minimum != null && n < f.minimum -> "Minimum ${fmt(f.minimum)}"
    f.maximum != null && n > f.maximum -> "Maximum ${fmt(f.maximum)}"
    else -> null
}

private fun fmt(d: Double) = if (d == Math.floor(d)) d.toLong().toString() else d.toString()

private fun patternHint(f: FieldSpec) = when (f.pattern) {
    "^[a-z][a-z0-9-]{1,30}$" -> "Lowercase letters, digits and dashes; starts with a letter (2–31 chars)"
    "^\\d+\\.\\d+\\.\\d+$" -> "Exact version like 1.22.3"
    else -> "Invalid format"
}

fun validateAll(fields: List<FieldSpec>, values: Map<String, String>): Map<String, String> =
    fields.mapNotNull { f -> validateField(f, values[f.key].orEmpty())?.let { f.key to it } }.toMap()

/** Builds typed params, omitting empty optional values so the agent applies its defaults. */
fun buildParams(fields: List<FieldSpec>, values: Map<String, String>): JsonObject = buildJsonObject {
    for (f in fields) {
        val v = values[f.key]?.trim().orEmpty()
        if (v.isEmpty()) continue
        val el: JsonElement = when (f.type) {
            "integer" -> JsonPrimitive(v.toLong())
            "number" -> JsonPrimitive(v.toDouble())
            "boolean" -> JsonPrimitive(v == "true")
            else -> JsonPrimitive(v)
        }
        put(f.key, el)
    }
}

/** Reads a value back out of a manifest/params object for display. */
fun JsonObject.display(key: String): String? = (this[key] as? JsonPrimitive)?.let { p -> p.longOrNull?.toString() ?: p.content }

@Suppress("unused")
private fun JsonElement.asText() = jsonPrimitive.content
