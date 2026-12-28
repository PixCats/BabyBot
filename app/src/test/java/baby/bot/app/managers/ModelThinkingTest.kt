package baby.bot.app.managers

import com.google.gson.JsonParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ModelThinkingTest {
    private fun show(s: String) = JsonParser.parseString(s).asJsonObject

    @Test fun ollamaTellsItsLevels() {
        val glm = ModelThinking.ollama(show("""{"thinking":{"values":["low","high","max"],"default":"max"}}"""), native = false)
        assertEquals(listOf("low", "high", "max"), glm.values); assertEquals("max", glm.default)
        assertEquals(listOf("off", "low", "medium", "high", "max"), ModelThinking.ollama(show("""{"thinking":{"values":[false,"low","medium","high","max"],"default":"max"}}"""), native = false).values)
        val onOff = """{"thinking":{"values":[true,false],"default":true}}"""
        assertEquals(listOf("on", "off"), ModelThinking.ollama(show(onOff), native = true).values)
        assertEquals("on", ModelThinking.ollama(show(onOff), native = true).default)
        for (s in listOf("{}", """{"thinking":{"values":[false]}}""", """{"thinking":null}""")) assertTrue(ModelThinking.ollama(show(s), native = true).values.isEmpty())
    }

    @Test fun geminiAndClaude() {
        assertEquals("high", ModelThinking.gemini("gemini-4-neon").default); assertTrue("xhigh" in ModelThinking.gemini("models/gemini-4-neon").values)
        assertEquals(listOf("low", "medium", "high"), ModelThinking.gemini("gemini-4-carbon").values)
        for (m in listOf("gemini-2.5-flash", "gemini-3.1-flash-image-preview", "gemini-nano-banana-3")) assertTrue(m, ModelThinking.gemini(m).values.isEmpty())
        assertEquals("medium", ModelThinking.claude("claude-haiku-5-5").default); assertTrue("max" in ModelThinking.claude("claude-haiku-5-5").values)
        assertEquals("high", ModelThinking.claude("claude-opus-5").default)
        assertEquals(listOf("low", "medium", "high", "max"), ModelThinking.claude("claude-sonnet-4-6").values)
        for (m in listOf("claude-haiku-4-5", "claude-sonnet-4-5", "claude-3-5-sonnet")) assertTrue(m, ModelThinking.claude(m).values.isEmpty())
    }

    @Test fun theButtonGoesRound() {
        val l = ModelThinking.Levels(listOf("low", "high", "max"), "max"); var x = ""
        assertEquals(listOf("low", "high", "max", ""), List(4) { x = ModelThinking.next(x, l); x })
        assertEquals("a level this model does not have", "", ModelThinking.next("medium", l))
    }
}
