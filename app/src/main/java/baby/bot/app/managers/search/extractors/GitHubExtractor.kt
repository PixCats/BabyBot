package baby.bot.app.managers.search.extractors

import android.util.Log
import baby.bot.app.managers.HttpClientHolder
import okhttp3.Request

/**
 * Handles github.com URLs. Recognised patterns:
 *   github.com/{owner}/{repo}                 → repo overview (README + meta + file tree)
 *   github.com/{owner}/{repo}/blob/{br}/{p}   → single file content
 *   github.com/{owner}/{repo}/tree/{br}/...   → subdirectory listing (or repo overview if path is empty)
 *   gist.github.com/{user}/{id}               → falls through to generic for now
 *
 * Strategy: raw.githubusercontent.com for file content, the public GitHub
 * API for metadata (stars/description/language, unauthenticated 60/hour),
 * and a light HTML crawl of the repo page for the file tree (no JS, no
 * API - just regexes the aria-labels GitHub renders for each row).
 */
internal object GitHubExtractor : Extractor {

    /**
     * Cap on the README portion of the markdown returned for a repo
     * overview. The file tree and meta are small and appear ABOVE the
     * README, so capping the README guarantees they always survive when
     * the digest/web_fetch layer truncates downstream. 4500 chars is
     * roughly 1000 tokens - enough for an installation snippet and a
     * code example, not so much that we drown the model in marketing.
     */
    private const val README_INTERNAL_CAP = 4500

    override fun matches(url: String): Boolean {
        return Regex("^https?://(www\\.)?github\\.com/[^/]+/[^/]+").containsMatchIn(url)
    }

    override fun extract(url: String, htmlIfFetched: String?): ExtractedContent? {
        return try {
            when (val parsed = parseUrl(url)) {
                is GitHubUrl.RepoRoot -> extractRepoOverview(parsed)
                is GitHubUrl.Blob -> extractSingleFile(parsed)
                is GitHubUrl.Tree -> {
                    // If the tree URL points at the repo root, treat it as a
                    // repo overview (README + meta + top-level tree). If it
                    // points at a subdirectory, list that subdirectory's
                    // contents so the model can navigate deeper.
                    if (parsed.path.isBlank()) {
                        extractRepoOverview(
                            GitHubUrl.RepoRoot(parsed.owner, parsed.repo, parsed.branch)
                        )
                    } else {
                        extractTreePath(parsed)
                    }
                }
                null -> null
            }
        } catch (e: Exception) {
            Log.w("BabySearch", "[GitHubExtractor] " + "extract failed for $url: ${e.message}")
            null
        }
    }

    private sealed class GitHubUrl {
        data class RepoRoot(val owner: String, val repo: String, val branch: String = "main") : GitHubUrl()
        data class Blob(val owner: String, val repo: String, val branch: String, val path: String) : GitHubUrl()
        data class Tree(val owner: String, val repo: String, val branch: String, val path: String) : GitHubUrl()
    }

    private fun parseUrl(url: String): GitHubUrl? {
        val clean = url.substringBefore("?").substringBefore("#").trimEnd('/')
        Regex("^https?://(?:www\\.)?github\\.com/([^/]+)/([^/]+)/blob/([^/]+)/(.+)$")
            .matchEntire(clean)?.let { m ->
                return GitHubUrl.Blob(m.groupValues[1], m.groupValues[2], m.groupValues[3], m.groupValues[4])
            }
        Regex("^https?://(?:www\\.)?github\\.com/([^/]+)/([^/]+)/tree/([^/]+)/?(.*)?$")
            .matchEntire(clean)?.let { m ->
                return GitHubUrl.Tree(m.groupValues[1], m.groupValues[2], m.groupValues[3], m.groupValues.getOrNull(4) ?: "")
            }
        Regex("^https?://(?:www\\.)?github\\.com/([^/]+)/([^/]+)$")
            .matchEntire(clean)?.let { m ->
                return GitHubUrl.RepoRoot(m.groupValues[1], m.groupValues[2])
            }
        return null
    }

