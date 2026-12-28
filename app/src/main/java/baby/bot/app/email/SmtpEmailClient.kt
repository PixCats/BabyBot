package baby.bot.app.email

import android.util.Log
import javax.mail.Authenticator
import javax.mail.Message
import javax.mail.MessagingException
import javax.mail.PasswordAuthentication
import javax.mail.Session
import javax.mail.Transport
import javax.mail.internet.AddressException
import javax.mail.internet.InternetAddress
import javax.mail.internet.MimeBodyPart
import javax.mail.internet.MimeMessage
import javax.mail.internet.MimeMultipart
import javax.mail.util.ByteArrayDataSource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.Properties
import javax.net.ssl.SSLHandshakeException

/**
 * Sends email via SMTP using Jakarta Mail.
 *
 * # Connection model
 *
 * The Jakarta Mail Session config follows Sun/Oracle's documented
 * properties. Two TLS modes matter:
 *
 *   STARTTLS (port 587, default):
 *     - mail.smtp.starttls.enable    = true
 *     - mail.smtp.starttls.required  = true
 *     - mail.smtp.ssl.enable         = false
 *
 *   SSL/TLS (port 465, "implicit TLS"):
 *     - mail.smtp.ssl.enable         = true
 *     - mail.smtp.starttls.enable    = false
 *
 * AUTO mode in [EmailAccount.tlsMode] resolves to one of these based
 * on port at send time.
 *
 * # Authentication
 *
 * Uses PLAIN/LOGIN over the TLS-secured channel. Gmail requires an
 * App Password (not the regular account password) since the SMTP
 * "less secure apps" path was retired - we surface this in the
 * AddEmailAccountDialog when host == smtp.gmail.com.
 *
 * # Error mapping
 *
 * Jakarta Mail throws very technical exceptions. We map common ones
 * to actionable user messages:
 *
 *  - AuthenticationFailedException     -> credential help
 *  - UnknownHostException              -> "couldn't reach host"
 *  - ConnectException / TimeoutException -> "network problem"
 *  - SSLHandshakeException             -> "TLS negotiation failed"
 *  - AddressException                  -> "invalid email address: X"
 *  - everything else                   -> raw message with class name
 */
