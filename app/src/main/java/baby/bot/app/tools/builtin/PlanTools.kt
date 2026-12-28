package baby.bot.app.tools.builtin

import android.content.Context
import baby.bot.app.managers.StateManager
import baby.bot.app.model.PlanStep
import baby.bot.app.model.PlanStepStatus
import baby.bot.app.tools.Tool
import baby.bot.app.tools.schema
import baby.bot.app.tools.stringArg
import com.google.gson.JsonArray
import com.google.gson.JsonObject

/**
 * Marker interface for plan-related tools. The dispatcher in ModelManager
 * checks this to decide whether to suppress the chat tool-bubble rendering
 * (we don't want the chat polluted with `🔧 update_plan_step(2, done)`
 * lines for every step the model ticks off). Real tool calls (open_app,
 * tap, type_text, etc.) still render normally.
 *
 * Why an interface rather than a name-list: future planner tools (e.g.
 * a recall_plan or replan tool if we ever add them) get silent-handling
 * automatically without having to remember to add their name to a set
 * somewhere.
 */
interface SilentTool

/**
 * make_plan - the entry point of the planner.
 *
 * The model calls this once near the start of a turn for any task that
 * needs 3 or more tool actions to complete. It writes down the steps
 * in plain English; the StateManager stores them; the tool result text
 * tells the model "here's your plan, step 1 is in_progress, do that
 * first". The plan content is then visible in the model's tool-result
 * history every time it reasons about its next move.
 *
 * Why "3+ steps" enforced here rather than just guidance in prompt:
 * small Ollama models sometimes call make_plan with one step ("send the
 * email") which is overhead with no benefit. Returning an error teaches
 * the model not to bother for trivial tasks.
 */
class MakePlanTool : Tool, SilentTool {
    override val name = "make_plan"
    override val description =
        "Create a step-by-step plan for the current task. Use BEFORE doing the work, " +
        "for any task needing 3+ tool actions (sending email through an app, " +
        "navigating multiple screens, etc.). Pass a list of steps in plain English. " +
        "After this returns, do step 1, then call update_plan_step. Don't stop until " +
        "every step is marked done."

    override val parameters: JsonObject = schema {
        // Steps come as a JSON array of strings. The schema-builder doesn't
        // have a typed array helper, so we describe it via the string-param
        // shape and accept the raw JsonArray in execute().
        // (Kept the description on the steps param explicit so the model
        // knows it's an array-of-strings even though Tool's mini-schema
        // builder can't express that natively.)
        stringParam(
            "steps",
            "JSON array of step descriptions, e.g. " +
                "[\"Open Gmail\", \"Tap compose\", \"Type recipient\", \"Type body\", \"Tap send\"]. " +
                "Minimum 3 steps. Each step is a short plain-English description.",
            required = true
        )
    }

