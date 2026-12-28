package baby.bot.app.tools.builtin

import android.content.Context
import baby.bot.app.managers.StateManager
import baby.bot.app.model.ChatMessage
import baby.bot.app.model.MessageRole
import baby.bot.app.tools.Tool
import baby.bot.app.tools.schema
import baby.bot.draw.core.Diagnostics
import baby.bot.draw.core.LenientJson
import baby.bot.draw.core.bool
import baby.bot.draw.living.LivingGl
import baby.bot.draw.living.LivingScene
import com.google.gson.JsonObject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

// ============================================================
// draw_living - a picture that moves, shown live in the chat.
// The AI only lists what is there; the engine in baby.bot.draw.living
// stamps one number per pixel once and after that only changes a
// colour list. No 3D renderer, no network, works below Android 13.
// ============================================================

class LivingDrawTool : Tool {
    override val name = "draw_living"

    override val description =
        "A QUICK landscape from ready-made parts, with a sun the user drags with a finger. Use it ONLY if the user wants to move the sun or light by hand, asks for a quick or simple scene, or wants to change the last draw_living picture. For every other picture, realistic landscapes too, use draw_code: it looks much better and gives you full freedom. " +
        "It is living: waves roll in, fire flickers, fireworks burst, rain and snow fall, lights blink, stars twinkle, and light, shadows and sky follow the sun. Set still=true for a normal picture that does not move. " +
        "You only list what is there - no camera, no lights, no pixels. Objects are ready-made (house, lighthouse, building, ruin, rock, rubble, tree, pine, palm, dead tree) or YOUR OWN design made of parts: do that for everything that is not ready-made. " +
        "For posters, text, logos, charts, or image files use draw instead."

