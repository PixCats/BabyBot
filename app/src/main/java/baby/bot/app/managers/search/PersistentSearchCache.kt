package baby.bot.app.managers.search

import android.content.Context
import android.util.Log
import baby.bot.app.model.ResearchDigest
import baby.bot.app.model.SearchIntent
import baby.bot.app.model.SearchResultBundle
import com.google.gson.Gson
import com.google.gson.GsonBuilder
import java.io.File
import java.security.MessageDigest

/**
 * On-disk cache for searches AND fetched pages. Per-conversation.
 *
 * Layout:
 *   filesDir/search_cache/{conversationId}/digests/{key}.json    -- search digests
 *   filesDir/search_cache/{conversationId}/searches/{queryHash}.json  -- raw bundles
 *   filesDir/search_cache/{conversationId}/fetches/{urlHash}.json    -- fetched pages
 *
 * Why per-conversation: a research thread's cache is conversation-scoped.
 * Mixing across conversations would surface stale/irrelevant data.
 *
 * Wipe rules: only conversation deletion clears the disk cache. Switching
 * chats does NOT wipe (so coming back to a chat rehydrates instantly).
 *
 * TTL is per-intent because data freshness needs differ:
 *   - CODE: stable, 7 day TTL
 *   - DOCS: very stable, 30 day TTL
 *   - GENERAL: less stable, 1 day TTL
 *   - GITHUB / STACKOVERFLOW: 7 days
 *   - MARKDOWN: 3 days
 */
internal object PersistentSearchCache {

    private const val ROOT_DIR = "search_cache"
    private const val MAX_DIGEST_ENTRIES = 50
    private const val MAX_BUNDLE_ENTRIES = 50
    private const val MAX_FETCH_ENTRIES = 100

    private val gson: Gson = GsonBuilder().setPrettyPrinting().create()

    // ---- Digest cache (the high-level, the LLM sees these) ----

    fun saveDigest(ctx: Context, conversationId: String, key: String, digest: ResearchDigest) {
        try {
            val dir = digestsDir(ctx, conversationId).apply { mkdirs() }
            val file = File(dir, hash(key) + ".json")
            file.writeText(gson.toJson(StoredDigest(key, digest, System.currentTimeMillis())))
            evictOldest(dir, MAX_DIGEST_ENTRIES)
        } catch (e: Exception) {
            Log.w("BabySearch", "[Cache] " + "saveDigest failed: ${e.message}")
        }
    }

    fun loadDigest(ctx: Context, conversationId: String, key: String, intent: SearchIntent): ResearchDigest? {
        return try {
            val file = File(digestsDir(ctx, conversationId), hash(key) + ".json")
            if (!file.exists()) return null
            val stored = gson.fromJson(file.readText(), StoredDigest::class.java)
            // TTL check
            val ageMs = System.currentTimeMillis() - stored.storedAt
            if (ageMs > ttlMs(intent)) {
                file.delete()
                return null
            }
            file.setLastModified(System.currentTimeMillis())  // LRU touch
            stored.digest
        } catch (e: Exception) {
            null
        }
    }

    // ---- Raw search bundle cache (used by SearchManager fallback) ----

    fun saveBundle(ctx: Context, conversationId: String, query: String, bundle: SearchResultBundle) {
        try {
            val dir = bundlesDir(ctx, conversationId).apply { mkdirs() }
            val file = File(dir, hash(query) + ".json")
            file.writeText(gson.toJson(StoredBundle(query, bundle, System.currentTimeMillis())))
            evictOldest(dir, MAX_BUNDLE_ENTRIES)
        } catch (e: Exception) {
            Log.w("BabySearch", "[Cache] " + "saveBundle failed: ${e.message}")
        }
    }

    fun loadBundle(ctx: Context, conversationId: String, query: String): SearchResultBundle? {
        return try {
            val file = File(bundlesDir(ctx, conversationId), hash(query) + ".json")
            if (!file.exists()) return null
            val stored = gson.fromJson(file.readText(), StoredBundle::class.java)
            file.setLastModified(System.currentTimeMillis())
            stored.bundle
        } catch (_: Exception) { null }
    }