    override suspend fun execute(ctx: Context, args: JsonObject): String {
        // Replan-addiction guard: if there's already an active plan (with
        // pending or in_progress steps), do NOT let the model rebuild it.
        // The original failure mode (logged) was: model calls make_plan,
        // doesn't execute, calls make_plan again, doesn't execute, etc -
        // 7 plans in 19 rounds and zero progress. A strict refusal here
        // breaks the loop and forces the model to start executing.
        //
        // Allowed cases (we DON'T block):
        //   - No plan yet (first call of the turn)
        //   - All existing steps are 'done' (rare but legitimate - a plan
        //     completed and the model is starting a follow-up sub-task in
        //     the same turn; let the new plan replace the old one)
        //   - All existing steps are 'failed' (the previous plan died,
        //     a fresh plan is the right move)
        val existing = StateManager.plan.value
        val hasLiveSteps = existing.any {
            it.status == PlanStepStatus.PENDING || it.status == PlanStepStatus.IN_PROGRESS
        }
        if (hasLiveSteps) {
            // Find the IN_PROGRESS step (or first PENDING if none) so we can
            // call out the literal next action the model should take.
            val inProgress = existing.firstOrNull { it.status == PlanStepStatus.IN_PROGRESS }
            val nextStep = inProgress ?: existing.firstOrNull { it.status == PlanStepStatus.PENDING }
            val nextStepIdx = existing.indexOf(nextStep) + 1

            return buildString {
                append("STOP. A plan already exists for this turn. ")
                append("make_plan is BLOCKED. Calling it again will fail again. ")
                append("Your next tool call MUST be one of: ")
                append("read_screen, tap, type_text, scroll, open_app, update_plan_step. ")
                append("Do NOT call make_plan.\n\n")
                append("Current plan:\n")
                existing.forEachIndexed { idx, step ->
                    append(idx + 1)
                    append(". [")
                    append(step.status.name)
                    append("] ")
                    append(step.text)
                    append('\n')
                }
                if (nextStep != null) {
                    append("\nDo step $nextStepIdx now: \"${nextStep.text}\". ")
                    append("If you finished a previous step, call update_plan_step ")
                    append("first to mark it done.")
                }
            }
        }

        // Steps may arrive either as a real JSON array (well-behaved model)
        // or as a string containing a JSON array (some Ollama models always
        // send tool args as strings). Handle both.
        val rawSteps = args.get("steps")
        val stepStrings: List<String> = when {
            rawSteps == null -> {
                return "ERROR: missing required 'steps' argument."
            }
            rawSteps.isJsonArray -> {
                rawSteps.asJsonArray.mapNotNull { it.takeIf { e -> e.isJsonPrimitive }?.asString }
            }
            rawSteps.isJsonPrimitive -> {
                // String form: try parsing it as JSON. If that fails, fall
                // back to splitting on newlines (some models emit the steps
                // as a numbered list inside a string).
                val str = rawSteps.asString
                runCatching {
                    com.google.gson.JsonParser.parseString(str).asJsonArray
                        .mapNotNull { it.takeIf { e -> e.isJsonPrimitive }?.asString }
                }.getOrElse {
                    str.lines()
                        .map { it.trim().removePrefix("-").removePrefix("*").trim() }
                        .map { it.replace(Regex("^\\d+[.)]\\s*"), "") }
                        .filter { it.isNotBlank() }
                }
            }
            else -> {
                return "ERROR: 'steps' must be a JSON array of strings."
            }
        }

        if (stepStrings.size < 3) {
            // Hard floor enforced here, not just in prompt. A 1-2 step task
            // doesn't need a plan - the model should just do the actions
            // directly. Returning an error rather than silently allowing it
            // gives the model a clear teaching signal it can recover from
            // ("ah, just do the action, no plan needed").
            return "ERROR: a plan needs at least 3 steps. For 1-2 step tasks, " +
                "just do the actions directly without calling make_plan."
        }

        // Build the plan: first step starts in_progress, rest are pending.
        // We don't keep the model waiting on a separate "start step 1" call -
        // emitting the plan IS the start.
        val plan = buildList<PlanStep> {
            stepStrings.forEachIndexed { idx, text ->
                add(PlanStep(
                    text = text,
                    status = if (idx == 0) PlanStepStatus.IN_PROGRESS else PlanStepStatus.PENDING
                ))
            }
        }
        StateManager.setPlan(plan)

        return formatPlanForModel(plan, headline = "Plan saved (${plan.size} steps).")
    }
}

/**
 * update_plan_step - mark progress on a step.
 *
 * Step number is 1-indexed (matches how the model emitted it: "step 1 is X").
 * Status is one of: in_progress, done, failed.
 *
 * On done: the next pending step (if any) auto-promotes to in_progress so
 * the model doesn't need a separate "start step N" call.
 * On failed: nothing else auto-changes - the model decides whether to retry,
 * skip, or emit a fresh plan via make_plan.
 */
class UpdatePlanStepTool : Tool, SilentTool {
    override val name = "update_plan_step"
    override val description =
        "Mark progress on a plan step. Call after EACH tool action you finish. " +
        "step is the 1-indexed step number. status is one of: in_progress, done, failed. " +
        "Use 'done' once you've completed the step's intent. Use 'failed' only when you " +
        "genuinely cannot complete a step (e.g. an app isn't installed)."

    override val parameters: JsonObject = schema {
        stringParam("step", "Step number, 1-indexed (e.g. \"1\", \"2\", \"3\")", required = true)
        stringParam("status", "One of: in_progress, done, failed", required = true)
    }