    private fun extractRepoOverview(root: GitHubUrl.RepoRoot): ExtractedContent? {
        val readme = fetchReadme(root.owner, root.repo)
        val meta = fetchRepoMeta(root.owner, root.repo)
        // Crawl the repo HTML page for the top-level file/dir listing.
        // Uses the github.com page (no API) - GitHub renders aria-label
        // markers for every tree entry which makes them trivial to extract.
        val tree = fetchFileTree(
            "https://github.com/${root.owner}/${root.repo}"
        )
        if (readme == null && meta == null && tree == null) return null

        val markdown = buildString {
            append("# ${root.owner}/${root.repo}\n\n")
            meta?.description?.let { append("_${it}_\n\n") }
            val info = mutableListOf<String>()
            meta?.stars?.let { info.add("⭐ $it") }
            meta?.language?.let { info.add("Language: $it") }
            if (info.isNotEmpty()) append(info.joinToString("  ·  ") + "\n\n")

            // File tree FIRST so it survives downstream truncation. The
            // README often runs long with prose; the tree is what the model
            // actually needs to navigate to source code.
            if (tree != null && tree.isNotEmpty()) {
                append("## Files (top level)\n\n")
                tree.forEach { entry ->
                    val marker = if (entry.isDirectory) "📁" else "📄"
                    append("- $marker ${entry.name}")
                    if (entry.isDirectory) append("/")
                    append("\n")
                }
                append("\n")
                append("To read a file's source code, web_fetch on ")
                append("`https://github.com/${root.owner}/${root.repo}/blob/${root.branch}/<path>`. ")
                append("To list a subdirectory, web_fetch on ")
                append("`https://github.com/${root.owner}/${root.repo}/tree/${root.branch}/<subdir>`.\n\n")
            }

            if (readme != null) {
                append("## README\n\n")
                // Internal cap so the tree and hint above always survive
                // even when the digest layer truncates aggressively.
                val capped = if (readme.length > README_INTERNAL_CAP) {
                    readme.take(README_INTERNAL_CAP) +
                        "\n\n... (README truncated; full text at the repo URL)\n"
                } else readme
                append(capped)
            }
        }
        return ExtractedContent(
            title = "${root.owner}/${root.repo}",
            markdown = markdown,
            contentType = "github"
        )
    }

    /**
     * Subdirectory listing. Crawls the GitHub /tree/{branch}/{path} HTML
     * and extracts the file/dir names visible in that directory. No API
     * call - same regex pattern as the root file tree.
     */
    private fun extractTreePath(tree: GitHubUrl.Tree): ExtractedContent? {
        val url = "https://github.com/${tree.owner}/${tree.repo}/tree/${tree.branch}/${tree.path}"
        val entries = fetchFileTree(url) ?: return null
        if (entries.isEmpty()) return null

        val markdown = buildString {
            append("# ${tree.owner}/${tree.repo} :: ${tree.path}/\n\n")
            append("Subdirectory listing.\n\n")
            append("## Files\n\n")
            entries.forEach { entry ->
                val marker = if (entry.isDirectory) "📁" else "📄"
                append("- $marker ${entry.name}")
                if (entry.isDirectory) append("/")
                append("\n")
            }
            append("\n")
            append("To read a file from here, web_fetch on ")
            append("`https://github.com/${tree.owner}/${tree.repo}/blob/${tree.branch}/${tree.path}/<filename>`. ")
            append("To go deeper, web_fetch on ")
            append("`https://github.com/${tree.owner}/${tree.repo}/tree/${tree.branch}/${tree.path}/<subdir>`.\n")
        }
        return ExtractedContent(
            title = "${tree.path}/ in ${tree.owner}/${tree.repo}",
            markdown = markdown,
            contentType = "github-tree"
        )
    }

    private data class TreeEntry(val name: String, val isDirectory: Boolean)

    /**
     * Pull the file tree from a github.com HTML page. Works on both repo
     * roots and /tree/{branch}/{path} URLs.
     *
     * Strategy: GitHub renders each tree row with an
     * aria-label="{name}, (File|Directory)" attribute. We regex these out
     * directly from the raw HTML. No JS execution, no API.
     *
     * Returns null on network failure, empty list if HTML loaded but
     * nothing matched (e.g. layout change).
     */
    private fun fetchFileTree(pageUrl: String): List<TreeEntry>? {
        // Crucially, use a browser-like User-Agent for the github.com HTML
        // crawl. GitHub serves a stripped/redirect-to-login page to bare
        // bot UAs, which would yield no aria-labels at all.
        val html = fetchRawWithBrowserUA(pageUrl) ?: return null
        // Match aria-label="{name}, (File)" or aria-label="{name}, (Directory)".
        // Written with explicit escapes (not a raw string) so the literal
        // doesn't end in a """" which is awkward to scan/read.
        val pattern = Regex("aria-label=\"([^\"]+), \\((File|Directory)\\)\"")
        val seen = LinkedHashSet<String>()
        val out = mutableListOf<TreeEntry>()
        for (m in pattern.findAll(html)) {
            val name = m.groupValues[1]
            val kind = m.groupValues[2]
            // Some rows render twice (mobile + desktop variants); dedupe.
            val key = "$name::$kind"
            if (!seen.add(key)) continue
            out.add(TreeEntry(name = name, isDirectory = kind == "Directory"))
            // Sanity cap. A repo root with 200 top-level entries is suspicious;
            // bail out to keep markdown small.
            if (out.size >= 200) break
        }
        if (out.isEmpty()) {
            // Page loaded but no tree rows matched. Probably means GitHub
            // changed the markup, rate-limited us, or served a login page.
            // Log size so the cause is easier to diagnose from logcat.
            Log.w("BabySearch", "[GitHubExtractor] fetchFileTree found 0 entries for $pageUrl (html=${html.length} chars)")
        } else {
            val dirs = out.count { it.isDirectory }
            Log.i(
                "BabySearch",
                "[GitHubExtractor] fetchFileTree got ${out.size} entries " +
                    "($dirs dirs, ${out.size - dirs} files) for $pageUrl"
            )
        }
        return out
    }

