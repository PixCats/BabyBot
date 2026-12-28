package baby.bot.app.ui.screens

import android.graphics.BitmapFactory
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import baby.bot.app.managers.ImageMemoryManager
import baby.bot.app.model.ImageCategory
import baby.bot.app.model.ImageSubject
import baby.bot.app.model.SavedPhoto
import baby.bot.app.ui.theme.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Top-level image memory screen. Two views governed by `selectedSubjectId`:
 *
 *   - null -> list of subjects grouped by category, each with thumb + count
 *   - non-null -> detail view of one subject: all photos as a grid,
 *                 metadata edit, delete-subject, delete-individual-photo
 *
 * Why nested rather than two separate screens: the list-and-detail flow
 * keeps state (scroll position, filter, etc.) cleanly within one
 * Composable and avoids extra plumbing in MainScreen for an inner nav.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ImageMemoryScreen(onBack: () -> Unit) {
    val ctx = LocalContext.current
    val subjects by ImageMemoryManager.subjects.collectAsState()
    var selectedSubjectId by remember { mutableStateOf<String?>(null) }

    // Add-photo flow state: a 2-step dance because Android image-pick
    // is asynchronous. (1) Tap FAB -> launch gallery picker. (2) Picker
    // returns a URI -> we decode bytes and open a dialog with form
    // fields. (3) Dialog confirm -> ImageMemoryManager.addPhoto.
    var pickedImageBytes by remember { mutableStateOf<ByteArray?>(null) }
    val pickScope = rememberCoroutineScope()

    val imagePicker = rememberLauncherForActivityResult(
        ActivityResultContracts.GetContent()
    ) { uri: Uri? ->
        if (uri != null) {
            // Decode the picked image into bytes. We do this off the
            // main thread because reading from a content URI can be
            // slow on some devices/providers.
            pickScope.launch {
                val bytes = withContext(Dispatchers.IO) {
                    try {
                        ctx.contentResolver.openInputStream(uri)?.use { it.readBytes() }
                    } catch (_: Exception) { null }
                }
                if (bytes != null) {
                    pickedImageBytes = bytes
                }
            }
        }
    }

    val selectedSubject = selectedSubjectId?.let { id ->
        subjects.firstOrNull { it.id == id }
    }

    if (selectedSubject != null) {
        SubjectDetailScreen(
            subject = selectedSubject,
            onBack = { selectedSubjectId = null }
        )
        return
    }

    // Add-photo dialog. Rendered above the Scaffold so it works whether
    // the subjects list is empty or not.
    pickedImageBytes?.let { bytes ->
        AddImageMemoryDialog(
            imageBytes = bytes,
            onCancel = { pickedImageBytes = null },
            onSave = { name, category, subjectDescription, photoDescription ->
                pickScope.launch {
                    val bitmap = withContext(Dispatchers.IO) {
                        BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                    } ?: return@launch
                    val phash = baby.bot.app.utils.PerceptualHash.compute(bitmap)
                    val compressed = baby.bot.app.utils.ImageUtils.bitmapToMemoryJpeg(bitmap)
                    val sharp = if (maxOf(bitmap.width, bitmap.height) > 1600) baby.bot.app.utils.ImageUtils.bitmapToMemoryJpeg(bitmap, baby.bot.app.utils.SharpCopies.SIDE) else null
                    bitmap.recycle()
                    val result = ImageMemoryManager.addPhoto(
                        ctx = ctx,
                        name = name,
                        category = category,
                        description = subjectDescription,
                        compressedJpeg = compressed,
                        phash = phash,
                        photoDescription = photoDescription,
                        sharpJpeg = sharp
                    )
                    val msg = when (result) {
                        is ImageMemoryManager.AddResult.SubjectCreated ->
                            "Saved '${result.subject.name}'"
                        is ImageMemoryManager.AddResult.PhotoAppended ->
                            "Added photo to '${result.subject.name}'"
                        is ImageMemoryManager.AddResult.Duplicate ->
                            result.message
                        is ImageMemoryManager.AddResult.Failure ->
                            "Save failed: ${result.reason}"
                    }
                    android.widget.Toast.makeText(ctx, msg, android.widget.Toast.LENGTH_SHORT).show()
                    pickedImageBytes = null
                }
            }
        )
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text(
                            "Image memories",
                            color = BabyBotText,
                            fontWeight = FontWeight.Medium
                        )
                        Text(
                            "${subjects.size} subject${if (subjects.size == 1) "" else "s"}, " +
                                "${subjects.sumOf { it.photos.size }} photo${if (subjects.sumOf { it.photos.size } == 1) "" else "s"}",
                            color = BabyBotSubtext,
                            fontSize = 11.sp
                        )
                    }
                },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(
                            Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = "Back",
                            tint = BabyBotText
                        )
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = BabyBotBlack)
            )
        },
        floatingActionButton = {
            // FAB for manual add-from-gallery. Companion to the
            // conversational "remember this" flow - both end up in the
            // same place (ImageMemoryManager.addPhoto), this one just
            // bypasses the chat. Especially handy for adding a batch of
            // historical photos without burning model tokens.
            FloatingActionButton(
                onClick = { imagePicker.launch("image/*") },
                containerColor = BabyBotAccent
            ) {
                Icon(
                    Icons.Default.Add,
                    contentDescription = "Add image from gallery",
                    tint = BabyBotBlack
                )
            }
        },
        containerColor = BabyBotBlack
    ) { padding ->
        if (subjects.isEmpty()) {
            EmptyImageMemoriesHint(modifier = Modifier.padding(padding))
        } else {
            LazyColumn(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(padding),
                contentPadding = PaddingValues(12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                // Group by category, render a header per non-empty group
                val grouped = subjects.groupBy { it.category }
                ImageCategory.entries.forEach { cat ->
                    val items = grouped[cat] ?: return@forEach
                    if (items.isEmpty()) return@forEach
                    item(key = "header_${cat.folderName}") {
                        Text(
                            cat.displayName.uppercase(),
                            color = BabyBotSubtext,
                            fontSize = 10.sp,
                            fontWeight = FontWeight.Bold,
                            modifier = Modifier.padding(start = 4.dp, top = 8.dp, bottom = 4.dp)
                        )
                    }
                    items(items.sortedByDescending { it.lastPhotoMs }, key = { it.id }) { subj ->
                        SubjectRow(
                            subject = subj,
                            onClick = { selectedSubjectId = subj.id }
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun EmptyImageMemoriesHint(modifier: Modifier = Modifier) {
    Column(
        modifier = modifier
            .fillMaxSize()
            .padding(32.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
    ) {
        Text(
            "No image memories yet",
            color = BabyBotText,
            fontSize = 16.sp,
            fontWeight = FontWeight.Medium
        )
        Spacer(Modifier.height(8.dp))
        Text(
            "Attach a photo and ask BabyBot to remember it - " +
                "e.g. \"this is my cat Whiskers\". " +
                "Save multiple photos of the same subject (different angles) " +
                "to help BabyBot recognise them later.",
            color = BabyBotSubtext,
            fontSize = 13.sp
        )
    }
}

@Composable
private fun SubjectRow(
    subject: ImageSubject,
    onClick: () -> Unit
) {
    val ctx = LocalContext.current
    var thumb by remember(subject.id, subject.photos.size) {
        mutableStateOf<androidx.compose.ui.graphics.ImageBitmap?>(null)
    }

    val latestPhoto = subject.photos.maxByOrNull { it.createdMs }

    LaunchedEffect(subject.id, latestPhoto?.id) {
        val photo = latestPhoto ?: return@LaunchedEffect
        val decoded = withContext(Dispatchers.IO) {
            try {
                val file = File(
                    File(File(File(ctx.applicationContext.filesDir, "image_memories"),
                        subject.category.folderName), subject.id),
                    photo.filename
                )
                if (!file.exists()) null
                else {
                    val opts = BitmapFactory.Options().apply { inSampleSize = 2 }
                    BitmapFactory.decodeFile(file.absolutePath, opts)?.asImageBitmap()
                }
            } catch (_: Exception) {
                null
            }
        }
        thumb = decoded
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .background(BabyBotSurface)
            .border(1.dp, BabyBotBorder, RoundedCornerShape(10.dp))
            .clickable { onClick() }
            .padding(8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            modifier = Modifier
                .size(56.dp)
                .clip(RoundedCornerShape(6.dp))
                .background(BabyBotBlack)
        ) {
            thumb?.let { bmp ->
                Image(
                    bitmap = bmp,
                    contentDescription = "Latest photo of ${subject.name}",
                    modifier = Modifier.fillMaxSize()
                )
            }
        }
        Spacer(Modifier.width(12.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                subject.name,
                color = BabyBotText,
                fontSize = 14.sp,
                fontWeight = FontWeight.Medium
            )
            Text(
                "${subject.photos.size} photo${if (subject.photos.size == 1) "" else "s"}",
                color = BabyBotAccent,
                fontSize = 11.sp
            )
            if (subject.description.isNotEmpty()) {
                Text(
                    subject.description,
                    color = BabyBotSubtext,
                    fontSize = 11.sp,
                    maxLines = 2
                )
            }
        }
        Text(
            "›",
            color = BabyBotAccent,
            fontSize = 22.sp,
            fontWeight = FontWeight.Light
        )
    }
}

/**
 * Detail view: one subject, all its photos shown as a grid, with edit
 * + delete-subject controls at the top.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SubjectDetailScreen(
    subject: ImageSubject,
    onBack: () -> Unit
) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var editing by remember { mutableStateOf(false) }
    var confirmDeleteSubject by remember { mutableStateOf(false) }

    // Add-photo-to-existing-subject state. The flow is identical to the
    // main screen's "+" but with the subject locked - we only ask for a
    // photo description, since the name/category are already known.
    var pickedImageBytes by remember { mutableStateOf<ByteArray?>(null) }

    val imagePicker = rememberLauncherForActivityResult(
        ActivityResultContracts.GetContent()
    ) { uri: Uri? ->
        if (uri != null) {
            scope.launch {
                val bytes = withContext(Dispatchers.IO) {
                    try {
                        ctx.contentResolver.openInputStream(uri)?.use { it.readBytes() }
                    } catch (_: Exception) { null }
                }
                if (bytes != null) {
                    pickedImageBytes = bytes
                }
            }
        }
    }

    // Add-to-existing-subject dialog. Sits above the Scaffold so it
    // overlays correctly regardless of scroll state below.
    pickedImageBytes?.let { bytes ->
        AddPhotoToSubjectDialog(
            subject = subject,
            imageBytes = bytes,
            onCancel = { pickedImageBytes = null },
            onSave = { photoDescription ->
                scope.launch {
                    val bitmap = withContext(Dispatchers.IO) {
                        BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                    } ?: return@launch
                    val phash = baby.bot.app.utils.PerceptualHash.compute(bitmap)
                    val compressed = baby.bot.app.utils.ImageUtils.bitmapToMemoryJpeg(bitmap)
                    val sharp = if (maxOf(bitmap.width, bitmap.height) > 1600) baby.bot.app.utils.ImageUtils.bitmapToMemoryJpeg(bitmap, baby.bot.app.utils.SharpCopies.SIDE) else null
                    bitmap.recycle()
                    val result = ImageMemoryManager.addPhoto(
                        ctx = ctx,
                        name = subject.name,
                        category = subject.category,
                        description = subject.description,
                        compressedJpeg = compressed,
                        phash = phash,
                        photoDescription = photoDescription,
                        sharpJpeg = sharp
                    )
                    val msg = when (result) {
                        is ImageMemoryManager.AddResult.SubjectCreated ->
                            "Saved photo to '${result.subject.name}'"
                        is ImageMemoryManager.AddResult.PhotoAppended ->
                            "Added photo to '${result.subject.name}'"
                        is ImageMemoryManager.AddResult.Duplicate ->
                            result.message
                        is ImageMemoryManager.AddResult.Failure ->
                            "Save failed: ${result.reason}"
                    }
                    android.widget.Toast.makeText(ctx, msg, android.widget.Toast.LENGTH_SHORT).show()
                    pickedImageBytes = null
                }
            }
        )
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text(
                            subject.name,
                            color = BabyBotText,
                            fontWeight = FontWeight.Medium
                        )
                        Text(
                            "${subject.category.displayName} - ${subject.photos.size} photo${if (subject.photos.size == 1) "" else "s"}",
                            color = BabyBotSubtext,
                            fontSize = 11.sp
                        )
                    }
                },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(
                            Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = "Back",
                            tint = BabyBotText
                        )
                    }
                },
                actions = {
                    IconButton(onClick = { editing = true }) {
                        Icon(Icons.Default.Edit, contentDescription = "Edit", tint = BabyBotAccent)
                    }
                    IconButton(onClick = { confirmDeleteSubject = true }) {
                        Icon(
                            Icons.Default.Delete,
                            contentDescription = "Delete subject",
                            tint = BabyBotSubtext
                        )
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = BabyBotBlack)
            )
        },
        floatingActionButton = {
            // FAB to add ANOTHER photo to this subject. Same intent as
            // saying "save another photo of Onyx" in chat, just via UI.
            FloatingActionButton(
                onClick = { imagePicker.launch("image/*") },
                containerColor = BabyBotAccent
            ) {
                Icon(
                    Icons.Default.Add,
                    contentDescription = "Add another photo to ${subject.name}",
                    tint = BabyBotBlack
                )
            }
        },
        containerColor = BabyBotBlack
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
        ) {
            if (subject.description.isNotEmpty()) {
                Text(
                    subject.description,
                    color = BabyBotSubtext,
                    fontSize = 13.sp,
                    modifier = Modifier.padding(16.dp)
                )
            }
            LazyVerticalGrid(
                columns = GridCells.Fixed(3),
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                items(subject.photos.sortedByDescending { it.createdMs }, key = { it.id }) { photo ->
                    PhotoTile(
                        subject = subject,
                        photo = photo,
                        onDelete = {
                            scope.launch {
                                ImageMemoryManager.deletePhoto(ctx, subject.id, photo.id)
                            }
                        },
                        onEditDescription = { newDesc ->
                            scope.launch {
                                ImageMemoryManager.updatePhotoDescription(
                                    ctx, subject.id, photo.id, newDesc
                                )
                            }
                        }
                    )
                }
            }
        }
    }

    if (editing) {
        EditSubjectDialog(
            subject = subject,
            onDismiss = { editing = false },
            onSave = { newName, newCategory, newDesc ->
                scope.launch {
                    ImageMemoryManager.updateSubject(ctx, subject.id, newName, newCategory, newDesc)
                }
                editing = false
            }
        )
    }

    if (confirmDeleteSubject) {
        ConfirmDeleteDialog(
            title = "Delete '${subject.name}'?",
            message = "This will remove the subject and all ${subject.photos.size} photo${if (subject.photos.size == 1) "" else "s"}. This can't be undone.",
            onDismiss = { confirmDeleteSubject = false },
            onConfirm = {
                scope.launch {
                    ImageMemoryManager.deleteSubject(ctx, subject.id)
                    onBack()
                }
            }
        )
    }
}

@Composable
private fun PhotoTile(
    subject: ImageSubject,
    photo: SavedPhoto,
    onDelete: () -> Unit,
    onEditDescription: (String) -> Unit
) {
    val ctx = LocalContext.current
    var thumb by remember(photo.id) {
        mutableStateOf<androidx.compose.ui.graphics.ImageBitmap?>(null)
    }
    var detailOpen by remember { mutableStateOf(false) }

    LaunchedEffect(photo.id) {
        val decoded = withContext(Dispatchers.IO) {
            try {
                val file = File(
                    File(File(File(ctx.applicationContext.filesDir, "image_memories"),
                        subject.category.folderName), subject.id),
                    photo.filename
                )
                if (!file.exists()) null
                else {
                    val opts = BitmapFactory.Options().apply { inSampleSize = 2 }
                    BitmapFactory.decodeFile(file.absolutePath, opts)?.asImageBitmap()
                }
            } catch (_: Exception) {
                null
            }
        }
        thumb = decoded
    }

    Box(
        modifier = Modifier
            .aspectRatio(1f)
            .clip(RoundedCornerShape(6.dp))
            .background(BabyBotSurface)
            .clickable { detailOpen = true }
    ) {
        thumb?.let { bmp ->
            Image(
                bitmap = bmp,
                contentDescription = "Saved photo",
                modifier = Modifier.fillMaxSize()
            )
        }
        // Small caption indicator overlay - tells the user this photo
        // has a description so they know it's worth tapping. Hidden if
        // no description, to keep the grid clean for old/un-captioned
        // photos.
        if (photo.description.isNotEmpty()) {
            Box(
                modifier = Modifier
                    .align(Alignment.BottomStart)
                    .padding(4.dp)
                    .background(
                        BabyBotBlack.copy(alpha = 0.7f),
                        RoundedCornerShape(4.dp)
                    )
                    .padding(horizontal = 6.dp, vertical = 2.dp)
            ) {
                Text(
                    "ⓘ",
                    color = BabyBotAccent,
                    fontSize = 11.sp
                )
            }
        }
    }

    if (detailOpen) {
        PhotoDetailDialog(
            subject = subject,
            photo = photo,
            thumb = thumb,
            onDismiss = { detailOpen = false },
            onDelete = {
                onDelete()
                detailOpen = false
            },
            onEditDescription = { newDesc ->
                onEditDescription(newDesc)
            }
        )
    }
}

/**
 * Full-photo detail dialog. Shows the saved photo larger than the
 * grid thumbnail, displays the photo's description (the per-photo
 * caption the AI or user wrote at save time), and lets the user
 * EDIT that description or delete the photo.
 *
 * Before this dialog existed, tapping a photo went straight to a
 * delete confirm with no way to see the saved description at all -
 * which made photo descriptions invisible in the UI even though they
 * were saved correctly. Now they have a clear surface.
 */
@Composable
private fun PhotoDetailDialog(
    subject: ImageSubject,
    photo: SavedPhoto,
    thumb: androidx.compose.ui.graphics.ImageBitmap?,
    onDismiss: () -> Unit,
    onDelete: () -> Unit,
    onEditDescription: (String) -> Unit
) {
    var editing by remember { mutableStateOf(false) }
    var descDraft by remember(photo.id) { mutableStateOf(photo.description) }
    var confirmDelete by remember { mutableStateOf(false) }

    Dialog(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier
                .clip(RoundedCornerShape(12.dp))
                .background(BabyBotSurface)
                .border(1.dp, BabyBotBorder, RoundedCornerShape(12.dp))
                .padding(16.dp)
                .fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Text(
                subject.name,
                color = BabyBotText,
                fontSize = 16.sp,
                fontWeight = FontWeight.Medium
            )

            // Photo preview - bigger than the grid tile so the user
            // can actually see what's in it.
            if (thumb != null) {
                Image(
                    bitmap = thumb,
                    contentDescription = "Photo",
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(220.dp)
                        .clip(RoundedCornerShape(8.dp))
                )
            }

            // Description section. Read-only by default, but tapping
            // the edit pencil flips into a text field. Saving commits
            // via onEditDescription.
            if (editing) {
                OutlinedTextField(
                    value = descDraft,
                    onValueChange = { descDraft = it },
                    label = { Text("Photo description", color = BabyBotSubtext) },
                    placeholder = { Text("What's special about THIS shot", color = BabyBotSubtext) },
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedTextColor = BabyBotText,
                        unfocusedTextColor = BabyBotText,
                        cursorColor = BabyBotAccent,
                        focusedBorderColor = BabyBotAccent,
                        unfocusedBorderColor = BabyBotBorder
                    ),
                    modifier = Modifier.fillMaxWidth()
                )
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.align(Alignment.End)
                ) {
                    TextButton(onClick = {
                        descDraft = photo.description
                        editing = false
                    }) {
                        Text("Cancel", color = BabyBotSubtext)
                    }
                    TextButton(onClick = {
                        onEditDescription(descDraft.trim())
                        editing = false
                    }) {
                        Text("Save", color = BabyBotAccent)
                    }
                }
            } else {
                Row(
                    verticalAlignment = Alignment.Top,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            "Description",
                            color = BabyBotSubtext,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Medium
                        )
                        Spacer(Modifier.height(4.dp))
                        Text(
                            if (photo.description.isEmpty()) "(no description yet)"
                            else photo.description,
                            color = if (photo.description.isEmpty()) BabyBotSubtext else BabyBotText,
                            fontSize = 13.sp
                        )
                    }
                    IconButton(onClick = { editing = true }) {
                        Icon(
                            Icons.Default.Edit,
                            contentDescription = "Edit description",
                            tint = BabyBotAccent,
                            modifier = Modifier.size(18.dp)
                        )
                    }
                }
            }

            // Action row. Close + Delete buttons.
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                TextButton(onClick = { confirmDelete = true }) {
                    Text("Delete", color = BabyBotAccent)
                }
                TextButton(onClick = onDismiss) {
                    Text("Close", color = BabyBotSubtext)
                }
            }
        }
    }

    if (confirmDelete) {
        ConfirmDeleteDialog(
            title = "Delete this photo?",
            message = "Removes this photo from '${subject.name}'. " +
                if (subject.photos.size == 1) "Since it's the last photo, the subject will also be removed." else "",
            onDismiss = { confirmDelete = false },
            onConfirm = {
                onDelete()
                confirmDelete = false
            }
        )
    }
}

@Composable
private fun EditSubjectDialog(
    subject: ImageSubject,
    onDismiss: () -> Unit,
    onSave: (newName: String, newCategory: ImageCategory, newDescription: String) -> Unit
) {
    var name by remember { mutableStateOf(subject.name) }
    var category by remember { mutableStateOf(subject.category) }
    var description by remember { mutableStateOf(subject.description) }
    var categoryMenuOpen by remember { mutableStateOf(false) }

    Dialog(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier
                .clip(RoundedCornerShape(12.dp))
                .background(BabyBotSurface)
                .border(1.dp, BabyBotBorder, RoundedCornerShape(12.dp))
                .padding(16.dp)
        ) {
            Text(
                "Edit subject",
                color = BabyBotText,
                fontSize = 16.sp,
                fontWeight = FontWeight.Medium
            )
            Spacer(Modifier.height(12.dp))

            Text("Name", color = BabyBotSubtext, fontSize = 11.sp)
            BasicTextField(
                value = name,
                onValueChange = { name = it },
                singleLine = true,
                textStyle = TextStyle(color = BabyBotText, fontSize = 14.sp),
                cursorBrush = SolidColor(BabyBotAccent),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 4.dp)
                    .clip(RoundedCornerShape(6.dp))
                    .background(BabyBotBlack)
                    .border(1.dp, BabyBotBorder, RoundedCornerShape(6.dp))
                    .padding(horizontal = 8.dp, vertical = 8.dp)
            )

            Spacer(Modifier.height(8.dp))
            Text("Category", color = BabyBotSubtext, fontSize = 11.sp)
            Box {
                Text(
                    category.displayName,
                    color = BabyBotText,
                    fontSize = 14.sp,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 4.dp)
                        .clip(RoundedCornerShape(6.dp))
                        .background(BabyBotBlack)
                        .border(1.dp, BabyBotBorder, RoundedCornerShape(6.dp))
                        .clickable { categoryMenuOpen = true }
                        .padding(horizontal = 8.dp, vertical = 10.dp)
                )
                DropdownMenu(
                    expanded = categoryMenuOpen,
                    onDismissRequest = { categoryMenuOpen = false }
                ) {
                    ImageCategory.entries.forEach { c ->
                        DropdownMenuItem(
                            text = { Text(c.displayName, color = BabyBotText) },
                            onClick = {
                                category = c
                                categoryMenuOpen = false
                            }
                        )
                    }
                }
            }

            Spacer(Modifier.height(8.dp))
            Text("Description", color = BabyBotSubtext, fontSize = 11.sp)
            BasicTextField(
                value = description,
                onValueChange = { description = it },
                textStyle = TextStyle(color = BabyBotText, fontSize = 14.sp),
                cursorBrush = SolidColor(BabyBotAccent),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 4.dp)
                    .heightIn(min = 64.dp)
                    .clip(RoundedCornerShape(6.dp))
                    .background(BabyBotBlack)
                    .border(1.dp, BabyBotBorder, RoundedCornerShape(6.dp))
                    .padding(horizontal = 8.dp, vertical = 8.dp)
            )

            Spacer(Modifier.height(12.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End
            ) {
                TextButton(onClick = onDismiss) {
                    Text("Cancel", color = BabyBotSubtext)
                }
                Spacer(Modifier.width(8.dp))
                Button(
                    onClick = { onSave(name, category, description) },
                    colors = ButtonDefaults.buttonColors(containerColor = BabyBotAccent)
                ) {
                    Text("Save", color = BabyBotBlack)
                }
            }
        }
    }
}

