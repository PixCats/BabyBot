package baby.bot.app.managers

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.util.Locale

/**
 * BabyBot speech-to-text manager.
 *
 * Important rules used here:
 * 1) Partial results are ONLY a live preview. They are not permanently appended.
 * 2) Final results are merged into committedText.
 * 3) Tap-to-send uses stopListening() and waits briefly for onResults().
 * 4) If Android never sends onResults(), we fall back to the best live partial.
 *
 * This fixes:
 * - repeated words from unstable partials: "hello hello hello"
 * - missing last word when the user taps send too fast
 * - stale callbacks from an old recognizer session polluting a new session
 */
object SttManager {

    private const val TAG = "SttManager"

    // How long tap-to-send waits for Android to deliver onResults().
    // 600-900ms is the useful range. 700ms is a good balance.
    private const val FINAL_RESULT_GRACE_MS = 700L

    // Delay between automatic chunks while holding/talking for a long time.
    private const val RESTART_CHUNK_DELAY_MS = 120L

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    private var recognizer: SpeechRecognizer? = null
    private var appContext: Context? = null
    private var initialised = false

    private var onFinal: ((String) -> Unit)? = null

    /**
     * Session version. Every start/stop/send increments this.
     * Listener callbacks carry the session they were created for.
     * If the IDs do not match, that callback is stale and ignored.
     */
    @Volatile
    private var currentSessionId: Long = 0L

    @Volatile
    private var recording: Boolean = false

    @Volatile
    private var finishing: Boolean = false

    /**
     * Text that came from onResults(). This is stable/final.
     */
    private var committedText: String = ""

    /**
     * Text that came from onPartialResults(). This is only preview/fallback.
     */
    private var livePartial: String = ""

    private var finishJob: Job? = null
    private var heartbeatJob: Job? = null

    private val _listening = MutableStateFlow(false)
    val listening: StateFlow<Boolean> = _listening.asStateFlow()

    private val _partialText = MutableStateFlow("")
    val partialText: StateFlow<String> = _partialText.asStateFlow()

    private val _error = MutableStateFlow<String?>(null)
    val error: StateFlow<String?> = _error.asStateFlow()

    /**
     * Tracks whether this STT session has acquired a foreground-service
     * reference. SttManager auto-restarts speech-recognition chunks; we
     * must acquire ONCE per logical session (start..stop) not per chunk
     * or the ref-count balloons.
     */
    @Volatile
    private var serviceAcquiredForSession: Boolean = false

    /**
     * Hands-free mode flag set per session. When true:
     *   - After a final result, schedule a silence timer; if no new
     *     speech arrives, auto-fire stopAndSend() so the LLM gets the
     *     message without the user having to tap send.
     *   - On NO_MATCH error with committed text already present, send
     *     immediately instead of restarting (user finished talking).
     * Push-to-talk mode keeps the old behaviour: accumulate forever,
     * send only when the user taps the mic button.
     */
    @Volatile
    private var handsFreeMode: Boolean = false

    /** Silence-fire timer for hands-free mode. */
    private var silenceFireJob: Job? = null

    /**
     * Window after the last final result before auto-sending. Tuned
     * for natural speech rhythm: short enough to feel responsive,
     * long enough that mid-sentence pauses don't truncate.
     */
    private const val HANDS_FREE_SILENCE_MS = 1200L

    private fun acquireServiceForSession() {
        if (serviceAcquiredForSession) return
        val ctx = appContext ?: return
        try {
            baby.bot.app.services.BackgroundWorkService.acquire(ctx)
            serviceAcquiredForSession = true
            Log.d(TAG, "acquireServiceForSession(): foreground service acquired for STT")
        } catch (e: Exception) {
            Log.w(TAG, "acquireServiceForSession(): failed", e)
        }
    }

    private fun releaseServiceForSession() {
        if (!serviceAcquiredForSession) return
        val ctx = appContext ?: return
        serviceAcquiredForSession = false
        try {
            baby.bot.app.services.BackgroundWorkService.release(ctx)
            Log.d(TAG, "releaseServiceForSession(): foreground service released for STT")
        } catch (e: Exception) {
            Log.w(TAG, "releaseServiceForSession(): failed", e)
        }
    }

