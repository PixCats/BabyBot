package baby.bot.app.managers.search.extractors

import android.util.Log
import baby.bot.app.managers.HttpClientHolder
import okhttp3.Request

/**
 * PyPI / npm / crates.io / mavencentral. These all have JSON APIs, but
 * since pages also render readable structure we just clean their HTML
 * with a docs-like extraction. PyPI specifically has a clean
 * "project_description" container we can target.
 */
internal object PackageRegistryExtractor : Extractor {

    override fun matches(url: String): Boolean {
        val u = url.lowercase()
        return "pypi.org/project/" in u ||
            "npmjs.com/package/" in u ||
            "crates.io/crates/" in u ||
            "search.maven.org" in u ||
            "mvnrepository.com" in u ||
            "rubygems.org/gems/" in u
    }

    override fun extract(url: String, htmlIfFetched: String?): ExtractedContent? {
        val html = htmlIfFetched ?: return null
        return try {
            val title = ExtractorUtils.extractMeta(html, "og:title")
                ?: ExtractorUtils.extractTitle(html)
                ?: return null

            // Try registry-specific containers first
            val description = when {
                "pypi.org" in url -> Regex("(?is)<div[^>]*id=\"description\"[^>]*>(.*?)</div>")
                    .find(html)?.groupValues?.get(1)
                    ?: Regex("(?is)<div[^>]*class=\"[^\"]*project-description[^\"]*\"[^>]*>(.*?)</div>")
                        .find(html)?.groupValues?.get(1)
                "npmjs.com" in url -> Regex("(?is)<div[^>]*id=\"readme\"[^>]*>(.*?)</div>")
                    .find(html)?.groupValues?.get(1)
                    ?: ExtractorUtils.extractMainContent(html)
                else -> ExtractorUtils.extractMainContent(html)
            } ?: return null

            val markdown = ExtractorUtils.htmlToMarkdown(description)
            if (markdown.isBlank()) return null

            val site = try { java.net.URI(url).host?.removePrefix("www.") ?: url } catch (_: Exception) { url }
            ExtractedContent(
                title = title,
                markdown = "_package on ${site}_\n\n$markdown",
                contentType = "package"
            )
        } catch (e: Exception) {
            Log.w("BabySearch", "[PackageExtractor] " + "extract failed: ${e.message}")
            null
        }
    }
}

/**
 * Reddit posts. Uses the public JSON API (.json suffix) instead of scraping
 * - much cleaner. Returns the post body + top voted comments.
 *
 * Why include Reddit at all: for niche debugging questions, a Reddit thread
 * is often the ONLY place with a real answer. Worth the complexity.
 */
internal object RedditExtractor : Extractor {

    override fun matches(url: String): Boolean {
        return Regex("^https?://(?:old\\.|new\\.|www\\.)?reddit\\.com/r/[^/]+/comments/").containsMatchIn(url)
    }

