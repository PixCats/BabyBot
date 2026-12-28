package baby.bot.app.tools

import com.google.gson.JsonArray
import com.google.gson.JsonObject

class SchemaBuilder {
    private val properties = JsonObject()
    private val required = JsonArray()

    fun stringParam(name: String, description: String, required: Boolean = false) {
        val obj = JsonObject().apply {
            addProperty("type", "string")
            addProperty("description", description)
        }
        properties.add(name, obj)
        if (required) this.required.add(name)
    }

    fun intParam(name: String, description: String, required: Boolean = false) {
        val obj = JsonObject().apply {
            addProperty("type", "integer")
            addProperty("description", description)
        }
        properties.add(name, obj)
        if (required) this.required.add(name)
    }

    fun doubleParam(name: String, description: String, required: Boolean = false) {
        val obj = JsonObject().apply {
            addProperty("type", "number")
            addProperty("description", description)
        }
        properties.add(name, obj)
        if (required) this.required.add(name)
    }

    /**
     * Array parameter, items typed as string. Used by tools like
     * research_topic that take a list of sub-questions.
     */
    fun arrayParam(name: String, description: String, required: Boolean = false) {
        val obj = JsonObject().apply {
            addProperty("type", "array")
            addProperty("description", description)
            add("items", JsonObject().apply { addProperty("type", "string") })
        }
        properties.add(name, obj)
        if (required) this.required.add(name)
    }

    fun build(): JsonObject = JsonObject().apply {
        addProperty("type", "object")
        add("properties", properties)
        if (required.size() > 0) add("required", required)
    }
}

fun schema(block: SchemaBuilder.() -> Unit): JsonObject {
    val builder = SchemaBuilder()
    builder.block()
    return builder.build()
}

fun JsonObject.stringArg(key: String): String? =
    if (has(key) && !get(key).isJsonNull) get(key).asString else null

fun JsonObject.intArg(key: String): Int? =
    if (has(key) && !get(key).isJsonNull) {
        try { get(key).asInt } catch (_: Exception) { null }
    } else null

fun JsonObject.doubleArg(key: String): Double? =
    if (has(key) && !get(key).isJsonNull) {
        try { get(key).asDouble } catch (_: Exception) { null }
    } else null
