package baby.bot.app.ui.components

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.animation.*
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.awaitLongPressOrCancellation
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.changedToUpIgnoreConsumed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import baby.bot.app.model.ChatMessage
import baby.bot.app.model.MessageRole
import baby.bot.app.model.SearchResultBundle
import baby.bot.app.model.GeneratedFile
import baby.bot.app.ui.theme.*
import baby.bot.app.utils.ImageUtils
import baby.bot.app.utils.VideoUtils
import baby.bot.app.model.SearchImageResult

@Composable
fun ChatHistoryPanel(
    messages: List<ChatMessage>,
    streamingText: String,
    visible: Boolean,
    onDismiss: () -> Unit,
    onRegenerate: (ChatMessage) -> Unit,
    onDelete: (ChatMessage) -> Unit,
    onImageTap: (images: List<String>, initialIndex: Int) -> Unit,
    // Tap on a generated-video thumbnail. Parent (MainScreen) opens
    // VideoPlayerDialog with the tapped file path - same ownership
    // pattern as onImageTap/viewerImages.
    onVideoTap: (path: String) -> Unit = { },
    onSearchImageTap: (allImages: List<SearchImageResult>, tappedIndex: Int) -> Unit = { _, _ -> },
    onTableTap: (headers: List<String>, rows: List<List<String>>) -> Unit = { _, _ -> },
    // Whether the panel is currently in full-screen mode (true) or the
    // default peek mode (false). The PARENT owns this state because in
    // expanded mode the parent reclaims the avatar's vertical space; the
    // panel just reports drag events via onExpandedChange.
    expanded: Boolean = false,
    onExpandedChange: (Boolean) -> Unit = {},
    modifier: Modifier = Modifier
) {
    // Hide the internal tool-call bubbles (🔧 get_weather(...) / ↳ result).
    // They're flagged isToolBubble=true purely for LLM-history filtering; the
    // user only wants to see the final summarized response.
    //
    // EXCEPTIONS: tool bubbles whose content carries a SearchResultBundle or
    // GeneratedFile embed are kept visible - they render as inline result
    // cards / file chips. The LLM still gets to summarize underneath.
    //
    // Computed BEFORE listState because listState's initial position depends
    // on visibleMessages.size (see "open-at-bottom" fix below).
    val visibleMessages = remember(messages) {
        messages.filter { msg ->
            !msg.isHiddenFromChat && (
                    !msg.isToolBubble ||
                            SearchResultBundle.extract(msg.content) != null ||
                            GeneratedFile.extract(msg.content) != null
                    )
        }
    }

    // Open-at-bottom fix using reverseLayout. The previous approach
    // (firstVisibleItemIndex = lastIndex) put the START of the last item
    // at the TOP of the viewport - meaning long assistant replies showed
    // their beginning with the rest cut off below the screen, which
    // looked like "opens at middle". The fundamental issue: scrollToItem
    // aligns item start with viewport start, not item end with viewport
    // end, so you can never reach "absolute bottom of content" by
    // scrolling to the last item alone.
    //
    // reverseLayout = true flips the LazyColumn so item 0 sits at the
    // absolute bottom of the viewport. scrollToItem(0) then lands at the
    // bottom of the content correctly. The items list also needs to be
    // reversed (newest first in the list = lowest index = at bottom) so
    // visual reading order stays oldest-at-top, newest-at-bottom. This
    // is the pattern Discord, Slack, WhatsApp et al use.
    //
    // Keyed on conversation switch so a new conversation lands at its
    // own bottom, not at the previous conversation's stale position.
    val conversationKey = messages.firstOrNull()?.id ?: 0L
    val listState = remember(conversationKey) {
        // Default firstVisibleItemIndex = 0 with reverseLayout = the bottom.
        // No further config needed.
        LazyListState()
    }

    // Work out which assistant message is the "last" one - only that one gets
    // the Regenerate option. Regenerate on an older reply would require
    // rewinding the whole conversation which is messy.
    val lastAssistantId = remember(visibleMessages) {
        visibleMessages.lastOrNull { it.role == MessageRole.ASSISTANT }?.id
    }

    // Don't-fight-the-user check. With reverseLayout, the BOTTOM of the
    // content corresponds to LOW item indices (0 = absolute bottom,
    // possibly 1 = next-to-bottom). "Near bottom" therefore means the
    // smallest visible index is 0 or 1 - i.e., we can see the latest
    // message (and the streaming bubble if any).
    //
    // If the user has scrolled UP (away from the bottom), the smallest
    // visible index climbs to 2, 3, ... and isNearBottom flips false.
    // The auto-scroll effect then skips its scroll call and leaves the
    // user where they put themselves. When they scroll back down, the
    // smallest visible index drops to 0/1 again and auto-scroll resumes.
    val isNearBottom by remember(listState) {
        derivedStateOf {
            val info = listState.layoutInfo
            val smallestVisible = info.visibleItemsInfo.firstOrNull()?.index
                ?: return@derivedStateOf true  // empty list = "at bottom"
            // 0 or 1 = near bottom. 1-item slack so the user isn't fought
            // when they're at second-to-bottom (which is just barely
            // "scrolled up" but feels like "still at the bottom").
            smallestVisible <= 1
        }
    }

    LaunchedEffect(visibleMessages.size, streamingText) {
        if (visibleMessages.isNotEmpty() && isNearBottom) {
            // With reverseLayout, item index 0 IS the bottom of the
            // content. animateScrollToItem(0) lands the newest message
            // (or streaming bubble) flush with the viewport bottom.
            listState.animateScrollToItem(0)
        }
    }

    // Latest-value refs for gesture handlers.
    //
    // The hold-and-drag observer is a long-lived coroutine inside
    // pointerInput. We MUST NOT key pointerInput on `expanded` because
    // when we call onExpandedChange(...) mid-gesture, the parent
    // recomposes with a new `expanded` value, which would cancel the
    // running gesture handler and force the user to lift and re-press.
    //
    // The fix: key pointerInput on Unit (so it never recreates), and
    // read the current `expanded` value through these state refs which
    // always reflect the latest recomposition. The handler stays alive
    // across state transitions and the user can drag continuously
    // through peek -> expand -> peek -> dismiss in one gesture.
    val expandedState = rememberUpdatedState(expanded)
    val onExpandedChangeState = rememberUpdatedState(onExpandedChange)
    val onDismissState = rememberUpdatedState(onDismiss)

    AnimatedVisibility(
        visible = visible,
        // Fade only, no slide. The slide-in/out conflicts with the
        // gesture: when the user flicks down to dismiss, the panel
        // briefly slid down too (matching the gesture), but the half-
        // slide felt clipped. Pure fade reads cleaner - the panel
        // dissolves regardless of direction.
        enter = fadeIn(),
        exit = fadeOut(),
        modifier = modifier.fillMaxSize()
    ) {
        // Hoisted so both the pill drag handler AND the panel-wide flick
        // observer can compute pixel thresholds.
        val density = LocalDensity.current
        val dragThresholdPx = with(density) { 24.dp.toPx() }
        // Flick velocity WINDOW (px/sec): a flick fires the gesture only
        // if its peak velocity lands inside this band. Both faster and
        // slower velocities are ignored - faster = real fast scrolling
        // through long context (don't accidentally close), slower =
        // casual scroll motion (no clear intent). The deliberate "I
        // really want to dismiss" gesture is the hold-and-drag handler
        // below.
        //
        // Widened to 1000-1300 dp/s per your current tuning. Genuine
        // fast scrolls through long chats clear 2000+ easily, so 1300
        // as a ceiling still keeps them out. Tune by editing the
        // two numbers.
        val flickLowDpPerSec  = with(density) { 1800.dp.toPx() }
        val flickHighDpPerSec = with(density) { 2000.dp.toPx() }

        // Panel-wide flick observer.
        //
        // Goal: let the user dismiss the panel by flicking downward
        // ANYWHERE on it - not just on the pill. But slow drags through
        // the message list must still scroll the LazyColumn normally.
        //
        // Mechanism: we attach a pointerInput that OBSERVES every pointer
        // event without consuming it. The LazyColumn beneath receives the
        // same events and handles scrolling. When the user lifts their
        // finger, we check the recorded velocity - if it was a fast
        // downward flick (above threshold), we treat it as dismiss.
        // Otherwise the gesture was just a scroll/touch and we do nothing.
        //
        // pointerInput key = Unit: the observer survives state changes
        // (expanded toggling, recomposition) without restart. Latest
        // `expanded` etc. are read through rememberUpdatedState refs.
        val flickModifier = Modifier.pointerInput(Unit) {
            awaitEachGesture {
                // Wait for finger DOWN. requireUnconsumed=false so we still
                // observe gestures that the LazyColumn beneath consumed for
                // scrolling - we're an OBSERVER, not a competitor.
                val down = awaitFirstDown(requireUnconsumed = false)
                val tracker = androidx.compose.ui.input.pointer.util.VelocityTracker()
                tracker.addPosition(down.uptimeMillis, down.position)
                // Feed the tracker every subsequent move event until the
                // finger lifts. We never call change.consume(), so the
                // LazyColumn below sees the same events and continues
                // scrolling as the user expects.
                while (true) {
                    val event = awaitPointerEvent()
                    val change = event.changes.firstOrNull { it.id == down.id } ?: break
                    tracker.addPosition(change.uptimeMillis, change.position)
                    if (change.changedToUpIgnoreConsumed()) break
                }
                val vy = tracker.calculateVelocity().y
                // Inside the velocity window? Positive vy = downward.
                val isDismissFlickDown = vy in flickLowDpPerSec..flickHighDpPerSec
                val isDismissFlickUp = -vy in flickLowDpPerSec..flickHighDpPerSec
                val isExpanded = expandedState.value
                if (!isExpanded && isDismissFlickDown) {
                    // Peek mode: deliberate flick DOWN dismisses.
                    onDismissState.value()
                } else if (!isExpanded && isDismissFlickUp) {
                    // Peek mode: deliberate flick UP expands to full screen.
                    onExpandedChangeState.value(true)
                } else if (isExpanded && isDismissFlickDown) {
                    // Expanded mode: deliberate flick DOWN collapses to peek.
                    onExpandedChangeState.value(false)
                }
            }
        }

        // Hold-and-drag observer.
        //
        // For deliberate gestures where the user doesn't want to time a
        // flick: press anywhere on the panel, HOLD for 200ms (so we know
        // it's not just the start of a scroll), then drag. Direction
        // tells us what to do:
        //   peek + drag down past threshold -> dismiss
        //   peek + drag up   past threshold -> expand
        //   expanded + drag down past threshold -> collapse to peek
        //
        // The 200ms hold is what separates this from scrolling: if the
        // user moves their finger during the wait, awaitLongPressOrCancel
        // returns null and we bow out, letting the LazyColumn handle the
        // gesture as a normal scroll. Only after the hold succeeds do we
        // consume the gesture and own it.
        //
        // CRITICAL: pointerInput key is Unit, NOT `expanded`. With a key
        // of `expanded` (or `visible`), calling onExpandedChange mid-
        // gesture would trigger recomposition, which would change the
        // key, which would dispose this pointerInput - killing the
        // running gesture handler. The user would then have to lift and
        // re-press to get any further transitions. Reading state via
        // rememberUpdatedState refs sidesteps that entirely.
        val holdThresholdPx = with(density) { 32.dp.toPx() }
        val holdAndDragModifier = Modifier.pointerInput(Unit) {
            awaitEachGesture {
                val down = awaitFirstDown(requireUnconsumed = false)
                // 200ms hold. If awaitLongPressOrCancellation returns
                // null the user moved during the wait - that's a scroll
                // gesture, abort and let the LazyColumn keep it.
                val held = awaitLongPressOrCancellation(down.id)
                if (held == null) return@awaitEachGesture
                // Long-press succeeded - the user is clearly intending
                // a panel gesture, not a scroll. From here we own the
                // pointer events for the duration of this finger hold.
                //
                // We track state LOCALLY because the rememberUpdatedState
                // ref may not have propagated yet by the time we read it
                // in the next loop iteration (Compose's recomposition is
                // async). Local var = source of truth during this gesture.
                //
                // Continuous behaviour: one hold-and-drag traverses
                // multiple state transitions as the finger keeps moving.
                // Reset dy to 0 after each fired transition so the
                // user needs another full 32dp of drag to step further.
                //   peek + drag down past threshold -> dismiss (gesture ends)
                //   peek + drag up   past threshold -> expand
                //     ... keep dragging up: no-op (already at top state)
                //     ... reverse and drag down: collapse to peek
                //     ... keep dragging down: dismiss (gesture ends)
                var dy = 0f
                var localExpanded = expandedState.value
                while (true) {
                    val event = awaitPointerEvent()
                    val change = event.changes.firstOrNull { it.id == down.id } ?: break
                    if (change.changedToUpIgnoreConsumed()) break
                    dy += change.positionChange().y
                    // Consume so the LazyColumn beneath stops scrolling.
                    change.consume()
                    if (!localExpanded && dy > holdThresholdPx) {
                        // Peek + drag down past threshold -> dismiss.
                        // Terminal: panel disappears, nothing to track.
                        onDismissState.value()
                        return@awaitEachGesture
                    } else if (!localExpanded && dy < -holdThresholdPx) {
                        // Peek + drag up past threshold -> expand.
                        // Don't exit - keep watching the finger in case
                        // the user reverses direction to dismiss.
                        onExpandedChangeState.value(true)
                        localExpanded = true
                        dy = 0f
                    } else if (localExpanded && dy > holdThresholdPx) {
                        // Expanded + drag down past threshold -> collapse
                        // to peek. Don't exit; another 32dp down dismisses.
                        onExpandedChangeState.value(false)
                        localExpanded = false
                        dy = 0f
                    }
                    // No-op cases (expanded + drag up, or any unmatched
                    // motion) just accumulate dy but don't fire.
                }
            }
        }

        Column(
            modifier = Modifier
                .fillMaxSize()
                // Rounded top corners read as "bottom sheet" - correct
                // in peek mode (avatar above, panel rises from beneath).
                // In expanded/full-screen they're a wasted strip showing
                // the parent's black background. Square them off when
                // there's nothing above the panel to be visually
                // "beneath" of.
                .clip(
                    if (expanded) RoundedCornerShape(0.dp)
                    else RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp)
                )
                .background(BabyBotSurface)
                // Two gesture observers run concurrently here:
                //  - flickModifier: detects velocity-windowed flicks
                //    (1000-1300 dp/s); never consumes events, so the
                //    LazyColumn keeps handling scroll on every gesture.
                //  - holdAndDragModifier: detects 200ms hold then drag;
                //    consumes events AFTER the hold succeeds so the
                //    LazyColumn stops scrolling once we own the gesture.
                // Both are designed to fall through to scrolling for
                // any gesture that doesn't match their pattern.
                .then(flickModifier)
                .then(holdAndDragModifier)
        ) {
            // Accumulated drag for the current gesture. Resets at
            // onDragEnd. Kept in remember so it survives recomposition
            // during the drag.
            val accDrag = remember { mutableStateOf(0f) }
            // Shared gesture handler for the pill. Consumes the gesture
            // so the LazyColumn does NOT scroll when the pill is being
            // dragged. Distinct from the flick observer above, which is
            // for the rest of the panel.
            //
            // The pill's pointerInput CAN safely key on `expanded`
            // because each pill drag is a single-shot action (one drag
            // == one state transition), so cancellation mid-gesture is
            // exactly what we want when the parent state changes.
            val dragModifier = Modifier.pointerInput(expanded) {
                detectVerticalDragGestures(
                    onDragStart = { accDrag.value = 0f },
                    onDragEnd = { accDrag.value = 0f },
                    onDragCancel = { accDrag.value = 0f }
                ) { _, dragAmount ->
                    accDrag.value += dragAmount
                    // Positive dragAmount = finger moved DOWN.
                    //   expanded + drag down past threshold -> collapse to peek
                    //   peek     + drag down past threshold -> dismiss panel
                    //   peek     + drag up   past threshold -> expand to full
                    if (expanded && accDrag.value > dragThresholdPx) {
                        onExpandedChange(false)
                        accDrag.value = 0f
                    } else if (!expanded && accDrag.value > dragThresholdPx) {
                        // Drag down from peek mode closes the panel.
                        // Matches the inverse of "drag up to expand" - same
                        // gesture vocabulary, just the other direction.
                        onDismiss()
                        accDrag.value = 0f
                    } else if (!expanded && accDrag.value < -dragThresholdPx) {
                        onExpandedChange(true)
                        accDrag.value = 0f
                    }
                }
            }

            // Handle bar - universal drag affordance, ALWAYS visible.
            //
            //   peek + drag up    -> expand to full screen
            //   peek + drag down  -> dismiss the panel
            //   expanded + drag down -> collapse back to peek
            //
            // Previously hidden in expanded mode because the header row
            // below carried its own drag modifier. With the header row
            // gone, the pill is the only drag target, so it must stay
            // visible in expanded mode too.
            //
            // Wrapping Box gets the drag modifier AND extra vertical
            // padding to give the finger a generous hit target (the pill
            // itself is only 4dp tall, way too thin to grab reliably).
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .then(dragModifier)
                    .padding(top = 10.dp, bottom = 10.dp),
                contentAlignment = Alignment.Center
            ) {
                Box(
                    modifier = Modifier
                        .width(40.dp)
                        .height(4.dp)
                        .clip(RoundedCornerShape(2.dp))
                        .background(BabyBotBorder)
                )
            }

            // Header row removed - the pill above is the universal drag
            // handle. Per user request the "History" label and "Close"
            // button are gone; swipe-down-from-peek dismisses, swipe-down-
            // from-expanded collapses, and the input bar's history icon
            // toggles open/closed.

            // NOTE: Bubble text is non-selectable - the system text-
            // selection toolbar would clutter the chat and compete with
            // our action icons below each bubble. Code blocks inside
            // markdown keep their own SelectionContainer + copy button.
            // reverseLayout = true flips the layout so item index 0 sits
            // at the BOTTOM of the viewport, not the top. This is the
            // chat-app pattern: scrolling to item 0 = scrolling to bottom
            // of content (which is what "new message arrived" should do).
            //
            // With reverseLayout, items are rendered bottom-up: the FIRST
            // item declared in the lambda body goes to the lowest position
            // on screen. So the streaming bubble goes BEFORE the messages
            // (so it's at the absolute bottom), and the messages list is
            // .asReversed() so the NEWEST message has the lowest index
            // (placing it just above the streaming bubble). The visual
            // result is unchanged: oldest at top, newest at bottom -
            // only the underlying index order flips.
            LazyColumn(
                state = listState,
                reverseLayout = true,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
                contentPadding = PaddingValues(vertical = 12.dp)
            ) {
                // Streaming bubble first = at bottom (index 0).
                if (streamingText.isNotEmpty()) {
                    item(key = "streaming") {
                        ChatBubble(
                            message = ChatMessage(
                                role = MessageRole.ASSISTANT,
                                content = streamingText
                            ),
                            isStreaming = true,
                            canRegenerate = false,
                            onRegenerate = {},
                            onDelete = {},
                            onImageTap = onImageTap,
                            onSearchImageTap = onSearchImageTap,
                            onTableTap = onTableTap
                        )
                    }
                }

                // Messages reversed: newest at low index (= near bottom),
                // oldest at high index (= near top). Keys stay stable per
                // message.id so item identity / animations work normally
                // despite the reverse iteration.
                items(items = visibleMessages.asReversed(), key = { it.id }) { message ->
                    ChatBubble(
                        message = message,
                        canRegenerate = message.id == lastAssistantId,
                        onRegenerate = { onRegenerate(message) },
                        onDelete = { onDelete(message) },
                        onImageTap = onImageTap,
                        onVideoTap = onVideoTap,
                        onSearchImageTap = onSearchImageTap,
                        onTableTap = onTableTap
                    )
                }
            }
        }
    }
}

