package com.example.gemini.ui.components

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.Settings
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.outlined.Folder
import androidx.compose.material.icons.outlined.Mic
import androidx.compose.material.icons.outlined.Notifications
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.app.ActivityCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.example.gemini.R
import com.example.gemini.theme.OnboardingPalette
import com.example.gemini.theme.isAppInDarkTheme
import com.example.gemini.theme.onboardingPalette
import com.example.gemini.ui.onboarding.AutoShrinkSingleLineText

object PermissionUtils {

    fun hasNotificationPermission(context: Context): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
        } else {
            NotificationManagerCompat.from(context).areNotificationsEnabled()
        }
    }

    fun hasStoragePermission(context: Context): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Environment.isExternalStorageManager()
        } else {
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.READ_EXTERNAL_STORAGE
            ) == PackageManager.PERMISSION_GRANTED
        }
    }

    fun hasAudioPermission(context: Context): Boolean {
        return ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
    }
}

@Composable
fun AppPermissionsDialog(
    onDismissOrCompleted: () -> Unit,
    showBackdrop: Boolean = true,
    isDark: Boolean = isAppInDarkTheme()
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val activity = context as? Activity
    val palette = onboardingPalette(isDark)

    var hasNotification by remember { mutableStateOf(PermissionUtils.hasNotificationPermission(context)) }
    var hasStorage by remember { mutableStateOf(PermissionUtils.hasStoragePermission(context)) }
    var hasAudio by remember { mutableStateOf(PermissionUtils.hasAudioPermission(context)) }

    var audioLaunchTimestampMs by remember { mutableLongStateOf(0L) }
    var audioRationaleBeforeLaunch by remember { mutableStateOf(false) }

    BackHandler(enabled = hasNotification) {
        onDismissOrCompleted()
    }

    // Re-check permissions when returning from system settings
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                hasNotification = PermissionUtils.hasNotificationPermission(context)
                hasStorage = PermissionUtils.hasStoragePermission(context)
                hasAudio = PermissionUtils.hasAudioPermission(context)
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
        }
    }

    fun openAppDetailsSettings() {
        try {
            val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                data = Uri.parse("package:${context.packageName}")
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
        } catch (_: Exception) {}
    }

    // Permission launchers (unchanged permission/settings flow)
    val notificationLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { granted ->
        hasNotification = granted || PermissionUtils.hasNotificationPermission(context)
        if (!granted && !PermissionUtils.hasNotificationPermission(context)) {
            try {
                val intent = Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).apply {
                    putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                context.startActivity(intent)
            } catch (_: Exception) {
                openAppDetailsSettings()
            }
        }
    }

    val audioLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { granted ->
        val nowGranted = granted || PermissionUtils.hasAudioPermission(context)
        hasAudio = nowGranted
        if (!nowGranted && activity != null) {
            val elapsedMs = System.currentTimeMillis() - audioLaunchTimestampMs
            val rationaleAfter = ActivityCompat.shouldShowRequestPermissionRationale(
                activity,
                Manifest.permission.RECORD_AUDIO
            )
            // If Android dismissed the request immediately with no rationale, the permission is permanently denied
            if (elapsedMs < 350L && !audioRationaleBeforeLaunch && !rationaleAfter) {
                openAppDetailsSettings()
            }
        }
    }

    val storageLegacyLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestMultiplePermissions()
    ) {
        hasStorage = PermissionUtils.hasStoragePermission(context)
    }

    fun requestStorage() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            try {
                val intent = Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION).apply {
                    data = Uri.parse("package:${context.packageName}")
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                context.startActivity(intent)
            } catch (_: Exception) {
                try {
                    val intent = Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION).apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    context.startActivity(intent)
                } catch (_: Exception) {}
            }
        } else {
            storageLegacyLauncher.launch(
                arrayOf(
                    Manifest.permission.READ_EXTERNAL_STORAGE,
                    Manifest.permission.WRITE_EXTERNAL_STORAGE
                )
            )
        }
    }

    val allowedCount = listOf(hasNotification, hasStorage, hasAudio).count { it }
    val fontScale = LocalDensity.current.fontScale

    Box(
        modifier = Modifier
            .fillMaxSize()
            .then(if (showBackdrop) Modifier.background(palette.surface) else Modifier)
    ) {
        if (showBackdrop) {
            AuraBackdrop(isDark = isDark)
        }

        BoxWithConstraints(
            modifier = Modifier
                .fillMaxSize()
                .statusBarsPadding()
                .navigationBarsPadding()
        ) {
            val minViewportHeight = maxHeight
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .heightIn(min = minViewportHeight)
                    .padding(start = 22.dp, end = 22.dp, top = 28.dp, bottom = 20.dp)
            ) {
                // Header block
                Text(
                    text = stringResource(R.string.perm_eyebrow),
                    fontSize = 14.sp,
                    fontWeight = FontWeight.Normal,
                    color = palette.textSecondary
                )
                Spacer(modifier = Modifier.height(6.dp))
                AutoShrinkSingleLineText(
                    text = stringResource(R.string.perm_title),
                    color = palette.textPrimary,
                    maxFontSize = 30.sp,
                    minFontSize = 26.sp,
                    fontWeight = FontWeight.Medium,
                    lineHeightMultiplier = 1.15f,
                    modifier = Modifier.fillMaxWidth()
                )
                Spacer(modifier = Modifier.height(12.dp))
                Text(
                    text = stringResource(R.string.perm_subtitle),
                    fontSize = 14.sp,
                    lineHeight = 21.sp,
                    fontWeight = FontWeight.Normal,
                    color = palette.textSecondary,
                    maxLines = if (fontScale > 1.15f) 3 else 2,
                    overflow = TextOverflow.Ellipsis
                )

                Spacer(modifier = Modifier.height(40.dp))

                // Permissions section header & counter
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = stringResource(R.string.perm_section_label),
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Medium,
                        letterSpacing = 0.4.sp,
                        color = palette.textMuted,
                        modifier = Modifier.weight(1f)
                    )
                    Text(
                        text = stringResource(R.string.perm_counter_format, allowedCount),
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Normal,
                        color = palette.textSecondary
                    )
                }

                Spacer(modifier = Modifier.height(8.dp))

                // Three-segment animated progress bar (Notifications, Files, Microphone)
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    ProgressSegment(granted = hasNotification, palette = palette, modifier = Modifier.weight(1f))
                    ProgressSegment(granted = hasStorage, palette = palette, modifier = Modifier.weight(1f))
                    ProgressSegment(granted = hasAudio, palette = palette, modifier = Modifier.weight(1f))
                }

                Spacer(modifier = Modifier.height(18.dp))

                // Grouped permissions card
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(16.dp),
                    color = palette.surface,
                    border = BorderStroke(0.5.dp, palette.borderStrong)
                ) {
                    Column {
                        PermissionRow(
                            icon = Icons.Outlined.Notifications,
                            title = stringResource(R.string.perm_notifications_title),
                            description = stringResource(R.string.perm_notifications_desc),
                            isGranted = hasNotification,
                            emphasizeAllow = true,
                            palette = palette,
                            allowContentDescription = stringResource(R.string.perm_cd_allow_notifications),
                            allowedContentDescription = stringResource(R.string.perm_cd_notifications_allowed),
                            onAllow = {
                                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                                    notificationLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                                } else {
                                    hasNotification = PermissionUtils.hasNotificationPermission(context)
                                    if (!hasNotification) openAppDetailsSettings()
                                }
                            }
                        )
                        HorizontalDivider(thickness = 0.5.dp, color = palette.divider)
                        PermissionRow(
                            icon = Icons.Outlined.Folder,
                            title = stringResource(R.string.perm_files_title),
                            description = stringResource(R.string.perm_files_desc),
                            isGranted = hasStorage,
                            emphasizeAllow = false,
                            palette = palette,
                            allowContentDescription = stringResource(R.string.perm_cd_allow_files),
                            allowedContentDescription = stringResource(R.string.perm_cd_files_allowed),
                            onAllow = { requestStorage() }
                        )
                        HorizontalDivider(thickness = 0.5.dp, color = palette.divider)
                        PermissionRow(
                            icon = Icons.Outlined.Mic,
                            title = stringResource(R.string.perm_mic_title),
                            description = stringResource(R.string.perm_mic_desc),
                            isGranted = hasAudio,
                            emphasizeAllow = false,
                            palette = palette,
                            allowContentDescription = stringResource(R.string.perm_cd_allow_mic),
                            allowedContentDescription = stringResource(R.string.perm_cd_mic_allowed),
                            onAllow = {
                                audioLaunchTimestampMs = System.currentTimeMillis()
                                audioRationaleBeforeLaunch = activity != null &&
                                    ActivityCompat.shouldShowRequestPermissionRationale(
                                        activity,
                                        Manifest.permission.RECORD_AUDIO
                                    )
                                audioLauncher.launch(Manifest.permission.RECORD_AUDIO)
                            }
                        )
                    }
                }

                Spacer(
                    modifier = Modifier
                        .weight(1f)
                        .defaultMinSize(minHeight = 28.dp)
                )

                ContinueButton(
                    enabled = hasNotification,
                    palette = palette,
                    label = stringResource(R.string.perm_continue),
                    onClick = onDismissOrCompleted
                )
            }
        }
    }
}

