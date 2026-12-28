package baby.bot.app.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import baby.bot.app.email.EmailAccount
import baby.bot.app.email.EmailAccountManager
import baby.bot.app.email.EmailClientFactory
import baby.bot.app.email.EmailResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import baby.bot.app.ui.theme.BabyBotAccent
import baby.bot.app.ui.theme.BabyBotAccentDim
import baby.bot.app.ui.theme.BabyBotBorder
import baby.bot.app.ui.theme.BabyBotCard
import baby.bot.app.ui.theme.BabyBotSubtext
import baby.bot.app.ui.theme.BabyBotSurface
import baby.bot.app.ui.theme.BabyBotText

/**
 * Email accounts section shown inside SettingsScreen.
 *
 *  - One row per saved account, with active radio + edit + delete + test
 *  - "Add account" button under the list
 *  - Empty state when no accounts are configured
 *
 * Styled to match the rest of BabyBot's settings - BabyBotCard rows
 * with BabyBotBorder, BabyBotAccent for the active selection.
 */
@Composable
fun EmailAccountsSection() {
    val ctx = LocalContext.current
    LaunchedEffect(Unit) { EmailAccountManager.init(ctx) }

    val accounts by EmailAccountManager.accounts.collectAsState()
    val activeId by EmailAccountManager.activeAccountId.collectAsState()

    var editing by remember { mutableStateOf<EmailAccount?>(null) }
    var showAddDialog by remember { mutableStateOf(false) }
    var deleteCandidate by remember { mutableStateOf<EmailAccount?>(null) }
    var testCandidate by remember { mutableStateOf<EmailAccount?>(null) }

    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        if (accounts.isEmpty()) {
            EmptyAccountsCard()
        } else {
            accounts.forEach { account ->
                AccountRow(
                    account = account,
                    isActive = account.id == activeId,
                    onSelect = { EmailAccountManager.setActive(ctx, account.id) },
                    onEdit = { editing = account },
                    onDelete = { deleteCandidate = account },
                    onTest = { testCandidate = account },
                    onWatchToggle = { enabled ->
                        // One tap from Settings: persists AND reconciles
                        // the watch service immediately via addOrUpdate's
                        // ensureRunning hook - no dialog round-trip.
                        EmailAccountManager.addOrUpdate(
                            ctx, account.copy(imapWatchEnabled = enabled)
                        )
                    },
                )
            }
        }

        DialogButton(
            label = "+ Add email account",
            onClick = { showAddDialog = true },
            primary = false,
            modifier = Modifier.fillMaxWidth(),
        )
    }

    if (showAddDialog) {
        AddEmailAccountDialog(
            editing = null,
            onDismiss = { showAddDialog = false },
            onSave = { newAccount ->
                EmailAccountManager.addOrUpdate(ctx, newAccount)
                if (activeId == null) {
                    EmailAccountManager.setActive(ctx, newAccount.id)
                }
                showAddDialog = false
            },
        )
    }

    editing?.let { acc ->
        AddEmailAccountDialog(
            editing = acc,
            onDismiss = { editing = null },
            onSave = { updated ->
                EmailAccountManager.addOrUpdate(ctx, updated)
                editing = null
            },
        )
    }

    deleteCandidate?.let { acc ->
        DeleteConfirmDialog(
            account = acc,
            onDismiss = { deleteCandidate = null },
            onConfirm = {
                EmailAccountManager.delete(ctx, acc.id)
                deleteCandidate = null
            },
        )
    }

    testCandidate?.let { acc ->
        SendTestEmailDialog(
            account = acc,
            onDismiss = { testCandidate = null },
        )
    }
}

/**
 * One row showing a saved email account. The active account is shown
 * with a filled BabyBotAccent dot; inactive accounts get a hollow
 * BabyBotSubtext circle. Tapping anywhere on the row makes it active.
 */