    override fun extract(url: String, htmlIfFetched: String?): ExtractedContent? {
        return try {
            // Convert to JSON API URL
            val cleanUrl = url.substringBefore("?").substringBefore("#").trimEnd('/')
            val jsonUrl = "$cleanUrl.json"
            val raw = fetchJson(jsonUrl) ?: return null

            val arr = com.google.gson.JsonParser.parseString(raw).asJsonArray
            if (arr.size() < 1) return null

            val postData = arr[0].asJsonObject
                .getAsJsonObject("data")
                ?.getAsJsonArray("children")
                ?.takeIf { it.size() > 0 }
                ?.get(0)?.asJsonObject
                ?.getAsJsonObject("data")
                ?: return null

            val title = postData.get("title")?.asString ?: return null
            val selftext = postData.get("selftext")?.asString.orEmpty()
            val score = postData.get("score")?.asInt
            val subreddit = postData.get("subreddit")?.asString
            val author = postData.get("author")?.asString
            val numComments = postData.get("num_comments")?.asInt

            // Top-level comments from second array element
            val comments = if (arr.size() > 1) {
                arr[1].asJsonObject.getAsJsonObject("data")
                    ?.getAsJsonArray("children")
                    ?.mapNotNull { child ->
                        val c = child.asJsonObject.getAsJsonObject("data") ?: return@mapNotNull null
                        val body = c.get("body")?.asString ?: return@mapNotNull null
                        val cscore = c.get("score")?.asInt ?: 0
                        val cauthor = c.get("author")?.asString ?: "?"
                        Triple(cauthor, cscore, body)
                    }
                    ?.sortedByDescending { it.second }
                    ?.take(5)
                    ?: emptyList()
            } else emptyList()

            val markdown = buildString {
                append("# $title\n\n")
                append("_r/${subreddit ?: "?"}  ·  by u/${author ?: "?"}")
                if (score != null) append("  ·  ↑ $score")
                if (numComments != null) append("  ·  $numComments comments")
                append("_\n\n")
                if (selftext.isNotBlank()) {
                    append("## Post\n\n")
                    append(selftext.take(2500))
                    append("\n\n")
                }
                if (comments.isNotEmpty()) {
                    append("## Top Comments\n\n")
                    comments.forEachIndexed { i, (cAuthor, cScore, cBody) ->
                        append("### ${i + 1}. u/$cAuthor (↑ $cScore)\n\n")
                        append(cBody.take(800))
                        append("\n\n")
                    }
                }
            }
            ExtractedContent(title = title, markdown = markdown, contentType = "reddit")
        } catch (e: Exception) {
            Log.w("BabySearch", "[RedditExtractor] " + "extract failed: ${e.message}")
            null
        }
    }

    private fun fetchJson(url: String): String? {
        return try {
            val req = Request.Builder()
                .url(url)
                .header("User-Agent", "BabyBot-Android/1.0")
                .header("Accept", "application/json")
                .build()
            HttpClientHolder.client.newCall(req).execute().use { r ->
                if (!r.isSuccessful) return null
                r.body?.string()
            }
        } catch (_: Exception) { null }
    }
}

/**
 * Hacker News story pages. Like Reddit, uses the public Algolia HN API
 * for clean structured data. Story title + URL + top comments.
 */
internal object HackerNewsExtractor : Extractor {

    override fun matches(url: String): Boolean {
        return Regex("^https?://news\\.ycombinator\\.com/item\\?id=\\d+").containsMatchIn(url)
    }

    override fun extract(url: String, htmlIfFetched: String?): ExtractedContent? {
        return try {
            val id = Regex("id=(\\d+)").find(url)?.groupValues?.get(1) ?: return null
            // Use the official HN API
            val raw = fetchJson("https://hacker-news.firebaseio.com/v0/item/$id.json") ?: return null
            val obj = com.google.gson.JsonParser.parseString(raw).asJsonObject

            val title = obj.get("title")?.asString ?: return null
            val storyUrl = obj.get("url")?.takeUnless { it.isJsonNull }?.asString
            val text = obj.get("text")?.takeUnless { it.isJsonNull }?.asString
            val score = obj.get("score")?.asInt
            val author = obj.get("by")?.asString

            // Fetch top 5 comment IDs
            val kids = obj.getAsJsonArray("kids")?.take(5) ?: emptyList()
            val comments = kids.mapNotNull { kid ->
                val cId = kid.asInt
                fetchJson("https://hacker-news.firebaseio.com/v0/item/$cId.json")?.let { craw ->
                    val c = com.google.gson.JsonParser.parseString(craw).asJsonObject
                    val body = c.get("text")?.takeUnless { it.isJsonNull }?.asString ?: return@let null
                    val cby = c.get("by")?.asString ?: "?"
                    cby to ExtractorUtils.stripHtml(body).take(700)
                }
            }

            val markdown = buildString {
                append("# $title\n\n")
                append("_HN  ·  by $author")
                if (score != null) append("  ·  ↑ $score")
                append("_\n")
                if (storyUrl != null) append("Linked URL: $storyUrl\n\n")
                if (text != null) {
                    append("## Story Text\n\n")
                    append(ExtractorUtils.stripHtml(text).take(2000))
                    append("\n\n")
                }
                if (comments.isNotEmpty()) {
                    append("## Top Comments\n\n")
                    comments.forEachIndexed { i, (cAuthor, cBody) ->
                        append("### ${i + 1}. $cAuthor\n\n")
                        append(cBody)
                        append("\n\n")
                    }
                }
            }
            ExtractedContent(title = title, markdown = markdown, contentType = "hackernews")
        } catch (e: Exception) {
            Log.w("BabySearch", "[HNExtractor] " + "extract failed: ${e.message}")
            null
        }
    }

