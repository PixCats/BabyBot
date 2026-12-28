package baby.bot.app.email

/**
 * Builds the right [EmailClient] for an [EmailAccount].
 *
 * Mirrors [baby.bot.app.managers.ClientFactory.forBackend] - one
 * function, type-based dispatch, room to grow. When we add HTTP-API
 * providers (Resend, SendGrid) this is the only place that learns
 * about them; everything downstream uses [EmailClient].
 */
object EmailClientFactory {
    fun forAccount(account: EmailAccount): EmailClient = when (account.type) {
        EmailAccountType.SMTP -> SmtpEmailClient(account)
    }
}