    private fun fetchRawWithBrowserUA(url: String): String? {
        return try {
            val request = Request.Builder()
                .url(url)
                .header(
                    "User-Agent",
                    "Mozilla/5.0 (Linux; Android 14; SM-S918B) AppleWebKit/537.36 " +
                        "(KHTML, like Gecko) Chrome/127.0.0.0 Mobile Safari/537.36"
                )
                .header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
                .header("Accept-Language", "en-GB,en;q=0.9")
                .build()
            HttpClientHolder.client.newCall(request).execute().use { resp ->
                if (!resp.isSuccessful) return null
                resp.body?.string()
            }
        } catch (_: Exception) { null }
    }

    private fun extractSingleFile(blob: GitHubUrl.Blob): ExtractedContent? {
        val raw = "https://raw.githubusercontent.com/${blob.owner}/${blob.repo}/${blob.branch}/${blob.path}"
        val content = fetchRaw(raw) ?: return null
        val lang = languageFromExtension(blob.path.substringAfterLast('.'))
        val markdown = buildString {
            append("# ${blob.owner}/${blob.repo} :: ${blob.path}\n\n")
            append("```${lang ?: ""}\n")
            append(content.take(8000))
            if (content.length > 8000) append("\n\n... (file truncated)\n")
            append("\n```\n")
        }
        return ExtractedContent(
            title = "${blob.path} in ${blob.owner}/${blob.repo}",
            markdown = markdown,
            contentType = "github-file"
        )
    }

    private fun fetchReadme(owner: String, repo: String): String? {
        val candidates = listOf(
            "main/README.md", "main/readme.md", "main/README.MD",
            "master/README.md", "master/readme.md"
        )
        for (path in candidates) {
            fetchRaw("https://raw.githubusercontent.com/$owner/$repo/$path")?.let { return it }
        }
        return null
    }

    private data class RepoMeta(
        val description: String?,
        val stars: Int?,
        val language: String?
    )

    private fun fetchRepoMeta(owner: String, repo: String): RepoMeta? {
        val raw = fetchRaw("https://api.github.com/repos/$owner/$repo") ?: return null
        return try {
            val obj = com.google.gson.JsonParser.parseString(raw).asJsonObject
            RepoMeta(
                description = obj.get("description")?.takeUnless { it.isJsonNull }?.asString,
                stars = obj.get("stargazers_count")?.takeUnless { it.isJsonNull }?.asInt,
                language = obj.get("language")?.takeUnless { it.isJsonNull }?.asString
            )
        } catch (_: Exception) { null }
    }

    private fun fetchRaw(url: String): String? {
        return try {
            val request = Request.Builder()
                .url(url)
                .header("User-Agent", "BabyBot-Android/1.0")
                .header("Accept", "*/*")
                .build()
            HttpClientHolder.client.newCall(request).execute().use { resp ->
                if (!resp.isSuccessful) return null
                resp.body?.string()
            }
        } catch (_: Exception) { null }
    }

    private fun languageFromExtension(ext: String): String? = when (ext.lowercase()) {
        "kt" -> "kotlin"; "py" -> "python"
        "js", "mjs", "cjs" -> "javascript"
        "ts" -> "typescript"; "tsx" -> "tsx"; "jsx" -> "jsx"
        "java" -> "java"; "cs" -> "csharp"; "rs" -> "rust"; "go" -> "go"
        "rb" -> "ruby"; "swift" -> "swift"
        "cpp", "cc", "cxx" -> "cpp"; "c" -> "c"; "h", "hpp" -> "cpp"
        "html" -> "html"; "css" -> "css"
        "md", "markdown" -> "markdown"
        "json" -> "json"; "xml" -> "xml"
        "yaml", "yml" -> "yaml"; "sh", "bash" -> "bash"; "sql" -> "sql"
        "php" -> "php"; "rb" -> "ruby"
        else -> null
    }
}
