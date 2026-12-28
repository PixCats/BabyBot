package baby.bot.app.tools

import android.content.Context
import com.google.gson.JsonObject

/**
 * A tool BabyBot can call. Each tool is a single function with:
 *  - a machine name (used in the LLM's function call)
 *  - a human description (helps the LLM decide when to call it)
 *  - a parameter schema (JSON Schema fragment for the LLM)
 *  - an execute() that actually does the work
 */
interface Tool {
    val name: String
    val description: String
    val parameters: JsonObject
    val requiresConfirmation: Boolean get() = false
    fun confirmationPreview(args: JsonObject): String = "$name(${args})"
    suspend fun execute(ctx: Context, args: JsonObject): String
}

/** A tool that can also give the model pictures to look at. */
interface SeeingTool : Tool {
    class Answer(val text: String, val pictures: List<String> = emptyList(), val note: String = "", val stay: Boolean = false)
    suspend fun answer(ctx: Context, args: JsonObject): Answer
    override suspend fun execute(ctx: Context, args: JsonObject): String = answer(ctx, args).text
}