    /**
     * List all queries cached for [conversationId]. Used by recall_search
     * to enumerate what the LLM can recall.
     */
    fun listQueries(ctx: Context, conversationId: String): List<String> {
        return try {
            val dir = bundlesDir(ctx, conversationId)
            if (!dir.exists()) return emptyList()
            dir.listFiles()
                ?.filter { it.isFile && it.extension == "json" }
                ?.sortedByDescending { it.lastModified() }
                ?.mapNotNull { f ->
                    try { gson.fromJson(f.readText(), StoredBundle::class.java).query } catch (_: Exception) { null }
                }
                ?: emptyList()
        } catch (_: Exception) { emptyList() }
    }

    // ---- Per-URL fetched page cache ----

    fun saveFetch(ctx: Context, conversationId: String, url: String, markdown: String, contentType: String) {
        try {
            val dir = fetchesDir(ctx, conversationId).apply { mkdirs() }
            val file = File(dir, hash(url) + ".json")
            file.writeText(gson.toJson(StoredFetch(url, markdown, contentType, System.currentTimeMillis())))
            evictOldest(dir, MAX_FETCH_ENTRIES)
        } catch (e: Exception) {
            Log.w("BabySearch", "[Cache] " + "saveFetch failed: ${e.message}")
        }
    }

    fun loadFetch(ctx: Context, conversationId: String, url: String): StoredFetch? {
        return try {
            val file = File(fetchesDir(ctx, conversationId), hash(url) + ".json")
            if (!file.exists()) return null
            file.setLastModified(System.currentTimeMillis())
            gson.fromJson(file.readText(), StoredFetch::class.java)
        } catch (_: Exception) { null }
    }

    // ---- Cache management ----

    /**
     * Wipe everything for a conversation. Called when the conversation is deleted.
     */
    fun clearConversation(ctx: Context, conversationId: String): Boolean {
        return try {
            val dir = conversationDir(ctx, conversationId)
            if (!dir.exists()) return false
            dir.deleteRecursively()
        } catch (e: Exception) {
            Log.w("BabySearch", "[Cache] " + "clearConversation failed: ${e.message}")
            false
        }
    }

    // ---- Helpers ----

    /**
     * Build a cache key for a digest from (query, intent, depth). Different
     * intents on the same query are different cache entries (they produce
     * different digests).
     */
    fun digestKey(query: String, intent: SearchIntent, depth: String): String {
        return "${query.trim().lowercase()}|${intent.name}|$depth"
    }

    private fun ttlMs(intent: SearchIntent): Long = when (intent) {
        SearchIntent.CODE -> 7L * 24 * 60 * 60 * 1000
        SearchIntent.DOCS -> 30L * 24 * 60 * 60 * 1000
        SearchIntent.GITHUB, SearchIntent.STACKOVERFLOW -> 7L * 24 * 60 * 60 * 1000
        SearchIntent.MARKDOWN -> 3L * 24 * 60 * 60 * 1000
        SearchIntent.GENERAL -> 1L * 24 * 60 * 60 * 1000
    }

    private fun rootDir(ctx: Context) = File(ctx.filesDir, ROOT_DIR)
    private fun conversationDir(ctx: Context, id: String) = File(rootDir(ctx), safeId(id))
    private fun digestsDir(ctx: Context, id: String) = File(conversationDir(ctx, id), "digests")
    private fun bundlesDir(ctx: Context, id: String) = File(conversationDir(ctx, id), "searches")
    private fun fetchesDir(ctx: Context, id: String) = File(conversationDir(ctx, id), "fetches")

    private fun safeId(id: String): String = id.replace(Regex("[^A-Za-z0-9_-]"), "_")

    private fun hash(input: String): String {
        val bytes = MessageDigest.getInstance("SHA-1").digest(input.lowercase().trim().toByteArray())
        return bytes.joinToString("") { "%02x".format(it) }
    }

    private fun evictOldest(dir: File, max: Int) {
        val files = dir.listFiles()?.filter { it.isFile } ?: return
        if (files.size <= max) return
        files.sortedBy { it.lastModified() }
            .take(files.size - max)
            .forEach { runCatching { it.delete() } }
    }

    // ---- Stored types ----

    private data class StoredDigest(
        val key: String,
        val digest: ResearchDigest,
        val storedAt: Long
    )

    private data class StoredBundle(
        val query: String,
        val bundle: SearchResultBundle,
        val storedAt: Long
    )

    data class StoredFetch(
        val url: String,
        val markdown: String,
        val contentType: String,
        val storedAt: Long
    )
}
