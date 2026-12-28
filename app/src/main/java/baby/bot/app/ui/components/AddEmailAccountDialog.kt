package baby.bot.app.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import baby.bot.app.email.EmailAccount
import baby.bot.app.email.EmailAccountManager
import baby.bot.app.email.TlsMode
import baby.bot.app.managers.StateManager
import baby.bot.app.ui.theme.BabyBotAccent
import baby.bot.app.ui.theme.BabyBotAccentDim
import baby.bot.app.ui.theme.BabyBotBorder
import baby.bot.app.ui.theme.BabyBotCard
import baby.bot.app.ui.theme.BabyBotSubtext
import baby.bot.app.ui.theme.BabyBotSurface
import baby.bot.app.ui.theme.BabyBotText

/**
 * Dialog for adding a new email account or editing an existing one.
 *
 * Styled to match the rest of BabyBot's dialogs:
 *  - Accent bar at the top of the dialog (uses [BabyBotAccent], so it
 *    changes with the user's theme choice).
 *  - BabyBotSurface background, BabyBotCard fields, BabyBotBorder
 *    borders, BabyBotText input, BabyBotSubtext labels.
 *  - Persistent labels above each field (small caption text), not the
 *    Material "label that floats up on focus" pattern - users open the
 *    dialog and immediately see what each field is.
 *
 * # Smart behaviors
 *
 *  - Typing into "From email" auto-fills the Username field on first
 *    edit (common case: SMTP login is the same as the email address).
 *  - Detects Gmail by host and shows inline App Password guidance.
 *  - TLS mode defaults to AUTO, which resolves to STARTTLS (587) or
 *    SSL (465) at send time. User can override.
 */
