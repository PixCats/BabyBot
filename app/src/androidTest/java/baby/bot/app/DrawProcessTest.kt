package baby.bot.app

import android.graphics.Bitmap
import android.graphics.Color
import android.os.Process
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import baby.bot.draw.code.CodeCheck
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/** On the phone, without any model: am instrument -w -e class baby.bot.app.DrawProcessTest#small baby.bot.app.test/androidx.test.runner.AndroidJUnitRunner */
@RunWith(AndroidJUnit4::class)
class DrawProcessTest {
    private val ctx = InstrumentationRegistry.getInstrumentation().targetContext
    private fun check(code: String, still: Int = 0, look: Boolean = false, was: Bitmap? = null) = runBlocking {
        val t = System.currentTimeMillis(); CodeCheck.run(ctx, code, still, look, null, was).also { Log.i("DrawTest", "${System.currentTimeMillis() - t}ms, bb ${Process.myPid()}: ${it.error?.take(90) ?: "ok"}, ${it.ms}ms a frame, picture ${it.picture?.width}x${it.picture?.height}, sheet ${it.sheet?.width}x${it.sheet?.height}") }
    }
    private val red = "function draw(c,W,H,t){c.fillStyle='#ff0000';c.fillRect(0,0,W,H);c.fillStyle='#0000ff';c.fillRect(t*20,0,100,100)}"

    @Test fun small() {
        val was = Bitmap.createBitmap(600, 450, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.GREEN) }
        val r = check(red, 1200, true, was); assertNull(r.error); assertTrue(r.moves); assertEquals(1200, r.picture!!.width)
        val p = r.picture!!.getPixel(1000, 800); assertTrue("red ${Integer.toHexString(p)}", Color.red(p) > 230 && Color.blue(p) < 40)
        val g = r.sheet!!.getPixel(100, 1000); assertTrue("the version before ${Integer.toHexString(g)}", Color.green(g) > 230 && Color.red(g) < 40)
        assertTrue(check("function draw(c,W,H,t){ c.fillRect(0,0,W,H; }").error != null)
        assertNull(check(red).error)
    }

    /** files/draw_code/test.js is put there by hand. */
    @Test fun fromFile() {
        val f = File(ctx.filesDir, "draw_code/test.js"); assumeTrue(f.exists()); val r = check(f.readText(), 1600, true)
        Log.i("DrawTest", "RESULT ${r.error ?: "ok"}"); if (r.error == null) assertNotNull(r.picture)
        assertNull("the next drawing works again", check(red).error)
    }
}
