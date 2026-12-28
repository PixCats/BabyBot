package baby.bot.app.ui.components

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.RadioButtonDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import baby.bot.app.managers.DrawSettings
import baby.bot.app.managers.ImageCreationMode
import baby.bot.app.ui.theme.BabyBotAccent
import baby.bot.app.ui.theme.BabyBotSubtext
import baby.bot.app.ui.theme.BabyBotText
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

// Settings > Image creation: Auto / On-device only / Image backend only.
// Applied in ToolRegistry.all() (which tools the model sees) and checked
// again inside each tool.
@Composable
fun ImageCreationSection() {
    val ctx = LocalContext.current
    val mode by DrawSettings.mode.collectAsState()
    Column(modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
        if (!DrawSettings.babyDrawSupported) {
            Text(
                "On-device drawing (BabyDraw) needs Android 13 or newer - only the active backend's image generation is available on this phone.",
                color = BabyBotSubtext, fontSize = 12.sp,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp)
            )
        }
        ImageCreationMode.values().forEach { m ->
            val enabled = DrawSettings.babyDrawSupported || m == ImageCreationMode.BACKEND_ONLY || m == ImageCreationMode.AUTO
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable(enabled = enabled) { DrawSettings.set(ctx, m) }
                    .padding(horizontal = 12.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                RadioButton(
                    selected = mode == m,
                    onClick = { if (enabled) DrawSettings.set(ctx, m) },
                    enabled = enabled,
                    colors = RadioButtonDefaults.colors(selectedColor = BabyBotAccent)
                )
                Column(modifier = Modifier.padding(start = 6.dp)) {
                    Text(m.label, color = if (enabled) BabyBotText else BabyBotSubtext, fontSize = 15.sp)
                    Text(m.sub, color = BabyBotSubtext, fontSize = 12.sp)
                }
            }
        }
        Text(
            "Images are only ever generated on the backend that's active for the chat - never on another saved one.",
            color = BabyBotSubtext, fontSize = 11.sp,
            modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 2.dp, bottom = 8.dp)
        )
        if (mode != ImageCreationMode.BACKEND_ONLY) LookRow()
        if (DrawSettings.babyDrawSupported) AssetsSection()
    }
}

// draw_code: the model sees its own drawing once before it answers
@Composable
private fun LookRow() {
    val ctx = LocalContext.current
    val on by DrawSettings.lookAtDrawing.collectAsState()
    Row(
        modifier = Modifier.fillMaxWidth().clickable { DrawSettings.setLookAtDrawing(ctx, !on) }.padding(horizontal = 16.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text("Look at its own drawings", color = BabyBotText, fontSize = 15.sp)
            Text("After drawing by code, the model gets to see the result, can step closer and repair mistakes, up to 5 looks. Better pictures, but every look is one more request. Only for models that can see images.",
                color = BabyBotSubtext, fontSize = 12.sp)
        }
        Switch(checked = on, onCheckedChange = { DrawSettings.setLookAtDrawing(ctx, it) },
            colors = SwitchDefaults.colors(checkedTrackColor = BabyBotAccent))
    }
}

