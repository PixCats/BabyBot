package baby.bot.draw.code

import baby.bot.app.tools.builtin.CodeDrawTool
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class CodePageTest {
    @Test fun programCannotLeaveItsString() {
        val nasty = "function draw(c,W,H,t){ /* </script><img src=x> \" \\ \u2028 */ }"
        val q = CodePage.quote(nasty); assertFalse(q.contains("</script")); assertFalse(q.contains("<")); assertFalse(q.contains('\u2028'))
        assertEquals(nasty, com.google.gson.JsonParser.parseString(q).asString)
        assertEquals("only the page's own end tag", 1, Regex("</script").findAll(CodePage.html(nasty, 800, true)).count())
    }

    @Test fun fencesAreTakenOff() {
        assertEquals("function draw(){}", CodePage.clean("Here:\n```js\nfunction draw(){}\n```\nEnjoy")); assertEquals("let a = 1", CodePage.clean("  let a = 1 "))
    }

    @Test fun sizeStaysWithTheProgram() {
        assertEquals(CodePage.Size(1200, 900), CodePage.shaped(4000, 3000)); assertEquals(CodePage.Size(900, 1200), CodePage.shaped(3000, 4000)); assertEquals(CodePage.Size(1200, 900), CodePage.size("let a = 1"))
        for (z in listOf(CodePage.shaped(1098, 2560), CodePage.shaped(1, 1), CodePage.shaped(16, 9), CodePage.shaped(1, 90))) {
            val c = CodePage.sized("let a = 1\nlet b", z); assertEquals(c, z, CodePage.size(c)); assertEquals(z, CodePage.size(CodeDrawTool.change(c, """[{"find":"a = 1","replace":"a = 2"}]""")))
            assertEquals("let a = 1\nlet b", CodePage.sized(c, CodePage.Size(1200, 900))); assertEquals("only one mark", CodePage.sized("let a = 1\nlet b", z), CodePage.sized(c, z)); assertTrue(z.w * z.h in 1_000_000..1_160_000)
        }
        assertEquals(CodePage.Size(900, 1200), CodePage.parse("900 x 1200")); assertEquals(CodePage.shaped(9, 16), CodePage.parse("9:16")); assertEquals(null, CodePage.parse("tall")); assertEquals(null, CodePage.parse("0x0"))
    }

    @Test fun aStillMayBeSlow() {
        val c = "function draw(c,W,H,t){}"; assertTrue(CodePage.html(c, 800, false).contains("__slow=90")); assertTrue(CodePage.html(c, 800, false, calm = true).contains("__slow=2500"))
        val heavy = "const S=`void mainImage(out vec4 o,in vec2 p){vec2 u=p/iResolution.xy;float a=0.;for(int i=0;i<300000;i++)a+=sin(float(i)*u.x+a*.001)*.001;o=vec4(u,abs(sin(a)),1.);}`;function draw(c,W,H,t){c.drawImage(shader(S),0,0,W,H)}"
        val d = File("build/code/calm").apply { mkdirs() }; File(d, "moving.html").writeText(CodePage.html(heavy, 800, false)); File(d, "still.html").writeText(CodePage.html(heavy, 800, false, calm = true))
    }

    @Test fun aSlowShaderIsNotAnEndlessLoop() {
        val plain = "function draw(c,W,H,t){while(1){}}"; val gl = "function draw(c,W,H,t){c.drawImage(shader('x'),0,0)}"
        assertTrue(CodePage.html(plain, 800, false).contains("a loop that never ends")); assertTrue(CodePage.html(gl, 800, false).contains("build the shader")); assertTrue("'" !in CodePage.tooLong(gl))
    }

    @Test fun editsMustFit() {
        assertEquals("let a = 2; let b = 1", CodeDrawTool.change("let a = 1; let b = 1", """[{"find":"a = 1","replace":"a = 2"}]"""))
        assertThrows(IllegalArgumentException::class.java) { CodeDrawTool.change("x x", """[{"find":"x","replace":"y"}]""") }
        assertThrows(IllegalArgumentException::class.java) { CodeDrawTool.change("x", """[{"find":"z","replace":"y"}]""") }
        assertThrows(IllegalArgumentException::class.java) { CodeDrawTool.change("x", "nonsense {") }
    }

    /** Pages to open in a real browser (build/code): good, broken, endless and curious programs. */
    @Test fun pagesForTheBrowser() {
        val d = File("build/code").apply { mkdirs() }; val ball = "function draw(c,W,H,t){c.fillStyle='#124';c.fillRect(0,0,W,H);c.fillStyle='#fc4';c.beginPath();c.arc(W/2+Math.sin(t)*W/4,H/2,H/8,0,7);c.fill()}"
        val all = mapOf("ball" to ball, "typo" to "function draw(c,W,H,t){\n  c.fillRect(0,0,W,H);\n  c.nothing();\n}", "syntax" to "function draw(c,W,H,t){\n  let a = ;\n}", "endless" to "function draw(c,W,H,t){ while(true){} }",
            "empty" to "function draw(c,W,H,t){ c.fillStyle='#123'; c.fillRect(0,0,W,H) }", "nodraw" to "let a = 1",
            "forgot-t" to ball.replace("c,W,H,t", "c,W,H").replace("sin(t)", "sin(T)"), "own-t" to "const T = 5; let t = 3;\n" + ball,
            "curious" to "let r=[];for(const n of ['fetch','XMLHttpRequest','WebSocket','importScripts','indexedDB','RTCPeerConnection','localStorage','Worker'])r.push(n+' '+typeof globalThis[n]);try{new Function('return 1')();r.push('eval works')}catch(e){r.push('eval blocked')}\nfunction draw(){throw new Error(r.join(', '))}")
        fun toy(body: String) = "const S=`void mainImage(out vec4 o, in vec2 p){\n  vec2 u=p/iResolution.xy;\n$body\n}`;\nfunction draw(c,W,H,t){c.drawImage(shader(S),0,0,W,H)}"
        val gl = mapOf("gl-good" to toy("  o=vec4(u,0.5+0.5*sin(iTime),1.);"), "gl-typo" to toy("  o=vec4(u,nothing,1.);"), "gl-js-typo" to toy("  o=vec4(u,0.,1.);").replace("shader(S)", "shader(S).nothing()"),
            "gl-heavy" to toy("  float a=0.;for(int i=0;i<60000;i++)a+=sin(float(i)*u.x+a+iTime);o=vec4(a);"),
            "gl-mixed" to "const F=`uniform vec2 at; void mainImage(out vec4 o, in vec2 p){float d=length(p/iResolution.xy-at);o=vec4(1.,.8,.3,smoothstep(.3,0.,d));}`;\n" + ball.dropLast(1) + ";c.drawImage(shader(F,{alpha:true,scale:.5,at:[.5+.3*Math.sin(t),.5]}),0,0,W,H)}",
            "tall" to CodePage.sized("function draw(c,W,H,t){c.fillStyle='#124';c.fillRect(0,0,W,H);c.fillStyle='#fc4';c.beginPath();c.arc(W/2+Math.sin(t)*W/4,H/2,W/6,0,7);c.fill();c.strokeStyle='#fff';c.lineWidth=20;c.strokeRect(10,10,W-20,H-20)}", CodePage.shaped(549, 1280)),
            "gl-tall" to CodePage.sized("const S=`void mainImage(out vec4 o,in vec2 p){vec2 u=(p-.5*iResolution.xy)/iResolution.x;o=vec4(vec3(step(length(u-vec2(.2*sin(iTime),0.)),.2)),1.);}`;function draw(c,W,H,t){c.drawImage(shader(S),0,0,W,H)}", CodePage.shaped(549, 1280)),
            "gl-main" to "const S=`#version 300 es\nprecision highp float;\nuniform vec2 iResolution;uniform float iTime;\nout vec4 fragColor;\nvoid main(){fragColor=vec4(gl_FragCoord.xy/iResolution.xy,fract(iTime*.3),1.);}`;function draw(c,W,H,t){c.drawImage(shader(S),0,0,W,H)}",
            "gl-many" to "function draw(c,W,H,t){c.drawImage(shader('void mainImage(out vec4 o,in vec2 p){o=vec4('+t.toFixed(3)+');}'),0,0,W,H);for(let i=0;i<9;i++)shader('void mainImage(out vec4 o,in vec2 p){o=vec4('+i+'.);}')}")
        val own = File("build/code/shader").listFiles()?.filter { it.extension == "glsl" }.orEmpty().associate { "gl-" + it.nameWithoutExtension to "const S=" + CodePage.quote(it.readText()) + ";function draw(c,W,H,t){c.drawImage(shader(S),0,0,W,H)}" }
        for ((n, c) in all + gl + own) { File(d, "$n.check.html").writeText(CodePage.html(c, 800, false)); File(d, "$n.live.html").writeText(CodePage.html(c, 800, true)) }
        File("build/code/onyx.js").takeIf { it.exists() }?.let { File(d, "onyx.check.html").writeText(CodePage.html(it.readText(), 800, false)); File(d, "onyx.live.html").writeText(CodePage.html(it.readText(), 1200, true)) }
        assertTrue(File(d, "ball.live.html").length() > 1000)
    }
}
