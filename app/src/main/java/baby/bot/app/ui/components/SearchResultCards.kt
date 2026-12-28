package baby.bot.app.ui.components

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.BrokenImage
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.Link
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import baby.bot.app.managers.HttpClientHolder
import baby.bot.app.model.SearchImageResult
import baby.bot.app.model.SearchResult
import baby.bot.app.model.SearchResultBundle
import baby.bot.app.ui.theme.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Request

/**
 * Inline rendering of a web_search tool result. Layout:
 *   - Header strip (always visible): search icon, query, source count,
 *     chevron toggle. Tapping anywhere on the header expands/collapses.
 *   - Horizontal scroll of image thumbnails (when present, ALWAYS visible -
 *     they're cheap visual context and small)
 *   - Vertical list of text result cards (collapsed by default, expanded
 *     via header tap). Each card tappable to open in browser.
 *
 * Designed to look like Telegram/iMessage link previews but compact - search
 * results shouldn't dominate the chat scroll-back when the answer below is
 * the actual content the user wants.
 */
@Composable
fun SearchResultCards(
    bundle: SearchResultBundle,
    onImageTap: (allImages: List<SearchImageResult>, tappedIndex: Int) -> Unit = { _, _ -> }
) {
    val ctx = LocalContext.current
    // Default collapsed - header + image strip is enough quick context. Tap
    // header to reveal the link cards.
    var expanded by remember(bundle) { mutableStateOf(false) }
    val chevronRotation by animateFloatAsState(
        targetValue = if (expanded) 180f else 0f,
        animationSpec = tween(durationMillis = 180),
        label = "chevron"
    )

    Column(modifier = Modifier.fillMaxWidth()) {
        // Header - clickable to expand/collapse the link cards. The whole
        // row is the touch target so it's easy to hit.
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(8.dp))
                .clickable { expanded = !expanded }
                .padding(vertical = 6.dp, horizontal = 4.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(
                imageVector = Icons.Default.Search,
                contentDescription = null,
                tint = BabyBotAccent,
                modifier = Modifier.size(14.dp)
            )
            Spacer(Modifier.width(6.dp))
            Text(
                text = "\"${bundle.query}\"",
                color = BabyBotText,
                fontSize = 12.sp,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f)
            )
            // Source count - so the user knows what's hidden behind the chevron
            // even when it's collapsed
            Text(
                text = "${bundle.results.size} sources",
                color = BabyBotSubtext,
                fontSize = 10.sp
            )
            Spacer(Modifier.width(4.dp))
            Icon(
                imageVector = Icons.Default.ExpandMore,
                contentDescription = if (expanded) "Collapse" else "Expand",
                tint = BabyBotSubtext,
                modifier = Modifier
                    .size(16.dp)
                    .rotate(chevronRotation)
            )
        }

        // Image strip (horizontal scroll) - ALWAYS visible. Images are quick
        // visual context and don't take much space.
        if (bundle.images.isNotEmpty()) {
            // Take the first 8 - this also becomes the swipeable set when
            // the user taps any of them. The full list is needed at tap
            // time (not just the tapped one) so the viewer can scroll
            // between siblings.
            val visibleImages = bundle.images.take(8)
            LazyRow(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 4.dp, bottom = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                itemsIndexed(visibleImages) { idx, img ->
                    SearchImageCard(
                        image = img,
                        onTap = { onImageTap(visibleImages, idx) }
                    )
                }
            }
        }

        // Text result cards - hidden behind the chevron. Cards are bulky and
        // we don't want them dominating the chat - the user can tap the
        // header when they actually want to see sources.
        AnimatedVisibility(
            visible = expanded,
            enter = expandVertically(animationSpec = tween(180)) + fadeIn(animationSpec = tween(180)),
            exit = shrinkVertically(animationSpec = tween(180)) + fadeOut(animationSpec = tween(180))
        ) {
            Column(modifier = Modifier.padding(top = 6.dp)) {
                bundle.results.forEach { r ->
                    SearchTextCard(result = r, onTap = { openUrl(ctx, r.url) })
                    Spacer(Modifier.height(6.dp))
                }
            }
        }
    }
}

@Composable
private fun SearchTextCard(result: SearchResult, onTap: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .background(BabyBotBlack.copy(alpha = 0.4f))
            .border(1.dp, BabyBotBorder, RoundedCornerShape(10.dp))
            .clickable { onTap() }
            .padding(10.dp),
        verticalAlignment = Alignment.Top
    ) {
        Icon(
            imageVector = Icons.Default.Link,
            contentDescription = null,
            tint = BabyBotAccent,
            modifier = Modifier
                .size(14.dp)
                .padding(top = 2.dp)
        )
        Spacer(Modifier.width(8.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = result.title,
                color = BabyBotText,
                fontSize = 13.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )
            Text(
                text = displayHost(result.url),
                color = BabyBotAccent,
                fontSize = 10.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            if (result.snippet.isNotBlank()) {
                Spacer(Modifier.height(2.dp))
                Text(
                    text = result.snippet,
                    color = BabyBotSubtext,
                    fontSize = 11.sp,
                    lineHeight = 14.sp,
                    maxLines = 3,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
    }
}

@Composable
private fun SearchImageCard(image: SearchImageResult, onTap: () -> Unit) {
    val ctx = LocalContext.current
    var bitmap by remember(image.url) { mutableStateOf<Bitmap?>(null) }
    var failed by remember(image.url) { mutableStateOf(false) }

    LaunchedEffect(image.url) {
        try {
            val bmp = withContext(Dispatchers.IO) { fetchBitmap(image.url) }
            if (bmp != null) bitmap = bmp else failed = true
        } catch (_: Exception) {
            failed = true
        }
    }

    Box(
        modifier = Modifier
            .size(96.dp)
            .clip(RoundedCornerShape(8.dp))
            .background(BabyBotCard)
            .clickable(enabled = bitmap != null) { onTap() },
        contentAlignment = Alignment.Center
    ) {
        when {
            bitmap != null -> Image(
                bitmap = bitmap!!.asImageBitmap(),
                contentDescription = image.title,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize()
            )
            failed -> Icon(
                imageVector = Icons.Default.BrokenImage,
                contentDescription = null,
                tint = BabyBotSubtext,
                modifier = Modifier.size(24.dp)
            )
            else -> CircularProgressIndicator(
                color = BabyBotAccent,
                strokeWidth = 2.dp,
                modifier = Modifier.size(20.dp)
            )
        }
    }
}

// Strip down a URL to just the host for display (e.g. "github.com/foo" -> "github.com")
private fun displayHost(url: String): String {
    return try {
        val u = java.net.URI(url)
        u.host?.removePrefix("www.") ?: url
    } catch (_: Exception) {
        url
    }
}

private fun openUrl(ctx: Context, url: String) {
    try {
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        ctx.startActivity(intent)
    } catch (e: Exception) {
        e.printStackTrace()
    }
}

private fun fetchBitmap(url: String): Bitmap? {
    return try {
        val req = Request.Builder()
            .url(url)
            .header(
                "User-Agent",
                "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36"
            )
            .get()
            .build()
        HttpClientHolder.client.newCall(req).execute().use { response ->
            if (!response.isSuccessful) return@use null
            val bytes = response.body?.bytes() ?: return@use null
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
        }
    } catch (_: Exception) {
        null
    }
}