// Free online assets for 3D drawings: switch, on-phone library, extra packs, credits
@Composable
private fun AssetsSection() {
    val ctx = LocalContext.current
    val on by DrawSettings.assetsOnline.collectAsState()
    val packs by DrawSettings.packUrls.collectAsState()
    var packText by remember(packs) { mutableStateOf(packs) }
    var usedMb by remember { mutableStateOf(-1L) }
    var showLib by remember { mutableStateOf(false) }
    var refresh by remember { mutableStateOf(0) }
    LaunchedEffect(refresh, showLib) {
        usedMb = withContext(Dispatchers.IO) { baby.bot.draw.assets.AssetStore.cacheBytes() / (1024 * 1024) }
    }
    Column(modifier = Modifier.fillMaxWidth().padding(top = 6.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth().clickable { DrawSettings.setAssetsOnline(ctx, !on) }.padding(horizontal = 16.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text("Free online 3D assets", color = BabyBotText, fontSize = 15.sp)
                Text("HDRI skies, photo textures and 3D models from Poly Haven and ambientCG (CC0), and real-world terrain. Downloaded the first time a drawing uses them and stored on the phone.",
                    color = BabyBotSubtext, fontSize = 12.sp)
            }
            Switch(checked = on, onCheckedChange = { DrawSettings.setAssetsOnline(ctx, it) },
                colors = SwitchDefaults.colors(checkedTrackColor = BabyBotAccent))
        }
        Row(modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
            val cap = baby.bot.draw.assets.AssetEnv.maxCacheMb
            val capTxt = if (cap == Int.MAX_VALUE) "no limit, keeps ${baby.bot.draw.assets.AssetEnv.minFreeMb / 1024} GB of the phone free" else "of $cap MB"
            Text(if (usedMb < 0) "Stored assets: ..." else "Stored assets: $usedMb MB ($capTxt)", color = BabyBotSubtext, fontSize = 12.sp, modifier = Modifier.weight(1f))
            TextButton(onClick = { showLib = true }) { Text("Library", color = BabyBotAccent, fontSize = 13.sp) }
        }
        OutlinedTextField(
            value = packText,
            onValueChange = { packText = it },
            label = { Text("Extra CC0 packs (manifest URLs, one per line)", fontSize = 12.sp) },
            enabled = on,
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
            textStyle = androidx.compose.ui.text.TextStyle(fontSize = 12.sp, color = BabyBotText),
            maxLines = 4
        )
        if (packText != packs) {
            TextButton(onClick = { DrawSettings.setPackUrls(ctx, packText) }, modifier = Modifier.padding(start = 8.dp)) {
                Text("Save packs", color = BabyBotAccent, fontSize = 13.sp)
            }
        }
        // one row per saved pack: status, download (kept on the phone), delete
        for (url in DrawSettings.parsePacks(packs)) {
            PackRow(url, on, refresh) { refresh++ }
        }
        // more model libraries: each needs the user's own free key (CC0 assets only)
        Text("More free models (CC0 only) - add your own free key:", color = BabyBotText, fontSize = 13.sp,
            modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 8.dp))
        SourceKeyRow("sketchfab", "Sketchfab API token", "Realistic furniture, cars, rooms, plants. sketchfab.com > Settings > Password & API", on)
        SourceKeyRow("smithsonian", "Smithsonian (api.data.gov key)", "Museum scans: fossils, statues, objects. api.data.gov/signup", on)
        Text(
            "Credits: assets Powered by Poly Haven (polyhaven.com, CC0); ambientCG (CC0); Sketchfab and Smithsonian Open Access models (CC0, author shown under each image). Terrain: Mapzen Terrain Tiles on AWS - 3DEP, SRTM and GMTED2010 courtesy of the U.S. Geological Survey; " +
                "ETOPO1 courtesy of NOAA; EU-DEM produced using Copernicus data and information funded by the European Union; other regional sources per github.com/tilezen/joerd. " +
                "Place search © OpenStreetMap contributors.",
            color = BabyBotSubtext, fontSize = 10.sp,
            modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 8.dp)
        )
    }
    if (showLib) AssetLibraryDialog(onClose = { showLib = false; refresh++ })
}

// a key field for one source; the key is shown masked and saved on the phone only
@Composable
private fun SourceKeyRow(source: String, label: String, hint: String, enabled: Boolean) {
    val ctx = LocalContext.current
    val keys by DrawSettings.sourceKeys.collectAsState()
    val saved = keys[source] ?: ""
    var text by remember(saved) { mutableStateOf(saved) }
    Column(modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 2.dp)) {
        OutlinedTextField(
            value = text,
            onValueChange = { text = it.trim() },
            label = { Text(label, fontSize = 12.sp) },
            enabled = enabled,
            singleLine = true,
            visualTransformation = androidx.compose.ui.text.input.PasswordVisualTransformation(),
            modifier = Modifier.fillMaxWidth(),
            textStyle = androidx.compose.ui.text.TextStyle(fontSize = 12.sp, color = BabyBotText)
        )
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(if (saved.isNotEmpty()) "On. $hint" else hint, color = BabyBotSubtext, fontSize = 11.sp, modifier = Modifier.weight(1f))
            if (text != saved) {
                TextButton(onClick = { DrawSettings.setSourceKey(ctx, source, text) }) {
                    Text(if (text.isEmpty()) "Remove" else "Save", color = BabyBotAccent, fontSize = 12.sp)
                }
            }
        }
    }
}

