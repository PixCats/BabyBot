package baby.bot.app.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import baby.bot.app.managers.StateManager
import baby.bot.app.model.PlanStep
import baby.bot.app.model.PlanStepStatus
import baby.bot.app.ui.theme.BabyBotAccent
import baby.bot.app.ui.theme.BabyBotBorder
import baby.bot.app.ui.theme.BabyBotCard
import baby.bot.app.ui.theme.BabyBotSubtext
import baby.bot.app.ui.theme.BabyBotText

/**
 * Optional debug surface for the planner. Renders the current plan as a
 * compact checklist with status indicators, only when:
 *   1. The Settings "Show plan execution" toggle is ON, AND
 *   2. There IS an active plan (non-empty list)
 *
 * Off by default - the whole point of the planner is that it's invisible
 * to the user during normal operation. This panel exists for debugging
 * cases where a multi-step task stops early and you want to see exactly
 * which step it died on.
 *
 * Style intentionally low-key: small text, muted card surface, sits inline
 * in the chat area. Doesn't compete with the chat or the bot's body.
 */
@Composable
fun PlanDebugPanel(modifier: Modifier = Modifier) {
    val showPlanDebug by StateManager.showPlanDebug.collectAsState()
    val plan by StateManager.plan.collectAsState()
    if (!showPlanDebug || plan.isEmpty()) return

    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 6.dp)
            .background(BabyBotCard, RoundedCornerShape(10.dp))
            .border(1.dp, BabyBotBorder, RoundedCornerShape(10.dp))
            .padding(horizontal = 12.dp, vertical = 10.dp)
    ) {
        Text(
            text = "Plan",
            color = BabyBotSubtext,
            fontSize = 11.sp,
            fontWeight = FontWeight.SemiBold
        )
        Spacer(Modifier.size(4.dp))
        plan.forEachIndexed { idx, step ->
            PlanStepRow(stepNum = idx + 1, step = step)
        }
    }
}

@Composable
private fun PlanStepRow(stepNum: Int, step: PlanStep) {
    Row(
        modifier = Modifier.padding(vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        // Status dot - colour and shape encode the state. Done = filled accent,
        // in_progress = pulsing accent (just an outlined ring for now, no
        // animation - the panel is debug, not a centrepiece), pending = empty
        // border, failed = red.
        Box(
            modifier = Modifier
                .size(10.dp)
                .background(
                    color = when (step.status) {
                        PlanStepStatus.DONE -> BabyBotAccent
                        PlanStepStatus.IN_PROGRESS -> BabyBotAccent.copy(alpha = 0.4f)
                        PlanStepStatus.FAILED -> Color(0xFFE57373)
                        PlanStepStatus.PENDING -> Color.Transparent
                    },
                    shape = CircleShape
                )
                .border(
                    width = 1.dp,
                    color = when (step.status) {
                        PlanStepStatus.PENDING -> BabyBotSubtext
                        PlanStepStatus.FAILED -> Color(0xFFE57373)
                        else -> BabyBotAccent
                    },
                    shape = CircleShape
                )
        )
        Spacer(Modifier.width(8.dp))
        Text(
            text = "$stepNum. ${step.text}",
            color = when (step.status) {
                PlanStepStatus.DONE -> BabyBotSubtext
                PlanStepStatus.FAILED -> Color(0xFFE57373)
                else -> BabyBotText
            },
            fontSize = 12.sp,
            textDecoration = when (step.status) {
                PlanStepStatus.DONE -> TextDecoration.LineThrough
                else -> TextDecoration.None
            }
        )
    }
}
