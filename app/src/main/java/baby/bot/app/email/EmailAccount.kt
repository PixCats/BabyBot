package baby.bot.app.email

/**
 * Represents a configured email account that BabyBot can send from.
 *
 * Mirrors the shape of [baby.bot.app.model.LlmBackend] so users get a
 * consistent mental model: configure multiple accounts in settings,
 * mark one active, swap between them. The model can also override
 * the active account by passing account_name in the send_email tool
 * call ("send work email to John" -> tool picks the "Work" account).
 *
 * # Account types
 *
 * Currently only [EmailAccountType.SMTP] is supported. The type enum
 * exists so future versions can add HTTP-API providers (Resend,
 * SendGrid, etc) without breaking the data shape - same pattern as
 * BackendType for LLM backends.
 *
 * # Storage
 *
 * Serialised to JSON and stored in DataStore via PersistenceManager.
 * Passwords are stored alongside other fields (Android's per-app
 * encrypted storage protects the prefs file). For production we
 * could move passwords into Android Keystore separately, but for the
 * closed-beta v1 the DataStore protection is consistent with how
 * other API keys are already handled.
 */
data class EmailAccount(
    /** Stable identifier across edits. Generate via UUID.randomUUID().toString(). */
    val id: String,

    /** User-facing label shown in settings and chat ("Personal Gmail", "Work"). */
    val name: String,

    /** Provider type. SMTP for now; HTTP-API providers can join later. */
    val type: EmailAccountType = EmailAccountType.SMTP,

    /** SMTP server hostname (e.g. "smtp.gmail.com"). */
    val smtpHost: String = "",

    /**
     * SMTP server port. Default 587 (submission with STARTTLS) - the
     * universally-supported modern port. 465 is implicit-TLS SMTPS,
     * also supported. Port 25 is intentionally NOT supported as a
     * default; it's the server-to-server relay port and is blocked
     * by virtually all ISPs and mobile carriers for client submission.
     */
    val smtpPort: Int = 587,

    /**
     * TLS mode. AUTO lets [SmtpEmailClient] pick based on port (587 ->
     * STARTTLS, 465 -> SSL, else NONE). Users with non-standard setups
     * can override.
     */
    val tlsMode: TlsMode = TlsMode.AUTO,

    /** SMTP auth username. Usually the same as the email address. */
    val username: String = "",

    /**
     * SMTP auth password. For Gmail this MUST be an App Password
     * generated at myaccount.google.com/apppasswords (Gmail no longer
     * accepts regular passwords over SMTP). The dialog detects
     * smtpHost == "smtp.gmail.com" and surfaces inline help for this.
     */
    val password: String = "",

    /**
     * The address that appears in the From: header of sent messages.
     * Usually identical to username but separated for setups where
     * the SMTP login differs from the visible sender (e.g. shared
     * mailboxes, group aliases).
     */
    val fromEmail: String = "",

    /**
     * Optional display name shown next to fromEmail. "Robert" turns
     * "robert@example.com" into "Robert <robert@example.com>" in
     * recipients' inboxes.
     */
    val fromName: String = "",

    /** Whether this account is the currently selected sender. */
    val isActive: Boolean = false,

    // ── IMAP (receive) ──────────────────────────────────────────────
    // Added for inbox read / reply support. All defaulted so accounts
    // stored before this feature existed deserialize cleanly. An
    // account with a blank imapHost simply can't receive - send-only.

    /** IMAP server hostname (e.g. "imap.gmail.com"). Blank = send-only account. */
    val imapHost: String = "",

    /**
     * IMAP server port. Default 993 (implicit-TLS IMAPS) - the standard
     * for every major provider. 143 with STARTTLS exists but is rare
     * for consumer providers; supported via [imapTlsMode] override.
     */
    val imapPort: Int = 993,

    /** TLS mode for the IMAP connection. AUTO: 993 -> SSL, 143 -> STARTTLS. */
    val imapTlsMode: TlsMode = TlsMode.AUTO,

    // ── Autonomy (Stage B - fields present now to avoid a second
    //    schema migration; UI + watch service wire up separately) ────

    /**
     * Per-account instructions injected when the model processes
     * incoming email for this account. Example: "You answer for my
     * workshop. If asked about availability say Mon-Sat 9-18 and to
     * call. Never quote prices. Sign as Alex." Blank = no special
     * instructions.
     */
    val emailPrompt: String = "",

    /**
     * Who is allowed to trigger an autonomous reply on this account.
     *  - OFF:        never reply autonomously (default - opt-in feature)
     *  - ALLOWLIST:  only senders in [allowedSenders]
     *  - OPEN:       anyone, subject to hard safety filters (business mode)
     */
    val replyPolicy: ReplyPolicy = ReplyPolicy.OFF,

    /**
     * Senders (full addresses or "@domain.com" suffixes) eligible for
     * autonomous replies when [replyPolicy] == ALLOWLIST.
     */
    val allowedSenders: List<String> = emptyList(),

    /**
     * Senders the user has granted "always allow" - replies to these
     * send WITHOUT per-message approval. Populated via the approval
     * notification's "Always allow" action. Everyone else gets a
     * draft-approval notification first.
     */
    val autoSendSenders: List<String> = emptyList(),

    /** Master switch for live inbox watching (IMAP IDLE). Lets the
     *  user pause autonomy without losing their IMAP/prompt/allowlist
     *  configuration. OFF: no background connection, no auto-replies;
     *  the manual list/read/reply tools still work on demand. */
    val imapWatchEnabled: Boolean = true,

    /** Optional email template name (from the templates folder) used
     *  for autonomous replies. When set, the LLM only fills the
     *  template's {{variables}} - the HTML itself (logo, branding,
     *  styles) is rendered verbatim from the stored template, so
     *  every auto-reply is brand-consistent. Blank = freeform reply. */
    val replyTemplate: String = "",
) {
    /**
     * Does this look like a Gmail account? Used by the dialog to show
     * App Password help inline.
     */
    fun isGmail(): Boolean {
        val h = smtpHost.trim().lowercase()
        return h == "smtp.gmail.com" || h == "smtp.googlemail.com"
    }

    /**
     * Does the account have the minimum fields to attempt a send?
     * Useful for the test-send button and the tool's preflight check.
     */
    fun isValid(): Boolean = smtpHost.isNotBlank() &&
        smtpPort in 1..65535 &&
        username.isNotBlank() &&
        password.isNotBlank() &&
        fromEmail.isNotBlank()
}