    private fun fetchJson(url: String): String? {
        return try {
            val req = Request.Builder()
                .url(url)
                .header("User-Agent", "BabyBot-Android/1.0")
                .build()
            HttpClientHolder.client.newCall(req).execute().use { r ->
                if (!r.isSuccessful) return null
                r.body?.string()
            }
        } catch (_: Exception) { null }
    }
}

/**
 * arxiv.org abstract pages. Pulls title, authors, abstract, and the
 * categories so the LLM gets a paper digest without scraping the PDF.
 */
internal object ArxivExtractor : Extractor {

    override fun matches(url: String): Boolean {
        return Regex("^https?://arxiv\\.org/abs/").containsMatchIn(url)
    }

    override fun extract(url: String, htmlIfFetched: String?): ExtractedContent? {
        val html = htmlIfFetched ?: return null
        return try {
            val title = ExtractorUtils.extractMeta(html, "citation_title")
                ?: ExtractorUtils.extractTitle(html)
                ?: return null

            val abstract = Regex("(?is)<blockquote[^>]*class=\"abstract[^\"]*\"[^>]*>(.*?)</blockquote>")
                .find(html)?.groupValues?.get(1)
                ?.let { ExtractorUtils.stripHtml(it).removePrefix("Abstract:").trim() }
                ?: return null

            val authors = Regex("(?is)<div[^>]*class=\"authors[^\"]*\"[^>]*>(.*?)</div>")
                .find(html)?.groupValues?.get(1)
                ?.let { ExtractorUtils.stripHtml(it).removePrefix("Authors:").trim() }

            val categories = Regex("(?is)<td[^>]*class=\"tablecell subjects[^\"]*\"[^>]*>(.*?)</td>")
                .find(html)?.groupValues?.get(1)
                ?.let { ExtractorUtils.stripHtml(it).trim() }

            val markdown = buildString {
                append("# $title\n\n")
                if (authors != null) append("_${authors}_\n\n")
                if (categories != null) append("**Categories:** $categories\n\n")
                append("## Abstract\n\n")
                append(abstract)
            }
            ExtractedContent(title = title, markdown = markdown, contentType = "arxiv")
        } catch (e: Exception) {
            Log.w("BabySearch", "[ArxivExtractor] " + "extract failed: ${e.message}")
            null
        }
    }
}

/**
 * Instagram posts, reels, and IGTV. We could go after their GraphQL
 * endpoint but it requires CSRF tokens, app IDs, and per-post doc_id
 * values which break whenever Meta tweaks them. og: meta tags are
 * what Instagram serves to unauthenticated requests and they're enough
 * for our use case (give the model a clean caption snippet to reason
 * about, not full transcript / comments / music metadata - that needs
 * the real API).
 *
 * Why we need this at all: the regular fall-through to GenericExtractor
 * hands the model 500KB+ of hydration JSON and atomic-CSS markup with
 * the caption buried in it. Models can't find the signal. This extractor
 * skips the body entirely and goes straight to the og: tags.
 *
 * Format we're parsing in og:description:
 *   "42 likes, 7 comments - @username on March 14, 2026: 'caption text'"
 * Sometimes:
 *   "username on Instagram: 'caption text'"
 * Sometimes the structure breaks down on older posts and we just get
 * the raw caption with no wrapper - we handle that too.
 */
internal object InstagramExtractor : Extractor {

    override fun matches(url: String): Boolean {
        return Regex("^https?://(?:www\\.)?(?:instagram\\.com|instagr\\.am)/").containsMatchIn(url)
    }