@Composable
private fun ProgressSegment(
    granted: Boolean,
    palette: OnboardingPalette,
    modifier: Modifier = Modifier
) {
    val segmentColor by animateColorAsState(
        targetValue = if (granted) palette.success else palette.borderStrong,
        animationSpec = tween(durationMillis = 200),
        label = "permSegmentColor"
    )
    Box(
        modifier = modifier
            .height(4.dp)
            .clip(CircleShape)
            .background(segmentColor)
    )
}

@Composable
private fun PermissionRow(
    icon: ImageVector,
    title: String,
    description: String,
    isGranted: Boolean,
    emphasizeAllow: Boolean,
    palette: OnboardingPalette,
    allowContentDescription: String,
    allowedContentDescription: String,
    onAllow: () -> Unit
) {
    val allowLabel = stringResource(R.string.perm_allow)

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 14.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        // Icon tile + text hold the 16dp vertical padding so the 48dp Allow touch area adds zero vertical bloat
        Row(
            modifier = Modifier
                .weight(1f)
                .padding(vertical = 16.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(
                modifier = Modifier
                    .size(40.dp)
                    .clip(RoundedCornerShape(12.dp))
                    .background(palette.neutralFill),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    tint = palette.textPrimary,
                    modifier = Modifier.size(20.dp)
                )
            }

            Spacer(modifier = Modifier.width(12.dp))

            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = title,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.Medium,
                    color = palette.textPrimary,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
                Spacer(modifier = Modifier.height(2.dp))
                val rowFontScale = LocalDensity.current.fontScale
                Text(
                    text = description,
                    fontSize = 13.sp,
                    lineHeight = 18.sp,
                    fontWeight = FontWeight.Normal,
                    color = palette.textSecondary,
                    maxLines = if (rowFontScale > 1.15f) 3 else 2,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }

        Spacer(modifier = Modifier.width(12.dp))

        AnimatedContent(
            targetState = isGranted,
            transitionSpec = {
                (fadeIn(tween(200)) + scaleIn(initialScale = 0.85f, animationSpec = tween(200)))
                    .togetherWith(fadeOut(tween(150)))
            },
            label = "permRowState"
        ) { granted ->
            if (granted) {
                Box(
                    modifier = Modifier
                        .padding(end = 3.dp)
                        .size(28.dp)
                        .clip(CircleShape)
                        .background(palette.success)
                        .semantics {
                            contentDescription = allowedContentDescription
                        },
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = Icons.Default.Check,
                        contentDescription = null,
                        tint = palette.onSuccess,
                        modifier = Modifier.size(16.dp)
                    )
                }
            } else {
                val fillColor = if (emphasizeAllow) palette.buttonFill else palette.secondaryButtonFill
                val labelColor = if (emphasizeAllow) palette.onButton else palette.textPrimary
                Box(
                    modifier = Modifier
                        .widthIn(min = 48.dp)
                        .clip(CircleShape)
                        .clickable(
                            role = Role.Button,
                            onClick = onAllow
                        )
                        .padding(vertical = 8.dp)
                        .semantics {
                            contentDescription = allowContentDescription
                        },
                    contentAlignment = Alignment.Center
                ) {
                    Box(
                        modifier = Modifier
                            .height(34.dp)
                            .clip(CircleShape)
                            .background(fillColor)
                            .padding(horizontal = 16.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = allowLabel,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.Medium,
                            color = labelColor,
                            maxLines = 1
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun ContinueButton(
    enabled: Boolean,
    palette: OnboardingPalette,
    label: String,
    onClick: () -> Unit
) {
    val containerColor by animateColorAsState(
        targetValue = if (enabled) palette.buttonFill else palette.secondaryButtonFill,
        animationSpec = tween(durationMillis = 200),
        label = "continueContainerColor"
    )
    val contentColor by animateColorAsState(
        targetValue = if (enabled) palette.onButton else palette.textMuted,
        animationSpec = tween(durationMillis = 200),
        label = "continueContentColor"
    )
    val shape = RoundedCornerShape(27.dp)

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(54.dp)
            .clip(shape)
            .background(containerColor)
            .semantics {
                role = Role.Button
                if (!enabled) disabled()
            }
            .then(
                if (enabled) {
                    Modifier.clickable(
                        role = Role.Button,
                        onClick = onClick
                    )
                } else {
                    Modifier
                }
            ),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = label,
            fontSize = 15.sp,
            fontWeight = FontWeight.Medium,
            color = contentColor,
            maxLines = 1
        )
    }
}