@Composable
private fun AccountRow(
    account: EmailAccount,
    isActive: Boolean,
    onSelect: () -> Unit,
    onEdit: () -> Unit,
    onDelete: () -> Unit,
    onTest: () -> Unit,
    onWatchToggle: (Boolean) -> Unit,
) {
    val borderColor = if (isActive) BabyBotAccent else BabyBotBorder

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(BabyBotCard)
            .border(1.dp, borderColor, RoundedCornerShape(12.dp))
            .clickable { onSelect() }
            .padding(horizontal = 12.dp, vertical = 10.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            // Active/inactive dot
            Box(
                modifier = Modifier
                    .size(16.dp)
                    .clip(CircleShape)
                    .border(
                        width = 2.dp,
                        color = if (isActive) BabyBotAccent else BabyBotSubtext,
                        shape = CircleShape,
                    ),
                contentAlignment = Alignment.Center,
            ) {
                if (isActive) {
                    Box(
                        modifier = Modifier
                            .size(8.dp)
                            .clip(CircleShape)
                            .background(BabyBotAccent)
                    )
                }
            }

            // Account name + from-email
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(
                    text = account.name,
                    color = BabyBotText,
                    fontSize = 14.sp,
                    fontWeight = if (isActive) FontWeight.Medium else FontWeight.Normal,
                )
                Text(
                    text = account.fromEmail.ifBlank { account.smtpHost },
                    color = BabyBotSubtext,
                    fontSize = 11.sp,
                )
            }

            // Inbox-watch toggle - only meaningful when the account
            // can receive (IMAP host configured). Lives here so pausing
            // autonomy is one tap from Settings instead of Edit->scroll->
            // toggle->Save.
            if (account.imapHost.isNotBlank()) {
                Switch(
                    checked = account.imapWatchEnabled,
                    onCheckedChange = onWatchToggle,
                    colors = SwitchDefaults.colors(
                        checkedTrackColor = BabyBotAccent,
                    ),
                )
            }

            // Action buttons
            RowActionButton(label = "Test", onClick = onTest)
            RowActionButton(label = "Edit", onClick = onEdit)
            RowActionButton(label = "✕", onClick = onDelete, danger = true)
        }
    }
}

@Composable
private fun RowActionButton(
    label: String,
    onClick: () -> Unit,
    danger: Boolean = false,
) {
    val fg = if (danger) BabyBotSubtext else BabyBotAccent
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(8.dp))
            .clickable { onClick() }
            .padding(horizontal = 8.dp, vertical = 6.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            color = fg,
            fontSize = 12.sp,
            fontWeight = FontWeight.Medium,
        )
    }
}

@Composable
private fun EmptyAccountsCard() {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(BabyBotCard)
            .border(1.dp, BabyBotBorder, RoundedCornerShape(12.dp))
            .padding(16.dp)
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(
                text = "No email accounts yet",
                color = BabyBotText,
                fontSize = 14.sp,
                fontWeight = FontWeight.Medium,
            )
            Text(
                text = "Add an SMTP account so BabyBot can send branded HTML " +
                    "emails on your behalf. For Gmail, generate an App Password " +
                    "first - the regular account password will not work.",
                color = BabyBotSubtext,
                fontSize = 12.sp,
            )
        }
    }
}

/**
 * Delete confirmation dialog. Styled with the BabyBot accent bar +
 * BabyBotSurface background + DialogButton actions so it matches the
 * rest of the dialogs in the app.
 */
@Composable
private fun DeleteConfirmDialog(
    account: EmailAccount,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
) {
    Dialog(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(20.dp))
                .background(BabyBotSurface)
        ) {
            // Accent strip at the top - changes with theme
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(5.dp)
                    .background(BabyBotAccent)
            )
            Column(
                modifier = Modifier.padding(20.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text(
                    text = "Delete email account?",
                    color = BabyBotText,
                    fontSize = 18.sp,
                    fontWeight = FontWeight.Medium,
                )
                Text(
                    text = "This will remove \"${account.name}\" (${account.fromEmail}) " +
                        "from BabyBot. You can add it back later if you change your mind.",
                    color = BabyBotSubtext,
                    fontSize = 13.sp,
                )
                Spacer(modifier = Modifier.height(4.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    DialogButton(
                        label = "Cancel",
                        onClick = onDismiss,
                        primary = false,
                        modifier = Modifier.weight(1f),
                    )
                    DialogButton(
                        label = "Delete",
                        onClick = onConfirm,
                        primary = true,
                        modifier = Modifier.weight(1f),
                    )
                }
            }
        }
    }
}

/**
 * Test-send dialog. Sends a small branded HTML email to whichever
 * address the user types, using the currently active SMTP account.
 *
 * Inline result card uses BabyBotAccentDim border on success, an
 * error tint on failure, with the actual provider message preserved
 * so credential and connectivity issues are diagnosable.
 */