    override fun extract(url: String, htmlIfFetched: String?): ExtractedContent? {
        // Instagram serves a JS SPA shell to real browsers but rich og: tags
        // to known social-media crawlers. We fetch ourselves with
        // facebookexternalhit UA to get the crawler version.
        val html = htmlIfFetched ?: fetchAsCrawler(url) ?: return null
        return try {
            val ogTitle = ExtractorUtils.extractMeta(html, "og:title")
            val ogDesc = ExtractorUtils.extractMeta(html, "og:description")
            val ogType = ExtractorUtils.extractMeta(html, "og:type")
            val ogImage = ExtractorUtils.extractMeta(html, "og:image")
            val twitterDesc = ExtractorUtils.extractMeta(html, "twitter:description")
            val htmlTitle = ExtractorUtils.extractTitle(html)

            // og:title is usually "@username on Instagram: ..." for posts,
            // sometimes just the username for profiles. Use it as the
            // ExtractedContent title.
            val title = ogTitle ?: htmlTitle ?: "Instagram"

            // Parse the structured og:description if it has the colon pattern.
            // The caption is the part AFTER the first ': ' that follows the
            // metadata prefix. If we can't find a colon, fall back to using
            // the whole string.
            val rawDesc = ogDesc ?: twitterDesc
            val caption: String? = rawDesc?.let { parseCaptionFromOgDescription(it) }

            // Determine what kind of post this is from the URL or og:type.
            // og:type is usually 'instapp:photo' for images and the URL has
            // /reel/ or /p/ or /tv/ for different post types.
            val postKind = when {
                url.contains("/reel/") -> "Reel"
                url.contains("/tv/") -> "IGTV"
                url.contains("/p/") -> "Post"
                url.contains("/stories/") -> "Story"
                ogType?.contains("video", ignoreCase = true) == true -> "Video"
                ogType?.contains("photo", ignoreCase = true) == true -> "Photo"
                else -> "Post"
            }

            // Build the markdown output. Kept under ~2KB so it doesn't
            // dominate the model's context against the rest of the
            // research bundle. Caption is the main signal.
            val markdown = buildString {
                append("# $title\n\n")
                append("_Instagram $postKind")
                if (ogImage != null) append("  ·  has image")
                append("_\n\n")
                if (caption != null && caption.isNotBlank()) {
                    append("## Caption\n\n")
                    append(caption.take(1800))
                    append("\n\n")
                } else if (rawDesc != null && rawDesc.isNotBlank()) {
                    // Couldn't parse the caption out of the structured
                    // description - just dump the whole description as
                    // a fallback so we don't lose ALL information.
                    append("## Description\n\n")
                    append(rawDesc.take(1800))
                    append("\n\n")
                } else {
                    // No caption found at all. Honest about it - tell the
                    // model nothing was extractable so it doesn't try to
                    // make up content.
                    append("_No caption or description was found in the Instagram " +
                        "page's metadata. The actual post content (video frames, " +
                        "audio, comments) is not accessible from the public HTML " +
                        "without authentication._\n\n")
                }
                append("_Source: ${url}_")
            }

            // Soft-success threshold: if we have absolutely nothing useful,
            // returning null lets GenericExtractor try its luck. But if we
            // got even a title, we're better than the alternative.
            if (markdown.length < 100) return null

            Log.i("BabySearch", "[InstagramExtractor] kind=$postKind " +
                "caption=${if (caption != null) "yes(${caption.length}c)" else "no"} " +
                "image=${ogImage != null}")

            ExtractedContent(title = title, markdown = markdown, contentType = "instagram")
        } catch (e: Exception) {
            Log.w("BabySearch", "[InstagramExtractor] " + "extract failed: ${e.message}")
            null
        }
    }

    /**
     * Pull the caption out of Instagram's structured og:description.
     *
     * Common shapes we've seen:
     *   "42 likes, 7 comments - @user on March 14, 2026: \"caption\""
     *   "42 likes, 7 comments - username on March 14: \"caption\""
     *   "username on Instagram: \"caption\""
     *   "see this Instagram photo by @user"  (no caption)
     *   raw caption text (older posts, no wrapper)
     *
     * Strategy: find a ': ' that's preceded by metadata-like words
     * ('likes', 'comments', 'on Instagram', 'on <date>'). Take everything
     * after as the caption. If no such marker, return the input unchanged
     * (might already be raw caption).
     *
     * Also strips surrounding quotes since Instagram wraps the caption in
     * either straight or curly quotes.
     */
    private fun parseCaptionFromOgDescription(desc: String): String {
        // Find the LAST ': ' in the first 200 chars - that's where the
        // metadata prefix ends and the caption begins. We anchor on
        // 'first 200 chars' because the caption itself may contain colons.
        val searchWindow = desc.take(200)
        val colonIdx = searchWindow.lastIndexOf(": ")

        val candidate = if (colonIdx > 0) {
            desc.substring(colonIdx + 2)
        } else {
            desc
        }

        // Strip surrounding quotes (straight, curly, both directions)
        return candidate.trim()
            .removePrefix("\"").removeSuffix("\"")
            .removePrefix("\u201C").removeSuffix("\u201D")
            .removePrefix("'").removeSuffix("'")
            .trim()
    }