@Composable
fun AddEmailAccountDialog(
    editing: EmailAccount?,
    onDismiss: () -> Unit,
    onSave: (EmailAccount) -> Unit,
) {
    var name by remember { mutableStateOf(editing?.name ?: "") }
    var host by remember { mutableStateOf(editing?.smtpHost ?: "") }
    var port by remember { mutableStateOf((editing?.smtpPort ?: 587).toString()) }
    var tls by remember { mutableStateOf(editing?.tlsMode ?: TlsMode.AUTO) }
    var username by remember { mutableStateOf(editing?.username ?: "") }
    var password by remember { mutableStateOf(editing?.password ?: "") }
    var fromEmail by remember { mutableStateOf(editing?.fromEmail ?: "") }
    var fromName by remember { mutableStateOf(editing?.fromName ?: "") }
    var imapHost by remember { mutableStateOf(editing?.imapHost ?: "") }
    var imapWatchEnabled by remember { mutableStateOf(editing?.imapWatchEnabled ?: true) }
    var imapPort by remember { mutableStateOf((editing?.imapPort ?: 993).toString()) }
    var replyPolicy by remember { mutableStateOf(editing?.replyPolicy ?: baby.bot.app.email.ReplyPolicy.OFF) }
    var emailPrompt by remember { mutableStateOf(editing?.emailPrompt ?: "") }
    var replyTemplate by remember { mutableStateOf(editing?.replyTemplate ?: "") }
    var allowedSendersText by remember {
        mutableStateOf(editing?.allowedSenders?.joinToString(", ") ?: "")
    }
    var policyMenuExpanded by remember { mutableStateOf(false) }

    var tlsMenuExpanded by remember { mutableStateOf(false) }
    var presetMenuExpanded by remember { mutableStateOf(false) }
    var showPassword by remember { mutableStateOf(false) }
    var usernameAutoFilled by remember { mutableStateOf(editing == null) }

    // Live preset detection - if the user types (or paste-fills) a host
    // that matches one of our presets, the dropdown label updates to
    // reflect that. Keeps the dropdown honest when users edit by hand.
    val detectedPreset = remember(host) { detectSmtpPreset(host) }

    val candidate = EmailAccount(
        id = editing?.id ?: EmailAccountManager.newAccountId(),
        name = name.trim().ifBlank { fromEmail.trim().ifBlank { "Email Account" } },
        smtpHost = host.trim(),
        smtpPort = port.toIntOrNull() ?: 0,
        tlsMode = tls,
        username = username.trim(),
        password = password,
        fromEmail = fromEmail.trim(),
        fromName = fromName.trim(),
        isActive = editing?.isActive ?: false,
        imapHost = imapHost.trim(),
        imapWatchEnabled = imapWatchEnabled,
        imapPort = imapPort.toIntOrNull() ?: 993,
        imapTlsMode = editing?.imapTlsMode ?: TlsMode.AUTO,
        emailPrompt = emailPrompt.trim(),
        replyTemplate = replyTemplate.trim(),
        replyPolicy = replyPolicy,
        allowedSenders = allowedSendersText.split(",")
            .map { it.trim().lowercase() }
            .filter { it.isNotBlank() },
        autoSendSenders = editing?.autoSendSenders ?: emptyList(),
    )

    Dialog(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(20.dp))
                .background(BabyBotSurface)
        ) {
            // Accent bar at the top - uses BabyBotAccent which changes
            // with the user's current theme. Gives the dialog a small
            // branded splash without dominating the layout.
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(5.dp)
                    .background(BabyBotAccent)
            )

            Column(
                modifier = Modifier
                    .padding(20.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Text(
                    text = if (editing == null) "Add email account" else "Edit email account",
                    color = BabyBotText,
                    fontSize = 18.sp,
                    fontWeight = FontWeight.Medium,
                )

                LabeledField(
                    label = "Account name",
                    value = name,
                    onChange = { name = it },
                    placeholder = "e.g. Personal, Work",
                )

                // Quick setup dropdown - one tap to fill smtp host + port
                // + tls for the major providers. Defaults to "Custom" so
                // existing accounts and unusual setups still work.
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text("Quick setup", color = BabyBotSubtext, fontSize = 11.sp)
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(10.dp))
                            .background(BabyBotCard)
                            .border(1.dp, BabyBotBorder, RoundedCornerShape(10.dp))
                            .clickable { presetMenuExpanded = true }
                            .padding(horizontal = 12.dp, vertical = 12.dp)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = detectedPreset?.displayName
                                    ?: "Custom — enter manually below",
                                color = if (detectedPreset != null) BabyBotText
                                    else BabyBotSubtext,
                                fontSize = 14.sp,
                            )
                            Text("▾", color = BabyBotSubtext, fontSize = 14.sp)
                        }
                        DropdownMenu(
                            expanded = presetMenuExpanded,
                            onDismissRequest = { presetMenuExpanded = false },
                        ) {
                            SmtpPreset.values().forEach { preset ->
                                DropdownMenuItem(
                                    text = {
                                        Text(
                                            preset.displayName,
                                            color = BabyBotText,
                                            fontSize = 14.sp,
                                        )
                                    },
                                    onClick = {
                                        host = preset.host
                                        port = preset.port.toString()
                                        tls = preset.tlsMode
                                        imapHost = preset.imapHost
                                        imapPort = preset.imapPort.toString()
                                        presetMenuExpanded = false
                                    },
                                )
                            }
                            DropdownMenuItem(
                                text = {
                                    Text(
                                        "Custom — enter manually",
                                        color = BabyBotSubtext,
                                        fontSize = 14.sp,
                                    )
                                },
                                onClick = {
                                    host = ""
                                    port = "587"
                                    tls = TlsMode.AUTO
                                    presetMenuExpanded = false
                                },
                            )
                        }
                    }
                }

                LabeledField(
                    label = "SMTP host",
                    value = host,
                    onChange = { host = it },
                    placeholder = "e.g. smtp.gmail.com",
                )

                // Port + TLS in one row
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Box(modifier = Modifier.width(110.dp)) {
                        LabeledField(
                            label = "Port",
                            value = port,
                            onChange = { newVal ->
                                if (newVal.all { it.isDigit() } || newVal.isEmpty()) {
                                    port = newVal
                                }
                            },
                            placeholder = "587",
                            keyboardType = KeyboardType.Number,
                        )
                    }
                    Box(modifier = Modifier.weight(1f)) {
                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text("TLS mode", color = BabyBotSubtext, fontSize = 11.sp)
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(10.dp))
                                    .background(BabyBotCard)
                                    .border(1.dp, BabyBotBorder, RoundedCornerShape(10.dp))
                                    .clickable { tlsMenuExpanded = true }
                                    .padding(horizontal = 12.dp, vertical = 12.dp)
                            ) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Text(
                                        text = tls.displayName,
                                        color = BabyBotText,
                                        fontSize = 14.sp,
                                    )
                                    Text("▾", color = BabyBotSubtext, fontSize = 14.sp)
                                }
                                DropdownMenu(
                                    expanded = tlsMenuExpanded,
                                    onDismissRequest = { tlsMenuExpanded = false },
                                ) {
                                    TlsMode.values().forEach { mode ->
                                        DropdownMenuItem(
                                            text = {
                                                Text(
                                                    mode.displayName,
                                                    color = BabyBotText,
                                                    fontSize = 14.sp,
                                                )
                                            },
                                            onClick = {
                                                tls = mode
                                                tlsMenuExpanded = false
                                            },
                                        )
                                    }
                                }
                            }
                        }
                    }
                }

                LabeledField(
                    label = "From email",
                    value = fromEmail,
                    onChange = { newVal ->
                        fromEmail = newVal
                        // Auto-fill username with the from-address on first
                        // edit. Once the user touches username manually, stop.
                        if (usernameAutoFilled) {
                            username = newVal.trim()
                        }
                    },
                    placeholder = "e.g. you@example.com",
                )

                LabeledField(
                    label = "From name (optional)",
                    value = fromName,
                    onChange = { fromName = it },
                    placeholder = "e.g. Bob",
                )

                LabeledField(
                    label = "Username",
                    value = username,
                    onChange = {
                        username = it
                        usernameAutoFilled = false
                    },
                    placeholder = "usually same as From email",
                )

                LabeledField(
                    label = if (detectedPreset != null) "App Password" else "Password",
                    value = password,
                    onChange = { password = it },
                    placeholder = if (detectedPreset != null) {
                        "App Password (NOT your regular account password)"
                    } else {
                        "SMTP password"
                    },
                    password = true,
                    passwordVisible = showPassword,
                    onPasswordToggle = { showPassword = !showPassword },
                )

                if (detectedPreset != null) {
                    ProviderAppPasswordHelp(detectedPreset)
                }

                // ── Receiving (IMAP) ─ optional ─────────────────────
                // Blank imapHost = send-only account; the inbox tools
                // explain how to enable receiving when called on one.
                // Presets autofill these; same username + App Password
                // is used for IMAP login on every major provider.
                Spacer(modifier = Modifier.height(6.dp))
                Text(
                    text = "Receiving (IMAP) — optional",
                    color = BabyBotSubtext,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    text = "Lets BabyBot read and reply to incoming mail. " +
                        "Uses the same username and password.",
                    color = BabyBotSubtext,
                    fontSize = 11.sp,
                    lineHeight = 15.sp,
                )

                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Box(modifier = Modifier.weight(2f)) {
                        LabeledField(
                            label = "IMAP host",
                            value = imapHost,
                            onChange = { imapHost = it },
                            placeholder = "e.g. imap.gmail.com",
                        )
                    }
                    Box(modifier = Modifier.weight(1f)) {
                        LabeledField(
                            label = "IMAP port",
                            value = imapPort,
                            onChange = { imapPort = it.filter { ch -> ch.isDigit() } },
                            placeholder = "993",
                        )
                    }
                }


                // ── Autonomy ─ off by default ───────────────────────
                // Who may trigger an autonomous reply, what standing
                // instructions guide the model, and (allowlist mode)
                // which senders qualify. The first reply to any sender
                // always asks for approval via notification; "Always
                // allow" there escalates them to silent auto-send.
                Spacer(modifier = Modifier.height(6.dp))
                Text(
                    text = "Auto-reply — off by default",
                    color = BabyBotSubtext,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    text = "BabyBot can answer incoming mail by itself. " +
                        "Every new sender needs your one-tap approval first.",
                    color = BabyBotSubtext,
                    fontSize = 11.sp,
                    lineHeight = 15.sp,
                )

                Column {
                    Text(
                        text = "Who can trigger replies",
                        color = BabyBotSubtext,
                        fontSize = 12.sp,
                    )
                    Spacer(modifier = Modifier.height(4.dp))
                    Box {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(10.dp))
                                .background(BabyBotCard)
                                .clickable { policyMenuExpanded = true }
                                .padding(horizontal = 12.dp, vertical = 12.dp),
                        ) {
                            Text(
                                text = replyPolicy.displayName,
                                color = BabyBotText,
                                fontSize = 14.sp,
                            )
                        }
                        DropdownMenu(
                            expanded = policyMenuExpanded,
                            onDismissRequest = { policyMenuExpanded = false },
                            modifier = Modifier.background(BabyBotCard),
                        ) {
                            baby.bot.app.email.ReplyPolicy.values().forEach { p ->
                                DropdownMenuItem(
                                    text = {
                                        Text(
                                            p.displayName,
                                            color = BabyBotText,
                                            fontSize = 14.sp,
                                        )
                                    },
                                    onClick = {
                                        replyPolicy = p
                                        policyMenuExpanded = false
                                    },
                                )
                            }
                        }
                    }
                }

                if (replyPolicy != baby.bot.app.email.ReplyPolicy.OFF) {
                    LabeledField(
                        label = "Instructions for auto-replies",
                        value = emailPrompt,
                        onChange = { emailPrompt = it },
                        placeholder = "e.g. Answer for my workshop. Open Mon-Sat 9-18. Never quote prices. Sign as Alex.",
                        singleLine = false,
                    )
                    LabeledField(
                        label = "Reply template (optional)",
                        value = replyTemplate,
                        onChange = { replyTemplate = it },
                        placeholder = "e.g. branded_notification - replies use this HTML template, the AI only fills its variables",
                    )
                }

                if (replyPolicy == baby.bot.app.email.ReplyPolicy.ALLOWLIST) {
                    LabeledField(
                        label = "Allowed senders (comma-separated)",
                        value = allowedSendersText,
                        onChange = { allowedSendersText = it },
                        placeholder = "john@x.com, @mycompany.com",
                    )
                }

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
                        label = if (editing == null) "Add" else "Save",
                        onClick = { onSave(candidate) },
                        primary = true,
                        enabled = candidate.isValid(),
                        modifier = Modifier.weight(1f),
                    )
                }
            }
        }
    }
}

