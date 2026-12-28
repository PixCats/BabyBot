package baby.bot.app.managers.search

import baby.bot.app.model.HostCategory

/**
 * Classifies hosts into HostCategory buckets. Pattern-based - matchers
 * are run in priority order; first match wins. Easier to extend than a
 * giant per-host map: drop in a new pattern for a category and you're done.
 *
 * Used by the scorer to assign per-intent priority. Used by the extractor
 * dispatcher to pick the right per-domain extractor.
 */
internal object HostClassifier {

    fun classify(url: String): HostCategory {
        val host = hostOf(url) ?: return HostCategory.UNKNOWN

        // Order matters: more specific patterns first.

        // Q & A
        if (host == "stackoverflow.com") return HostCategory.Q_AND_A
        if (host.endsWith(".stackexchange.com")) return HostCategory.Q_AND_A

        // Code hosts
        if (host == "github.com" || host == "raw.githubusercontent.com") return HostCategory.CODE_HOST
        if (host == "gist.github.com") return HostCategory.CODE_HOST
        if (host == "gitlab.com" || host == "bitbucket.org") return HostCategory.CODE_HOST
        if (host == "codepen.io" || host == "codesandbox.io" || host == "stackblitz.com") return HostCategory.CODE_HOST

        // Encyclopedia
        if (host == "wikipedia.org" || host.endsWith(".wikipedia.org")) return HostCategory.ENCYCLOPEDIA
        if (host == "wiktionary.org" || host.endsWith(".wiktionary.org")) return HostCategory.ENCYCLOPEDIA

        // Package registries
        if (host == "pypi.org") return HostCategory.PACKAGE_REGISTRY
        if (host == "npmjs.com" || host == "www.npmjs.com") return HostCategory.PACKAGE_REGISTRY
        if (host == "crates.io") return HostCategory.PACKAGE_REGISTRY
        if (host == "search.maven.org" || host == "mvnrepository.com") return HostCategory.PACKAGE_REGISTRY
        if (host == "rubygems.org") return HostCategory.PACKAGE_REGISTRY

        // Official docs - check before generic blog
        if (host == "developer.mozilla.org") return HostCategory.OFFICIAL_DOCS
        if (host == "developer.android.com") return HostCategory.OFFICIAL_DOCS
        if (host == "developer.apple.com") return HostCategory.OFFICIAL_DOCS
        if (host == "kotlinlang.org") return HostCategory.OFFICIAL_DOCS
        if (host == "python.org" || host.endsWith(".python.org")) return HostCategory.OFFICIAL_DOCS
        if (host == "doc.rust-lang.org" || host == "docs.rs") return HostCategory.OFFICIAL_DOCS
        if (host == "go.dev" || host == "pkg.go.dev") return HostCategory.OFFICIAL_DOCS
        if (host.startsWith("docs.")) return HostCategory.OFFICIAL_DOCS
        if (host.endsWith(".readthedocs.io")) return HostCategory.OFFICIAL_DOCS

        // Academic
        if (host == "arxiv.org") return HostCategory.ACADEMIC
        if (host == "scholar.google.com") return HostCategory.ACADEMIC
        if (host == "researchgate.net") return HostCategory.ACADEMIC
        if (host == "semanticscholar.org") return HostCategory.ACADEMIC
        if (host == "ieee.org" || host.endsWith(".ieee.org")) return HostCategory.ACADEMIC

        // Community
        if (host == "reddit.com" || host == "old.reddit.com" || host == "new.reddit.com") return HostCategory.COMMUNITY
        if (host == "news.ycombinator.com") return HostCategory.COMMUNITY
        if (host == "lobste.rs") return HostCategory.COMMUNITY
        if (host == "lemmy.world") return HostCategory.COMMUNITY

        // High-quality blogs
        if (host == "dev.to") return HostCategory.BLOG_HIGH_QUALITY
        if (host == "freecodecamp.org" || host == "www.freecodecamp.org") return HostCategory.BLOG_HIGH_QUALITY
        if (host == "css-tricks.com") return HostCategory.BLOG_HIGH_QUALITY
        if (host == "smashingmagazine.com") return HostCategory.BLOG_HIGH_QUALITY
        if (host == "web.dev") return HostCategory.BLOG_HIGH_QUALITY
        if (host == "android-developers.googleblog.com") return HostCategory.BLOG_HIGH_QUALITY

        // Low quality SEO mills - check before generic blog
        if (host == "w3schools.com") return HostCategory.LOW_QUALITY
        if (host == "tutorialspoint.com") return HostCategory.LOW_QUALITY
        if (host == "geeksforgeeks.org") return HostCategory.LOW_QUALITY
        if (host == "javatpoint.com") return HostCategory.LOW_QUALITY
        if (host == "guru99.com") return HostCategory.LOW_QUALITY
        if (host == "sitepoint.com") return HostCategory.LOW_QUALITY
        if (host == "java2blog.com") return HostCategory.LOW_QUALITY
        if (host == "scaler.com") return HostCategory.LOW_QUALITY

        // Generic blogs - heuristic: contains /blog/, ends in known platforms
        if (host == "medium.com") return HostCategory.BLOG
        if (host.endsWith(".medium.com")) return HostCategory.BLOG
        if (host.endsWith(".substack.com")) return HostCategory.BLOG
        if (host.endsWith(".hashnode.dev") || host.endsWith(".hashnode.com")) return HostCategory.BLOG_HIGH_QUALITY
        if (host.endsWith(".github.io")) return HostCategory.BLOG  // many devs use github pages

        return HostCategory.UNKNOWN
    }

    fun hostOf(url: String): String? = try {
        val u = java.net.URI(url)
        u.host?.lowercase()?.removePrefix("www.")
    } catch (_: Exception) { null }
}