    override val parameters: JsonObject = schema {
        stringParam(
            "scene",
            "Scene JSON: {\"time\":\"sunrise|morning|day|noon|afternoon|sunset|dusk|night\",\"ground\":\"sand|grass|snow|stone|dirt\",\"hills\":\"none|hills|mountains\",\"trees\":12,\"tree\":\"pine|round|palm|dead\",\"water\":true,\"waves\":1,\"clouds\":0.5,\"objects\":[OBJECT,...]}. " +
            "trees = how many (0-${LivingScene.MAX_TREES}), placed for you. water with hills = a lake; water false = open land. waves 0-2, clouds 0-1. OBJECT: {\"shape\":\"house|lighthouse|building|ruin|rock|rubble|tree|pine|palm|dead tree|ball|box|cylinder|cone\",\"pos\":[x,z],\"size\":1.5,\"color\":\"#c0302a\",\"material\":\"gold|silver|chrome|copper|bronze|steel|wood|stone\",\"rot\":30}. " +
            "Metres. x: -4 (left) to 4 (right), z: -1 (near) to 4 (far); the water starts at z 5. pos [x,up,z] lifts an object: up = height of its underside, so a cone on a 2 m tall cylinder has up 2. " +
            "size: one number, or [width,height], or [width,height,depth]. Max ${LivingScene.MAX_THINGS} objects, keep them from overlapping by accident. " +
            "building (windows light up at night) and ruin (broken, hollow, with rubble): size = height up to 30, or [width,height,depth]; put them at z 4-25, big ones further away, never stack boxes for them. " +
            "Ruined city: {\"time\":\"dusk\",\"ground\":\"dirt\",\"water\":false,\"clouds\":0.8,\"trees\":6,\"tree\":\"dead\",\"objects\":[{\"shape\":\"ruin\",\"pos\":[-3,5],\"size\":[4,6,4]},{\"shape\":\"building\",\"pos\":[6,18],\"size\":[5,14,5]},{\"shape\":\"rubble\",\"pos\":[1.5,1.5],\"size\":1.6}]}. " +
            "MOVING EFFECTS, scene key \"effects\":[\"fireworks\",\"lightning\",\"rain\",\"snowfall\",\"fireflies\",\"aurora\"] (only what fits; fireworks, fireflies and aurora need dusk or night). " +
            "Real flames: object {\"shape\":\"fire\",\"pos\":[x,up,z],\"size\":[width,height]} (up to ${LivingScene.MAX_FIRES}, not counted as objects; burning roof: up = roof height; color for blue or green fire) - never build a fire from parts. " +
            "FIRE BREATH, rocket, flamethrower, torch: a part of YOUR OWN DESIGN: {\"shape\":\"fire\",\"a\":[x,y,z],\"b\":[x,y,z],\"size\":width} = one flame out of a (the open mouth) towards b (its target, 1-3 body lengths away, never through its own body). " +
            "YOUR OWN DESIGN: {\"name\":\"robot\",\"pos\":[0,2],\"rot\":20,\"height\":2,\"blend\":0.05,\"parts\":[PART,...]}. Inside it x = right, y = up, z = TOWARDS the viewer (the front), y 0 = ground, x 0 z 0 = its middle; height scales the whole thing: the main subject should be about (z + 5.5) / 3 tall, more if it is wide, on water put it at z 8-14. " +
            "SCULPT it, do not stack balls and boxes. The shapes for that: " +
            "curve = one smooth body through points, each with its own radius: {\"shape\":\"curve\",\"points\":[[x,y,z,r],...]} (body with neck and tail in ONE curve, legs with thigh, knee and ankle, arms, fingers, horns, claws, hair, roots, cables; 4-15 points, r changes from point to point like real muscles). " +
            "loft = a skin over cross sections: {\"shape\":\"loft\",\"axis\":\"z\",\"sections\":[[z,width,height,up,round],...]} (round 1 = oval, 0 = box; axis x, y or z; heads with snout, helmets, torsos, car bodies, boats, planes, shoes; 5-12 sections). " +
            "mesh = corners and faces: {\"shape\":\"mesh\",\"points\":[[x,y,z],...],\"faces\":[[0,1,2],[0,2,3,4],...],\"thick\":0.02} (wing skin between the fingers, sails, capes, blades, crystals, leaves, hulls, armour plates; up to 80 triangles). " +
            "formula = you write the distance function: {\"shape\":\"formula\",\"size\":[w,h,d],\"pos\":[x,y,z],\"f\":\"a=length(x,y*1.3,z)-0.5; b=length(x-0.3,y-0.2,z)-0.2; smin(a,b,0.1)+0.02*sin(20*y)\"} (0,0,0 = its middle, < 0 inside, size = the box it fits in, last line = the result; + - * / ^ < > ?: and length min max smin smax abs sin cos atan sqrt pow exp mod floor fract clamp mix smoothstep noise(x,y,z) box(x,y,z,halfw,halfh,halfd) capsule(x,y,z, ax,ay,az, bx,by,bz, r1,r2); mod repeats, noise and sin give wrinkles, folds, fur, ribs, bark, carved ornaments; skulls, faces, shells, twisted or organic things). " +
            "PART (these simple ones for details and man-made things): {\"shape\":\"sphere|box|cylinder|cone|capsule|torus|ellipsoid|pyramid|octahedron|wedge|extrude|revolve\",\"pos\":[x,y,z] (its centre),\"size\":[w,h,d],\"rot\":[x,y,z] degrees,\"color\":\"#a03020\"}. " +
            "A straight part between two points: {\"shape\":\"capsule|cylinder|cone|box\",\"a\":[x,y,z],\"b\":[x,y,z],\"size\":[w,0,d]} (no pos or rot; a cone points to b). extrude \"points\":[[x,y],...],\"depth\" (signs, fins); revolve \"profile\":[[radius,y],...] (bottles, domes, wheels, towers). scale [x,y,z] stretches any part. " +
            "Any part may also have: metal true; glow 1 or \"night\" (lamps, eyes, lit windows; lights the ground); move \"fire|flicker|pulse|blink|rainbow|flow\" = its colours move (fire breath, broken neon, breathing eyes, police lights, disco, lava or waterfall); pattern stripes|checks|dots|bricks|scales|planks|spots with color2 and patternSize; corner (rounded box); twist, bend, displace {\"amp\":0.05,\"freq\":4}; " +
            "mirror \"x\" (a copy on the other side: draw ONE wing, leg, eye or wheel at x > 0); ring 8 (copies around the middle; {\"count\":4,\"axis\":\"z\"} = like a wheel seen from the front); repeat {\"count\":[4,1,1],\"spacing\":[0.5,0,0]}. " +
            "Groups: {\"op\":\"union|subtract|intersect\",\"k\":0.1 (soft joint),\"children\":[PART,...],\"pos\",\"rot\",\"color\"}; subtract cuts children 2+ out of the first (doors, windows, mouths). " +
            "Skin and joints: put the curves and lofts of one body in {\"op\":\"union\",\"k\":0.06,\"children\":[...]} so they flow into each other. " +
            "Think like a sculptor: first the pose (never stiff or symmetric like a toy: turn the head, shift the weight, bend the tail), then the big flowing body, then muscles, face, hands and feet, then small details (teeth, claws, spikes, folds, straps, rivets). Real proportions, parts that touch, several colours, 15-60 parts. Never copy an example. " +
            "Give every object its own pos. Mountain lake: {\"time\":\"sunset\",\"ground\":\"grass\",\"hills\":\"mountains\",\"trees\":14,\"tree\":\"pine\",\"water\":true,\"waves\":0.3,\"objects\":[{\"shape\":\"house\",\"pos\":[1.5,2],\"size\":1.8}]}. " +
            "Beach: {\"time\":\"afternoon\",\"ground\":\"sand\",\"water\":true,\"trees\":5,\"tree\":\"palm\",\"objects\":[{\"shape\":\"lighthouse\",\"pos\":[-1.5,3],\"size\":3.4},{\"shape\":\"ball\",\"pos\":[1,0.5],\"size\":1,\"material\":\"gold\"}]}",
            required = true
        )
        stringParam("still", "\"true\" = a normal still picture, false (default) = living drawing that moves.")
    }

