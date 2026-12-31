package com.example.gemini.ui.contacts

import android.widget.Toast
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import com.example.gemini.data.automation.AuraContactsManager
import com.example.gemini.data.automation.TelegramMessenger
import com.example.gemini.data.automation.WhatsAppMessenger
import com.example.gemini.theme.AppColors

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ContactsScreen(
    onBack: () -> Unit
) {
    val context = LocalContext.current
    LaunchedEffect(Unit) {
        AuraContactsManager.init(context)
    }

    val contactsList by AuraContactsManager.contacts.collectAsState()
    var searchQuery by remember { mutableStateOf("") }
    var showAddDialog by remember { mutableStateOf(false) }
    var editingContact by remember { mutableStateOf<AuraContactsManager.ContactItem?>(null) }

    val filteredContacts = remember(contactsList, searchQuery) {
        if (searchQuery.isBlank()) contactsList
        else {
            val q = searchQuery.trim().lowercase()
            contactsList.filter {
                it.name.lowercase().contains(q) ||
                    it.number.contains(q) ||
                    it.aliases.any { a -> a.lowercase().contains(q) }
            }
        }
    }

    val cardBg = MaterialTheme.colorScheme.surface
    val cardBorder = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))

    Box(modifier = Modifier.fillMaxSize()) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 16.dp)
        ) {
            Spacer(modifier = Modifier.height(10.dp))

            // Slim single-line Search Bar
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(42.dp)
                    .clip(RoundedCornerShape(12.dp))
                    .background(MaterialTheme.colorScheme.surface)
                    .border(
                        BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                        RoundedCornerShape(12.dp)
                    )
                    .padding(horizontal = 12.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(
                    Icons.Outlined.Search,
                    contentDescription = null,
                    tint = Color(0xFF9E9E9E),
                    modifier = Modifier.size(18.dp)
                )
                Spacer(modifier = Modifier.width(8.dp))
                Box(
                    modifier = Modifier.weight(1f),
                    contentAlignment = Alignment.CenterStart
                ) {
                    if (searchQuery.isEmpty()) {
                        Text(
                            text = "Search by name, number or nickname…",
                            fontSize = 13.5.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1
                        )
                    }
                    BasicTextField(
                        value = searchQuery,
                        onValueChange = { searchQuery = it },
                        singleLine = true,
                        textStyle = TextStyle(
                            color = MaterialTheme.colorScheme.onSurface,
                            fontSize = 13.5.sp
                        ),
                        cursorBrush = SolidColor(Color(0xFF111111)),
                        modifier = Modifier.fillMaxWidth()
                    )
                }
                if (searchQuery.isNotEmpty()) {
                    IconButton(
                        onClick = { searchQuery = "" },
                        modifier = Modifier.size(28.dp)
                    ) {
                        Icon(
                            Icons.Outlined.Close,
                            contentDescription = "Clear",
                            modifier = Modifier.size(16.dp)
                        )
                    }
                }
            }

            Spacer(modifier = Modifier.height(12.dp))

            if (filteredContacts.isEmpty()) {
                Box(
                    modifier = Modifier.fillMaxSize(),
                    contentAlignment = Alignment.Center
                ) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Icon(
                            Icons.Outlined.Contacts,
                            contentDescription = null,
                            modifier = Modifier.size(56.dp),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f)
                        )
                        Spacer(modifier = Modifier.height(12.dp))
                        Text(
                            text = if (searchQuery.isNotBlank()) "No contacts found" else "No custom contacts yet",
                            fontSize = 16.sp,
                            fontWeight = FontWeight.Medium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Spacer(modifier = Modifier.height(4.dp))
                        Text(
                            text = "Add contacts with nicknames like 'Bhai' or 'Papa' for voice calls",
                            fontSize = 13.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f)
                        )
                    }
                }
            } else {
                LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                    contentPadding = PaddingValues(bottom = 80.dp)
                ) {
                    items(filteredContacts, key = { it.id }) { contact ->
                        Surface(
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(18.dp),
                            color = Color.White,
                            border = BorderStroke(0.6.dp, Color(0x12000000)),
                            shadowElevation = 2.dp
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(14.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                // Monochrome Avatar with initial
                                Box(
                                    modifier = Modifier
                                        .size(40.dp)
                                        .clip(CircleShape)
                                        .background(com.example.gemini.theme.AppColors.fill),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Text(
                                        text = contact.name.take(1).uppercase(),
                                        fontSize = 16.sp,
                                        fontWeight = FontWeight.Bold,
                                        color = com.example.gemini.theme.AppColors.onBackground
                                    )
                                }

                                Spacer(modifier = Modifier.width(12.dp))

                                // Contact Details
                                Column(modifier = Modifier.weight(1f)) {
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                                    ) {
                                        Text(
                                            text = contact.name,
                                            fontSize = 15.sp,
                                            fontWeight = FontWeight.SemiBold,
                                            color = com.example.gemini.theme.AppColors.onBackground
                                        )
                                        if (contact.autoReplyEnabled) {
                                            Surface(
                                                shape = RoundedCornerShape(6.dp),
                                                color = com.example.gemini.theme.AppColors.fill
                                            ) {
                                                Text(
                                                    text = "Auto-Reply",
                                                    fontSize = 10.sp,
                                                    fontWeight = FontWeight.SemiBold,
                                                    color = com.example.gemini.theme.AppColors.onBackground,
                                                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                                                )
                                            }
                                        }
                                    }
                                    Text(
                                        text = contact.number,
                                        fontSize = 13.sp,
                                        color = com.example.gemini.theme.AppColors.textSecondary
                                    )

                                    Spacer(modifier = Modifier.height(5.dp))
                                    Row(
                                        horizontalArrangement = Arrangement.spacedBy(5.dp),
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        if (contact.isWhatsApp) {
                                            Surface(
                                                shape = RoundedCornerShape(6.dp),
                                                color = com.example.gemini.theme.AppColors.fill,
                                                modifier = Modifier.clickable {
                                                    val res = WhatsAppMessenger.openChat(context, contact.number)
                                                    if (res is WhatsAppMessenger.SendResult.Error) {
                                                        Toast.makeText(context, res.reason, Toast.LENGTH_SHORT).show()
                                                    }
                                                }
                                            ) {
                                                Text(
                                                    text = "WA",
                                                    fontSize = 10.sp,
                                                    fontWeight = FontWeight.SemiBold,
                                                    color = com.example.gemini.theme.AppColors.onBackground,
                                                    modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp)
                                                )
                                            }
                                        }
                                        if (contact.isTelegram) {
                                            Surface(
                                                shape = RoundedCornerShape(6.dp),
                                                color = com.example.gemini.theme.AppColors.fill,
                                                modifier = Modifier.clickable {
                                                    val res = TelegramMessenger.openChat(context, contact.number)
                                                    if (res is TelegramMessenger.OpenResult.Error) {
                                                        Toast.makeText(context, res.reason, Toast.LENGTH_SHORT).show()
                                                    }
                                                }
                                            ) {
                                                Text(
                                                    text = "TG",
                                                    fontSize = 10.sp,
                                                    fontWeight = FontWeight.SemiBold,
                                                    color = com.example.gemini.theme.AppColors.onBackground,
                                                    modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp)
                                                )
                                            }
                                        }
                                        contact.aliases.forEach { alias ->
                                            Surface(
                                                shape = RoundedCornerShape(6.dp),
                                                color = com.example.gemini.theme.AppColors.fill
                                            ) {
                                                Text(
                                                    text = alias,
                                                    fontSize = 11.sp,
                                                    fontWeight = FontWeight.Medium,
                                                    color = com.example.gemini.theme.AppColors.textSecondary,
                                                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                                                )
                                            }
                                        }
                                    }
                                }

                                // Actions
                                Row {
                                    IconButton(
                                        onClick = {
                                            editingContact = contact
                                            showAddDialog = true
                                        }
                                    ) {
                                        Icon(
                                            Icons.Outlined.Edit,
                                            contentDescription = "Edit",
                                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                            modifier = Modifier.size(20.dp)
                                        )
                                    }
                                    IconButton(
                                        onClick = {
                                            AuraContactsManager.deleteContact(contact.id)
                                            Toast.makeText(context, "Deleted ${contact.name}", Toast.LENGTH_SHORT).show()
                                        }
                                    ) {
                                        Icon(
                                            Icons.Outlined.DeleteOutline,
                                            contentDescription = "Delete",
                                            tint = MaterialTheme.colorScheme.error,
                                            modifier = Modifier.size(20.dp)
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }

        FloatingActionButton(
            onClick = {
                editingContact = null
                showAddDialog = true
            },
            containerColor = AppColors.accentTeal,
            contentColor = Color.White,
            shape = CircleShape,
            modifier = Modifier
                .align(Alignment.BottomEnd)
                .padding(16.dp)
        ) {
            Icon(Icons.Outlined.Add, contentDescription = "Add Contact")
        }
    }

    if (showAddDialog) {
        ContactEditDialog(
            initial = editingContact,
            onDismiss = { showAddDialog = false },
            onSave = { name, number, aliases, isWhatsApp, isPhone, isTelegram, autoReplyEnabled ->
                if (editingContact == null) {
                    AuraContactsManager.addContact(name, number, aliases, isWhatsApp, isPhone, autoReplyEnabled, isTelegram)
                    Toast.makeText(context, "Added $name", Toast.LENGTH_SHORT).show()
                } else {
                    AuraContactsManager.updateContact(editingContact!!.id, name, number, aliases, isWhatsApp, isPhone, autoReplyEnabled, isTelegram)
                    Toast.makeText(context, "Updated $name", Toast.LENGTH_SHORT).show()
                }
                showAddDialog = false
            }
        )
    }
}

@Composable
private fun ContactEditDialog(
    initial: AuraContactsManager.ContactItem?,
    onDismiss: () -> Unit,
    onSave: (name: String, number: String, aliases: List<String>, isWhatsApp: Boolean, isPhone: Boolean, isTelegram: Boolean, autoReplyEnabled: Boolean) -> Unit
) {
    var name by remember { mutableStateOf(initial?.name ?: "") }
    var number by remember { mutableStateOf(initial?.number ?: "") }
    var aliasesText by remember { mutableStateOf(initial?.aliases?.joinToString(", ") ?: "") }
    var isWhatsApp by remember { mutableStateOf(initial?.isWhatsApp ?: true) }
    var isPhone by remember { mutableStateOf(initial?.isPhone ?: true) }
    var isTelegram by remember { mutableStateOf(initial?.isTelegram ?: true) }
    var autoReplyEnabled by remember { mutableStateOf(initial?.autoReplyEnabled ?: false) }

    DisposableEffect(Unit) {
        com.example.gemini.data.live.ChatContextBridge.setModalDialogActive(true)
        onDispose {
            com.example.gemini.data.live.ChatContextBridge.setModalDialogActive(false)
        }
    }

    Dialog(onDismissRequest = onDismiss) {
        Surface(
            shape = RoundedCornerShape(22.dp),
            color = com.example.gemini.theme.AppColors.card,
            shadowElevation = if (com.example.gemini.theme.isAppInDarkTheme()) 0.dp else 6.dp,
            border = BorderStroke(0.8.dp, com.example.gemini.theme.AppColors.border),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(18.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Text(
                    text = if (initial == null) "Add Contact" else "Edit Contact",
                    fontSize = 17.sp,
                    fontWeight = FontWeight.Bold,
                    color = com.example.gemini.theme.AppColors.onBackground
                )

                val fieldColors = OutlinedTextFieldDefaults.colors(
                    focusedBorderColor = com.example.gemini.theme.AppColors.onBackground,
                    unfocusedBorderColor = com.example.gemini.theme.AppColors.border,
                    focusedLabelColor = com.example.gemini.theme.AppColors.onBackground,
                    cursorColor = com.example.gemini.theme.AppColors.onBackground
                )

                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text("Name", fontSize = 12.sp) },
                    singleLine = true,
                    shape = RoundedCornerShape(12.dp),
                    colors = fieldColors,
                    textStyle = TextStyle(fontSize = 13.5.sp),
                    modifier = Modifier.fillMaxWidth()
                )

                OutlinedTextField(
                    value = number,
                    onValueChange = { number = it },
                    label = { Text("Phone number", fontSize = 12.sp) },
                    singleLine = true,
                    shape = RoundedCornerShape(12.dp),
                    colors = fieldColors,
                    textStyle = TextStyle(fontSize = 13.5.sp),
                    modifier = Modifier.fillMaxWidth()
                )

                OutlinedTextField(
                    value = aliasesText,
                    onValueChange = { aliasesText = it },
                    label = { Text("Nicknames (comma-separated)", fontSize = 12.sp) },
                    singleLine = true,
                    shape = RoundedCornerShape(12.dp),
                    colors = fieldColors,
                    textStyle = TextStyle(fontSize = 13.5.sp),
                    modifier = Modifier.fillMaxWidth()
                )

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Checkbox(
                        checked = isWhatsApp,
                        onCheckedChange = { isWhatsApp = it },
                        colors = CheckboxDefaults.colors(checkedColor = com.example.gemini.theme.AppColors.onBackground)
                    )
                    Text("WhatsApp", fontSize = 13.sp, color = com.example.gemini.theme.AppColors.onBackground)

                    Spacer(modifier = Modifier.width(12.dp))

                    Checkbox(
                        checked = isPhone,
                        onCheckedChange = { isPhone = it },
                        colors = CheckboxDefaults.colors(checkedColor = com.example.gemini.theme.AppColors.onBackground)
                    )
                    Text("Direct call", fontSize = 13.sp, color = com.example.gemini.theme.AppColors.onBackground)
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Checkbox(
                        checked = isTelegram,
                        onCheckedChange = { isTelegram = it },
                        colors = CheckboxDefaults.colors(checkedColor = com.example.gemini.theme.AppColors.onBackground)
                    )
                    Text("Telegram direct link", fontSize = 13.sp, color = com.example.gemini.theme.AppColors.onBackground)
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Checkbox(
                        checked = autoReplyEnabled,
                        onCheckedChange = { autoReplyEnabled = it },
                        enabled = isWhatsApp,
                        colors = CheckboxDefaults.colors(checkedColor = com.example.gemini.theme.AppColors.onBackground)
                    )
                    Text("Direct WhatsApp auto-reply", fontSize = 13.sp, color = com.example.gemini.theme.AppColors.onBackground)
                }

                Row(
                    modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
                    horizontalArrangement = Arrangement.End
                ) {
                    TextButton(onClick = onDismiss) {
                        Text("Cancel", color = Color(0xFF52525B))
                    }
                    Spacer(modifier = Modifier.width(8.dp))
                    Button(
                        onClick = {
                            if (name.isBlank() || number.isBlank()) return@Button
                            val aliasesList = aliasesText.split(",").map { it.trim() }.filter { it.isNotEmpty() }
                            onSave(name, number, aliasesList, isWhatsApp, isPhone, isTelegram, autoReplyEnabled)
                        },
                        colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF111111), contentColor = Color.White),
                        shape = RoundedCornerShape(12.dp),
                        enabled = name.isNotBlank() && number.isNotBlank()
                    ) {
                        Text("Save", color = Color.White)
                    }
                }
            }
        }
    }
}
