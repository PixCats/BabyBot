package baby.bot.app.model

/**
 * Status of a single step in a plan. Models a tiny finite state machine:
 *
 *   PENDING ──> IN_PROGRESS ──> DONE
 *                    └─────────> FAILED
 *
 * Steps don't go backwards. If a plan needs to retry, the model emits a
 * fresh plan via make_plan rather than mutating an existing failed step.
 * Keeps the state simple and makes "what's next" trivially derivable -
 * the next step to work on is the first PENDING after the IN_PROGRESS one.
 */
enum class PlanStepStatus {
    PENDING,
    IN_PROGRESS,
    DONE,
    FAILED,
}

/**
 * One step in a plan emitted by the LLM via the make_plan tool.
 *
 * Steps are plain English strings ("Open Gmail", "Tap compose button",
 * "Type recipient") rather than structured action objects. Reasons:
 *  - The plan is a self-prompting commitment device for the model, not
 *    a machine-executable script. Real execution happens via real tool
 *    calls (open_app, tap, type_text) - the plan just describes intent.
 *  - Strings avoid having to invent and maintain a parallel mini-language
 *    that mirrors the actual tool surface. The model can describe a step
 *    however it phrases it most naturally for the task.
 *  - Keeps the prompt teaching the model dead simple.
 */
data class PlanStep(
    val text: String,
    val status: PlanStepStatus = PlanStepStatus.PENDING,
)