/**
 * Email provider type. Currently only SMTP. The enum exists so the
 * settings UI can branch by type later when we add HTTP-API providers.
 */
enum class EmailAccountType(val displayName: String) {
    SMTP("SMTP"),
    // Future: RESEND("Resend"), SENDGRID("SendGrid"), MAILGUN("Mailgun")
}

/**
 * TLS handshake mode for SMTP connections.
 *
 *  - [AUTO]      Pick based on port: 587 -> STARTTLS, 465 -> SSL, else NONE.
 *                Recommended default; covers 99% of real-world configs.
 *  - [STARTTLS]  Connect plaintext on the submission port (typically 587),
 *                then negotiate TLS via the STARTTLS command.
 *  - [SSL]       Connect with TLS from the first byte (typically 465).
 *                Sometimes called "SMTPS" or "implicit TLS".
 *  - [NONE]      No TLS. Only acceptable for local/intranet relays.
 *                Never use on the public internet.
 */
enum class TlsMode(val displayName: String) {
    AUTO("Auto-detect from port"),
    STARTTLS("STARTTLS (port 587)"),
    SSL("SSL/TLS (port 465)"),
    NONE("None (plaintext - INSECURE)");

    /**
     * Resolve [AUTO] to a concrete mode based on the given port.
     * Non-AUTO values return themselves.
     */
    fun resolve(port: Int): TlsMode = when (this) {
        AUTO -> when (port) {
            587 -> STARTTLS
            465 -> SSL
            else -> NONE
        }
        else -> this
    }

    /**
     * IMAP variant of [resolve]: 993 -> implicit SSL (IMAPS), 143 ->
     * STARTTLS on the cleartext port. Everything else NONE (rare,
     * self-hosted setups can override explicitly).
     */
    fun resolveImap(port: Int): TlsMode = when (this) {
        AUTO -> when (port) {
            993 -> SSL
            143 -> STARTTLS
            else -> NONE
        }
        else -> this
    }
}

/**
 * Autonomous-reply policy for an [EmailAccount]. Controls who can
 * trigger BabyBot to compose a reply on its own (Stage B feature -
 * inbox watch + auto-reply).
 *
 * Regardless of policy, hard safety filters ALWAYS apply: no-reply
 * senders, mailing lists (List-Unsubscribe), auto-submitted mail and
 * anything carrying our own X-BabyBot-Auto marker are never answered.
 */
enum class ReplyPolicy(val displayName: String) {
    /** Never reply autonomously. Manual chat-driven email still works. */
    OFF("Off - manual only"),

    /** Only senders on the account's allowlist trigger autonomous replies. */
    ALLOWLIST("Allowlist only"),

    /** Any sender can trigger a reply (business inbox mode). Hard filters still apply. */
    OPEN("Anyone (business mode)"),
}