    /**
     * Fetch the URL identifying as Facebook's link-preview crawler. Meta
     * serves rich og: tags to facebookexternalhit (they have to - their own
     * WhatsApp / Messenger link previews depend on it) but serves a JS SPA
     * shell to real browser UAs. Industry-standard trick used by every link
     * preview tool (Discord, Slack, iMessage). Returns null on any failure.
     */
    private fun fetchAsCrawler(url: String): String? {
        return try {
            val req = Request.Builder()
                .url(url)
                .header("User-Agent", "facebookexternalhit/1.1")
                .header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
                .header("Accept-Language", "en-GB,en;q=0.9")
                .build()
            HttpClientHolder.client.newCall(req).execute().use { r ->
                if (!r.isSuccessful) {
                    Log.w("BabySearch", "[InstagramExtractor] HTTP ${r.code} for $url")
                    return null
                }
                r.body?.string()
            }
        } catch (e: Exception) {
            Log.w("BabySearch", "[InstagramExtractor] fetch failed: ${e.message}")
            null
        }
    }
}

/**
 * TikTok videos. TikTok serves clean og: meta tags to unauthenticated
 * requests (their public oEmbed endpoint also exists but is rate-limited
 * and gives strictly less info than the HTML head). Same architectural
 * shape as InstagramExtractor.
 *
 * Format we're parsing in og:description:
 *   "creator on TikTok: \"caption text #hashtag #anotherhashtag\""
 *   "creator (@username) on TikTok: \"caption\""
 *   sometimes just the raw caption with no wrapper
 *
 * Honest limitation: comments, full audio metadata, and per-frame data
 * aren't in the HTML. The model gets caption + creator + duration if
 * available. For "what song is in this TikTok" type questions, the
 * caption usually mentions the song if it's the post's hook, but
 * background music without a callout is invisible to us.
 */
internal object TikTokExtractor : Extractor {

    override fun matches(url: String): Boolean {
        return Regex("^https?://(?:www\\.|vm\\.|vt\\.)?tiktok\\.com/").containsMatchIn(url)
    }

    override fun extract(url: String, htmlIfFetched: String?): ExtractedContent? {
        // TikTok serves a JS SPA shell to real browsers but rich og: tags to
        // known social-media crawlers. Same trick as Instagram - we identify
        // as facebookexternalhit and TikTok gives us the link-preview version
        // with caption text already inlined.
        val html = htmlIfFetched ?: fetchAsCrawler(url) ?: return null
        return try {
            val ogTitle = ExtractorUtils.extractMeta(html, "og:title")
            val ogDesc = ExtractorUtils.extractMeta(html, "og:description")
            val ogImage = ExtractorUtils.extractMeta(html, "og:image")
            val twitterDesc = ExtractorUtils.extractMeta(html, "twitter:description")
            val htmlTitle = ExtractorUtils.extractTitle(html)

            val title = ogTitle ?: htmlTitle ?: "TikTok"

            val rawDesc = ogDesc ?: twitterDesc
            val caption: String? = rawDesc?.let { parseTikTokCaption(it) }

            // Classify by URL: /video/ for normal videos, /@user for profiles,
            // /tag/ for hashtag pages, /music/ for sound pages.
            val postKind = when {
                url.contains("/video/") -> "Video"
                url.contains("/tag/") -> "Hashtag Page"
                url.contains("/music/") -> "Sound Page"
                Regex("/@[^/]+/?$").containsMatchIn(url) -> "Profile"
                else -> "Post"
            }

            val markdown = buildString {
                append("# $title\n\n")
                append("_TikTok $postKind")
                if (ogImage != null) append("  ·  has image")
                append("_\n\n")
                if (caption != null && caption.isNotBlank()) {
                    append("## Caption\n\n")
                    append(caption.take(1800))
                    append("\n\n")
                } else if (rawDesc != null && rawDesc.isNotBlank()) {
                    append("## Description\n\n")
                    append(rawDesc.take(1800))
                    append("\n\n")
                } else {
                    append("_No caption or description was found in the TikTok " +
                        "page's metadata. Audio, comments, and engagement metrics " +
                        "are not accessible from the public HTML._\n\n")
                }
                append("_Source: ${url}_")
            }

            if (markdown.length < 100) return null

            Log.i("BabySearch", "[TikTokExtractor] kind=$postKind " +
                "caption=${if (caption != null) "yes(${caption.length}c)" else "no"} " +
                "image=${ogImage != null}")

            ExtractedContent(title = title, markdown = markdown, contentType = "tiktok")
        } catch (e: Exception) {
            Log.w("BabySearch", "[TikTokExtractor] " + "extract failed: ${e.message}")
            null
        }
    }