@Composable
fun ChatBubble(
    message: ChatMessage,
    isStreaming: Boolean = false,
    canRegenerate: Boolean,
    onRegenerate: () -> Unit,
    onDelete: () -> Unit,
    onImageTap: (images: List<String>, initialIndex: Int) -> Unit,
    onVideoTap: (path: String) -> Unit = { },
    onSearchImageTap: (allImages: List<SearchImageResult>, tappedIndex: Int) -> Unit = { _, _ -> },
    onTableTap: (headers: List<String>, rows: List<List<String>>) -> Unit = { _, _ -> }
) {
    val ctx = LocalContext.current
    val isUser = message.role == MessageRole.USER

    // Detect whether this assistant bubble is going to render an embedded
    // result card (search / file). Card bubbles get a slightly more transparent
    // background so the embedded card itself reads as the primary element,
    // and the bubble feels like a frame rather than a competing surface.
    val isCardBubble = !isUser && (
            SearchResultBundle.extract(message.content) != null ||
                    GeneratedFile.extract(message.content) != null
            )
    val bubbleBg = when {
        isUser -> BabyBotAccent.copy(alpha = 0.15f)
        isCardBubble -> BabyBotCard.copy(alpha = 0.55f)  // softer for card frames
        else -> BabyBotCard
    }

    // Responsive max width. Old hardcoded 340.dp was a phone-portrait
    // assumption that left tablet landscape with a narrow column where
    // text wrapped awkwardly. Strategy: take 78% of the screen width,
    // capped at 1000dp.
    //  - phone portrait (~360dp): ~280dp -> comfortable, matches old feel
    //  - phone landscape (~780dp): ~610dp -> roomy without going silly
    //  - tablet portrait (~800dp): ~624dp -> uses the space nicely
    //  - tablet landscape (~1280dp+): capped at 1000dp -> uses most of
    //    the screen instead of leaving wasted margins. Especially helps
    //    code blocks (more code visible without horizontal scroll) and
    //    wide tables. Slightly over the "ideal 50-75 char line length"
    //    rule for prose but conversation chat doesn't read like prose,
    //    and the cramped tablet view was a real problem.
    val configuration = LocalConfiguration.current
    val maxBubbleWidth = (configuration.screenWidthDp * 0.78f).dp
        .coerceAtMost(1150.dp)

    Column(
        modifier = Modifier.fillMaxWidth(),
        horizontalAlignment = if (isUser) Alignment.End else Alignment.Start
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = if (isUser) Arrangement.End else Arrangement.Start
        ) {
            Box {
                // De-bubble mode: plain-markdown assistant messages render
                // directly on the chat background, no rounded container.
                // This frees tables and code blocks to use the full text
                // column width (no bubble margin eating their space) and
                // matches the Claude.ai / ChatGPT pattern. User messages
                // and card-frame assistant messages (search/file cards)
                // keep their bubble - cards in particular look orphaned
                // floating bare on the page.
                val useBubbleContainer = isUser || isCardBubble
                val containerWidth = if (useBubbleContainer) {
                    Modifier.widthIn(max = maxBubbleWidth)
                } else {
                    // Plain assistant: take the full text column width,
                    // capped at the same max as user bubbles for line-
                    // length comfort on tablets. No clip, no background,
                    // no padding - just content flowing on the page.
                    Modifier.widthIn(max = maxBubbleWidth)
                }
                val containerChrome = if (useBubbleContainer) {
                    Modifier
                        .clip(
                            RoundedCornerShape(
                                topStart = 20.dp,
                                topEnd = 20.dp,
                                bottomStart = if (isUser) 20.dp else 6.dp,
                                bottomEnd = if (isUser) 6.dp else 20.dp
                            )
                        )
                        .background(bubbleBg)
                        .padding(horizontal = 8.dp, vertical = 6.dp)
                } else {
                    // No chrome for plain assistant. Tiny vertical padding
                    // only, so successive assistant turns don't visually
                    // collide.
                    Modifier.padding(vertical = 2.dp)
                }
                Column(
                    modifier = containerWidth.then(containerChrome),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                    horizontalAlignment = if (isUser) Alignment.End else Alignment.Start
                ) {
                    // Images: maps render BIG (the map is the answer, the user
                    // should see street labels without tapping); everything else
                    // (user photos, generated AI images, etc) renders as the
                    // standard 96.dp thumbnail row.
                    if (message.images.isNotEmpty()) {
                        if (message.isMapMessage) {
                            // Single map image, large preview, aspect-fit so the
                            // whole map area is visible (Crop would lop the
                            // edges off and lose context). Tap to view full-size
                            // in ImageViewerDialog.
                            val b64 = message.images.first()
                            val bmp = remember(b64) { ImageUtils.base64ToBitmap(b64) }
                            if (bmp != null) {
                                Image(
                                    bitmap = bmp.asImageBitmap(),
                                    contentDescription = "Map",
                                    contentScale = ContentScale.Fit,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .heightIn(max = 320.dp)
                                        .padding(horizontal = 4.dp, vertical = 4.dp)
                                        .clip(RoundedCornerShape(12.dp))
                                        .clickable { onImageTap(message.images, 0) }
                                )
                            }
                        } else {
                            // Standard image row: horizontal scrollable 96dp
                            // square thumbs. Tap to open the ImageViewerDialog
                            // at full size.
                            LazyRow(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 4.dp, vertical = 2.dp),
                                horizontalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                itemsIndexed(message.images) { index, b64 ->
                                    val bmp = remember(b64) { ImageUtils.base64ToBitmap(b64) }
                                    if (bmp != null) {
                                        Image(
                                            bitmap = bmp.asImageBitmap(),
                                            contentDescription = "Attached image",
                                            contentScale = ContentScale.Crop,
                                            modifier = Modifier
                                                .size(96.dp)
                                                .clip(RoundedCornerShape(10.dp))
                                                .clickable { onImageTap(message.images, index) }
                                        )
                                    }
                                }
                            }
                        }
                    }

                    // Provenance caption under images ("drawn on device ·
                    // BabyDraw", "rendered by <backend> · <model>", ...).
                    // Display-only; never part of the LLM history.
                    if (message.images.isNotEmpty() && !message.imageCaption.isNullOrBlank()) {
                        Text(
                            text = message.imageCaption!!,
                            color = androidx.compose.ui.graphics.Color.Gray,
                            fontSize = 11.sp,
                            modifier = Modifier.padding(horizontal = 6.dp)
                        )
                    }

                    // Living drawing: moves on its own, drag = sun, tap = full screen.
                    message.livingScene?.let { s -> val code = remember(s) { drawingCode(s) }; if (code != null) CodeDrawingCard(code, message.id) else LivingDrawingCard(s) }

                    // Generated videos: thumbnail cards with a play-button
                    // overlay and a duration badge. Tap opens the fullscreen
                    // VideoPlayerDialog (seek bar, save, close) via
                    // onVideoTap. Thumbnail extraction hits
                    // MediaMetadataRetriever which is NOT cheap, so it's
                    // cached per-path with remember + produced off the main
                    // thread - a cold history scroll with several videos
                    // must not jank.
                    if (message.videos.isNotEmpty()) {
                        LazyRow(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 4.dp, vertical = 2.dp),
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            items(items = message.videos) { path ->
                                var thumb by remember(path) {
                                    mutableStateOf<android.graphics.Bitmap?>(null)
                                }
                                var durationLabel by remember(path) {
                                    mutableStateOf("")
                                }
                                LaunchedEffect(path) {
                                    kotlinx.coroutines.withContext(
                                        kotlinx.coroutines.Dispatchers.IO
                                    ) {
                                        val t = VideoUtils.extractThumbnail(path)
                                        val d = VideoUtils.durationMs(path)
                                        kotlinx.coroutines.withContext(
                                            kotlinx.coroutines.Dispatchers.Main
                                        ) {
                                            thumb = t
                                            if (d > 0) durationLabel = VideoUtils.formatTime(d)
                                        }
                                    }
                                }
                                Box(
                                    modifier = Modifier
                                        .size(width = 170.dp, height = 96.dp)
                                        .clip(RoundedCornerShape(10.dp))
                                        .background(Color.Black)
                                        .clickable { onVideoTap(path) }
                                ) {
                                    val t = thumb
                                    if (t != null) {
                                        Image(
                                            bitmap = t.asImageBitmap(),
                                            contentDescription = "Generated video",
                                            contentScale = ContentScale.Crop,
                                            modifier = Modifier.fillMaxSize()
                                        )
                                    }
                                    // Play affordance - always shown so the
                                    // card reads as "video" at a glance even
                                    // while the thumbnail is still loading
                                    // (or when the file is gone and the card
                                    // stays black).
                                    Box(
                                        modifier = Modifier
                                            .align(Alignment.Center)
                                            .size(40.dp)
                                            .clip(CircleShape)
                                            .background(Color.Black.copy(alpha = 0.55f)),
                                        contentAlignment = Alignment.Center
                                    ) {
                                        Icon(
                                            imageVector = Icons.Filled.PlayArrow,
                                            contentDescription = "Play video",
                                            tint = Color.White,
                                            modifier = Modifier.size(26.dp)
                                        )
                                    }
                                    if (durationLabel.isNotEmpty()) {
                                        Text(
                                            text = durationLabel,
                                            color = Color.White,
                                            fontSize = 11.sp,
                                            modifier = Modifier
                                                .align(Alignment.BottomEnd)
                                                .padding(6.dp)
                                                .clip(RoundedCornerShape(6.dp))
                                                .background(Color.Black.copy(alpha = 0.6f))
                                                .padding(horizontal = 5.dp, vertical = 1.dp)
                                        )
                                    }
                                }
                            }
                        }
                    }

                    if (message.content.isNotBlank() || isStreaming) {
                        // Bubble text is non-selectable: the system text-
                        // selection toolbar (Copy/Select all/Translate) adds
                        // clutter and competes with our action icons under
                        // the bubble. Code blocks inside MarkdownText keep
                        // their own SelectionContainer because copying source
                        // ranges there is a normal expectation.
                        if (isUser) {
                            // Users write plain text - no markdown needed
                            Text(
                                text = message.content + if (isStreaming) "▍" else "",
                                color = BabyBotAccent,
                                fontSize = 17.sp,
                                lineHeight = 24.sp,
                                fontFamily = FontFamily.Default,
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                            )
                        } else {
                            // Assistant output: detect embedded search results
                            // or generated files. When present, render ONLY
                            // the cards/chip - no markdown text below. The
                            // summary text is purely there for the LLM's
                            // context (so future turns know what happened);
                            // the user only needs the visual element.
                            val searchBundle = remember(message.content) {
                                SearchResultBundle.extract(message.content)
                            }
                            val generatedFile = remember(message.content) {
                                GeneratedFile.extract(message.content)
                            }
                            Column(
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                            ) {
                                when {
                                    searchBundle != null -> SearchResultCards(
                                        bundle = searchBundle,
                                        onImageTap = onSearchImageTap
                                    )
                                    generatedFile != null -> GeneratedFileChip(
                                        file = generatedFile
                                    )
                                    else -> MarkdownText(
                                        text = message.content + if (isStreaming) "▍" else "",
                                        textColor = BabyBotText,
                                        onTableTap = onTableTap
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }

        // Action icons under the bubble. Always visible at low opacity
        // so they're discoverable without crowding the reading area.
        // Replaces the old long-press popup menu - that approach kept
        // fighting Compose's gesture system (ClickableText for links
        // inside MarkdownText, LazyColumn scroll, parent vs child
        // event consumption). Icons sit in their own row OUTSIDE the
        // bubble, so there's zero gesture competition with anything
        // inside the bubble. Links work, scrolling works, no surprises.
        //
        // Layout: aligned to the same side as the bubble (right for
        // user, left for assistant). Hidden while streaming to avoid
        // the user tapping Regenerate mid-stream.
        if (!isStreaming) {
            Row(
                horizontalArrangement = Arrangement.spacedBy(2.dp),
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.padding(
                    // Inset slightly from the bubble corner so the
                    // icons don't visually fuse with the bubble edge.
                    start = if (isUser) 0.dp else 6.dp,
                    end = if (isUser) 6.dp else 0.dp,
                    top = 2.dp,
                    bottom = 2.dp
                )
            ) {
                BubbleActionIcon(
                    icon = Icons.Default.ContentCopy,
                    contentDescription = "Copy",
                    onClick = { copyMessageToClipboard(ctx, message.content) }
                )
                if (canRegenerate) {
                    BubbleActionIcon(
                        icon = Icons.Default.Refresh,
                        contentDescription = "Regenerate",
                        onClick = onRegenerate
                    )
                }
                BubbleActionIcon(
                    icon = Icons.Default.Delete,
                    contentDescription = "Delete",
                    onClick = onDelete
                )
            }
        }
    }
}

/**
 * Small action icon for the row under each chat bubble. The button
 * itself is 32dp (vs Material's default 48dp) and the icon inside is
 * 16dp - small enough that a row of 3 doesn't dominate the chat layout,
 * large enough to hit reliably. Subtle tint when idle so the icons
 * read as secondary UI, not competing with the message text.
 */
@Composable
private fun BubbleActionIcon(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    contentDescription: String,
    onClick: () -> Unit
) {
    androidx.compose.material3.IconButton(
        onClick = onClick,
        modifier = Modifier.size(32.dp)
    ) {
        androidx.compose.material3.Icon(
            imageVector = icon,
            contentDescription = contentDescription,
            tint = BabyBotSubtext,
            modifier = Modifier.size(16.dp)
        )
    }
}

private fun copyMessageToClipboard(ctx: Context, text: String) {
    val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
    cm.setPrimaryClip(ClipData.newPlainText("BabyBot message", text))
}