    private fun scheduleHandsFreeSilenceFire() {
        silenceFireJob?.cancel()
        silenceFireJob = scope.launch {
            delay(HANDS_FREE_SILENCE_MS)
            if (!recording || !handsFreeMode) return@launch
            if (committedText.isBlank() && livePartial.isBlank()) return@launch
            Log.d(TAG, "scheduleHandsFreeSilenceFire(): firing stopAndSend after silence")
            stopAndSend()
        }
    }

    private fun cancelHandsFreeSilenceFire() {
        silenceFireJob?.cancel()
        silenceFireJob = null
    }

    /**
     * Secondary speech language selected by the user.
     *
     * Empty string = no secondary language. In that case we use only the
     * device/default language.
     *
     * Important: this value no longer replaces the device language.
     * It is added beside the device language so Android can switch between:
     *
     *   primary/device language + secondary/user language
     *
     * Example:
     *   device language = en-GB
     *   secondary = ro-RO
     *   active recognizer languages = [en-GB, ro-RO]
     */
    private val _languageTag = MutableStateFlow("")
    val languageTag: StateFlow<String> = _languageTag.asStateFlow()

    /**
     * Hint for the next recognition session. This changes after Android reports
     * a detected language, but it never removes/replaces the device language.
     */
    private var lastSuccessfulLanguageTag: String = normalizeLanguageTag(
        Locale.getDefault().toLanguageTag()
    ).ifBlank { "en-GB" }

    /**
     * Some Android recognizers ignore the Android 14 language switching extras.
     * When that happens we fall back to explicitly forcing one of the two active
     * languages per recognition session.
     */
    private var nativeLanguageSwitchSeen: Boolean = false
    private var lastAttemptedLanguageTag: String = lastSuccessfulLanguageTag

    fun setLanguageTag(ctx: Context, tag: String) {
        val clean = normalizeLanguageTag(tag.trim())
        _languageTag.value = clean

        lastSuccessfulLanguageTag = if (clean.isNotBlank()) {
            clean
        } else {
            getPrimaryDeviceLanguageTag()
        }

        scope.launch(Dispatchers.IO) {
            PersistenceManager.saveSttLanguageTag(
                ctx.applicationContext,
                _languageTag.value
            )
        }
    }
    fun isAvailable(ctx: Context): Boolean {
        return SpeechRecognizer.isRecognitionAvailable(ctx.applicationContext)
    }

    fun init(ctx: Context) {
        if (initialised) return
        initialised = true
        appContext = ctx.applicationContext

        scope.launch(Dispatchers.IO) {
            val saved = normalizeLanguageTag(
                PersistenceManager.loadSttLanguageTag(ctx.applicationContext)
            )
            if (saved.isNotBlank()) {
                _languageTag.value = saved
                lastSuccessfulLanguageTag = saved
            } else {
                lastSuccessfulLanguageTag = getPrimaryDeviceLanguageTag()
            }
        }
        // Warm one recognizer so first tap is faster.
        try {
            if (isAvailable(ctx.applicationContext)) {
                recognizer = SpeechRecognizer.createSpeechRecognizer(ctx.applicationContext)
                Log.d(TAG, "init(): pre-warmed SpeechRecognizer")
            }
        } catch (e: Exception) {
            Log.w(TAG, "init(): failed to pre-warm recognizer", e)
        }
    }

