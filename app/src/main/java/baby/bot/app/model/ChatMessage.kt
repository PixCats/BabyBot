package baby.bot.app.model

import java.util.concurrent.atomic.AtomicLong

data class ChatMessage(
    val id: Long = nextMessageId(),
    val role: MessageRole,
    val content: String,
    val timestamp: Long = System.currentTimeMillis(),
    /**
     * Base64-encoded JPEGs attached to this message (user messages only).
     * Stored without the "data:image/jpeg;base64," prefix.
     */
    val images: List<String> = emptyList(),
    /**
     * EXIF / camera metadata extracted from each attached image, parallel
     * to [images] by index. Entries are null when the source had no
     * extractable EXIF (very common - screenshots, web downloads, anything
     * post-social-media-upload).
     *
     * Captured at attach time before Bitmap.compress strips EXIF, see
     * [baby.bot.app.utils.PhotoMetadataExtractor]. Old saved conversations
     * from before this field existed will deserialize with an empty list -
     * the get_photo_metadata tool handles that gracefully.
     */
    val imageMetadata: List<PhotoMetadata?> = emptyList(),
    /**
     * Visual clues extracted from each attached image by ImageDecomposer
     * (Pass 3), parallel to [images] by index. Each entry holds the
     * visible-text strings and content labels that ML Kit detected.
     * Null entries mean decomposition was skipped (clipboard paste,
     * screenshot suggestion path) or deserialised from a pre-Pass-3
     * conversation; the get_image_clues tool handles both gracefully.
     */
    val imageClues: List<PhotoClues?> = emptyList(),
    /**
     * Multi-signal interrogation result for each attached image, parallel
     * to [images] by index. Produced by [baby.bot.app.signals.ImageInterrogator]
     * at attach time.
     *
     * This is the NEW unified shape that replaces the per-modality
     * scattering of [imageMetadata] (EXIF) + [imageClues] (OCR + labels)
     * across two separate fields. The [imageInterrogation] entry holds
     * ALL signal outputs (EXIF, OCR, labels, object detection regions,
     * plus any optional signals enabled at attach time) in a unified
     * [baby.bot.app.signals.InterrogationResult].
     *
     * The auto-context builder in MainScreen uses this field to produce
     * the unified context block the model sees. The old fields are still
     * populated in parallel (derived from the same interrogation result)
     * so legacy code paths (ShowMapTool's GPS lookup, PhotoMatchTools'
     * get_image_clues tool) keep working without breaks.
     *
     * Null entries here mean the attach path didn't run the interrogator
     * (clipboard paste, screenshot suggestion, very old saved chats from
     * before this field existed).
     */
    val imageInterrogation: List<baby.bot.app.signals.InterrogationResult?> = emptyList(),
    /**
     * Absolute file paths of generated videos attached to this message
     * (assistant messages, produced by the generate_video tool).
     *
     * PATHS not base64, unlike [images]: a Veo clip is several MB and
     * base64-ing it into the conversation JSON would balloon DataStore
     * writes and heap on every persistence round-trip. The mp4 lives in
     * app-private storage (see VideoUtils.videosDir - no permissions
     * needed, survives restarts, dies with uninstall) and the message
     * carries only the path.
     *
     * NEVER sent to the LLM - none of the outbound clients read this
     * field (they only serialize [images]), which is correct: no chat
     * provider we target accepts video input over these code paths.
     * The assistant message's text content carries the confirmation
     * the model sees in later turns.
     *
     * Old saved conversations deserialize with an empty list (nullable
     * DTO field, see PersistenceManager.MessageDto).
     */
    val videos: List<String> = emptyList(),
    /**
     * Marks messages that are for UI display only (e.g. tool invocation bubbles
     * like "🔧 set_timer(...)" and "↳ Timer set"). These are NOT sent to the LLM
     * in subsequent turns - if they were, small models would re-trigger the same
     * tool or get confused by the conversation history.
     */
    val isToolBubble: Boolean = false,
    /**
     * Optional override for the version of this message sent to the LLM.
     * When present, [content] is what the user sees in the UI (clean,
     * concise), while [llmContentOverride] is what gets sent to the model
     * (verbose, with attached file contents inlined as text blocks).
     *
     * Used for file attachments: the chat bubble shows "📎 1 file: foo.py"
     * but the model receives "[File: foo.py]\n<entire file content>...".
     */
    val llmContentOverride: String? = null,
    /**
     * Files the LLM produced via the create_file tool. Render as tappable
     * chips in this assistant message's bubble - tap to open with the
     * system app appropriate for the file's mime type.
     */
    val generatedFiles: List<GeneratedFile> = emptyList(),
    /**
     * Hide this message from the chat UI but keep it in the LLM history.
     *
     * This is the inverse of [isToolBubble]: tool bubbles are visible in
     * chat but stripped from LLM history; hidden messages are invisible
     * in chat but kept in LLM history.
     *
     * Used by silent tools (the planner's make_plan / update_plan_step)
     * to record their calls and results in the model's conversation
     * memory across rounds, without polluting the user's chat with
     * planner internals. Without this, plan tool history is lost between
     * rounds and the model loses track of its own plan - which was the
     * round-5-amnesia bug that surfaced when the planner shipped.
     */
    val isHiddenFromChat: Boolean = false,
    /**
     * Marks ASSISTANT messages whose image(s) are MAPS (from
     * [baby.bot.app.tools.builtin.ShowMapTool]) rather than generated art
     * or other content. The chat renderer uses this to draw the image
     * MUCH bigger and with ContentScale.Fit instead of Crop, because a
     * map is the ANSWER to the user's question and should be readable
     * inline without requiring a tap to open the full-size viewer.
     *
     * Doesn't affect LLM history at all - the assistant message's text
     * carries the model's narrative, and the image base64 is in [images]
     * exactly as before. This is purely a rendering hint.
     *
     * Default false preserves existing behavior for user-attached photos
     * and AI-generated images (they keep the 96.dp thumbnail style).
     */
    val isMapMessage: Boolean = false,
    /**
     * Provenance line shown as small grey text under this message's
     * image(s): "drawn on device · BabyDraw", "rendered by <backend> ·
     * <model>", "found online · <host>". Display-only - NEVER sent to
     * the LLM (no client serialises it). Null = no caption, which is
     * also what old saved chats deserialise to.
     */
    val imageCaption: String? = null,
    /**
     * Scene JSON of a living drawing (draw_living tool): shown live in the
     * chat by LivingDrawingCard. Display-only, the model gets a one-line
     * note through [llmContentOverride]. Null for every other message.
     */
    val livingScene: String? = null
) {
    /** Use this whenever building history for the LLM. */
    val contentForLlm: String get() = llmContentOverride ?: content
}

enum class MessageRole {
    USER,
    ASSISTANT,
    SYSTEM
}

/**
 * Monotonic, process-unique message id generator.
 *
 * THE FIX for the LazyColumn crash:
 *   java.lang.IllegalArgumentException: Key "1779387042197" was already used.
 * The old id default was System.currentTimeMillis(). When several messages
 * are created inside the same millisecond - e.g. the synthesis fallback
 * writing 4 files in a tight loop - they all got the SAME id. ChatHistoryPanel's
 * LazyColumn keys items by id (key = { it.id }), and duplicate keys are a
 * fatal Compose error, so the whole app crashed the instant those bubbles
 * tried to render.
 *
 * AtomicLong guarantees every call returns a distinct value, even under the
 * rapid-fire adds the synthesis path produces. We seed it from the current
 * time so ids stay roughly chronological and sort the same way the old ones
 * did (existing code that compares ids for "newest" ordering keeps working),
 * then increment monotonically from there. Stable across recomposition
 * because the value is assigned once at construction, not re-read.
 */
private val messageIdCounter = AtomicLong(System.currentTimeMillis())

fun nextMessageId(): Long = messageIdCounter.incrementAndGet()
