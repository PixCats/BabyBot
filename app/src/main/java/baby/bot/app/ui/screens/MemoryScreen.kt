package baby.bot.app.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.PushPin
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import baby.bot.app.managers.MemoryManager
import baby.bot.app.managers.StateManager
import baby.bot.app.model.MemoryCategory
import baby.bot.app.model.UserMemory
import baby.bot.app.ui.theme.*

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MemoryScreen(
    onBack: () -> Unit,
    onOpenImageMemories: () -> Unit
) {
    val ctx = LocalContext.current
    val memories by MemoryManager.memories.collectAsState()
    val enabled by MemoryManager.enabled.collectAsState()
    val imageSubjects by baby.bot.app.managers.ImageMemoryManager.subjects.collectAsState()

    var editing by remember { mutableStateOf<UserMemory?>(null) }
    var addingNew by remember { mutableStateOf(false) }
    var confirmClearAll by remember { mutableStateOf(false) }

    val grouped = memories
        .sortedWith(compareByDescending<UserMemory> { it.pinned }.thenByDescending { it.updatedAt })
        .groupBy { it.category }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text(
                            "Memories",
                            color = BabyBotText,
                            fontWeight = FontWeight.Medium
                        )
                        Text(
                            "${memories.size} remembered",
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
                    IconButton(onClick = { addingNew = true }) {
                        Icon(Icons.Default.Add, contentDescription = "Add", tint = BabyBotAccent)
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = BabyBotBlack)
            )
        },
        containerColor = BabyBotBlack
    ) { padding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .padding(horizontal = 16.dp),
            contentPadding = PaddingValues(vertical = 16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            // Toggle card
            item {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(14.dp))
                        .background(BabyBotSurface)
                        .padding(16.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "Long-term memory",
                            color = BabyBotText,
                            fontSize = 15.sp,
                            fontWeight = FontWeight.Medium
                        )
                        Text(
                            text = if (enabled) "BabyBot is learning about you" else "Paused - no new facts saved",
                            color = BabyBotSubtext,
                            fontSize = 12.sp
                        )
                    }
                    Switch(
                        checked = enabled,
                        onCheckedChange = { MemoryManager.setEnabled(ctx, it) },
                        colors = SwitchDefaults.colors(
                            checkedThumbColor = BabyBotBlack,
                            checkedTrackColor = BabyBotAccent
                        )
                    )
                }
            }

            // Image memories link row - opens the dedicated screen for
            // photos the user has asked BabyBot to remember (cats, family,
            // objects, etc). Counted total displayed on the right.
            item {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(14.dp))
                        .background(BabyBotSurface)
                        .clickable { onOpenImageMemories() }
                        .padding(16.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "Image memories",
                            color = BabyBotText,
                            fontSize = 15.sp,
                            fontWeight = FontWeight.Medium
                        )
                        Text(
                            text = if (imageSubjects.isEmpty())
                                "No photos saved yet"
                            else {
                                val subjCount = imageSubjects.size
                                val photoCount = imageSubjects.sumOf { it.photos.size }
                                "$subjCount subject${if (subjCount == 1) "" else "s"}, " +
                                    "$photoCount photo${if (photoCount == 1) "" else "s"}"
                            },
                            color = BabyBotSubtext,
                            fontSize = 12.sp
                        )
                    }
                    Text(
                        text = "›",
                        color = BabyBotAccent,
                        fontSize = 22.sp,
                        fontWeight = FontWeight.Light
                    )
                }
            }

            if (memories.isEmpty()) {
                item {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 48.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            Text("\uD83E\uDDE0", fontSize = 48.sp)
                            Spacer(Modifier.height(12.dp))
                            Text(
                                "No memories yet",
                                color = BabyBotText,
                                fontSize = 15.sp
                            )
                            Spacer(Modifier.height(4.dp))
                            Text(
                                "BabyBot will learn as you chat",
                                color = BabyBotSubtext,
                                fontSize = 12.sp
                            )
                        }
                    }
                }
            } else {
                grouped.forEach { (category, list) ->
                    item {
                        Row(
                            modifier = Modifier.padding(start = 4.dp, top = 12.dp, bottom = 6.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(category.emoji, fontSize = 14.sp)
                            Spacer(Modifier.width(6.dp))
                            Text(
                                category.displayName.uppercase(),
                                color = BabyBotAccent,
                                fontSize = 11.sp,
                                fontWeight = FontWeight.Bold,
                                letterSpacing = 1.5.sp
                            )
                        }
                    }
                    items(list, key = { it.id }) { mem ->
                        MemoryCard(
                            memory = mem,
                            onEdit = { editing = mem },
                            onDelete = { MemoryManager.deleteMemory(ctx, mem.id) },
                            onTogglePin = { MemoryManager.togglePin(ctx, mem.id) }
                        )
                    }
                }

                item {
                    Spacer(Modifier.height(24.dp))
                    TextButton(
                        onClick = { confirmClearAll = true },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(
                            "Forget everything",
                            color = MaterialTheme.colorScheme.error,
                            fontSize = 13.sp
                        )
                    }
                }
            }
        }
    }

    if (editing != null) {
        MemoryEditDialog(
            memory = editing!!,
            onDismiss = { editing = null },
            onSave = { newText ->
                MemoryManager.updateMemory(ctx, editing!!.id, newText)
                editing = null
            }
        )
    }

    if (addingNew) {
        MemoryAddDialog(
            onDismiss = { addingNew = false },
            onSave = { content, category ->
                MemoryManager.addMemory(
                    ctx,
                    UserMemory.create(content = content, category = category)
                )
                addingNew = false
            }
        )
    }

    if (confirmClearAll) {
        AlertDialog(
            onDismissRequest = { confirmClearAll = false },
            title = { Text("Forget everything?", color = BabyBotText) },
            text = {
                Text(
                    "BabyBot will lose all ${memories.size} memories. This cannot be undone.",
                    color = BabyBotSubtext
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    MemoryManager.clearAll(ctx)
                    confirmClearAll = false
                }) {
                    Text("Forget all", color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                TextButton(onClick = { confirmClearAll = false }) {
                    Text("Cancel", color = BabyBotSubtext)
                }
            },
            containerColor = BabyBotSurface
        )
    }
}