    /**
     * Pull the caption out of TikTok's og:description. Same shape strategy
     * as Instagram (find ': ' marker, take everything after) but TikTok's
     * captions tend to include heavy hashtag clusters at the end which
     * we keep intact - hashtags are signal for the model.
     */
    private fun parseTikTokCaption(desc: String): String {
        val searchWindow = desc.take(200)
        val colonIdx = searchWindow.lastIndexOf(": ")

        val candidate = if (colonIdx > 0) {
            desc.substring(colonIdx + 2)
        } else {
            desc
        }

        return candidate.trim()
            .removePrefix("\"").removeSuffix("\"")
            .removePrefix("\u201C").removeSuffix("\u201D")
            .removePrefix("'").removeSuffix("'")
            .trim()
    }

    /**
     * Fetch the URL identifying as Facebook's link-preview crawler. Same
     * pattern as InstagramExtractor.fetchAsCrawler - TikTok serves the
     * SPA shell to browser UAs and proper og: tags to known social
     * crawlers. We use facebookexternalhit because it's the most widely
     * recognised crawler UA.
     */
    private fun fetchAsCrawler(url: String): String? {
        return try {
            val req = Request.Builder()
                .url(url)
                .header("User-Agent", "facebookexternalhit/1.1")
                .header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
                .header("Accept-Language", "en-GB,en;q=0.9")
                .build()
            HttpClientHolder.client.newCall(req).execute().use { r ->
                if (!r.isSuccessful) {
                    Log.w("BabySearch", "[TikTokExtractor] HTTP ${r.code} for $url")
                    return null
                }
                r.body?.string()
            }
        } catch (e: Exception) {
            Log.w("BabySearch", "[TikTokExtractor] fetch failed: ${e.message}")
            null
        }
    }
}

/**
 * YouTube videos, Shorts, and channel pages. YouTube serves rich og:
 * meta tags AND additional itemprop meta tags that the model can use
 * (e.g. itemprop="description" usually has the full video description,
 * not just the first sentence like og:description does).
 *
 * No third-party dependencies. No API key. Just the page HTML which
 * YouTube serves cleanly to unauthenticated user-agents.
 *
 * Format notes:
 *   - og:title is the bare video title (without channel name)
 *   - og:description is truncated description (~200 chars usually)
 *   - <meta itemprop="description"> is the FULL description (can be 5000+ chars)
 *   - <meta itemprop="name"> sometimes has the title with author prefix
 *   - The page DOES have a __INITIAL_DATA__ blob with everything, but
 *     parsing it is brittle and we don't need to.
 *
 * Honest limitation: transcripts, comments, exact view count at this
 * second, and engagement metrics aren't in the basic meta tags.
 * The model gets title + channel hint + description + thumbnail, which
 * is enough to answer "what's this video about" questions.
 */
internal object YouTubeExtractor : Extractor {

    override fun matches(url: String): Boolean {
        return Regex("^https?://(?:www\\.|m\\.|music\\.)?(?:youtube\\.com|youtu\\.be)/").containsMatchIn(url)
    }

