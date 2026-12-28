package baby.bot.app.email

/**
 * Abstraction over "send an email". One implementation per provider type.
 * Currently: [SmtpEmailClient]. Future: ResendEmailClient, SendGridEmailClient
 * etc - same interface, different transport.
 *
 * Implementations should:
 *  - Never throw. Wrap failures in [EmailResult.Failure].
 *  - Run on Dispatchers.IO internally (callers may be on Main).
 *  - Return useful, actionable error messages - "authentication failed,
 *    check username and password (Gmail requires App Password)" beats
 *    "javax.mail.AuthenticationFailedException: 535-5.7.8 ...".
 */
interface EmailClient {
    /**
     * Send an email. All parameters are validated by the implementation;
     * an invalid request returns [EmailResult.Failure] rather than
     * throwing. Caller doesn't need a try/catch.
     *
     * Either [htmlBody] or [textBody] must be non-null. When both are
     * provided, the implementation builds a multipart/alternative MIME
     * message so each recipient's client picks the variant it prefers
     * (HTML in modern clients, plain text in CLI / accessibility tools).
     *
     * @param to        Recipient email addresses (one or more)
     * @param subject   Subject line - leave blank for "(no subject)"
     * @param htmlBody  HTML body. Pass null for text-only.
     * @param textBody  Plain text body. Pass null for HTML-only.
     * @param cc        Optional CC recipients
     * @param bcc       Optional BCC recipients
     * @param attachments  Optional file attachments
     * @param extraHeaders Additional RFC 822 headers to set verbatim on
     *                  the message. Used for reply threading (In-Reply-To,
     *                  References) and the X-BabyBot-Auto loop-prevention
     *                  marker on autonomous replies.
     */
    suspend fun sendEmail(
        to: List<String>,
        subject: String,
        htmlBody: String? = null,
        textBody: String? = null,
        cc: List<String> = emptyList(),
        bcc: List<String> = emptyList(),
        attachments: List<EmailAttachment> = emptyList(),
        extraHeaders: Map<String, String> = emptyMap(),
    ): EmailResult
}

/**
 * A file attached to an outgoing email. The tool reads file bytes from
 * disk / content URIs and constructs this; the client doesn't deal with
 * Android-specific File/Uri APIs.
 */
data class EmailAttachment(
    /** Filename as it should appear in the recipient's inbox. */
    val filename: String,
    /** MIME type, e.g. "application/pdf", "image/jpeg". Falls back to
     *  "application/octet-stream" if blank. */
    val mimeType: String,
    /** Raw file contents. */
    val data: ByteArray,
) {
    /**
     * Standard equals/hashCode (data class auto-impl uses reference
     * equality for ByteArray, which is almost never what you want).
     */
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is EmailAttachment) return false
        return filename == other.filename &&
            mimeType == other.mimeType &&
            data.contentEquals(other.data)
    }

    override fun hashCode(): Int {
        var result = filename.hashCode()
        result = 31 * result + mimeType.hashCode()
        result = 31 * result + data.contentHashCode()
        return result
    }
}

/**
 * A file attached to an INCOMING email that BabyBot pulled from IMAP.
 *
 * Distinct from [EmailAttachment] (the outbound counterpart) because the
 * inbound path has an extra concern: we don't always want to load the
 * full byte content into memory. Very large attachments (25MB video from
 * Gmail's limit, etc.) would be surfaced as "there's a big attachment"
 * without decoding. [data] is nullable to allow that shape - null means
 * "skipped, too large" and [sizeBytes] carries the size the model can
 * still reference.
 *
 * The autonomy engine and any future read-side tooling decide what to do
 * per attachment based on this shape:
 *   - data present + FileFormatRegistry has a handler → extract text
 *     in-memory and splice into the model prompt
 *   - data present + no handler (zip, exe, mp4) → mention filename +
 *     size + type so the model knows something's attached, and doesn't
 *     write "I don't see anything attached"
 *   - data null (skipped for size) → mention with the "too large to
 *     read" note
 */
data class InboundAttachment(
    /** Filename as declared by the sender. May be blank if none. */
    val filename: String,
    /** MIME type from the Content-Type header, lowercased. Falls back
     *  to "application/octet-stream" when the header was missing. */
    val mimeType: String,
    /** Size in bytes as reported by the MIME part. Preserved even when
     *  [data] is null so the model can reference "a 12MB file". */
    val sizeBytes: Int,
    /** Raw bytes if we decoded them, null if the part was skipped for
     *  size or decode failure. Callers must handle null before feeding
     *  to a format handler. */
    val data: ByteArray?,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is InboundAttachment) return false
        return filename == other.filename &&
            mimeType == other.mimeType &&
            sizeBytes == other.sizeBytes &&
            (data?.contentEquals(other.data ?: return false) ?: (other.data == null))
    }

    override fun hashCode(): Int {
        var result = filename.hashCode()
        result = 31 * result + mimeType.hashCode()
        result = 31 * result + sizeBytes
        result = 31 * result + (data?.contentHashCode() ?: 0)
        return result
    }
}

/**
 * Result of [EmailClient.sendEmail].
 *
 *  - [Success]  Email accepted by the SMTP server for delivery. Note this
 *               doesn't guarantee the recipient receives it; bouncebacks
 *               happen later and arrive in the sender's inbox.
 *  - [Failure]  Send failed. [reason] is a human-readable message safe
 *               to surface to the user. The boolean classifiers help the
 *               caller decide whether to suggest credential checks vs
 *               network checks vs "try again later".
 */
sealed class EmailResult {
    object Success : EmailResult()

    data class Failure(
        /** Human-readable error message. Safe for end-user display. */
        val reason: String,
        /** True if the failure was an authentication problem (bad
         *  username / password / App Password). UI can suggest the user
         *  check their credentials. */
        val isAuthError: Boolean = false,
        /** True if the failure was a network-level problem (DNS,
         *  unreachable host, TLS handshake). UI can suggest checking
         *  internet connection. */
        val isNetworkError: Boolean = false,
    ) : EmailResult()
}