@Composable
private fun MemoryCard(
    memory: UserMemory,
    onEdit: () -> Unit,
    onDelete: () -> Unit,
    onTogglePin: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(BabyBotSurface)
            .padding(horizontal = 14.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = memory.content,
                color = BabyBotText,
                fontSize = 14.sp,
                lineHeight = 19.sp
            )
            if (memory.pinned) {
                Text(
                    text = "\uD83D\uDCCC Pinned",
                    color = BabyBotAccent,
                    fontSize = 10.sp,
                    modifier = Modifier.padding(top = 2.dp)
                )
            }
        }
        IconButton(onClick = onTogglePin, modifier = Modifier.size(36.dp)) {
            Icon(
                Icons.Default.PushPin,
                contentDescription = "Pin",
                tint = if (memory.pinned) BabyBotAccent else BabyBotSubtext,
                modifier = Modifier.size(16.dp)
            )
        }
        IconButton(onClick = onEdit, modifier = Modifier.size(36.dp)) {
            Icon(Icons.Default.Edit, contentDescription = "Edit", tint = BabyBotSubtext, modifier = Modifier.size(16.dp))
        }
        IconButton(onClick = onDelete, modifier = Modifier.size(36.dp)) {
            Icon(Icons.Default.Delete, contentDescription = "Delete", tint = BabyBotSubtext, modifier = Modifier.size(16.dp))
        }
    }
}

