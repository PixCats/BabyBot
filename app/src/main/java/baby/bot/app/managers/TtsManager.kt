package baby.bot.app.managers

import android.content.Context
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.speech.tts.Voice
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.util.Locale
import java.util.UUID

/**
 * Text-to-Speech wrapper using Android's built-in engine.
 *
 * Important behaviour:
 * - The phone/device language is treated as the PRIMARY TTS language.
 * - The voice chosen in Settings is treated as an OPTIONAL SECONDARY voice/language.
 * - speak(text) detects whether the text looks closer to the primary or secondary language.
 * - TTS then switches voice/language just before speaking.
 *
 * This avoids the old behaviour where picking a Romanian/Hungarian/etc voice replaced
 * the phone/default language globally and made every response speak with that one voice.
 */
object TtsManager {

    private const val TAG = "TtsManager"

    /** A user-facing voice option for the settings picker. */
    data class VoiceOption(
        val name: String,        // system identifier, e.g. "en-gb-x-gba-local"
        val displayName: String, // human-friendly for the picker
        val locale: Locale,
        val isNetwork: Boolean,  // needs internet
        val quality: Int         // Voice.QUALITY_VERY_LOW..VERY_HIGH
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    private var tts: TextToSpeech? = null
    private var ready = false
    private var initialised = false

    private val primaryLocale: Locale by lazy { normalizeLocale(Locale.getDefault()) }

    // This is now the optional secondary voice selected by the user.
    private var pendingSecondaryVoiceName: String? = null

    // Fallback secondary language from the existing STT language menu.
    // This fixes the case where the user selected "Română" in the language
    // menu, but did not pick/save a specific Romanian TTS voice.
    private var pendingSecondaryLanguageTag: String? = null

    private var activeVoiceName: String? = null
    private var activeLocale: Locale? = null

    private val _enabled = MutableStateFlow(false)
    val enabled: StateFlow<Boolean> = _enabled.asStateFlow()

    private val _speechRate = MutableStateFlow(1.0f)
    val speechRate: StateFlow<Float> = _speechRate.asStateFlow()

    private val _pitch = MutableStateFlow(1.0f)
    val pitch: StateFlow<Float> = _pitch.asStateFlow()

    private val _speaking = MutableStateFlow(false)
    val speaking: StateFlow<Boolean> = _speaking.asStateFlow()

    // Kept with the old public name so your UI does not need to change.
    // Think of this as "secondary selected voice" now.
    private val _selectedVoiceName = MutableStateFlow<String?>(null)
    val selectedVoiceName: StateFlow<String?> = _selectedVoiceName.asStateFlow()

    private val _availableVoices = MutableStateFlow<List<VoiceOption>>(emptyList())
    val availableVoices: StateFlow<List<VoiceOption>> = _availableVoices.asStateFlow()

    fun init(ctx: Context) {
        if (tts != null && ready) return

        val appCtx = ctx.applicationContext

        try { tts?.shutdown() } catch (_: Exception) {}
        tts = null
        ready = false

        scope.launch {
            _enabled.value = PersistenceManager.loadTtsEnabled(appCtx)
            _speechRate.value = PersistenceManager.loadTtsRate(appCtx)
            _pitch.value = PersistenceManager.loadTtsPitch(appCtx)
            pendingSecondaryVoiceName = PersistenceManager.loadTtsVoiceName(appCtx)?.takeIf { it.isNotBlank() }
            pendingSecondaryLanguageTag = PersistenceManager.loadSttLanguageTag(appCtx)?.takeIf { it.isNotBlank() }
            _selectedVoiceName.value = pendingSecondaryVoiceName
        }

        tts = TextToSpeech(appCtx) { status ->
            if (status == TextToSpeech.SUCCESS) {
                ready = true

                tts?.setSpeechRate(_speechRate.value)
                tts?.setPitch(_pitch.value)
                tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                    override fun onStart(utteranceId: String?) { _speaking.value = true }
                    override fun onDone(utteranceId: String?) { _speaking.value = false }
                    @Deprecated("Deprecated in Java")
                    override fun onError(utteranceId: String?) { _speaking.value = false }
                })

                refreshVoices()

                // Start from the phone/default language. The selected voice is only used
                // when the text looks like that secondary language.
                applyBestVoiceForLocale(primaryLocale, force = true)

                Log.d(
                    TAG,
                    "init(): primary=${primaryLocale.toLanguageTag()} secondaryVoice=$pendingSecondaryVoiceName"
                )
            } else {
                ready = false
                Log.w(TAG, "init(): TextToSpeech engine failed with status=$status")
            }
        }
        initialised = true
    }

    private fun refreshVoices() {
        val voices = tts?.voices?.mapNotNull { v ->
            try {
                VoiceOption(
                    name = v.name,
                    displayName = prettyName(v),
                    locale = normalizeLocale(v.locale),
                    isNetwork = v.isNetworkConnectionRequired,
                    quality = v.quality
                )
            } catch (_: Exception) { null }
        }.orEmpty()
            .sortedWith(
                compareByDescending<VoiceOption> { it.quality }
                    .thenBy { it.isNetwork }
                    .thenBy { it.displayName }
            )

        _availableVoices.value = voices
    }

    /**
     * Android voice names look like "en-gb-x-gba-local" which is useless to users.
     * Build something like "English (United Kingdom) · Local · High · local".
     */
    private fun prettyName(v: Voice): String {
        val locale = normalizeLocale(v.locale)
        val lang = locale.displayLanguage.ifBlank { locale.language }
        val country = locale.displayCountry.ifBlank { null }
        val qualityTag = qualityTag(v.quality)
        val networkTag = if (v.isNetworkConnectionRequired) "Network" else "Local"
        val base = if (country != null) "$lang ($country)" else lang
        val variantTag = v.name.substringAfterLast("-").take(6).ifBlank { "voice" }
        return "$base · $networkTag · $qualityTag · $variantTag"
    }

    private fun qualityTag(q: Int): String = when {
        q >= Voice.QUALITY_VERY_HIGH -> "Very High"
        q >= Voice.QUALITY_HIGH -> "High"
        q >= Voice.QUALITY_NORMAL -> "Normal"
        q >= Voice.QUALITY_LOW -> "Low"
        else -> "Very Low"
    }

    fun setEnabled(ctx: Context, value: Boolean) {
        _enabled.value = value
        if (!value) stop()
        scope.launch { PersistenceManager.saveTtsEnabled(ctx.applicationContext, value) }
    }

    fun setSpeechRate(ctx: Context, rate: Float) {
        val clamped = rate.coerceIn(0.5f, 2.0f)
        _speechRate.value = clamped
        tts?.setSpeechRate(clamped)
        scope.launch { PersistenceManager.saveTtsRate(ctx.applicationContext, clamped) }
    }

    fun setPitch(ctx: Context, pitch: Float) {
        val clamped = pitch.coerceIn(0.5f, 2.0f)
        _pitch.value = clamped
        tts?.setPitch(clamped)
        scope.launch { PersistenceManager.saveTtsPitch(ctx.applicationContext, clamped) }
    }

    /**
     * Existing UI calls this when the user picks a voice.
     * We keep the function name, but behaviour is now:
     * selected voice = secondary voice, not permanent replacement for everything.
     */
    fun setVoice(ctx: Context, voiceName: String) {
        val clean = voiceName.takeIf { it.isNotBlank() }
        pendingSecondaryVoiceName = clean
        _selectedVoiceName.value = clean
        scope.launch { PersistenceManager.saveTtsVoiceName(ctx.applicationContext, clean.orEmpty()) }

        val secondaryLocale = secondaryLocale()
        Log.d(
            TAG,
            "setVoice(): secondaryVoice=${clean ?: "none"} secondaryLocale=${secondaryLocale?.toLanguageTag()} primary=${primaryLocale.toLanguageTag()}"
        )
    }

    /**
     * Call this from the same menu that calls SttManager.setLanguageTag(), if
     * you want TTS to immediately know the selected secondary language too.
     * Even if you do not call it, secondaryLocale() also reads SttManager live.
     */
    fun setSecondaryLanguageTag(ctx: Context, tag: String) {
        val clean = normalizeLanguageTag(tag).takeIf { it.isNotBlank() }
        pendingSecondaryLanguageTag = clean
        scope.launch { PersistenceManager.saveSttLanguageTag(ctx.applicationContext, clean.orEmpty()) }
        Log.d(
            TAG,
            "setSecondaryLanguageTag(): secondaryLanguage=${clean ?: "none"} primary=${primaryLocale.toLanguageTag()}"
        )
    }

    /** Optional helper if later you add a "clear secondary voice" button. */
    fun clearSecondaryVoice(ctx: Context) {
        pendingSecondaryVoiceName = null
        _selectedVoiceName.value = null
        activeVoiceName = null
        activeLocale = null
        applyBestVoiceForLocale(primaryLocale, force = true)
        scope.launch { PersistenceManager.saveTtsVoiceName(ctx.applicationContext, "") }
    }

    fun speak(text: String) {
        if (!_enabled.value || !ready) return

        val cleaned = cleanTextForSpeech(text)
        if (cleaned.isBlank()) return

        val chosenLocale = chooseLocaleForText(cleaned)
        applyBestVoiceForLocale(chosenLocale, force = false)

        val id = UUID.randomUUID().toString()
        Log.d(
            TAG,
            "speak(): chosen=${chosenLocale.toLanguageTag()} primary=${primaryLocale.toLanguageTag()} secondary=${secondaryLocale()?.toLanguageTag()} voice=$activeVoiceName text='${cleaned.take(80)}'"
        )
        // Set speaking flag IMMEDIATELY so any auto-listen watcher knows
        // TTS intent is live. The TextToSpeech engine fires onStart
        // asynchronously some milliseconds later when audio actually
        // begins; without this synchronous set, the hands-free watcher
        // races to open the mic in the gap (which then either blocks
        // TTS audio routing or causes bleed-back). onDone correctly
        // resets the flag when the utterance finishes.
        _speaking.value = true
        tts?.speak(cleaned, TextToSpeech.QUEUE_FLUSH, null, id)
    }

    /** Speak a short sample - used by the voice picker to preview voices. */
    fun speakSample(voiceName: String) {
        if (!ready) return

        val voice = tts?.voices?.firstOrNull { it.name == voiceName }
        val sampleLocale = normalizeLocale(voice?.locale ?: primaryLocale)

        applyVoiceByName(voiceName)
        val sample = sampleTextFor(sampleLocale)
        val id = UUID.randomUUID().toString()
        tts?.speak(sample, TextToSpeech.QUEUE_FLUSH, null, id)
    }

    fun stop() {
        tts?.stop()
        _speaking.value = false
    }

    fun shutdown() {
        try { tts?.shutdown() } catch (_: Exception) {}
        tts = null
        ready = false
    }

    private fun secondaryLocale(): Locale? {
        // 1) Best case: user picked an exact TTS voice.
        val name = pendingSecondaryVoiceName?.takeIf { it.isNotBlank() }
        val fromVoice = name
            ?.let { voiceName -> tts?.voices?.firstOrNull { it.name == voiceName } }
            ?.locale
            ?.let { normalizeLocale(it) }
        if (fromVoice != null) return fromVoice

        // 2) Fallback: use the existing STT language menu selection.
        val liveSttTag = runCatching { SttManager.languageTag.value }.getOrNull()
        val tag = normalizeLanguageTag(liveSttTag)
            .ifBlank { normalizeLanguageTag(pendingSecondaryLanguageTag) }

        return tag.takeIf { it.isNotBlank() }
            ?.let { Locale.forLanguageTag(it) }
            ?.let { normalizeLocale(it) }
    }

    private fun chooseLocaleForText(text: String): Locale {
        val secondary = secondaryLocale() ?: return primaryLocale

        // If both voices are the same language, there is nothing useful to switch.
        if (secondary.language.equals(primaryLocale.language, ignoreCase = true)) {
            return primaryLocale
        }

        val primaryScore = scoreTextForLocale(text, primaryLocale)
        val secondaryScore = scoreTextForLocale(text, secondary)

        Log.d(
            TAG,
            "chooseLocaleForText(): primary=${primaryLocale.toLanguageTag()} score=$primaryScore secondary=${secondary.toLanguageTag()} score=$secondaryScore"
        )

        // Need a small margin so random short text does not bounce voices constantly.
        return if (secondaryScore >= primaryScore + 2) secondary else primaryLocale
    }

    private fun applyBestVoiceForLocale(locale: Locale, force: Boolean) {
        if (!force && activeLocale?.language == locale.language && activeLocale?.country == locale.country) return

        val secondaryName = pendingSecondaryVoiceName?.takeIf { it.isNotBlank() }
        val secondaryVoice = secondaryName?.let { name -> tts?.voices?.firstOrNull { it.name == name } }

        // If the selected secondary voice matches the target language, use it first.
        if (secondaryVoice != null && secondaryVoice.locale.language.equals(locale.language, ignoreCase = true)) {
            applyVoice(secondaryVoice)
            return
        }

        val best = findBestVoiceForLocale(locale)
        if (best != null) {
            applyVoice(best)
            return
        }

        // Final fallback: ask TTS engine to use the locale even if we did not find a voice object.
        try {
            val result = tts?.setLanguage(locale)
            activeLocale = locale
            activeVoiceName = null
            Log.d(TAG, "applyBestVoiceForLocale(): setLanguage(${locale.toLanguageTag()}) result=$result")
        } catch (e: Exception) {
            Log.w(TAG, "applyBestVoiceForLocale(): failed for ${locale.toLanguageTag()}", e)
        }
    }

    private fun findBestVoiceForLocale(locale: Locale): Voice? {
        val voices = tts?.voices.orEmpty()
        if (voices.isEmpty()) return null

        val exact = voices.filter {
            it.locale.language.equals(locale.language, ignoreCase = true) &&
                    it.locale.country.equals(locale.country, ignoreCase = true)
        }

        val sameLanguage = voices.filter {
            it.locale.language.equals(locale.language, ignoreCase = true)
        }

        return (exact.ifEmpty { sameLanguage })
            .sortedWith(
                compareByDescending<Voice> { it.quality }
                    .thenBy { it.isNetworkConnectionRequired }
                    .thenBy { it.name }
            )
            .firstOrNull()
    }

    private fun applyVoiceByName(name: String) {
        val match = tts?.voices?.firstOrNull { it.name == name } ?: return
        applyVoice(match)
    }

    private fun applyVoice(voice: Voice) {
        try {
            tts?.voice = voice
            activeVoiceName = voice.name
            activeLocale = normalizeLocale(voice.locale)
            Log.d(TAG, "applyVoice(): ${voice.name} locale=${voice.locale.toLanguageTag()}")
        } catch (e: Exception) {
            Log.w(TAG, "applyVoice(): failed ${voice.name}", e)
        }
    }

    private fun normalizeLanguageTag(tag: String?): String {
        val clean = tag
            ?.trim()
            ?.replace('_', '-')
            .orEmpty()

        if (clean.isBlank()) return ""

        return when {
            clean.equals("auto", true) -> ""
            clean.equals("system", true) -> ""
            clean.equals("default", true) -> ""

            clean.equals("en", true) -> "en-GB"
            clean.equals("en-UK", true) -> "en-GB"
            clean.equals("en-GB", true) -> "en-GB"
            clean.equals("en-US", true) -> "en-US"

            clean.equals("ro", true) -> "ro-RO"
            clean.equals("ro-RO", true) -> "ro-RO"

            clean.equals("hu", true) -> "hu-HU"
            clean.equals("hu-HU", true) -> "hu-HU"

            clean.equals("it", true) -> "it-IT"
            clean.equals("it-IT", true) -> "it-IT"

            clean.equals("es", true) -> "es-ES"
            clean.equals("es-ES", true) -> "es-ES"
            clean.equals("es-MX", true) -> "es-MX"

            clean.equals("fr", true) -> "fr-FR"
            clean.equals("fr-FR", true) -> "fr-FR"

            clean.equals("de", true) -> "de-DE"
            clean.equals("de-DE", true) -> "de-DE"

            clean.equals("pt", true) -> "pt-PT"
            clean.equals("pt-PT", true) -> "pt-PT"
            clean.equals("pt-BR", true) -> "pt-BR"

            else -> clean
        }
    }

    private fun normalizeLocale(locale: Locale): Locale {
        // Keep common country variants stable. This helps matching STT/TTS language tags.
        return when (locale.language.lowercase(Locale.ROOT)) {
            "en" -> if (locale.country.isBlank()) Locale.UK else locale
            "ro" -> Locale("ro", "RO")
            "hu" -> Locale("hu", "HU")
            "es" -> if (locale.country.isBlank()) Locale("es", "ES") else locale
            "it" -> Locale("it", "IT")
            "fr" -> Locale("fr", "FR")
            "de" -> Locale("de", "DE")
            "pt" -> if (locale.country.isBlank()) Locale("pt", "PT") else locale
            else -> locale
        }
    }

    private fun scoreTextForLocale(text: String, locale: Locale): Int {
        val lang = locale.language.lowercase(Locale.ROOT)
        val lower = text.lowercase(Locale.ROOT)
        val words = lower.split(Regex("[^\\p{L}']+")).filter { it.isNotBlank() }
        if (words.isEmpty()) return 0

        var score = 0

        // Strong signals from characters that almost never belong to English.
        score += when (lang) {
            "ro" -> countAny(lower, "ăâîșşțţ") * 3
            "hu" -> countAny(lower, "áéíóöőúüű") * 3
            "es" -> countAny(lower, "áéíóúüñ¿¡") * 3
            "it" -> countAny(lower, "àèéìíîòóùú") * 2
            "fr" -> countAny(lower, "àâæçéèêëîïôœùûüÿ") * 2
            "de" -> countAny(lower, "äöüß") * 3
            "pt" -> countAny(lower, "áâãàçéêíóôõú") * 2
            "pl" -> countAny(lower, "ąćęłńóśźż") * 3
            "cs", "sk" -> countAny(lower, "áčďéěíľĺňóôřšťúůýž") * 2
            "tr" -> countAny(lower, "çğıöşü") * 3
            "ru", "uk", "bg" -> lower.count { it in '\u0400'..'\u04FF' } * 3
            "el" -> lower.count { it in '\u0370'..'\u03FF' } * 3
            "ar", "fa", "ur" -> lower.count { it in '\u0600'..'\u06FF' } * 3
            "he" -> lower.count { it in '\u0590'..'\u05FF' } * 3
            "hi", "mr", "ne" -> lower.count { it in '\u0900'..'\u097F' } * 3
            "zh" -> lower.count { it in '\u4E00'..'\u9FFF' } * 3
            "ja" -> lower.count { it in '\u3040'..'\u30FF' || it in '\u4E00'..'\u9FFF' } * 3
            "ko" -> lower.count { it in '\uAC00'..'\uD7AF' } * 3
            "th" -> lower.count { it in '\u0E00'..'\u0E7F' } * 3
            else -> 0
        }

        val stopwords = languageStopwords[lang].orEmpty()
        if (stopwords.isNotEmpty()) {
            words.forEach { w ->
                if (w in stopwords) score += 2
            }
        }

        return score
    }

    private fun countAny(text: String, chars: String): Int {
        val set = chars.toSet()
        return text.count { it in set }
    }

    private fun sampleTextFor(locale: Locale): String {
        return when (locale.language.lowercase(Locale.ROOT)) {
            "ro" -> "Salut, sunt BabyBot. Așa sună vocea mea."
            "hu" -> "Szia, BabyBot vagyok. Így hangzik a hangom."
            "es" -> "Hola, soy BabyBot. Así suena mi voz."
            "it" -> "Ciao, sono BabyBot. Questa è la mia voce."
            "fr" -> "Bonjour, je suis BabyBot. Voilà ma voix."
            "de" -> "Hallo, ich bin BabyBot. So klingt meine Stimme."
            "pt" -> "Olá, eu sou o BabyBot. Esta é a minha voz."
            else -> "Hi, I'm BabyBot. This is how I sound."
        }
    }

    private fun cleanTextForSpeech(text: String): String {
        var t = text
        // Drop emoji + symbol chars
        t = t.replace(Regex("[\\p{So}\\p{Cn}\\p{Cs}]"), "")
        // Drop common markdown inline markers
        t = t.replace(Regex("[*_`~]+"), "")
        // Strip markdown header markers: "### Title" -> "Title"
        // (and "##" / "#" too). Matches 1-6 leading '#' chars followed
        // by a space, at start of line. We REQUIRE a space after the
        // hashes so mid-sentence "#1" or color codes "#abc" stay intact.
        t = t.replace(Regex("(?m)^#{1,6}\\s+"), "")
        // Strip leading blockquote markers ("> quoted") - the marker
        // itself isn't spoken usefully ("greater than"), the content is.
        t = t.replace(Regex("(?m)^>\\s+"), "")
        // Drop leading tool-bubble prefixes
        t = t.removePrefix("🔧").removePrefix("↳").removePrefix("⚠️")
        // Collapse whitespace
        t = t.replace(Regex("\\s+"), " ").trim()
        return t
    }

    private val languageStopwords: Map<String, Set<String>> = mapOf(
        "en" to setOf(
            "the", "and", "you", "are", "is", "it", "that", "this", "with", "for", "not", "can", "have", "your", "from", "what", "when", "where", "how", "hello", "thanks", "please", "because"
        ),
        "ro" to setOf(
            "și", "si", "este", "sunt", "e", "eu", "tu", "noi", "voi", "da", "nu", "cum", "ce", "unde", "cand", "când", "pentru", "din", "la", "cu", "pe", "care", "asta", "acum", "salut", "mulțumesc", "multumesc"
        ),
        "hu" to setOf(
            "és", "vagy", "van", "nem", "igen", "hogy", "mit", "mi", "hol", "mikor", "hogyan", "ez", "az", "egy", "a", "azt", "nekem", "veled", "szia", "köszönöm", "koszonom"
        ),
        "es" to setOf(
            "el", "la", "los", "las", "y", "es", "soy", "eres", "que", "qué", "como", "cómo", "donde", "dónde", "cuando", "cuándo", "para", "con", "por", "hola", "gracias", "usted", "tú"
        ),
        "it" to setOf(
            "il", "la", "lo", "gli", "le", "e", "è", "sono", "sei", "che", "come", "dove", "quando", "per", "con", "ciao", "grazie", "questo", "questa"
        ),
        "fr" to setOf(
            "le", "la", "les", "et", "est", "suis", "es", "que", "quoi", "comment", "où", "quand", "pour", "avec", "bonjour", "merci", "vous", "toi", "ce", "cette"
        ),
        "de" to setOf(
            "der", "die", "das", "und", "ist", "bin", "bist", "nicht", "was", "wie", "wo", "wann", "für", "mit", "hallo", "danke", "du", "sie", "ich"
        ),
        "pt" to setOf(
            "o", "a", "os", "as", "e", "é", "sou", "és", "que", "como", "onde", "quando", "para", "com", "por", "olá", "obrigado", "obrigada", "você"
        )
    )
}