@Composable
private fun SendTestEmailDialog(
    account: EmailAccount,
    onDismiss: () -> Unit,
) {
    var recipient by remember { mutableStateOf(account.fromEmail) }
    var sending by remember { mutableStateOf(false) }
    var resultText by remember { mutableStateOf<String?>(null) }
    var resultIsSuccess by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()

    Dialog(onDismissRequest = { if (!sending) onDismiss() }) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(20.dp))
                .background(BabyBotSurface)
        ) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(5.dp)
                    .background(BabyBotAccent)
            )
            Column(
                modifier = Modifier.padding(20.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text(
                    text = "Send test email",
                    color = BabyBotText,
                    fontSize = 18.sp,
                    fontWeight = FontWeight.Medium,
                )
                Text(
                    text = "Sends a small branded test email from \"${account.name}\" " +
                        "(${account.fromEmail}) so you can verify the SMTP settings.",
                    color = BabyBotSubtext,
                    fontSize = 12.sp,
                )

                LabeledField(
                    label = "Send to",
                    value = recipient,
                    onChange = { recipient = it },
                    placeholder = "e.g. you@example.com",
                )

                resultText?.let { msg ->
                    val border = if (resultIsSuccess) BabyBotAccentDim else BabyBotBorder
                    val fg = if (resultIsSuccess) BabyBotAccent else BabyBotText
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(10.dp))
                            .background(BabyBotCard)
                            .border(1.dp, border, RoundedCornerShape(10.dp))
                            .padding(12.dp)
                    ) {
                        Text(
                            text = msg,
                            color = fg,
                            fontSize = 12.sp,
                        )
                    }
                }

                Spacer(modifier = Modifier.height(4.dp))

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    DialogButton(
                        label = "Close",
                        onClick = onDismiss,
                        primary = false,
                        enabled = !sending,
                        modifier = Modifier.weight(1f),
                    )
                    DialogButton(
                        label = if (sending) "Sending..." else "Send test",
                        onClick = {
                            val target = recipient.trim()
                            if (target.isEmpty()) {
                                resultText = "Please enter a recipient address."
                                resultIsSuccess = false
                                return@DialogButton
                            }
                            sending = true
                            resultText = null
                            scope.launch {
                                val result = withContext(Dispatchers.IO) {
                                    val client = EmailClientFactory.forAccount(account)
                                    client.sendEmail(
                                        to = listOf(target),
                                        subject = "BabyBot test email",
                                        htmlBody = TEST_BODY_HTML,
                                        textBody = TEST_BODY_TEXT,
                                        cc = emptyList(),
                                        bcc = emptyList(),
                                        attachments = emptyList(),
                                    )
                                }
                                sending = false
                                when (result) {
                                    is EmailResult.Success -> {
                                        resultIsSuccess = true
                                        resultText = "✓ Test email sent to $target."
                                    }
                                    is EmailResult.Failure -> {
                                        resultIsSuccess = false
                                        resultText = "✕ Send failed: ${result.reason}"
                                    }
                                }
                            }
                        },
                        primary = true,
                        enabled = !sending && recipient.isNotBlank(),
                        modifier = Modifier.weight(1f),
                    )
                }
            }
        }
    }
}

private const val TEST_BODY_HTML = """
<!DOCTYPE html><html><head><meta charset="UTF-8"></head>
<body style="margin:0;padding:0;background:#0f0f1a;font-family:-apple-system,BlinkMacSystemFont,'Segoe UI',Roboto,sans-serif;color:#e0e0e0;">
  <div style="max-width:520px;margin:0 auto;background:#0f0f1a;">
    <div style="background:#16162a;padding:32px 24px;border-left:4px solid #a855f7;">
      <div style="color:#a855f7;font-size:11px;font-weight:600;letter-spacing:2px;text-transform:uppercase;margin-bottom:12px;">BabyBot SMTP Test</div>
      <h1 style="font-size:22px;font-weight:800;line-height:1.3;color:#fff;margin:0;">SMTP is working ✓</h1>
    </div>
    <div style="padding:24px;font-size:14px;line-height:1.6;color:#c7c7d1;">
      <p style="margin:0 0 12px 0;">This is a test message from <strong style="color:#fff;">BabyBot</strong>.</p>
      <p style="margin:0;">If you can read this, your SMTP credentials, host, port, and TLS mode are all configured correctly. Branded HTML emails will work end-to-end.</p>
    </div>
    <div style="padding:0 24px 32px;font-size:12px;color:#6b6b7b;">
      Sent by BabyBot — your local AI Android assistant.
    </div>
  </div>
</body></html>
"""

private const val TEST_BODY_TEXT = """SMTP is working ✓

This is a test message from BabyBot.

If you can read this, your SMTP credentials, host, port, and TLS mode are all configured correctly. Branded HTML emails will work end-to-end.

Sent by BabyBot — your local AI Android assistant."""