@Composable
private fun PackRow(url: String, enabled: Boolean, refresh: Int, onChanged: () -> Unit) {
    val scope = rememberCoroutineScope()
    var status by remember(url) { mutableStateOf("checking...") }
    var have by remember(url) { mutableStateOf(0) }
    var total by remember(url) { mutableStateOf(0) }
    var busy by remember(url) { mutableStateOf(false) }
    LaunchedEffect(url, refresh) {
        withContext(Dispatchers.IO) {
            val p = try { baby.bot.draw.assets.AssetStore.packFor(url) } catch (_: Exception) { null }
            status = baby.bot.draw.assets.AssetStore.packStatus[url] ?: "not loaded"
            total = p?.assets?.size ?: 0
            have = try { baby.bot.draw.assets.AssetStore.packDownloaded(url) } catch (_: Exception) { 0 }
        }
    }
    Column(modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 2.dp)) {
        Text(url.substringAfterLast('/').ifEmpty { url }, color = BabyBotText, fontSize = 12.sp)
        Text(if (total > 0) "$status - $have of $total on the phone" else status, color = BabyBotSubtext, fontSize = 11.sp)
        Row {
            TextButton(enabled = enabled && !busy && total > 0 && have < total, onClick = {
                busy = true
                scope.launch {
                    val r = withContext(Dispatchers.IO) {
                        baby.bot.draw.assets.AssetStore.downloadPack(url) { d, t -> status = "downloading $d of $t..." }
                    }
                    status = r; busy = false; onChanged()
                }
            }) { Text(if (busy) "Downloading..." else "Download", color = BabyBotAccent, fontSize = 12.sp) }
            TextButton(enabled = !busy && have > 0, onClick = {
                scope.launch {
                    status = withContext(Dispatchers.IO) { baby.bot.draw.assets.AssetStore.deletePack(url) }
                    onChanged()
                }
            }) { Text("Delete", color = BabyBotAccent, fontSize = 12.sp) }
        }
    }
}

// everything drawings downloaded: keep (never auto-removed) or delete
@Composable
private fun AssetLibraryDialog(onClose: () -> Unit) {
    val scope = rememberCoroutineScope()
    var items by remember { mutableStateOf(listOf<baby.bot.draw.assets.LibItem>()) }
    var tick by remember { mutableStateOf(0) }
    LaunchedEffect(tick) { items = withContext(Dispatchers.IO) { baby.bot.draw.assets.AssetLibrary.list() } }
    fun mb(b: Long) = if (b >= 1024 * 1024) "${b / (1024 * 1024)} MB" else "${maxOf(1L, b / 1024)} KB"
    androidx.compose.material3.AlertDialog(
        onDismissRequest = onClose,
        confirmButton = { TextButton(onClick = onClose) { Text("Close", color = BabyBotAccent) } },
        dismissButton = {
            TextButton(onClick = {
                scope.launch { withContext(Dispatchers.IO) { baby.bot.draw.assets.AssetStore.clearCache() }; tick++ }
            }) { Text("Delete all not kept", color = BabyBotAccent) }
        },
        title = { Text("Asset library", color = BabyBotText) },
        text = {
            Column {
                Text("${items.size} assets, ${mb(items.sumOf { it.bytes })}. Kept ones are never removed automatically; the others only go (oldest first) if the phone runs low on space.",
                    color = BabyBotSubtext, fontSize = 12.sp)
                if (items.isEmpty()) Text("Nothing downloaded yet.", color = BabyBotSubtext, fontSize = 13.sp, modifier = Modifier.padding(top = 8.dp))
                androidx.compose.foundation.lazy.LazyColumn(modifier = Modifier.fillMaxWidth().heightIn(max = 420.dp)) {
                    items(items.size) { i ->
                        val e = items[i]
                        Row(modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(e.name, color = BabyBotText, fontSize = 13.sp)
                                Text("${e.type} - ${mb(e.bytes)} - ${e.ref}", color = BabyBotSubtext, fontSize = 10.sp)
                            }
                            TextButton(onClick = {
                                scope.launch { withContext(Dispatchers.IO) { baby.bot.draw.assets.AssetLibrary.setPinned(e.ref, !e.pinned) }; tick++ }
                            }) { Text(if (e.pinned) "Kept" else "Keep", color = if (e.pinned) BabyBotAccent else BabyBotSubtext, fontSize = 12.sp) }
                            TextButton(onClick = {
                                scope.launch { withContext(Dispatchers.IO) { baby.bot.draw.assets.AssetLibrary.delete(e.ref) }; tick++ }
                            }) { Text("Delete", color = BabyBotAccent, fontSize = 12.sp) }
                        }
                    }
                }
            }
        }
    )
}