    fun start(
        ctx: Context,
        handsFree: Boolean = false,
        onFinalTranscript: (String) -> Unit
    ) {
        val appCtx = ctx.applicationContext
        appContext = appCtx

        Log.d(TAG, "start() called handsFree=$handsFree")

        if (!isAvailable(appCtx)) {
            Log.w(TAG, "start() aborted: SpeechRecognizer not available")
            _error.value = "Speech recognition isn't available on this device."
            return
        }

        // Stop TTS before opening the mic, otherwise some devices silently fail.
        try {
            TtsManager.stop()
        } catch (_: Exception) {
        }

        scope.launch {
            val granted = PermissionManager.request(
                appCtx,
                android.Manifest.permission.RECORD_AUDIO
            )
            if (!granted) {
                Log.w(TAG, "start() aborted: RECORD_AUDIO not granted")
                _error.value = "Microphone permission is needed to use voice input."
                return@launch
            }

            // New speech session.
            val sessionId = ++currentSessionId
            Log.d(TAG, "start(): new session id=$sessionId")

            // Reset per-session flags.
            handsFreeMode = handsFree
            silenceFireJob?.cancel()
            silenceFireJob = null

            // Acquire foreground service so always-listen survives the
            // app being backgrounded. Released on stop()/finishAndSend.
            acquireServiceForSession()

            finishJob?.cancel()
            finishing = false
            recording = true
            onFinal = onFinalTranscript
            committedText = ""
            livePartial = ""
            _partialText.value = ""
            _error.value = null
            _listening.value = false

            if (recognizer == null) {
                Log.d(TAG, "start(): creating recognizer")
                recognizer = SpeechRecognizer.createSpeechRecognizer(appCtx)
                // Cold binding can be slightly async. This avoids dropped starts.
                delay(180)
                if (sessionId != currentSessionId || !recording) {
                    Log.d(TAG, "start(): session superseded during cold create")
                    return@launch
                }
            }

            recognizer?.setRecognitionListener(makeListener(sessionId))
            beginChunk(appCtx, sessionId)
        }
    }

    /**
     * Tap-to-send.
     * Do NOT cancel/destroy immediately. That is what loses the last word.
     */
    fun stopAndSend() {
        Log.d(
            TAG,
            "stopAndSend() called recording=$recording finishing=$finishing committed='$committedText' partial='$livePartial'"
        )

        if (!recording && !finishing) return

        recording = false
        finishing = true
        _listening.value = false
        cancelHeartbeat()

        // Ask Android to finish the current utterance and deliver onResults().
        try {
            recognizer?.stopListening()
        } catch (e: Exception) {
            Log.w(TAG, "stopAndSend(): stopListening failed, using fallback", e)
        }

        finishJob?.cancel()
        finishJob = scope.launch {
            delay(FINAL_RESULT_GRACE_MS)
            Log.d(TAG, "stopAndSend(): grace timeout, sending fallback")
            finishAndSend()
        }
    }

    /**
     * Stop without sending anything.
     */
    fun stop() {
        Log.d(TAG, "stop() called")

        currentSessionId++
        recording = false
        finishing = false
        onFinal = null
        committedText = ""
        livePartial = ""
        finishJob?.cancel()
        finishJob = null
        cancelHeartbeat()
        cancelHandsFreeSilenceFire()
        handsFreeMode = false

        _listening.value = false
        _partialText.value = ""

        try {
            recognizer?.cancel()
        } catch (_: Exception) {
        }
        try {
            recognizer?.destroy()
        } catch (_: Exception) {
        }
        recognizer = null

        releaseServiceForSession()

        rewarmRecognizerAsync()
    }

    fun shutdown() {
        Log.d(TAG, "shutdown() called")
        stop()
        try {
            recognizer?.destroy()
        } catch (_: Exception) {
        }
        recognizer = null
    }