@Composable
private fun ConfirmDeleteDialog(
    title: String,
    message: String,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit
) {
    Dialog(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier
                .clip(RoundedCornerShape(12.dp))
                .background(BabyBotSurface)
                .border(1.dp, BabyBotBorder, RoundedCornerShape(12.dp))
                .padding(16.dp)
        ) {
            Text(title, color = BabyBotText, fontSize = 16.sp, fontWeight = FontWeight.Medium)
            Spacer(Modifier.height(8.dp))
            Text(message, color = BabyBotSubtext, fontSize = 13.sp)
            Spacer(Modifier.height(16.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End
            ) {
                TextButton(onClick = onDismiss) {
                    Text("Cancel", color = BabyBotSubtext)
                }
                Spacer(Modifier.width(8.dp))
                Button(
                    onClick = onConfirm,
                    colors = ButtonDefaults.buttonColors(containerColor = BabyBotAccent)
                ) {
                    Text("Delete", color = BabyBotBlack)
                }
            }
        }
    }
}

/**
 * Dialog for the manual "+ add image to memory" flow on the
 * ImageMemoryScreen. Shows the picked image preview, then collects
 * name, category, subject description, and photo description. On
 * confirm hands the values to the caller via [onSave] which deals
 * with the actual addPhoto call.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun AddImageMemoryDialog(
    imageBytes: ByteArray,
    onCancel: () -> Unit,
    onSave: (
        name: String,
        category: ImageCategory,
        subjectDescription: String,
        photoDescription: String
    ) -> Unit
) {
    var name by remember { mutableStateOf("") }
    var subjectDescription by remember { mutableStateOf("") }
    var photoDescription by remember { mutableStateOf("") }
    var category by remember { mutableStateOf(ImageCategory.OTHER) }
    var categoryExpanded by remember { mutableStateOf(false) }

    // Decode the preview bitmap once - we display it as a small
    // thumbnail at the top so the user can see what they're saving.
    val previewBitmap = remember(imageBytes) {
        try {
            BitmapFactory.decodeByteArray(imageBytes, 0, imageBytes.size)
        } catch (_: Exception) { null }
    }

    AlertDialog(
        onDismissRequest = onCancel,
        containerColor = BabyBotSurface,
        title = {
            Text("Add to memory", color = BabyBotText)
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                if (previewBitmap != null) {
                    Image(
                        bitmap = previewBitmap.asImageBitmap(),
                        contentDescription = "Preview",
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(160.dp)
                            .clip(RoundedCornerShape(8.dp))
                    )
                }
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text("Subject name *", color = BabyBotSubtext) },
                    placeholder = { Text("e.g. Onyx, my car, mum", color = BabyBotSubtext) },
                    singleLine = true,
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedTextColor = BabyBotText,
                        unfocusedTextColor = BabyBotText,
                        cursorColor = BabyBotAccent,
                        focusedBorderColor = BabyBotAccent,
                        unfocusedBorderColor = BabyBotBorder
                    ),
                    modifier = Modifier.fillMaxWidth()
                )
                // Category picker. ExposedDropdownMenuBox is the
                // Material 3 idiom for a labeled select.
                ExposedDropdownMenuBox(
                    expanded = categoryExpanded,
                    onExpandedChange = { categoryExpanded = !categoryExpanded }
                ) {
                    OutlinedTextField(
                        value = category.displayName,
                        onValueChange = { },
                        readOnly = true,
                        label = { Text("Category", color = BabyBotSubtext) },
                        trailingIcon = {
                            ExposedDropdownMenuDefaults.TrailingIcon(expanded = categoryExpanded)
                        },
                        colors = OutlinedTextFieldDefaults.colors(
                            focusedTextColor = BabyBotText,
                            unfocusedTextColor = BabyBotText,
                            focusedBorderColor = BabyBotAccent,
                            unfocusedBorderColor = BabyBotBorder
                        ),
                        modifier = Modifier
                            .fillMaxWidth()
                            .menuAnchor()
                    )
                    ExposedDropdownMenu(
                        expanded = categoryExpanded,
                        onDismissRequest = { categoryExpanded = false },
                        modifier = Modifier.background(BabyBotSurface)
                    ) {
                        ImageCategory.entries.forEach { cat ->
                            DropdownMenuItem(
                                text = { Text(cat.displayName, color = BabyBotText) },
                                onClick = {
                                    category = cat
                                    categoryExpanded = false
                                }
                            )
                        }
                    }
                }
                OutlinedTextField(
                    value = subjectDescription,
                    onValueChange = { subjectDescription = it },
                    label = { Text("Subject description (optional)", color = BabyBotSubtext) },
                    placeholder = { Text("Who/what this subject IS", color = BabyBotSubtext) },
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedTextColor = BabyBotText,
                        unfocusedTextColor = BabyBotText,
                        cursorColor = BabyBotAccent,
                        focusedBorderColor = BabyBotAccent,
                        unfocusedBorderColor = BabyBotBorder
                    ),
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = photoDescription,
                    onValueChange = { photoDescription = it },
                    label = { Text("This photo (optional)", color = BabyBotSubtext) },
                    placeholder = { Text("What's special about THIS shot", color = BabyBotSubtext) },
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedTextColor = BabyBotText,
                        unfocusedTextColor = BabyBotText,
                        cursorColor = BabyBotAccent,
                        focusedBorderColor = BabyBotAccent,
                        unfocusedBorderColor = BabyBotBorder
                    ),
                    modifier = Modifier.fillMaxWidth()
                )
            }
        },
        confirmButton = {
            TextButton(
                onClick = {
                    if (name.isNotBlank()) {
                        onSave(name.trim(), category, subjectDescription.trim(), photoDescription.trim())
                    }
                },
                enabled = name.isNotBlank()
            ) {
                Text(
                    "Save",
                    color = if (name.isNotBlank()) BabyBotAccent else BabyBotSubtext
                )
            }
        },
        dismissButton = {
            TextButton(onClick = onCancel) {
                Text("Cancel", color = BabyBotSubtext)
            }
        }
    )
}

/**
 * Mini version of AddImageMemoryDialog for the case where we already
 * know which subject we're adding to. Only collects the per-photo
 * description; name and category come from the parent subject.
 */