@Composable
private fun MemoryEditDialog(
    memory: UserMemory,
    onDismiss: () -> Unit,
    onSave: (String) -> Unit
) {
    var text by remember { mutableStateOf(memory.content) }

    Dialog(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(20.dp))
                .background(BabyBotSurface)
                .padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            Text("Edit memory", color = BabyBotText, fontSize = 18.sp, fontWeight = FontWeight.Medium)
            MemoryTextField(value = text, onChange = { text = it })

            Row(horizontalArrangement = Arrangement.End, modifier = Modifier.fillMaxWidth()) {
                TextButton(onClick = onDismiss) {
                    Text("Cancel", color = BabyBotSubtext)
                }
                Spacer(Modifier.width(4.dp))
                Button(
                    onClick = { if (text.isNotBlank()) onSave(text) },
                    enabled = text.isNotBlank(),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = BabyBotAccent,
                        contentColor = BabyBotBlack
                    )
                ) {
                    Text("Save")
                }
            }
        }
    }
}

@Composable
private fun MemoryAddDialog(
    onDismiss: () -> Unit,
    onSave: (String, MemoryCategory) -> Unit
) {
    var text by remember { mutableStateOf("") }
    var selectedCategory by remember { mutableStateOf(MemoryCategory.FACT) }

    Dialog(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(20.dp))
                .background(BabyBotSurface)
                .padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            Text("Add memory", color = BabyBotText, fontSize = 18.sp, fontWeight = FontWeight.Medium)
            Text(
                "Tell BabyBot something it should remember forever.",
                color = BabyBotSubtext,
                fontSize = 12.sp
            )
            MemoryTextField(value = text, onChange = { text = it })

            Text("Category", color = BabyBotSubtext, fontSize = 11.sp)
            Row(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                MemoryCategory.values().take(3).forEach { cat ->
                    CategoryChip(
                        category = cat,
                        selected = cat == selectedCategory,
                        onClick = { selectedCategory = cat },
                        modifier = Modifier.weight(1f)
                    )
                }
            }
            Row(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                MemoryCategory.values().drop(3).forEach { cat ->
                    CategoryChip(
                        category = cat,
                        selected = cat == selectedCategory,
                        onClick = { selectedCategory = cat },
                        modifier = Modifier.weight(1f)
                    )
                }
            }

            Row(horizontalArrangement = Arrangement.End, modifier = Modifier.fillMaxWidth()) {
                TextButton(onClick = onDismiss) {
                    Text("Cancel", color = BabyBotSubtext)
                }
                Spacer(Modifier.width(4.dp))
                Button(
                    onClick = { if (text.isNotBlank()) onSave(text, selectedCategory) },
                    enabled = text.isNotBlank(),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = BabyBotAccent,
                        contentColor = BabyBotBlack
                    )
                ) {
                    Text("Remember")
                }
            }
        }
    }
}

@Composable
private fun CategoryChip(
    category: MemoryCategory,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    Row(
        modifier = modifier
            .clip(RoundedCornerShape(8.dp))
            .background(if (selected) BabyBotAccent.copy(alpha = 0.2f) else BabyBotCard)
            .border(
                width = 1.dp,
                color = if (selected) BabyBotAccent else BabyBotBorder,
                shape = RoundedCornerShape(8.dp)
            )
            .clickable(onClick = onClick)
            .padding(horizontal = 8.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(category.emoji, fontSize = 13.sp)
        Spacer(Modifier.width(4.dp))
        Text(
            category.displayName,
            color = if (selected) BabyBotAccent else BabyBotText,
            fontSize = 11.sp
        )
    }
}

@Composable
private fun MemoryTextField(value: String, onChange: (String) -> Unit) {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .background(BabyBotCard)
            .border(1.dp, BabyBotBorder, RoundedCornerShape(10.dp))
            .padding(horizontal = 12.dp, vertical = 12.dp)
    ) {
        BasicTextField(
            value = value,
            onValueChange = {
                onChange(it)
                StateManager.notifyUserActivity()
            },
            modifier = Modifier.fillMaxWidth(),
            textStyle = TextStyle(color = BabyBotText, fontSize = 14.sp),
            cursorBrush = SolidColor(BabyBotAccent),
            maxLines = 4
        )
    }
}