/**
 * Persistent-label text field. Label sits above the input in
 * BabyBotSubtext, the input itself is a BasicTextField inside a styled
 * BabyBotCard box. Mirrors the LabeledField in AddBackendDialog but
 * adds password show/hide support.
 */
@Composable
internal fun LabeledField(
    label: String,
    value: String,
    onChange: (String) -> Unit,
    placeholder: String = "",
    keyboardType: KeyboardType = KeyboardType.Text,
    password: Boolean = false,
    passwordVisible: Boolean = false,
    onPasswordToggle: (() -> Unit)? = null,
    singleLine: Boolean = true,
) {
    // The decorated box is bigger than the text line inside it. Without
    // forwarding, taps on the padding/border area (most of what the user
    // SEES as "the field") hit dead decoration and nothing focuses -
    // the infamous "I have to tap 5 times" bug. The whole box now
    // requests focus for the field.
    val fieldFocus = remember { FocusRequester() }
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(label, color = BabyBotSubtext, fontSize = 11.sp)
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(10.dp))
                .background(BabyBotCard)
                .border(1.dp, BabyBotBorder, RoundedCornerShape(10.dp))
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                ) { fieldFocus.requestFocus() }
                .padding(horizontal = 12.dp, vertical = 12.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(modifier = Modifier.weight(1f)) {
                    if (value.isEmpty() && placeholder.isNotEmpty()) {
                        Text(
                            text = placeholder,
                            color = BabyBotSubtext,
                            fontSize = 14.sp,
                        )
                    }
                    BasicTextField(
                        value = value,
                        onValueChange = {
                            onChange(it)
                            StateManager.notifyUserActivity()
                        },
                        modifier = Modifier
                            .fillMaxWidth()
                            .focusRequester(fieldFocus),
                        textStyle = TextStyle(color = BabyBotText, fontSize = 14.sp),
                        cursorBrush = SolidColor(BabyBotAccent),
                        singleLine = singleLine,
                        maxLines = if (singleLine) 1 else 5,
                        keyboardOptions = KeyboardOptions(keyboardType = keyboardType),
                        visualTransformation = if (password && !passwordVisible) {
                            PasswordVisualTransformation()
                        } else {
                            VisualTransformation.None
                        },
                    )
                }
                if (password && onPasswordToggle != null) {
                    Box(
                        modifier = Modifier
                            .size(28.dp)
                            .clickable { onPasswordToggle() },
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = if (passwordVisible) "🙈" else "👁",
                            fontSize = 14.sp,
                        )
                    }
                }
            }
        }
    }
}

