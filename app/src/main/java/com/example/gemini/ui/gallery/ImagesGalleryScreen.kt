package com.example.gemini.ui.gallery

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Fullscreen
import androidx.compose.material.icons.outlined.PhotoLibrary
import android.widget.Toast
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import coil.request.ImageRequest
import com.example.gemini.domain.model.ChatMessage
import com.example.gemini.domain.model.ToolType
import com.example.gemini.theme.isAppInDarkTheme
import com.example.gemini.ui.components.FullScreenImageDialog
import com.example.gemini.ui.components.ImageDownloadHelper
import com.example.gemini.ui.components.LocalSnackbarHostState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

private val IMAGE_REGEX = Regex(".*\\.(png|jpe?g|webp|gif)(\\?.*)?$", RegexOption.IGNORE_CASE)
private val MARKDOWN_IMAGE_REGEX = Regex("!\\[(.*?)\\]\\((.*?)\\)")

data class GalleryItem(
    val id: String,
    val uri: String,
    val title: String,
    val timestamp: Long = System.currentTimeMillis()
)

@Composable
fun ImagesGalleryScreen(
    messages: List<ChatMessage> = emptyList(),
    onBack: () -> Unit
) {
    BackHandler(onBack = onBack)
    val context = LocalContext.current
    val isDark = isAppInDarkTheme()
    val bgColor = MaterialTheme.colorScheme.background
    val topBarBg = if (isDark) Color(0xFF1C1C1E) else Color.White
    val textColor = if (isDark) Color(0xFFEDEDED) else Color(0xFF1A1A1A)
    val descColor = if (isDark) Color(0xFFA1A1AA) else Color(0xFF8A8A8E)
    val cardBg = if (isDark) Color(0xFF27272A) else Color.White

    var galleryItems by remember { mutableStateOf<List<GalleryItem>>(emptyList()) }
    var isLoading by remember { mutableStateOf(true) }
    var fullScreenItem by remember { mutableStateOf<GalleryItem?>(null) }
    var itemToDelete by remember { mutableStateOf<GalleryItem?>(null) }

    val coroutineScope = rememberCoroutineScope()
    val snackbarHostState = LocalSnackbarHostState.current

    // Key off lightweight structural signature so streaming text tokens never flicker the spinner.
    val messagesRefreshKey = remember(messages) {
        Triple(messages.size, messages.lastOrNull()?.id, messages.sumOf { it.toolCalls.size })
    }

    LaunchedEffect(messagesRefreshKey) {
        if (galleryItems.isEmpty()) isLoading = true
        val items = withContext(Dispatchers.IO) {
            val list = mutableListOf<GalleryItem>()
            val seenKeys = mutableSetOf<String>()

            fun addItem(uri: String, title: String, timestamp: Long) {
                val clean = uri.trim()
                if (!ImageGalleryDeduplicator.isSupportedImageUri(clean)) return

                var fileSize = -1L
                val canonicalUri = if (clean.startsWith("file://") || clean.startsWith("/")) {
                    val filePath = clean.removePrefix("file://").substringBefore('?')
                    val file = File(filePath)
                    if (!file.exists() || !file.isFile || file.length() <= 0L) return
                    fileSize = file.length()
                    "file://${file.canonicalPath}"
                } else {
                    clean
                }

                val key = ImageGalleryDeduplicator.dedupeKey(canonicalUri, fileSize)
                if (!seenKeys.add(key)) return

                val cleanTitle = ImageGalleryDeduplicator.cleanTitle(title, canonicalUri)
                list.add(
                    GalleryItem(
                        id = "img_${key.hashCode()}_${list.size}",
                        uri = canonicalUri,
                        title = cleanTitle,
                        timestamp = timestamp
                    )
                )
            }

            // 0. Dedicated persistent AI-generated image folders first (fastest, highest metadata quality)
            val auraCreationFolders = listOf(
                File(context.filesDir, "generated_images"),
                File("/sdcard/Pictures/AURA_Vision"),
                File("/sdcard/DCIM/AURA_AI_Chats"),
                File("/sdcard/Download/Aura AI"),
                File("/sdcard/Download/AntiGem"),
                File(context.filesDir, "images"),
                File(context.cacheDir, "images"),
                File(context.filesDir, "home/.gemini/antigravity/brain"),
                File(context.filesDir, "home/.gemini/antigravity-cli/brain")
            )

            auraCreationFolders.forEach { folder ->
                if (folder.exists() && folder.isDirectory) {
                    val files = if (folder.name == "brain") {
                        // Only scan direct artifact images under brain/<convId>/ — never scratch/, .system_generated/, or extracted video frames.
                        folder.listFiles()
                            ?.filter { it.isDirectory && !it.name.startsWith(".") }
                            ?.flatMap { convDir ->
                                convDir.listFiles()?.filter {
                                    it.isFile && it.name.matches(IMAGE_REGEX) &&
                                        !ImageGalleryDeduplicator.isExcludedSource(it.absolutePath)
                                }.orEmpty()
                            }.orEmpty()
                    } else {
                        folder.listFiles()?.filter {
                            it.isFile && it.name.matches(IMAGE_REGEX) &&
                                !ImageGalleryDeduplicator.isExcludedSource(it.absolutePath)
                        } ?: emptyList()
                    }
                    files.forEach { f ->
                        addItem("file://${f.absolutePath}", f.nameWithoutExtension, f.lastModified())
                    }
                }
            }

            // 1. In-RAM Image Cache (HubMediaResolver) - both data URIs and resolved local file URIs
            com.example.gemini.data.remote.HubMediaResolver.getAllCachedImages().forEach { (k, v) ->
                if (v.isNotBlank() && !ImageGalleryDeduplicator.isExcludedSource(k) && !ImageGalleryDeduplicator.isExcludedSource(v)) {
                    val title = ImageGalleryDeduplicator.cleanTitle("", k)
                    addItem(v, title, System.currentTimeMillis())
                }
            }

            // 2. Scan active chat + ALL historical assistant messages from ChatDatabase
            val dbMessages = runCatching {
                com.example.gemini.data.database.ChatDatabase.getInstance(context).getAllAssistantImageMessages()
            }.getOrDefault(emptyList())
            val combinedAssistantMsgs = (messages + dbMessages)
                .filter { it.role != com.example.gemini.domain.model.MessageRole.USER }
                .distinctBy { it.id }

            combinedAssistantMsgs.forEach { msg ->
                val time = msg.createdAt
                msg.toolCalls.forEach { tc ->
                    val out = tc.output.trim()
                    val isImageGenTool = tc.toolType == ToolType.GENERATE_IMAGE ||
                        tc.name.contains("generate_image", ignoreCase = true) ||
                        tc.name.contains("image_gen", ignoreCase = true) ||
                        tc.name.contains("create_image", ignoreCase = true)
                    if (out.startsWith("data:image/")) {
                        addItem(out, tc.command.ifBlank { "Generated image" }, time)
                    } else if (isImageGenTool) {
                        Regex("(/[^\\s\"'<>]+?\\.(png|jpe?g|webp|gif))", RegexOption.IGNORE_CASE).findAll(out).forEach { m ->
                            val p = m.groupValues[1]
                            addItem("file://$p", tc.command.ifBlank { File(p).nameWithoutExtension }, time)
                        }
                    }
                }
                MARKDOWN_IMAGE_REGEX.findAll(msg.content).forEach { match ->
                    val alt = match.groupValues.getOrNull(1) ?: "Generated image"
                    val rawUrl = match.groupValues.getOrNull(2)?.trim().orEmpty()
                    if (rawUrl.isNotBlank() && !ImageGalleryDeduplicator.isExcludedSource(rawUrl)) {
                        val resolvedSync = com.example.gemini.data.remote.HubMediaResolver.getResolvedUriSync(context, rawUrl)
                        val candidateUri = resolvedSync.ifBlank { rawUrl }
                        val cleanUrl = if (candidateUri.startsWith("/") && !candidateUri.startsWith("file://")) "file://$candidateUri" else candidateUri
                        addItem(cleanUrl, alt, time)
                    }
                }
            }

            // Sort by most recent first
            list.sortedByDescending { it.timestamp }
        }

        galleryItems = items
        isLoading = false
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(bgColor)
            .statusBarsPadding()
            .navigationBarsPadding()
    ) {
        // Top Header
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 12.dp),
            contentAlignment = Alignment.Center
        ) {
            Surface(
                onClick = onBack,
                shape = CircleShape,
                color = topBarBg,
                shadowElevation = 2.dp,
                modifier = Modifier
                    .size(44.dp)
                    .align(Alignment.CenterStart)
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Outlined.ArrowBack,
                        contentDescription = "Back",
                        tint = textColor,
                        modifier = Modifier.size(20.dp)
                    )
                }
            }

            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Text(
                    text = "Images",
                    fontSize = 18.sp,
                    fontWeight = FontWeight.Medium,
                    color = textColor,
                    textAlign = TextAlign.Center
                )
                if (galleryItems.isNotEmpty()) {
                    Text(
                        text = "${galleryItems.size} ${if (galleryItems.size == 1) "image" else "images"}",
                        fontSize = 12.sp,
                        color = descColor
                    )
                }
            }
        }

        if (isLoading) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(32.dp),
                contentAlignment = Alignment.Center
            ) {
                CircularProgressIndicator(
                    strokeWidth = 2.dp,
                    color = Color(0xFF2F6FED)
                )
            }
        } else if (galleryItems.isEmpty()) {
            // Empty State
            Spacer(modifier = Modifier.weight(0.35f))
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 32.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Box(
                    modifier = Modifier
                        .size(72.dp)
                        .clip(CircleShape)
                        .background(if (isDark) Color(0xFF27272A) else Color(0xFFE5E5EA)),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = Icons.Outlined.PhotoLibrary,
                        contentDescription = null,
                        tint = descColor,
                        modifier = Modifier.size(36.dp)
                    )
                }

                Spacer(modifier = Modifier.height(20.dp))

                Text(
                    text = "No images yet",
                    fontSize = 20.sp,
                    fontWeight = FontWeight.Medium,
                    color = textColor,
                    textAlign = TextAlign.Center
                )

                Spacer(modifier = Modifier.height(8.dp))

                Text(
                    text = "Images generated by Aura during your chats or saved to your device will appear here.",
                    fontSize = 14.5.sp,
                    color = descColor,
                    textAlign = TextAlign.Center,
                    lineHeight = 20.sp
                )
            }
            Spacer(modifier = Modifier.weight(0.65f))
        } else {
            // 2-Column Responsive Image Grid
            LazyVerticalGrid(
                columns = GridCells.Fixed(2),
                contentPadding = PaddingValues(horizontal = 14.dp, vertical = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
                modifier = Modifier.fillMaxSize()
            ) {
                items(galleryItems, key = { it.id }) { item ->
                    GalleryCard(
                        item = item,
                        cardBg = cardBg,
                        textColor = textColor,
                        onClick = { fullScreenItem = item },
                        onDownload = {
                            ImageDownloadHelper.downloadImage(
                                context = context,
                                imageSource = item.uri,
                                title = item.title,
                                coroutineScope = coroutineScope,
                                snackbarHostState = snackbarHostState
                            )
                        },
                        onDelete = { itemToDelete = item }
                    )
                }
            }
        }
    }

    if (itemToDelete != null) {
        val target = itemToDelete!!
        AlertDialog(
            onDismissRequest = { itemToDelete = null },
            title = {
                Text(
                    text = "Delete Image",
                    fontWeight = FontWeight.SemiBold,
                    fontSize = 18.sp,
                    color = textColor
                )
            },
            text = {
                Text(
                    text = "Are you sure you want to delete \"${target.title}\"?",
                    fontSize = 14.sp,
                    color = descColor
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        val path = target.uri.removePrefix("file://").substringBefore('?')
                        val file = File(path)
                        if (file.exists() && file.isFile) {
                            file.delete()
                        }
                        com.example.gemini.data.remote.HubMediaResolver.removeCachedImage(target.uri)
                        galleryItems = galleryItems.filter { it.id != target.id }
                        Toast.makeText(context, "Image deleted", Toast.LENGTH_SHORT).show()
                        itemToDelete = null
                        if (fullScreenItem?.id == target.id) fullScreenItem = null
                    }
                ) {
                    Text("Delete", color = Color(0xFFDC2626), fontWeight = FontWeight.SemiBold)
                }
            },
            dismissButton = {
                TextButton(onClick = { itemToDelete = null }) {
                    Text("Cancel", color = textColor)
                }
            },
            containerColor = cardBg,
            shape = RoundedCornerShape(20.dp)
        )
    }

    if (fullScreenItem != null) {
        FullScreenImageDialog(
            imageUrl = fullScreenItem!!.uri,
            title = fullScreenItem!!.title,
            onDismiss = { fullScreenItem = null }
        )
    }
}