    override suspend fun execute(ctx: Context, args: JsonObject): String {
        // small models often pass the scene as an object, or put its keys at the top level
        val e = args.get("scene")
        val raw = when {
            e == null || e.isJsonNull -> if (args.has("objects") || args.has("time")) args.toString() else null
            e.isJsonPrimitive -> e.asString
            else -> e.toString()
        }?.trim()
        if (raw.isNullOrBlank()) return "ERROR: missing 'scene'. Pass JSON like {\"time\":\"sunset\",\"water\":true,\"objects\":[{\"shape\":\"ball\",\"pos\":[0,1],\"size\":1.5,\"material\":\"gold\"}]}"
        if (raw.length > 60_000) return "ERROR: the scene is too long - max ${LivingScene.MAX_THINGS} objects."
        val diag = Diagnostics()
        val obj = LenientJson.parseObject(raw, diag) ?: return "ERROR: could not read the scene JSON." + DrawNotes.block(diag)
        val scene = LivingScene.parse(obj, diag)
        val sv = args.get("still")?.takeIf { it.isJsonPrimitive }?.asString ?: obj.map["still"].bool()?.toString()
        if (sv.equals("true", ignoreCase = true)) {
            val b64 = try {
                withContext(Dispatchers.Default) {
                    val bmp = LivingGl.still(scene, 1440, 1080, LivingGl.big(ctx)); val o = java.io.ByteArrayOutputStream()
                    bmp.compress(android.graphics.Bitmap.CompressFormat.JPEG, 92, o); bmp.recycle()
                    android.util.Base64.encodeToString(o.toByteArray(), android.util.Base64.NO_WRAP)
                }
            } catch (e2: Exception) { return "ERROR: this phone could not make the picture (${e2.message})." }
            StateManager.addMessage(ctx, ChatMessage(role = MessageRole.ASSISTANT, content = "", images = listOf(b64), imageCaption = "Made on your phone with BabyDraw"))
            return "The picture is in the chat. STOP - do not draw it again unless the user asks. Tell the user in one short sentence what it shows." + DrawNotes.block(diag)
        }
        StateManager.addMessage(
            ctx,
            ChatMessage(
                role = MessageRole.ASSISTANT, content = "", livingScene = obj.toJson(false),
                llmContentOverride = "[A living drawing was shown to the user here.]"
            )
        )
        return "The living drawing is in the chat and moving (${scene.things.size} objects). STOP - do not draw it again unless the user asks. " +
            "Tell the user in one short sentence that they can drag it sideways to move the sun, and tap it for full screen." + DrawNotes.block(diag)
    }
}

private object DrawNotes {
    fun block(d: Diagnostics): String { val s = d.summary(8); return if (s.isEmpty()) "" else "\nNotes:\n$s" }
}
