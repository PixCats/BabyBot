package baby.bot.app.managers

import baby.bot.app.tools.ToolResult
import baby.bot.app.tools.pictureText
import com.google.gson.JsonParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ModelEyesTest {
    private fun j(s: String) = JsonParser.parseString(s).asJsonObject

    @Test fun serversTellWhoCanSee() {
        assertTrue(ModelEyes.hasVision(j("""{"capabilities":["vision","thinking","completion","tools"]}""")))
        assertFalse(ModelEyes.hasVision(j("""{"capabilities":["completion","tools"]}""")))
        assertFalse("an old Ollama says nothing", ModelEyes.hasVision(j("{}")))
        assertTrue(ModelEyes.takesImages(j("""{"data":{"architecture":{"input_modalities":["text","image"]}}}""")))
        assertFalse(ModelEyes.takesImages(j("""{"data":{"architecture":{"input_modalities":["text"]}}}""")))
    }

    @Test fun onlyARealRefusalCountsAsBlind() {
        assertTrue(ModelEyes.refusedPicture("HTTP 400: Bad Request this model does not support images"))
        assertTrue(ModelEyes.refusedPicture("HTTP 500: image input is not supported"))
        assertFalse(ModelEyes.refusedPicture("HTTP 429: Too Many Requests"))
        assertFalse(ModelEyes.refusedPicture("HTTP 503: Service Unavailable"))
        assertFalse(ModelEyes.refusedPicture("Unable to resolve host"))
    }

    @Test fun theNoteOfARoundIsSaidOnce() {
        val p = ToolResult("1", "draw_code", "ok", pictures = listOf("x"), pictureNote = "look")
        assertEquals("look", listOf(p, p.copy(id = "2"), ToolResult("3", "search", "ok")).pictureText())
        assertEquals("", listOf(ToolResult("3", "search", "ok")).pictureText())
    }
}