    override suspend fun execute(ctx: Context, args: JsonObject): String {
        val stepArg = args.stringArg("step")
            ?: return "ERROR: missing required 'step' argument."
        val statusArg = args.stringArg("status")?.lowercase()?.trim()
            ?: return "ERROR: missing required 'status' argument."

        val stepIdx1 = stepArg.trim().toIntOrNull()
            ?: return "ERROR: 'step' must be a number (got '$stepArg')."

        val newStatus = when (statusArg) {
            "in_progress", "in-progress", "inprogress" -> PlanStepStatus.IN_PROGRESS
            "done", "complete", "completed" -> PlanStepStatus.DONE
            "failed", "fail", "error" -> PlanStepStatus.FAILED
            "pending" ->
                // Permitted spelling but disallowed semantics: steps don't
                // go backwards. Accept the call but reject the operation
                // with a hint, rather than silently ignoring.
                return "ERROR: cannot move a step back to pending. If you need to redo, " +
                    "call make_plan with a fresh plan."
            else ->
                return "ERROR: 'status' must be one of: in_progress, done, failed (got '$statusArg')."
        }

        val current = StateManager.plan.value
        if (current.isEmpty()) {
            return "ERROR: no active plan. Call make_plan first."
        }
        if (stepIdx1 < 1 || stepIdx1 > current.size) {
            return "ERROR: step $stepIdx1 is out of range. Plan has ${current.size} steps."
        }

        val stepIdx0 = stepIdx1 - 1
        val updated = current.toMutableList()

        // Self-heal stuck IN_PROGRESS steps. The model is unreliable about
        // marking steps DONE - it frequently flips the NEXT step to in_progress
        // while leaving the previous step stuck at IN_PROGRESS (and a malformed
        // batched call can drop a 'done' update entirely). Since the planner
        // only ever moves FORWARD, starting step N is proof that every earlier
        // step's work is already finished (its file is on disk). Without this,
        // nextStep (which prefers the first IN_PROGRESS step) keeps pointing
        // back at an already-built early step, so the model re-runs create_file
        // and overwrites a good file with different content (the config.yaml
        // written-twice bug). Promote any earlier IN_PROGRESS step to DONE.
        if (newStatus == PlanStepStatus.IN_PROGRESS) {
            for (i in 0 until stepIdx0) {
                if (updated[i].status == PlanStepStatus.IN_PROGRESS) {
                    updated[i] = updated[i].copy(status = PlanStepStatus.DONE)
                }
            }
        }

        updated[stepIdx0] = updated[stepIdx0].copy(status = newStatus)

        // Auto-promote: if this step just completed, kick the next pending
        // step into in_progress so the model has an obvious "what's next"
        // signal in the tool result.
        if (newStatus == PlanStepStatus.DONE) {
            val nextPendingIdx = updated.indexOfFirst { it.status == PlanStepStatus.PENDING }
            if (nextPendingIdx >= 0) {
                updated[nextPendingIdx] = updated[nextPendingIdx].copy(
                    status = PlanStepStatus.IN_PROGRESS
                )
            }
        }

        StateManager.setPlan(updated)

        // Build the headline. If everything's done, say so unambiguously -
        // that's the model's signal to stop calling tools and produce a
        // final reply to the user.
        val headline = when {
            updated.all { it.status == PlanStepStatus.DONE } ->
                "All ${updated.size} steps complete. Plan finished - send your final reply to the user now."
            updated.any { it.status == PlanStepStatus.FAILED } && newStatus == PlanStepStatus.FAILED -> {
                "Step $stepIdx1 marked failed. Decide: retry, skip, or call make_plan with a revised plan."
            }
            else -> "Step $stepIdx1 marked ${statusArg}."
        }
        return formatPlanForModel(updated, headline = headline)
    }
}

/**
 * Render the plan in a compact, model-friendly form. This text is what the
 * model SEES on every tool-result that comes back from a plan tool, so it
 * IS the next-action prompt - keep it scannable.
 *
 * Format example:
 *   Plan saved (5 steps).
 *   1. [DONE] Open Gmail
 *   2. [IN_PROGRESS] Tap compose button
 *   3. [PENDING] Type recipient
 *   4. [PENDING] Type body
 *   5. [PENDING] Tap send
 */
private fun formatPlanForModel(plan: List<PlanStep>, headline: String): String {
    return buildString {
        append(headline)
        append('\n')
        plan.forEachIndexed { idx, step ->
            append(idx + 1)
            append(". [")
            append(step.status.name)
            append("] ")
            append(step.text)
            append('\n')
        }
    }.trimEnd()
}