    override fun extract(url: String, htmlIfFetched: String?): ExtractedContent? {
        val html = htmlIfFetched ?: return null
        return try {
            val ogTitle = ExtractorUtils.extractMeta(html, "og:title")
            val ogDescShort = ExtractorUtils.extractMeta(html, "og:description")
            val ogImage = ExtractorUtils.extractMeta(html, "og:image")
            val ogVideoType = ExtractorUtils.extractMeta(html, "og:video:type")
            val htmlTitle = ExtractorUtils.extractTitle(html)

            // YouTube's itemprop meta tags give richer content than og: alone.
            // itemprop="description" is the FULL description (vs og's truncated one)
            // itemprop="name" is sometimes a longer title with channel attribution
            // itemprop="duration" is ISO 8601 duration (PT4M13S etc)
            val itempropDesc = extractItemProp(html, "description")
            val itempropDuration = extractItemProp(html, "duration")
            val itempropChannelName = extractChannelName(html)

            val title = ogTitle ?: htmlTitle ?: "YouTube Video"

            // Prefer the rich itemprop description; fall back to og:description.
            // The full description usually has timestamps, links, hashtags - all
            // useful signal that the truncated og version drops.
            val description = itempropDesc?.takeIf { it.isNotBlank() }
                ?: ogDescShort

            // Classify content type from URL pattern (more reliable than og:video:type
            // which YouTube doesn't always set).
            val postKind = when {
                url.contains("/shorts/") -> "Short"
                url.contains("/playlist") -> "Playlist"
                url.contains("/live/") -> "Live Stream"
                url.contains("/watch") || url.contains("youtu.be/") -> "Video"
                Regex("/(?:c|channel|@)[^/]+/?$").containsMatchIn(url) -> "Channel"
                else -> "Page"
            }

            // Format duration nicely if present. ISO 8601 PT4M13S -> "4m 13s"
            val durationDisplay = itempropDuration?.let { formatIsoDuration(it) }

            val markdown = buildString {
                append("# $title\n\n")
                append("_YouTube $postKind")
                if (itempropChannelName != null) append("  ·  channel: $itempropChannelName")
                if (durationDisplay != null) append("  ·  $durationDisplay")
                if (ogImage != null) append("  ·  has thumbnail")
                append("_\n\n")
                if (description != null && description.isNotBlank()) {
                    append("## Description\n\n")
                    append(description.take(3000))
                    append("\n\n")
                } else {
                    append("_No description was found in the YouTube page's metadata. " +
                        "The video itself (frames, audio, transcript) is not " +
                        "accessible from the public HTML._\n\n")
                }
                append("_Source: ${url}_")
            }

            if (markdown.length < 100) return null

            Log.i("BabySearch", "[YouTubeExtractor] kind=$postKind " +
                "desc=${if (description != null) "yes(${description.length}c)" else "no"} " +
                "duration=${durationDisplay ?: "no"} " +
                "channel=${itempropChannelName ?: "no"}")

            ExtractedContent(title = title, markdown = markdown, contentType = "youtube")
        } catch (e: Exception) {
            Log.w("BabySearch", "[YouTubeExtractor] " + "extract failed: ${e.message}")
            null
        }
    }

    /**
     * Pull a <meta itemprop="X" content="Y"> tag from YouTube's HTML.
     * Distinct from og: meta tags (different attribute name) so
     * ExtractorUtils.extractMeta won't find these. Handles both
     * attribute orderings.
     */
    private fun extractItemProp(html: String, prop: String): String? {
        // <meta itemprop="X" content="Y">
        Regex(
            "(?i)<meta\\s+itemprop\\s*=\\s*[\"']${Regex.escape(prop)}[\"']\\s+content\\s*=\\s*[\"']([^\"']+)[\"']"
        ).find(html)?.let { return ExtractorUtils.decodeEntities(it.groupValues[1]) }
        // <meta content="Y" itemprop="X"> (reversed order)
        Regex(
            "(?i)<meta\\s+content\\s*=\\s*[\"']([^\"']+)[\"']\\s+itemprop\\s*=\\s*[\"']${Regex.escape(prop)}[\"']"
        ).find(html)?.let { return ExtractorUtils.decodeEntities(it.groupValues[1]) }
        return null
    }