    private fun beginChunk(appCtx: Context, sessionId: Long) {
        if (sessionId != currentSessionId || !recording) return

        val primaryLang = getPrimaryDeviceLanguageTag()
        val secondaryLang = _languageTag.value.trim().takeIf { it.isNotBlank() }
        val activeLanguages = getActiveRecognizerLanguages()
        val twoLanguageMode = activeLanguages.size > 1

        // If native language switching never fires on this device, force the
        // current hint language. This is much more reliable than hoping Android
        // will auto-switch when it already proved it will not.
        val forcedLanguage = if (twoLanguageMode && !nativeLanguageSwitchSeen) {
            normalizeLanguageTag(lastSuccessfulLanguageTag).takeIf { forced ->
                forced.isNotBlank() && activeLanguages.any { it.equals(forced, ignoreCase = true) }
            } ?: activeLanguages.first()
        } else {
            null
        }

        lastAttemptedLanguageTag = forcedLanguage ?: lastSuccessfulLanguageTag

        Log.d(
            TAG,
            "beginChunk(): session=$sessionId primary=$primaryLang secondary=${secondaryLang ?: "none"} active=$activeLanguages hint=$lastSuccessfulLanguageTag forced=${forcedLanguage ?: "none"} nativeSwitchSeen=$nativeLanguageSwitchSeen"
        )

        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(
                RecognizerIntent.EXTRA_LANGUAGE_MODEL,
                RecognizerIntent.LANGUAGE_MODEL_FREE_FORM
            )

            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 5)
            putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, appCtx.packageName)

            if (forcedLanguage != null) {
                // Fallback path for devices/services that ignore native language
                // switching. Hard-locking makes Romanian/Hungarian/etc actually
                // work instead of being decoded through English.
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, forcedLanguage)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, forcedLanguage)
            } else if (activeLanguages.size <= 1) {
                // Only one language is active, so hard-lock for best accuracy.
                val only = activeLanguages.firstOrNull() ?: primaryLang
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, only)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, only)
            } else {
                // Native auto-switch path. Used only after we have seen
                // onLanguageDetection(), proving the recognizer supports it.
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, lastSuccessfulLanguageTag)

                if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                    putExtra(RecognizerIntent.EXTRA_ENABLE_LANGUAGE_DETECTION, true)
                    putExtra(RecognizerIntent.EXTRA_ENABLE_LANGUAGE_SWITCH, true)

                    putStringArrayListExtra(
                        RecognizerIntent.EXTRA_LANGUAGE_DETECTION_ALLOWED_LANGUAGES,
                        activeLanguages
                    )
                    putStringArrayListExtra(
                        RecognizerIntent.EXTRA_LANGUAGE_SWITCH_ALLOWED_LANGUAGES,
                        activeLanguages
                    )
                }
            }

            // Online recognition is usually better for names/rare words.
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.S) {
                putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, false)
            }

            // These keep the recognizer from closing too aggressively.
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_MINIMUM_LENGTH_MILLIS, 2500L)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 1800L)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 1200L)
        }

        try {
            livePartial = ""
            updatePreview()
            recognizer?.startListening(intent)
            Log.d(TAG, "beginChunk(): startListening returned")
        } catch (e: Exception) {
            Log.e(TAG, "beginChunk(): startListening threw", e)
            _error.value = "Couldn't start voice recognition: ${e.message}"
            _listening.value = false
            recording = false
            finishing = false
            try {
                recognizer?.destroy()
            } catch (_: Exception) {
            }
            recognizer = null
            rewarmRecognizerAsync()
        }
    }

    /**
     * Current chunk finished naturally. Commit final result if available,
     * then restart a fresh chunk if the user is still recording.
     */
    private fun restartChunk(mySessionId: Long) {
        if (mySessionId != currentSessionId || !recording) return

        livePartial = ""
        updatePreview()
        _listening.value = false
        cancelHeartbeat()

        scope.launch {
            delay(RESTART_CHUNK_DELAY_MS)
            if (mySessionId == currentSessionId && recording) {
                appContext?.let { beginChunk(it, mySessionId) }
            }
        }
    }

    private fun makeListener(mySessionId: Long): RecognitionListener {
        return object : RecognitionListener {

            override fun onReadyForSpeech(params: Bundle?) {
                Log.d(
                    TAG,
                    "onReadyForSpeech() session=$mySessionId current=$currentSessionId recording=$recording"
                )
                if (mySessionId != currentSessionId || !recording) return

                _listening.value = true
                // Vibration removed - was originally a dev indicator while
                // building STT, but in hands-free mode chunks restart every
                // few seconds (each emitting onReadyForSpeech), buzzing
                // constantly. The mic icon accent colour signals listening.
                startHeartbeat()
            }

            override fun onBeginningOfSpeech() {
                Log.d(TAG, "onBeginningOfSpeech()")
                cancelHandsFreeSilenceFire()
            }

            override fun onRmsChanged(rmsdB: Float) {}

            override fun onBufferReceived(buffer: ByteArray?) {}

            override fun onEndOfSpeech() {
                Log.d(TAG, "onEndOfSpeech()")
                _listening.value = false
                cancelHeartbeat()
            }

            override fun onError(error: Int) {
                Log.w(
                    TAG,
                    "onError($error)=${errorMessage(error)} session=$mySessionId current=$currentSessionId recording=$recording finishing=$finishing committed='$committedText' partial='$livePartial'"
                )

                if (mySessionId != currentSessionId) return

                _listening.value = false
                cancelHeartbeat()

                // If tap-to-send is waiting and Android reports no final result,
                // send the best fallback text instead of losing the last word.
                if (finishing) {
                    finishJob?.cancel()
                    finishAndSend()
                    return
                }

                if (!recording) return

                when (error) {
                    SpeechRecognizer.ERROR_NO_MATCH,
                    SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> {
                        if (handsFreeMode && committedText.isNotBlank()) {
                            Log.d(TAG, "onError(NO_MATCH) in hands-free with content: firing stopAndSend")
                            cancelHandsFreeSilenceFire()
                            stopAndSend()
                            return
                        }

                        // If native auto-switch is unsupported and the forced
                        // language heard nothing, try the other active language
                        // on the next chunk/session.
                        rotateForcedLanguageAfterNoMatch()

                        // Do not permanently append partial garbage here.
                        // Just restart listening.
                        restartChunk(mySessionId)
                    }

                    SpeechRecognizer.ERROR_CLIENT,
                    SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> {
                        Log.w(TAG, "onError(): recognizer busy/client, recreating")
                        try {
                            recognizer?.destroy()
                        } catch (_: Exception) {
                        }
                        recognizer = appContext?.let { SpeechRecognizer.createSpeechRecognizer(it) }
                        recognizer?.setRecognitionListener(makeListener(mySessionId))
                        restartChunk(mySessionId)
                    }

                    else -> {
                        _error.value = errorMessage(error)
                        recording = false
                        finishing = false
                        currentSessionId++
                        onFinal = null
                        committedText = ""
                        livePartial = ""
                        _partialText.value = ""
                    }
                }
            }

            override fun onResults(results: Bundle?) {
                if (mySessionId != currentSessionId) return

                val finalResult = bestRecognitionText(results)
                Log.d(TAG, "onResults(): finalResult='$finalResult'")

                if (finalResult.isNotBlank()) {
                    committedText = mergeSpeech(committedText, finalResult)
                    livePartial = ""
                    if (lastAttemptedLanguageTag.isNotBlank()) {
                        lastSuccessfulLanguageTag = lastAttemptedLanguageTag
                    }
                    updatePreview()
                }

                if (finishing) {
                    finishJob?.cancel()
                    finishAndSend()
                    return
                }

                if (recording) {
                    if (handsFreeMode && committedText.isNotBlank()) {
                        scheduleHandsFreeSilenceFire()
                    }
                    restartChunk(mySessionId)
                } else {
                    _listening.value = false
                    cancelHeartbeat()
                }
            }

            override fun onPartialResults(partialResults: Bundle?) {
                if (mySessionId != currentSessionId || !recording) return

                val partial = bestRecognitionText(partialResults)
                if (partial.isNotBlank()) {
                    Log.d(TAG, "onPartialResults(): partial='$partial'")
                    livePartial = partial
                    updatePreview()
                }
            }

            override fun onLanguageDetection(results: Bundle) {
                if (mySessionId != currentSessionId) return

                if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                    return
                }

                val detected = results.getString(SpeechRecognizer.DETECTED_LANGUAGE)
                val normalized = normalizeLanguageTag(detected)
                val active = getActiveRecognizerLanguages()

                val confidence = results.getInt(
                    SpeechRecognizer.LANGUAGE_DETECTION_CONFIDENCE_LEVEL,
                    SpeechRecognizer.LANGUAGE_DETECTION_CONFIDENCE_LEVEL_UNKNOWN
                )
                val switchResult = results.getInt(
                    SpeechRecognizer.LANGUAGE_SWITCH_RESULT,
                    SpeechRecognizer.LANGUAGE_SWITCH_RESULT_NOT_ATTEMPTED
                )

                nativeLanguageSwitchSeen = true

                Log.d(
                    TAG,
                    "onLanguageDetection(): detected=$detected normalized=$normalized confidence=$confidence switchResult=$switchResult active=$active"
                )

                if (normalized.isNotBlank() && active.any { it.equals(normalized, ignoreCase = true) }) {
                    lastSuccessfulLanguageTag = normalized
                }
            }
            override fun onEvent(eventType: Int, params: Bundle?) {}
        }
    }

    /**
     * Send final transcript exactly once.
     */
    private fun finishAndSend() {
        val callback = onFinal

        val finalText = mergeSpeech(committedText, livePartial).trim()
        Log.d(TAG, "finishAndSend(): finalText='$finalText'")

        finishJob?.cancel()
        finishJob = null
        cancelHandsFreeSilenceFire()

        currentSessionId++
        recording = false
        finishing = false
        onFinal = null
        committedText = ""
        livePartial = ""
        _partialText.value = ""
        _listening.value = false
        cancelHeartbeat()
        handsFreeMode = false

        try {
            recognizer?.cancel()
        } catch (_: Exception) {
        }
        try {
            recognizer?.destroy()
        } catch (_: Exception) {
        }
        recognizer = null

        if (finalText.isNotBlank()) {
            callback?.invoke(finalText)
        }

        releaseServiceForSession()

        rewarmRecognizerAsync()
    }

    private fun updatePreview() {
        _partialText.value = mergeSpeech(committedText, livePartial).trim()
    }

    /**
     * Pick the best candidate from Android's list.
     * Usually index 0 is best, but we clean it because partials can produce
     * things like "hello hello hello" while the recognizer is still guessing.
     */
    private fun bestRecognitionText(bundle: Bundle?): String {
        val matches = bundle
            ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
            .orEmpty()
            .map { cleanCandidate(it) }
            .filter { it.isNotBlank() }

        if (matches.isEmpty()) return ""

        // Prefer the first cleaned candidate. Android orders by confidence.
        return matches.first()
    }

    /**
     * Light cleanup only. This removes obvious repeated STT stutter like:
     * "hello hello hello" -> "hello"
     * "how how how" -> "how"
     *
     * It does NOT try to be clever with grammar.
     */
    private fun cleanCandidate(raw: String): String {
        val text = raw
            .replace(Regex("\\s+"), " ")
            .trim()

        if (text.isBlank()) return ""

        val words = text.split(" ")
        if (words.size >= 3) {
            val lower = words.map { it.lowercase(Locale.ROOT).trimPunctuationForCompare() }
            val allSame = lower.all { it.isNotBlank() && it == lower.first() }
            if (allSame) return words.first()
        }

        return text
    }

    /**
     * Merge a new phrase into existing text without duplicating overlaps.
     * Examples:
     * old="hello how", new="hello how are you" -> "hello how are you"
     * old="hello how are", new="are you" -> "hello how are you"
     * old="", new="hello" -> "hello"
     */
    private fun mergeSpeech(old: String, new: String): String {
        val a = cleanCandidate(old)
        val b = cleanCandidate(new)

        if (a.isBlank()) return b
        if (b.isBlank()) return a

        val al = normalizeForCompare(a)
        val bl = normalizeForCompare(b)

        if (al == bl) return a
        if (al.endsWith(bl)) return a
        if (bl.startsWith(al)) return b

        val oldWords = a.split(Regex("\\s+")).filter { it.isNotBlank() }
        val newWords = b.split(Regex("\\s+")).filter { it.isNotBlank() }

        val maxOverlap = minOf(oldWords.size, newWords.size)
        for (overlap in maxOverlap downTo 1) {
            val oldTail = normalizeForCompare(oldWords.takeLast(overlap).joinToString(" "))
            val newHead = normalizeForCompare(newWords.take(overlap).joinToString(" "))
            if (oldTail == newHead) {
                return (oldWords + newWords.drop(overlap)).joinToString(" ")
            }
        }

        return "$a $b"
    }

    private fun normalizeForCompare(value: String): String {
        return value
            .lowercase(Locale.ROOT)
            .replace(Regex("\\s+"), " ")
            .trim()
            .trimPunctuationForCompare()
    }

    private fun String.trimPunctuationForCompare(): String {
        return trim { ch ->
            ch.isWhitespace() || ch == '.' || ch == ',' || ch == '!' || ch == '?' ||
                ch == ';' || ch == ':' || ch == '"' || ch == '\'' || ch == '`'
        }
    }

    private fun rotateForcedLanguageAfterNoMatch() {
        val active = getActiveRecognizerLanguages()
        if (active.size <= 1 || nativeLanguageSwitchSeen) return

        val current = normalizeLanguageTag(lastAttemptedLanguageTag).ifBlank { lastSuccessfulLanguageTag }
        val next = active.firstOrNull { !it.equals(current, ignoreCase = true) } ?: return
        lastSuccessfulLanguageTag = next

        Log.d(
            TAG,
            "rotateForcedLanguageAfterNoMatch(): current=$current next=$next active=$active"
        )
    }

    private fun getPrimaryDeviceLanguageTag(): String {
        return normalizeLanguageTag(Locale.getDefault().toLanguageTag()).ifBlank { "en-GB" }
    }

    private fun getActiveRecognizerLanguages(): ArrayList<String> {
        val primary = getPrimaryDeviceLanguageTag()
        val secondary = normalizeLanguageTag(_languageTag.value)

        val languages = mutableListOf(primary)
        if (secondary.isNotBlank() && !secondary.equals(primary, ignoreCase = true)) {
            languages += secondary
        }

        return ArrayList(languages.distinctBy { it.lowercase(Locale.ROOT) })
    }

    private fun normalizeLanguageTag(tag: String?): String {
        val clean = tag
            ?.trim()
            ?.replace('_', '-')
            .orEmpty()

        if (clean.isBlank()) return ""

        return when {
            clean.equals("auto", ignoreCase = true) -> ""
            clean.equals("system", ignoreCase = true) -> ""
            clean.equals("default", ignoreCase = true) -> ""

            clean.equals("en", ignoreCase = true) -> "en-GB"
            clean.equals("en-UK", ignoreCase = true) -> "en-GB"
            clean.equals("en-GB", ignoreCase = true) -> "en-GB"
            clean.equals("en-US", ignoreCase = true) -> "en-US"

            clean.equals("ro", ignoreCase = true) -> "ro-RO"
            clean.equals("ro-RO", ignoreCase = true) -> "ro-RO"

            clean.equals("hu", ignoreCase = true) -> "hu-HU"
            clean.equals("hu-HU", ignoreCase = true) -> "hu-HU"

            clean.equals("it", ignoreCase = true) -> "it-IT"
            clean.equals("it-IT", ignoreCase = true) -> "it-IT"

            clean.equals("es", ignoreCase = true) -> "es-ES"
            clean.equals("es-ES", ignoreCase = true) -> "es-ES"
            clean.equals("es-MX", ignoreCase = true) -> "es-MX"

            clean.equals("fr", ignoreCase = true) -> "fr-FR"
            clean.equals("fr-FR", ignoreCase = true) -> "fr-FR"

            clean.equals("de", ignoreCase = true) -> "de-DE"
            clean.equals("de-DE", ignoreCase = true) -> "de-DE"

            clean.equals("pt", ignoreCase = true) -> "pt-PT"
            clean.equals("pt-PT", ignoreCase = true) -> "pt-PT"
            clean.equals("pt-BR", ignoreCase = true) -> "pt-BR"

            clean.equals("nl", ignoreCase = true) -> "nl-NL"
            clean.equals("nl-NL", ignoreCase = true) -> "nl-NL"

            clean.equals("pl", ignoreCase = true) -> "pl-PL"
            clean.equals("pl-PL", ignoreCase = true) -> "pl-PL"

            clean.equals("ru", ignoreCase = true) -> "ru-RU"
            clean.equals("ru-RU", ignoreCase = true) -> "ru-RU"

            clean.equals("tr", ignoreCase = true) -> "tr-TR"
            clean.equals("tr-TR", ignoreCase = true) -> "tr-TR"

            clean.equals("ja", ignoreCase = true) -> "ja-JP"
            clean.equals("ja-JP", ignoreCase = true) -> "ja-JP"

            clean.equals("ko", ignoreCase = true) -> "ko-KR"
            clean.equals("ko-KR", ignoreCase = true) -> "ko-KR"

            clean.equals("zh", ignoreCase = true) -> "zh-CN"
            clean.equals("zh-CN", ignoreCase = true) -> "zh-CN"
            clean.equals("zh-TW", ignoreCase = true) -> "zh-TW"

            clean.equals("ar", ignoreCase = true) -> "ar-SA"
            clean.equals("ar-SA", ignoreCase = true) -> "ar-SA"

            clean.equals("hi", ignoreCase = true) -> "hi-IN"
            clean.equals("hi-IN", ignoreCase = true) -> "hi-IN"

            else -> clean
        }
    }

    private fun vibrateReady(ctx: Context?) = vibratePulse(ctx, 25L, strong = true)

    private fun vibratePulse(ctx: Context?, durationMs: Long, strong: Boolean) {
        if (ctx == null) return
        try {
            val vibrator = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.S) {
                val mgr = ctx.getSystemService(Context.VIBRATOR_MANAGER_SERVICE)
                    as? android.os.VibratorManager
                mgr?.defaultVibrator
            } else {
                @Suppress("DEPRECATION")
                ctx.getSystemService(Context.VIBRATOR_SERVICE) as? android.os.Vibrator
            } ?: return

            if (!vibrator.hasVibrator()) return

            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
                val amplitude = if (strong) {
                    android.os.VibrationEffect.DEFAULT_AMPLITUDE
                } else {
                    50
                }
                vibrator.vibrate(
                    android.os.VibrationEffect.createOneShot(durationMs, amplitude)
                )
            } else {
                @Suppress("DEPRECATION")
                vibrator.vibrate(durationMs)
            }
        } catch (_: Exception) {
            // Vibration is optional. Never crash because of it.
        }
    }

    private fun startHeartbeat() {
        // No-op. Previously fired a tiny vibration every 2.5s as a
        // "still listening" pulse - removed as part of dropping all
        // vibration feedback. Function kept so call sites don't change.
        cancelHeartbeat()
    }

    private fun cancelHeartbeat() {
        heartbeatJob?.cancel()
        heartbeatJob = null
    }

    private fun rewarmRecognizerAsync() {
        val ctx = appContext ?: return
        scope.launch {
            delay(80)

            if (recording || finishing || recognizer != null) return@launch

            try {
                if (isAvailable(ctx)) {
                    recognizer = SpeechRecognizer.createSpeechRecognizer(ctx)
                    Log.d(TAG, "rewarmRecognizerAsync(): recognizer ready")
                }
            } catch (e: Exception) {
                Log.w(TAG, "rewarmRecognizerAsync(): failed", e)
            }
        }
    }

    private fun errorMessage(code: Int): String = when (code) {
        SpeechRecognizer.ERROR_AUDIO -> "Audio recording error."
        SpeechRecognizer.ERROR_CLIENT -> "Voice recognizer client error."
        SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "Microphone permission required."
        SpeechRecognizer.ERROR_NETWORK -> "Network error during voice recognition."
        SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> "Voice recognition timed out."
        SpeechRecognizer.ERROR_NO_MATCH -> "Didn't catch that."
        SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> "Recognizer busy - try again in a moment."
        SpeechRecognizer.ERROR_SERVER -> "Voice recognition server error."
        SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "No speech heard."
        else -> "Voice recognition error ($code)."
    }
}