@Composable
private fun GalleryCard(
    item: GalleryItem,
    cardBg: Color,
    textColor: Color,
    onClick: () -> Unit,
    onDownload: () -> Unit,
    onDelete: () -> Unit
) {
    val context = LocalContext.current
    Surface(
        shape = RoundedCornerShape(18.dp),
        color = cardBg,
        shadowElevation = 2.dp,
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(18.dp))
            .clickable { onClick() }
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .aspectRatio(1f)
                    .background(Color(0xFFE5E5EA)),
                contentAlignment = Alignment.Center
            ) {
                AsyncImage(
                    model = ImageRequest.Builder(context)
                        .data(if (item.uri.startsWith("file://") || item.uri.startsWith("http") || item.uri.startsWith("data:")) item.uri else "file://${item.uri}")
                        .crossfade(true)
                        .build(),
                    contentDescription = item.title,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize()
                )

                // Bottom Gradient Scrim for subtle title readability
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(
                            Brush.verticalGradient(
                                colors = listOf(Color.Transparent, Color.Black.copy(alpha = 0.55f)),
                                startY = 120f
                            )
                        )
                )

                // Delete icon overlay (top left)
                IconButton(
                    onClick = onDelete,
                    modifier = Modifier
                        .align(Alignment.TopStart)
                        .padding(8.dp)
                        .size(32.dp)
                        .clip(CircleShape)
                        .background(Color.White.copy(alpha = 0.22f))
                ) {
                    Icon(
                        imageVector = Icons.Default.Delete,
                        contentDescription = "Delete",
                        tint = Color.White,
                        modifier = Modifier.size(16.dp)
                    )
                }

                // Quick Fullscreen Icon overlay (top right)
                IconButton(
                    onClick = onClick,
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .padding(8.dp)
                        .size(32.dp)
                        .clip(CircleShape)
                        .background(Color.White.copy(alpha = 0.22f))
                ) {
                    Icon(
                        imageVector = Icons.Default.Fullscreen,
                        contentDescription = "Expand",
                        tint = Color.White,
                        modifier = Modifier.size(16.dp)
                    )
                }

                // Download icon overlay (bottom right)
                IconButton(
                    onClick = onDownload,
                    modifier = Modifier
                        .align(Alignment.BottomEnd)
                        .padding(8.dp)
                        .size(32.dp)
                        .clip(CircleShape)
                        .background(Color.White.copy(alpha = 0.22f))
                ) {
                    Icon(
                        imageVector = Icons.Default.Download,
                        contentDescription = "Download",
                        tint = Color.White,
                        modifier = Modifier.size(16.dp)
                    )
                }

                // Title label (bottom left)
                Text(
                    text = item.title,
                    fontSize = 11.5.sp,
                    fontWeight = FontWeight.Medium,
                    color = Color.White,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier
                        .align(Alignment.BottomStart)
                        .padding(start = 10.dp, bottom = 10.dp, end = 44.dp)
                )
            }
        }
    }
}
