package com.example.gemini.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.rounded.SkipNext
import androidx.compose.material.icons.rounded.SkipPrevious
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.zIndex
import coil.compose.AsyncImage
import com.example.gemini.data.media.YouTubeMediaSessionManager
import kotlin.math.roundToInt

/**
 * Floating in-app controller for active YouTube playback across Chat, IDE, Browser, and Terminal.
 * Provides instant Play/Pause toggle and Stop/Kill button to terminate background playback and free CPU & RAM.
 */
@Composable
fun FloatingVideoPlayerOverlay(
    modifier: Modifier = Modifier
) {
    val playback by YouTubeMediaSessionManager.playbackState.collectAsState()
    val activeState = playback ?: return
    val context = androidx.compose.ui.platform.LocalContext.current
    val thumbnailRequest = remember(context, activeState.thumbnailUrl) {
        coil.request.ImageRequest.Builder(context)
            .data(activeState.thumbnailUrl)
            .diskCachePolicy(coil.request.CachePolicy.DISABLED)
            .build()
    }

    var isExpanded by remember { mutableStateOf(false) }

    val configuration = LocalConfiguration.current
    val density = LocalDensity.current
    val screenWidthPx = with(density) { configuration.screenWidthDp.dp.toPx() }
    val screenHeightPx = with(density) { configuration.screenHeightDp.dp.toPx() }

    var offsetX by remember { mutableStateOf(screenWidthPx - with(density) { 68.dp.toPx() }) }
    var offsetY by remember { mutableStateOf(screenHeightPx - with(density) { 184.dp.toPx() }) }

    val isDark = com.example.gemini.theme.isAppInDarkTheme()
    val bgColor = com.example.gemini.theme.AppColors.card
    val borderColor = com.example.gemini.theme.AppColors.border
    val contentColor = com.example.gemini.theme.AppColors.onBackground

    Box(
        modifier = modifier
            .fillMaxSize()
            .zIndex(120f)
    ) {
        Box(
            modifier = Modifier
                .offset {
                    val cardWidthPx = with(density) { if (isExpanded) 316.dp.toPx() else 56.dp.toPx() }
                    IntOffset(
                        x = offsetX.roundToInt().coerceIn(16, (screenWidthPx - cardWidthPx).toInt().coerceAtLeast(16)),
                        y = offsetY.roundToInt().coerceIn(48, (screenHeightPx - with(density) { 130.dp.toPx() }).toInt().coerceAtLeast(48))
                    )
                }
                .pointerInput(isExpanded) {
                    detectDragGestures { change, dragAmount ->
                        change.consume()
                        offsetX += dragAmount.x
                        offsetY += dragAmount.y
                    }
                }
        ) {
            if (!isExpanded) {
                // Compact Floating Circle Button — dark fallback so white Play/Pause icon is always crisp
                Surface(
                    onClick = { isExpanded = true },
                    shape = CircleShape,
                    color = Color(0xFF18181B),
                    border = BorderStroke(1.2.dp, Color.White.copy(alpha = 0.25f)),
                    shadowElevation = 6.dp,
                    modifier = Modifier.size(48.dp)
                ) {
                    Box(
                        contentAlignment = Alignment.Center,
                        modifier = Modifier.fillMaxSize()
                    ) {
                        if (!activeState.thumbnailUrl.isNullOrBlank()) {
                            AsyncImage(
                                model = thumbnailRequest,
                                contentDescription = activeState.title,
                                contentScale = ContentScale.Crop,
                                modifier = Modifier
                                    .fillMaxSize()
                                    .clip(CircleShape)
                            )
                            Box(
                                modifier = Modifier
                                    .fillMaxSize()
                                    .background(Color.Black.copy(alpha = 0.42f))
                            )
                        }

                        Icon(
                            imageVector = if (activeState.isPlaying) Icons.Filled.Pause else Icons.Filled.PlayArrow,
                            contentDescription = if (activeState.isPlaying) "Pause" else "Play",
                            tint = Color.White,
                            modifier = Modifier.size(22.dp)
                        )

                        if (activeState.isPlaying) {
                            Box(
                                modifier = Modifier
                                    .align(Alignment.TopEnd)
                                    .padding(4.dp)
                                    .size(7.dp)
                                    .clip(CircleShape)
                                    .background(Color(0xFFEF4444))
                            )
                        }
                    }
                }
            } else {
                // Clean monochrome floating media bar with Previous / -10s / Play-Pause / +10s / Next
                Surface(
                    shape = RoundedCornerShape(18.dp),
                    color = bgColor.copy(alpha = 0.98f),
                    border = BorderStroke(0.6.dp, borderColor),
                    shadowElevation = 8.dp,
                    modifier = Modifier
                        .width(304.dp)
                        .wrapContentHeight()
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp, vertical = 10.dp)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(width = 40.dp, height = 26.dp)
                                    .clip(RoundedCornerShape(6.dp))
                                    .background(Color(0xFF18181B)),
                                contentAlignment = Alignment.Center
                            ) {
                                if (!activeState.thumbnailUrl.isNullOrBlank()) {
                                    AsyncImage(
                                        model = thumbnailRequest,
                                        contentDescription = null,
                                        contentScale = ContentScale.Crop,
                                        modifier = Modifier.fillMaxSize()
                                    )
                                } else {
                                    Icon(
                                        imageVector = Icons.Filled.PlayArrow,
                                        contentDescription = null,
                                        tint = Color.White,
                                        modifier = Modifier.size(15.dp)
                                    )
                                }
                            }

                            Spacer(modifier = Modifier.width(8.dp))

                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = activeState.title,
                                    style = MaterialTheme.typography.labelMedium,
                                    fontWeight = FontWeight.SemiBold,
                                    color = contentColor,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                val posFormatted = formatMs(activeState.positionMs)
                                val durFormatted = formatMs(activeState.durationMs)
                                Text(
                                    text = "$posFormatted / $durFormatted",
                                    fontSize = 11.sp,
                                    color = Color(0xFF71717A)
                                )
                            }

                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(2.dp)
                            ) {
                                IconButton(
                                    onClick = { isExpanded = false },
                                    modifier = Modifier.size(26.dp)
                                ) {
                                    Icon(
                                        imageVector = Icons.Filled.ExpandLess,
                                        contentDescription = "Collapse",
                                        tint = Color(0xFF52525B),
                                        modifier = Modifier.size(17.dp)
                                    )
                                }

                                IconButton(
                                    onClick = {
                                        isExpanded = false
                                        YouTubeMediaSessionManager.release()
                                    },
                                    modifier = Modifier.size(26.dp)
                                ) {
                                    Icon(
                                        imageVector = Icons.Filled.Close,
                                        contentDescription = "Stop & Close",
                                        tint = Color(0xFF52525B),
                                        modifier = Modifier.size(15.dp)
                                    )
                                }
                            }
                        }

                        Spacer(modifier = Modifier.height(8.dp))

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceEvenly,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            IconButton(
                                onClick = { YouTubeMediaSessionManager.previous() },
                                modifier = Modifier.size(32.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.SkipPrevious,
                                    contentDescription = "Previous",
                                    tint = contentColor,
                                    modifier = Modifier.size(22.dp)
                                )
                            }

                            OutlinedButton(
                                onClick = {
                                    val newPos = (activeState.positionMs - 10000L).coerceAtLeast(0L)
                                    YouTubeMediaSessionManager.seekTo(newPos)
                                },
                                shape = RoundedCornerShape(10.dp),
                                border = BorderStroke(0.8.dp, borderColor),
                                colors = ButtonDefaults.outlinedButtonColors(contentColor = contentColor),
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 0.dp),
                                modifier = Modifier.height(28.dp)
                            ) {
                                Text("-10s", fontSize = 11.sp, fontWeight = FontWeight.Medium)
                            }

                            FilledIconButton(
                                onClick = {
                                    if (activeState.isPlaying) {
                                        YouTubeMediaSessionManager.pause()
                                    } else {
                                        YouTubeMediaSessionManager.play()
                                    }
                                },
                                colors = IconButtonDefaults.filledIconButtonColors(
                                    containerColor = contentColor,
                                    contentColor = com.example.gemini.theme.AppColors.background
                                ),
                                modifier = Modifier.size(36.dp)
                            ) {
                                Icon(
                                    imageVector = if (activeState.isPlaying) Icons.Filled.Pause else Icons.Filled.PlayArrow,
                                    contentDescription = if (activeState.isPlaying) "Pause" else "Play",
                                    tint = com.example.gemini.theme.AppColors.background,
                                    modifier = Modifier.size(19.dp)
                                )
                            }

                            OutlinedButton(
                                onClick = {
                                    val newPos = (activeState.positionMs + 10000L).coerceAtMost(activeState.durationMs.coerceAtLeast(0L))
                                    YouTubeMediaSessionManager.seekTo(newPos)
                                },
                                shape = RoundedCornerShape(10.dp),
                                border = BorderStroke(0.8.dp, borderColor),
                                colors = ButtonDefaults.outlinedButtonColors(contentColor = contentColor),
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 0.dp),
                                modifier = Modifier.height(28.dp)
                            ) {
                                Text("+10s", fontSize = 11.sp, fontWeight = FontWeight.Medium)
                            }

                            IconButton(
                                onClick = { YouTubeMediaSessionManager.next() },
                                modifier = Modifier.size(32.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.SkipNext,
                                    contentDescription = "Next",
                                    tint = contentColor,
                                    modifier = Modifier.size(22.dp)
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

private fun formatMs(ms: Long): String {
    if (ms <= 0L) return "0:00"
    val totalSec = ms / 1000
    val minutes = totalSec / 60
    val seconds = totalSec % 60
    return String.format("%d:%02d", minutes, seconds)
}