    /**
     * Try to find the channel/uploader name. YouTube has it in three
     * different places and which one is present varies by page type
     * (Video vs Short vs Playlist vs Channel page).
     *
     * Strategy 1: <link itemprop="name" content="..."> inside an author block.
     *   YouTube wraps the author info in <span itemprop="author" itemscope>
     *   ...<link itemprop="name" content="ChannelName">...</span>. The link
     *   tag uses 'content' attribute even though it's a <link> not a <meta>.
     * Strategy 2: "ownerChannelName":"..." in the page's initial-data JSON.
     *   Embedded by YouTube for the player to use. Works on most video pages.
     * Strategy 3: <meta name="author" content="..."> - sometimes present
     *   for the page-level author tag, fallback for older layouts.
     */
    private fun extractChannelName(html: String): String? {
        // Strategy 1: <link itemprop="name" content="ChannelName">
        // This is the canonical structured-data location on Video pages.
        Regex(
            "(?i)<link\\s+itemprop\\s*=\\s*[\"']name[\"']\\s+content\\s*=\\s*[\"']([^\"']+)[\"']"
        ).find(html)?.let { return ExtractorUtils.decodeEntities(it.groupValues[1]) }
        // Same but reversed attribute order
        Regex(
            "(?i)<link\\s+content\\s*=\\s*[\"']([^\"']+)[\"']\\s+itemprop\\s*=\\s*[\"']name[\"']"
        ).find(html)?.let { return ExtractorUtils.decodeEntities(it.groupValues[1]) }

        // Strategy 2: JSON field in the initial-data blob.
        // "ownerChannelName":"..." appears verbatim in the player config.
        Regex("\"ownerChannelName\"\\s*:\\s*\"([^\"]+)\"")
            .find(html)?.let { return ExtractorUtils.decodeEntities(it.groupValues[1]) }
        // Author key also appears in some places.
        Regex("\"author\"\\s*:\\s*\"([^\"]+)\"")
            .find(html)?.let { return ExtractorUtils.decodeEntities(it.groupValues[1]) }

        // Strategy 3: simple <meta name="author" content="...">
        return ExtractorUtils.extractMeta(html, "author")
    }

    /**
     * Convert ISO 8601 duration (e.g. "PT4M13S", "PT1H22M5S") to a
     * human-readable short form like "4m 13s" or "1h 22m 5s". This is
     * what users actually want to see, and the model can reason about
     * the value better than ISO format.
     */
    private fun formatIsoDuration(iso: String): String? {
        val match = Regex("(?i)PT(?:(\\d+)H)?(?:(\\d+)M)?(?:(\\d+)S)?").matchEntire(iso) ?: return null
        val hours = match.groupValues[1].toIntOrNull()
        val minutes = match.groupValues[2].toIntOrNull()
        val seconds = match.groupValues[3].toIntOrNull()
        if (hours == null && minutes == null && seconds == null) return null
        return buildString {
            if (hours != null) append("${hours}h ")
            if (minutes != null) append("${minutes}m ")
            if (seconds != null) append("${seconds}s")
        }.trim()
    }
}

/**
 * Fallback extractor - generic HTML cleaning for unknown hosts. Pulls main
 * content area, converts to markdown-ish form. Always matches as last resort.
 */
internal object GenericExtractor : Extractor {

    override fun matches(url: String): Boolean = true   // last-resort fallback

    override fun extract(url: String, htmlIfFetched: String?): ExtractedContent? {
        val html = htmlIfFetched ?: return null
        return try {
            val title = ExtractorUtils.extractMeta(html, "og:title")
                ?: ExtractorUtils.extractTitle(html)
                ?: "Untitled"
            val main = ExtractorUtils.extractMainContent(html)
            val markdown = ExtractorUtils.htmlToMarkdown(main)
            if (markdown.isBlank()) return null
            ExtractedContent(title = title, markdown = markdown, contentType = "generic")
        } catch (e: Exception) {
            Log.w("BabySearch", "[GenericExtractor] " + "extract failed: ${e.message}")
            null
        }
    }
}