/**
 * Built-in SMTP presets for the major email providers. Picking one
 * from the Quick setup dropdown fills SMTP host + port + TLS in one
 * tap; the user still types their own username / password / from-name.
 *
 * Help URL is shown inline once the preset is detected so users don't
 * have to alt-tab to a search engine to find where to generate the App
 * Password for their provider.
 */
private enum class SmtpPreset(
    val displayName: String,
    val host: String,
    val port: Int,
    val tlsMode: TlsMode,
    val imapHost: String,
    val imapPort: Int,
    val helpUrl: String,
    val helpNote: String,
) {
    GMAIL(
        displayName = "Gmail / Google Workspace",
        host = "smtp.gmail.com",
        port = 587,
        tlsMode = TlsMode.STARTTLS,
        imapHost = "imap.gmail.com",
        imapPort = 993,
        helpUrl = "myaccount.google.com/apppasswords",
        helpNote = "(2-Step Verification must be on first)",
    ),
    OUTLOOK(
        displayName = "Outlook.com / Hotmail / Live",
        host = "smtp-mail.outlook.com",
        port = 587,
        tlsMode = TlsMode.STARTTLS,
        imapHost = "outlook.office365.com",
        imapPort = 993,
        helpUrl = "account.live.com/proofs/AppPassword",
        helpNote = "(2-Step Verification must be on first)",
    ),
    YAHOO(
        displayName = "Yahoo Mail",
        host = "smtp.mail.yahoo.com",
        port = 587,
        tlsMode = TlsMode.STARTTLS,
        imapHost = "imap.mail.yahoo.com",
        imapPort = 993,
        helpUrl = "login.yahoo.com/account/security → Generate app password",
        helpNote = "(2-Step Verification must be on first)",
    ),
    ICLOUD(
        displayName = "iCloud Mail",
        host = "smtp.mail.me.com",
        port = 587,
        tlsMode = TlsMode.STARTTLS,
        imapHost = "imap.mail.me.com",
        imapPort = 993,
        helpUrl = "appleid.apple.com → Sign-In and Security → App-Specific Passwords",
        helpNote = "(2FA must be enabled on your Apple ID)",
    ),
}