@Composable
private fun AddPhotoToSubjectDialog(
    subject: ImageSubject,
    imageBytes: ByteArray,
    onCancel: () -> Unit,
    onSave: (photoDescription: String) -> Unit
) {
    var photoDescription by remember { mutableStateOf("") }
    val previewBitmap = remember(imageBytes) {
        try {
            BitmapFactory.decodeByteArray(imageBytes, 0, imageBytes.size)
        } catch (_: Exception) { null }
    }

    AlertDialog(
        onDismissRequest = onCancel,
        containerColor = BabyBotSurface,
        title = {
            Text("Add to '${subject.name}'", color = BabyBotText)
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                if (previewBitmap != null) {
                    Image(
                        bitmap = previewBitmap.asImageBitmap(),
                        contentDescription = "Preview",
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(160.dp)
                            .clip(RoundedCornerShape(8.dp))
                    )
                }
                OutlinedTextField(
                    value = photoDescription,
                    onValueChange = { photoDescription = it },
                    label = { Text("This photo (optional)", color = BabyBotSubtext) },
                    placeholder = { Text("What's special about THIS shot", color = BabyBotSubtext) },
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedTextColor = BabyBotText,
                        unfocusedTextColor = BabyBotText,
                        cursorColor = BabyBotAccent,
                        focusedBorderColor = BabyBotAccent,
                        unfocusedBorderColor = BabyBotBorder
                    ),
                    modifier = Modifier.fillMaxWidth()
                )
            }
        },
        confirmButton = {
            TextButton(onClick = { onSave(photoDescription.trim()) }) {
                Text("Save", color = BabyBotAccent)
            }
        },
        dismissButton = {
            TextButton(onClick = onCancel) {
                Text("Cancel", color = BabyBotSubtext)
            }
        }
    )
}
