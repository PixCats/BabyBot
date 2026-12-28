package baby.bot.app.util

/**
 * Detects intent for the manual idle-scene trigger from a user message.
 *
 * Returns a scene-key string compatible with [baby.bot.app.managers.StateManager.requestScene]
 * ("RETRO_GAME", "VECTOR_ARCADE", "MUSIC", "SLEEP") or null if nothing matches.
 *
 * Match rules:
 * - Whole-word, case-insensitive (so "playing" matches "play" → game,
 *   but "display" does NOT match "play" because we anchor on word boundaries).
 * - Multi-word phrases (e.g. "good night") are checked as substrings since they
 *   already span a word boundary.
 * - Order of priority: SLEEP > MUSIC > ARCADE > GAME, because sleep phrases
 *   are the most specific. If a message says both "good night" and "let's play
 *   a game" we honor the more emotionally-grounded sleep cue.
 *
 * Designed to be called once per *user-sent* message; bot responses should
 * never feed this parser.
 */
object SceneTriggerParser {
    private val SLEEP_WORDS = listOf(
        // single tokens (matched as whole words)
        "sleep", "sleepy", "tired", "nap", "rest", "bedtime", "bed",
        "gn", "goodnight", "zzz", "dreams"
    )
    private val SLEEP_PHRASES = listOf(
        "good night", "going to sleep", "going to bed", "off to bed",
        "off to sleep", "night night", "nighty night", "head to bed",
        "hit the hay", "call it a night", "pass out", "knock out",
        "get some sleep", "get some rest", "i'm beat"
    )

    private val MUSIC_WORDS = listOf(
        "sing", "rap", "music", "song", "beat", "dance", "dj",
        "melody", "rhythm", "lyrics", "tune", "vibe", "groove",
        "jam", "rhyme", "freestyle", "verse", "chorus", "karaoke",
        "bop", "banger", "beatbox", "hum", "humming"
    )
    private val MUSIC_PHRASES = listOf(
        "drop a beat", "drop the beat", "spit some bars",
        "let me hear", "make me a song"
    )

    private val ARCADE_WORDS = listOf(
        "arcade", "neon", "vector", "pacman", "pac-man", "tron",
        "synthwave", "joystick", "asteroids", "tempest", "galaga"
    )
    private val ARCADE_PHRASES = listOf(
        "80s game", "old school", "vector graphics"
    )

    private val GAME_WORDS = listOf(
        "game", "play", "playing", "gaming", "level", "retro",
        "mario", "zelda", "nintendo", "snes", "nes", "gameboy",
        "boss", "respawn", "1up", "console", "cartridge", "speedrun"
    )
    private val GAME_PHRASES = listOf(
        "let's play", "lets play", "wanna play", "want to play",
        "level up", "play a game", "game over"
    )

    private val CHASE_WORDS = listOf(
        "chase", "rabbit", "bunny", "hare", "park"
    )
    private val CHASE_PHRASES = listOf(
        "chase the rabbit", "chase a rabbit", "chase the bunny",
        "go run", "run around", "let's run"
    )

    private val ICECREAM_WORDS = listOf(
        "icecream", "gelato", "scoop", "cone", "sundae", "dessert", "sweet", "sweets",
        "popsicle", "sorbet", "sherbet"
    )
    private val ICECREAM_PHRASES = listOf(
        "ice cream", "ice-cream", "i scream"
    )

    private val BEACH_WORDS = listOf(
        "beach", "ocean", "sea", "waves", "wave", "sand", "umbrella",
        "vacation", "holiday", "sunbathe", "shore", "summer", "outside", "outdoors"
    )
    private val BEACH_PHRASES = listOf(
        "go to the beach", "at the beach", "by the sea", "go outside",
        "ocean breeze", "summer day"
    )

    private val MOSQUITO_WORDS = listOf(
        "mosquito", "mosquitos", "mosquitoes", "bug", "bugs", "fly", "flies",
        "slap", "swat", "buzzing", "pest", "pests", "annoying"
    )
    private val MOSQUITO_PHRASES = listOf(
        "kill the bug", "swat the fly", "get out of here"
    )

    private val FISHING_WORDS = listOf(
        "fish", "fishing", "angler", "angling", "pier", "bait",
        "reel", "rod", "tackle", "lure", "bobber", "trout", "bass",
        "catfish", "salmon"
    )
    private val FISHING_PHRASES = listOf(
        "go fishing", "catch a fish", "catch fish", "on the pier",
        "by the lake", "at the lake", "out fishing"
    )

    private val SUNSET_WORDS = listOf(
        "sunset", "dusk", "twilight", "goldenhour", "horizon",
        "chill", "chilling", "chillin", "peaceful", "calm",
        "fireflies", "firefly"
        )
    private val SUNSET_PHRASES = listOf(
        "golden hour", "sun set", "sun is setting", "watching the sunset",
        "end of the day", "wind down", "winding down", "chill out"
    )

    private val WATERMELON_WORDS = listOf(
        "watermelon", "melon", "picnic", "juicy", "snack", "fruit"
    )
    private val WATERMELON_PHRASES = listOf(
        "water melon", "slice of watermelon", "have a snack",
        "on a picnic", "summer fruit"
    )

    fun parse(text: String): String? {
        if (text.isBlank()) return null
        val lower = text.lowercase()

        if (matchAny(lower, SLEEP_WORDS, SLEEP_PHRASES)) return "SLEEP"
        if (matchAny(lower, MUSIC_WORDS, MUSIC_PHRASES)) return "MUSIC"
        if (matchAny(lower, ICECREAM_WORDS, ICECREAM_PHRASES)) return "ICE_CREAM"
        if (matchAny(lower, BEACH_WORDS, BEACH_PHRASES)) return "BEACH"
        if (matchAny(lower, MOSQUITO_WORDS, MOSQUITO_PHRASES)) return "MOSQUITO_HUNT"
        if (matchAny(lower, FISHING_WORDS, FISHING_PHRASES)) return "FISHING"
        if (matchAny(lower, WATERMELON_WORDS, WATERMELON_PHRASES)) return "WATERMELON"
        if (matchAny(lower, SUNSET_WORDS, SUNSET_PHRASES)) return "SUNSET_CHILL"
        if (matchAny(lower, CHASE_WORDS, CHASE_PHRASES)) return "RABBIT_CHASE"
        if (matchAny(lower, ARCADE_WORDS, ARCADE_PHRASES)) return "VECTOR_ARCADE"
        if (matchAny(lower, GAME_WORDS, GAME_PHRASES)) return "RETRO_GAME"
        return null
    }

    private fun matchAny(lower: String, words: List<String>, phrases: List<String>): Boolean {
        // Phrases span at least one space, so a plain substring search is
        // already a "word-bounded" match in practice ("good night" can't be
        // a substring of any single word).
        if (phrases.any { lower.contains(it) }) return true
        // Whole-word match for single tokens — guard with non-letter-or-digit
        // boundaries so "play" doesn't fire on "display" or "playground".
        for (w in words) {
            if (containsWord(lower, w)) return true
        }
        return false
    }

    private fun containsWord(haystack: String, word: String): Boolean {
        var idx = 0
        while (true) {
            val found = haystack.indexOf(word, idx)
            if (found < 0) return false
            val before = if (found == 0) ' ' else haystack[found - 1]
            val afterIdx = found + word.length
            val after = if (afterIdx >= haystack.length) ' ' else haystack[afterIdx]
            if (!before.isLetterOrDigit() && !after.isLetterOrDigit()) return true
            idx = found + 1
        }
    }
}