/**
 * Detect which preset (if any) matches the host the user has typed.
 * Returns null for unknown hosts (including blank). Match is by host
 * suffix to allow Google Workspace custom domains (which still use
 * smtp.gmail.com) and the rare smtp.googlemail.com legacy alias.
 */
private fun detectSmtpPreset(host: String): SmtpPreset? {
    val h = host.trim().lowercase()
    if (h.isEmpty()) return null
    return when (h) {
        "smtp.gmail.com", "smtp.googlemail.com" -> SmtpPreset.GMAIL
        "smtp-mail.outlook.com", "smtp.office365.com",
        "smtp.live.com", "smtp.hotmail.com" -> SmtpPreset.OUTLOOK
        "smtp.mail.yahoo.com", "smtp.yahoo.com" -> SmtpPreset.YAHOO
        "smtp.mail.me.com", "smtp.me.com" -> SmtpPreset.ICLOUD
        else -> null
    }
}

/**
 * Info banner shown when the host matches one of our known providers.
 * Every major consumer provider now requires an App-specific password
 * over SMTP - regular account passwords no longer work. The banner
 * names the provider and shows the exact URL where the user can
 * generate one, so they don't have to alt-tab to a search engine.
 */
@Composable
private fun ProviderAppPasswordHelp(preset: SmtpPreset) {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .background(BabyBotCard)
            .border(1.dp, BabyBotAccentDim, RoundedCornerShape(10.dp))
            .padding(12.dp)
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(
                text = "ℹ  ${preset.providerShortName} requires an App-specific password",
                color = BabyBotAccent,
                fontSize = 12.sp,
                fontWeight = FontWeight.Bold,
            )
            Text(
                text = "Your regular ${preset.providerShortName} password will NOT work over " +
                    "SMTP. Generate one at ${preset.helpUrl} ${preset.helpNote}, then paste it above.",
                color = BabyBotSubtext,
                fontSize = 12.sp,
            )
        }
    }
}

/** Short brand name for the help banner (the displayName has extra
 *  qualifying text like "/ Google Workspace" that reads awkwardly in
 *  a sentence).
 */
private val SmtpPreset.providerShortName: String
    get() = when (this) {
        SmtpPreset.GMAIL -> "Gmail"
        SmtpPreset.OUTLOOK -> "Outlook"
        SmtpPreset.YAHOO -> "Yahoo"
        SmtpPreset.ICLOUD -> "iCloud"
    }

/**
 * Cancel/Save button styled to match BabyBot's other dialogs. Primary
 * variant fills with BabyBotAccent; secondary variant is a card with a
 * border.
 */
@Composable
internal fun DialogButton(
    label: String,
    onClick: () -> Unit,
    primary: Boolean,
    enabled: Boolean = true,
    modifier: Modifier = Modifier,
) {
    val bg = when {
        !enabled -> BabyBotCard
        primary -> BabyBotAccent
        else -> BabyBotCard
    }
    val fg = when {
        !enabled -> BabyBotSubtext
        primary -> BabyBotText
        else -> BabyBotText
    }
    val borderColor = if (primary) BabyBotAccent else BabyBotBorder

    Box(
        modifier = modifier
            .clip(RoundedCornerShape(10.dp))
            .background(bg)
            .border(1.dp, borderColor, RoundedCornerShape(10.dp))
            .clickable(enabled = enabled) { onClick() }
            .padding(vertical = 12.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            color = fg,
            fontSize = 14.sp,
            fontWeight = FontWeight.Medium,
        )
    }
}