class SmtpEmailClient(
    private val account: EmailAccount,
) : EmailClient {

    private val tag = "SmtpEmailClient"

    override suspend fun sendEmail(
        to: List<String>,
        subject: String,
        htmlBody: String?,
        textBody: String?,
        cc: List<String>,
        bcc: List<String>,
        attachments: List<EmailAttachment>,
        extraHeaders: Map<String, String>,
    ): EmailResult = withContext(Dispatchers.IO) {
        // Argument validation - fail fast with clear messages before
        // we even open a socket.
        if (to.isEmpty()) {
            return@withContext EmailResult.Failure("No recipient address provided.")
        }
        if (htmlBody.isNullOrBlank() && textBody.isNullOrBlank()) {
            return@withContext EmailResult.Failure(
                "Email body is empty. Provide body_html, body_text, or both."
            )
        }
        if (!account.isValid()) {
            return@withContext EmailResult.Failure(
                "Email account '${account.name}' is incomplete. " +
                    "Open Settings → Email Accounts and check the host, " +
                    "port, username, password, and from-email fields."
            )
        }

        // Retry loop. Transient network errors (DNS hiccups, brief WiFi
        // drops, captive-portal stalls) recover within seconds, so a
        // small amount of automatic resilience prevents flaky-network
        // false-failures without being so persistent it triggers rate
        // limits or locks accounts.
        //
        // Retry policy:
        //   - 3 attempts max (initial + 2 retries)
        //   - Backoff before retries: 1.5s, then 4s (~5.5s total)
        //   - Retry ONLY when the failure is flagged isNetworkError.
        //     Auth errors, address errors, and permanent server errors
        //     are terminal - retrying makes them worse (rate limits,
        //     "suspicious activity" lockouts, no chance of recovery).
        //   - Successful send returns immediately
        //   - All-attempts-exhausted failure prefixes the reason with
        //     "After 3 attempts:" so the user knows we tried
        var lastFailure: EmailResult.Failure? = null
        for (attempt in 1..MAX_ATTEMPTS) {
            if (attempt > 1) {
                val waitMs = RETRY_BACKOFF_MS[attempt - 2]
                Log.d(tag, "send: waiting ${waitMs}ms before retry attempt $attempt/$MAX_ATTEMPTS")
                delay(waitMs)
            }

            val result = attemptSendOnce(to, subject, htmlBody, textBody, cc, bcc, attachments, extraHeaders)

            when (result) {
                is EmailResult.Success -> {
                    if (attempt > 1) {
                        Log.d(tag, "send: succeeded on retry attempt $attempt/$MAX_ATTEMPTS")
                    }
                    return@withContext result
                }
                is EmailResult.Failure -> {
                    lastFailure = result
                    if (!result.isNetworkError) {
                        // Terminal failure - auth, address, permanent
                        // server error. Don't waste attempts on
                        // something that can't recover.
                        return@withContext result
                    }
                    Log.w(
                        tag,
                        "send: attempt $attempt/$MAX_ATTEMPTS failed with network " +
                            "error, will ${if (attempt < MAX_ATTEMPTS) "retry" else "give up"}: ${result.reason}"
                    )
                }
            }
        }

        // All attempts exhausted - return the last failure with
        // retry-aware messaging so the user knows we didn't just
        // give up immediately.
        val final = lastFailure ?: EmailResult.Failure(reason = "Unknown send failure.")
        return@withContext final.copy(
            reason = "After $MAX_ATTEMPTS attempts: ${final.reason}"
        )
    }

    /**
     * Single send attempt. Returns the outcome as an EmailResult.
     * Wrapped by the retry loop in [sendEmail], so network failures
     * here may be retried; auth / address / permanent errors are
     * terminal and the retry loop will surface them immediately.
     */
    private fun attemptSendOnce(
        to: List<String>,
        subject: String,
        htmlBody: String?,
        textBody: String?,
        cc: List<String>,
        bcc: List<String>,
        attachments: List<EmailAttachment>,
        extraHeaders: Map<String, String>,
    ): EmailResult {
        val tls = account.tlsMode.resolve(account.smtpPort)
        val session = buildSession(tls)

        return try {
            val message = buildMessage(session, to, subject, htmlBody, textBody, cc, bcc, attachments, extraHeaders)
            Transport.send(message)
            Log.d(tag, "send: OK via ${account.smtpHost}:${account.smtpPort} ($tls)")
            EmailResult.Success
        } catch (e: javax.mail.AuthenticationFailedException) {
            Log.w(tag, "send: auth failed", e)
            val hint = if (account.isGmail()) {
                " Gmail requires an App Password (NOT your regular " +
                    "password). Generate one at " +
                    "myaccount.google.com/apppasswords and paste it in " +
                    "the password field."
            } else {
                " Check your username and password."
            }
            EmailResult.Failure(
                reason = "Authentication failed.$hint",
                isAuthError = true,
            )
        } catch (e: AddressException) {
            Log.w(tag, "send: address parse failed", e)
            EmailResult.Failure(
                reason = "Invalid email address: ${e.ref ?: e.message ?: "unknown"}"
            )
        } catch (e: SSLHandshakeException) {
            Log.w(tag, "send: TLS handshake failed", e)
            EmailResult.Failure(
                reason = "Couldn't negotiate TLS with ${account.smtpHost}:${account.smtpPort}. " +
                    "Try switching the TLS mode in account settings " +
                    "(STARTTLS vs SSL/TLS).",
                isNetworkError = true,
            )
        } catch (e: UnknownHostException) {
            Log.w(tag, "send: unknown host", e)
            EmailResult.Failure(
                reason = "Couldn't reach ${account.smtpHost} (host not found). " +
                    "Check the host name in account settings, and your " +
                    "internet connection.",
                isNetworkError = true,
            )
        } catch (e: ConnectException) {
            Log.w(tag, "send: connect failed", e)
            EmailResult.Failure(
                reason = "Couldn't connect to ${account.smtpHost}:${account.smtpPort}. " +
                    "Check the port (587 for STARTTLS, 465 for SSL/TLS) " +
                    "and your internet connection.",
                isNetworkError = true,
            )
        } catch (e: SocketTimeoutException) {
            Log.w(tag, "send: timeout", e)
            EmailResult.Failure(
                reason = "Connection to ${account.smtpHost} timed out. " +
                    "Your network may be blocking SMTP. Try again, or " +
                    "switch networks (some mobile carriers throttle " +
                    "SMTP traffic).",
                isNetworkError = true,
            )
        } catch (e: MessagingException) {
            Log.w(tag, "send: messaging exception", e)
            EmailResult.Failure(
                reason = "Email send failed: ${e.message ?: e.javaClass.simpleName}"
            )
        } catch (e: Throwable) {
            Log.e(tag, "send: unexpected failure", e)
            EmailResult.Failure(
                reason = "Email send failed unexpectedly: ${e.javaClass.simpleName}: " +
                    (e.message ?: "no message")
            )
        }
    }

    private companion object {
        /** Maximum send attempts before giving up (initial + retries). */
        const val MAX_ATTEMPTS = 3

        /**
         * Wait time before each retry, in ms. Index 0 = before attempt 2,
         * index 1 = before attempt 3. Lightly exponential so a brief blip
         * recovers fast (1.5s) while a sustained outage gives up before
         * the user thinks the app is frozen.
         */
        val RETRY_BACKOFF_MS = longArrayOf(1500L, 4000L)
    }

    /**
     * Build the Jakarta Mail Session with TLS + auth configured.
     */
    private fun buildSession(tls: TlsMode): Session {
        val props = Properties().apply {
            put("mail.smtp.host", account.smtpHost)
            put("mail.smtp.port", account.smtpPort.toString())
            put("mail.smtp.auth", "true")
            // Reasonable timeouts so a stuck SMTP server doesn't hang
            // the tool call indefinitely. 30s connect, 60s read.
            put("mail.smtp.connectiontimeout", "30000")
            put("mail.smtp.timeout", "60000")
            put("mail.smtp.writetimeout", "60000")

            when (tls) {
                TlsMode.STARTTLS -> {
                    put("mail.smtp.starttls.enable", "true")
                    put("mail.smtp.starttls.required", "true")
                    put("mail.smtp.ssl.enable", "false")
                }
                TlsMode.SSL -> {
                    put("mail.smtp.ssl.enable", "true")
                    put("mail.smtp.starttls.enable", "false")
                    // For implicit TLS we also need the SSL socket factory.
                    put("mail.smtp.socketFactory.class", "javax.net.ssl.SSLSocketFactory")
                    put("mail.smtp.socketFactory.port", account.smtpPort.toString())
                }
                TlsMode.NONE -> {
                    put("mail.smtp.starttls.enable", "false")
                    put("mail.smtp.ssl.enable", "false")
                }
                TlsMode.AUTO -> {
                    // Should never hit AUTO here - resolve() collapses it
                    // to a concrete mode before we build the session.
                    // Defensive fallback: treat as NONE.
                    put("mail.smtp.starttls.enable", "false")
                    put("mail.smtp.ssl.enable", "false")
                }
            }
        }

        val authenticator = object : Authenticator() {
            override fun getPasswordAuthentication(): PasswordAuthentication =
                PasswordAuthentication(account.username, account.password)
        }

        return Session.getInstance(props, authenticator)
    }

    /**
     * Build the MIME message. Handles three body shapes:
     *
     *  - HTML only       -> single MimeMessage with HTML content type
     *  - Text only       -> single MimeMessage with text content type
     *  - HTML + text     -> multipart/alternative
     *  - +attachments    -> multipart/mixed wrapping the above
     */
    private fun buildMessage(
        session: Session,
        to: List<String>,
        subject: String,
        htmlBody: String?,
        textBody: String?,
        cc: List<String>,
        bcc: List<String>,
        attachments: List<EmailAttachment>,
        extraHeaders: Map<String, String>,
    ): MimeMessage {
        val message = MimeMessage(session)

        // From address - use fromName if set ("Robert" <robert@x.com>),
        // else bare address.
        val fromAddr = if (account.fromName.isNotBlank()) {
            InternetAddress(account.fromEmail, account.fromName, "UTF-8")
        } else {
            InternetAddress(account.fromEmail)
        }
        message.setFrom(fromAddr)

        message.setRecipients(
            Message.RecipientType.TO,
            to.map { InternetAddress(it.trim()) }.toTypedArray()
        )
        if (cc.isNotEmpty()) {
            message.setRecipients(
                Message.RecipientType.CC,
                cc.map { InternetAddress(it.trim()) }.toTypedArray()
            )
        }
        if (bcc.isNotEmpty()) {
            message.setRecipients(
                Message.RecipientType.BCC,
                bcc.map { InternetAddress(it.trim()) }.toTypedArray()
            )
        }
        message.subject = subject.ifBlank { "(no subject)" }

        // Extra RFC 822 headers - reply threading (In-Reply-To,
        // References) and the X-BabyBot-Auto autonomous-reply marker.
        // Set verbatim; caller owns correctness of the values.
        for ((name, value) in extraHeaders) {
            if (name.isNotBlank() && value.isNotBlank()) {
                message.setHeader(name, value)
            }
        }
        message.sentDate = java.util.Date()

        // Build the body. Three shapes (see KDoc above).
        val bodyPart: MimeBodyPart? = when {
            htmlBody != null && textBody != null -> {
                // multipart/alternative - both versions, recipient's
                // client picks. Order matters: text first, HTML last
                // (per RFC 2046 the LAST part is the preferred one).
                val alternative = MimeMultipart("alternative")
                val textPart = MimeBodyPart().apply {
                    setText(textBody, "UTF-8")
                }
                val htmlPart = MimeBodyPart().apply {
                    setContent(htmlBody, "text/html; charset=UTF-8")
                }
                alternative.addBodyPart(textPart)
                alternative.addBodyPart(htmlPart)

                if (attachments.isEmpty()) {
                    message.setContent(alternative)
                    null
                } else {
                    MimeBodyPart().apply { setContent(alternative) }
                }
            }
            htmlBody != null -> {
                if (attachments.isEmpty()) {
                    message.setContent(htmlBody, "text/html; charset=UTF-8")
                    null
                } else {
                    MimeBodyPart().apply {
                        setContent(htmlBody, "text/html; charset=UTF-8")
                    }
                }
            }
            textBody != null -> {
                if (attachments.isEmpty()) {
                    message.setText(textBody, "UTF-8")
                    null
                } else {
                    MimeBodyPart().apply { setText(textBody, "UTF-8") }
                }
            }
            else -> null  // Caught by validation above, but keep compiler happy.
        }

        if (attachments.isNotEmpty() && bodyPart != null) {
            // multipart/mixed: body part(s) + each attachment as a part.
            val mixed = MimeMultipart("mixed")
            mixed.addBodyPart(bodyPart)
            for (att in attachments) {
                val attachmentPart = MimeBodyPart().apply {
                    val mime = att.mimeType.ifBlank { "application/octet-stream" }
                    dataHandler = javax.activation.DataHandler(
                        ByteArrayDataSource(att.data, mime)
                    )
                    fileName = att.filename
                }
                mixed.addBodyPart(attachmentPart)
            }
            message.setContent(mixed)
        }

        // X-Mailer header so recipients can identify BabyBot-sent mail.
        message.setHeader("X-Mailer", "BabyBot")

        message.saveChanges()
        return message
    }
}
