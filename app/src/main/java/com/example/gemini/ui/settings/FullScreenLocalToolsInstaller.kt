package com.example.gemini.ui.settings

import android.app.Activity
import android.content.ContextWrapper
import android.view.WindowManager
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.gemini.R
import com.example.gemini.data.local.BootstrapSource
import com.example.gemini.data.local.LocalEnvironmentManager
import com.example.gemini.data.local.LocalInstallerState
import com.example.gemini.data.preferences.AuthPreferences
import com.example.gemini.theme.AppColors
import com.example.gemini.theme.OnboardingPalette
import com.example.gemini.theme.isAppInDarkTheme
import com.example.gemini.theme.onboardingPalette
import com.example.gemini.ui.components.AuraBackdrop
import com.example.gemini.ui.onboarding.AutoShrinkSingleLineText
import kotlinx.coroutines.delay
import kotlin.math.max
import kotlin.math.roundToInt

private const val READY_HOLD_DURATION_MS = 600L
private const val BYTES_PER_MIB = 1024.0 * 1024.0

@Immutable
internal data class WorkspaceInstallProgressUi(
    val isActive: Boolean,
    val isReady: Boolean,
    val fraction: Float,
    val percent: Int,
    val downloadedMb: Int,
    val totalMb: Int
)

/**
 * Maps multi-stage [LocalInstallerState] onto a single monotonic 0..100% progress curve so
 * transitions between download, extraction, shell configuration, and verification never step backward.
 */
internal object WorkspaceInstallerProgress {

    fun mapState(
        state: LocalInstallerState,
        previousMaxFraction: Float,
        defaultTotalBytes: Long,
        observedTotalBytes: Long
    ): WorkspaceInstallProgressUi {
        val effectiveTotalBytes = when (state) {
            is LocalInstallerState.Downloading -> if (state.totalBytes > 0L) state.totalBytes else defaultTotalBytes
            else -> if (observedTotalBytes > 0L) observedTotalBytes else defaultTotalBytes
        }
        val totalMb = (effectiveTotalBytes / BYTES_PER_MIB).roundToInt().coerceAtLeast(1)

        return when (state) {
            is LocalInstallerState.Idle,
            is LocalInstallerState.Error,
            is LocalInstallerState.AwaitingConfirmation -> WorkspaceInstallProgressUi(
                isActive = false,
                isReady = false,
                fraction = 0f,
                percent = 0,
                downloadedMb = 0,
                totalMb = totalMb
            )

            is LocalInstallerState.Discovering -> {
                val fraction = max(previousMaxFraction, 0.01f)
                WorkspaceInstallProgressUi(
                    isActive = true,
                    isReady = false,
                    fraction = fraction,
                    percent = (fraction * 100f).roundToInt().coerceIn(0, 99),
                    downloadedMb = 0,
                    totalMb = totalMb
                )
            }

            is LocalInstallerState.Downloading -> {
                val raw = state.progressFraction.coerceIn(0f, 1f) * 0.70f
                val fraction = max(previousMaxFraction, raw).coerceIn(0f, 0.70f)
                val downloadedMb = (state.bytesDownloaded / BYTES_PER_MIB).roundToInt().coerceIn(0, totalMb)
                WorkspaceInstallProgressUi(
                    isActive = true,
                    isReady = false,
                    fraction = fraction,
                    percent = (fraction * 100f).roundToInt().coerceIn(1, 70),
                    downloadedMb = downloadedMb,
                    totalMb = totalMb
                )
            }

            is LocalInstallerState.Extracting -> {
                val raw = 0.70f + state.progressFraction.coerceIn(0f, 1f) * 0.22f
                val fraction = max(previousMaxFraction, raw).coerceIn(0.70f, 0.92f)
                WorkspaceInstallProgressUi(
                    isActive = true,
                    isReady = false,
                    fraction = fraction,
                    percent = (fraction * 100f).roundToInt().coerceIn(70, 92),
                    downloadedMb = totalMb,
                    totalMb = totalMb
                )
            }

            is LocalInstallerState.Configuring -> {
                val raw = 0.92f + state.progressFraction.coerceIn(0f, 1f) * 0.05f
                val fraction = max(previousMaxFraction, raw).coerceIn(0.92f, 0.97f)
                WorkspaceInstallProgressUi(
                    isActive = true,
                    isReady = false,
                    fraction = fraction,
                    percent = (fraction * 100f).roundToInt().coerceIn(92, 97),
                    downloadedMb = totalMb,
                    totalMb = totalMb
                )
            }

            is LocalInstallerState.Verifying -> {
                val fraction = max(previousMaxFraction, 0.98f).coerceIn(0.97f, 0.99f)
                WorkspaceInstallProgressUi(
                    isActive = true,
                    isReady = false,
                    fraction = fraction,
                    percent = (fraction * 100f).roundToInt().coerceIn(97, 99),
                    downloadedMb = totalMb,
                    totalMb = totalMb
                )
            }

            is LocalInstallerState.Success -> WorkspaceInstallProgressUi(
                isActive = false,
                isReady = true,
                fraction = 1f,
                percent = 100,
                downloadedMb = totalMb,
                totalMb = totalMb
            )
        }
    }

    fun formatActiveMetrics(progress: WorkspaceInstallProgressUi): String =
        "${progress.downloadedMb}/${progress.totalMb} MB · ${progress.percent}%"

    fun formatPackageSizeLabel(isTermuxPackage: Boolean): String =
        if (isTermuxPackage) "350 MB" else "35 MB"
}

/** Synchronous single-run tracker so monotonic clamping never lags one recomposition frame behind. */
private class WorkspaceProgressTracker(private val defaultTotalBytes: Long) {
    private var maxFraction: Float = 0f
    private var observedTotalBytes: Long = defaultTotalBytes

    fun advance(state: LocalInstallerState): WorkspaceInstallProgressUi {
        when (state) {
            is LocalInstallerState.Idle,
            is LocalInstallerState.Error,
            is LocalInstallerState.AwaitingConfirmation -> {
                maxFraction = 0f
                observedTotalBytes = defaultTotalBytes
            }
            is LocalInstallerState.Downloading -> {
                if (state.totalBytes > 0L) observedTotalBytes = state.totalBytes
            }
            else -> Unit
        }
        val mapped = WorkspaceInstallerProgress.mapState(
            state = state,
            previousMaxFraction = maxFraction,
            defaultTotalBytes = defaultTotalBytes,
            observedTotalBytes = observedTotalBytes
        )
        maxFraction = mapped.fraction
        return mapped
    }
}

/** First-launch onboarding setup of the local workspace runtime using real installer state and inline button progress. */
@Composable
fun FullScreenLocalToolsInstaller(
    authPreferences: AuthPreferences,
    onSkip: () -> Unit,
    onComplete: () -> Unit,
    showBackdrop: Boolean = true,
    isDark: Boolean = isAppInDarkTheme()
) {
    val context = LocalContext.current
    val palette = onboardingPalette(isDark)
    val installerState by LocalEnvironmentManager.installerState.collectAsState()

    val isTermux = remember(context) { LocalEnvironmentManager.isTermuxPackage(context) }
    val unsupported = remember { LocalEnvironmentManager.isUnsupported32BitDevice() }

    if (unsupported) {
        UnsupportedDeviceScreen(
            palette = palette,
            showBackdrop = showBackdrop,
            isDark = isDark,
            onContinue = onSkip
        )
        return
    }

    val defaultTotalBytes = if (isTermux) {
        LocalEnvironmentManager.HARDCODED_ROOTFS_SIZE_BYTES
    } else {
        LocalEnvironmentManager.UBUNTU_ROOTFS_SIZE_BYTES
    }

    val tracker = remember(defaultTotalBytes) { WorkspaceProgressTracker(defaultTotalBytes) }
    val progressUi = remember(installerState, defaultTotalBytes) {
        tracker.advance(installerState)
    }

    val isInstalling = progressUi.isActive
    val isReady = progressUi.isReady

    // Keep screen awake during active setup
    val activity = (context as? Activity)
        ?: ((context as? ContextWrapper)?.baseContext as? Activity)
    DisposableEffect(isInstalling) {
        val window = activity?.window
        if (isInstalling) {
            window?.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            window?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
        onDispose {
            window?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }

    // Hold "Ready" briefly before completing into the workspace
    LaunchedEffect(isReady) {
        if (isReady) {
            delay(READY_HOLD_DURATION_MS)
            onComplete()
        }
    }

    var infoExpanded by remember { mutableStateOf(false) }
    val fontScale = LocalDensity.current.fontScale
    val packageSizeLabel = if (isTermux) {
        stringResource(R.string.setup_size_label)
    } else {
        WorkspaceInstallerProgress.formatPackageSizeLabel(isTermuxPackage = false)
    }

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
                    text = stringResource(R.string.setup_eyebrow),
                    fontSize = 14.sp,
                    fontWeight = FontWeight.Normal,
                    color = palette.textSecondary
                )
                Spacer(modifier = Modifier.height(6.dp))
                AutoShrinkSingleLineText(
                    text = stringResource(R.string.setup_title),
                    color = palette.textPrimary,
                    maxFontSize = 30.sp,
                    minFontSize = 26.sp,
                    fontWeight = FontWeight.Medium,
                    lineHeightMultiplier = 1.15f,
                    modifier = Modifier.fillMaxWidth()
                )
                Spacer(modifier = Modifier.height(12.dp))
                Text(
                    text = stringResource(R.string.setup_subtitle),
                    fontSize = 14.sp,
                    lineHeight = 21.sp,
                    fontWeight = FontWeight.Normal,
                    color = palette.textSecondary,
                    maxLines = if (fontScale > 1.15f) 3 else 2,
                    overflow = TextOverflow.Ellipsis
                )

                Spacer(modifier = Modifier.height(32.dp))

                // Single non-selectable Complete setup card
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(16.dp),
                    color = palette.surface,
                    border = BorderStroke(1.dp, palette.borderStronger)
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 18.dp),
                        verticalAlignment = Alignment.Top
                    ) {
                        Box(
                            modifier = Modifier
                                .padding(top = 7.dp)
                                .size(8.dp)
                                .clip(CircleShape)
                                .background(palette.success)
                        )

                        Spacer(modifier = Modifier.width(12.dp))

                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = stringResource(R.string.setup_card_title),
                                fontSize = 16.sp,
                                fontWeight = FontWeight.Medium,
                                color = palette.textPrimary
                            )
                            Spacer(modifier = Modifier.height(4.dp))
                            Text(
                                text = stringResource(R.string.setup_card_desc),
                                fontSize = 13.sp,
                                lineHeight = 19.sp,
                                fontWeight = FontWeight.Normal,
                                color = palette.textSecondary,
                                maxLines = if (fontScale > 1.15f) 3 else 2,
                                overflow = TextOverflow.Ellipsis
                            )
                        }

                        Spacer(modifier = Modifier.width(12.dp))

                        Column(
                            horizontalAlignment = Alignment.End,
                            verticalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            Text(
                                text = packageSizeLabel,
                                fontSize = 13.sp,
                                fontWeight = FontWeight.Medium,
                                color = palette.textPrimary,
                                modifier = Modifier.padding(top = 2.dp)
                            )

                            InfoCircleButton(
                                expanded = infoExpanded,
                                palette = palette,
                                onClick = { infoExpanded = !infoExpanded }
                            )
                        }
                    }
                }

                // Expandable safety info note
                AnimatedVisibility(
                    visible = infoExpanded,
                    enter = fadeIn(tween(200)) + expandVertically(tween(200)),
                    exit = fadeOut(tween(200)) + shrinkVertically(tween(200))
                ) {
                    Surface(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = 10.dp),
                        shape = RoundedCornerShape(12.dp),
                        color = palette.neutralFill
                    ) {
                        Text(
                            text = stringResource(R.string.setup_info_note),
                            fontSize = 13.sp,
                            lineHeight = 19.5.sp,
                            fontWeight = FontWeight.Normal,
                            color = palette.textSecondary,
                            modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp)
                        )
                    }
                }

                val errorState = installerState as? LocalInstallerState.Error
                if (errorState != null) {
                    Spacer(modifier = Modifier.height(10.dp))
                    Text(
                        text = errorState.errorMessage,
                        fontSize = 12.5.sp,
                        lineHeight = 17.sp,
                        color = AppColors.danger
                    )
                }

                Spacer(modifier = Modifier.height(34.dp))

                // "What you get" section
                Text(
                    text = stringResource(R.string.setup_benefits_label),
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Medium,
                    letterSpacing = 0.4.sp,
                    color = palette.textMuted
                )
                Spacer(modifier = Modifier.height(16.dp))

                Column(verticalArrangement = Arrangement.spacedBy(18.dp)) {
                    BenefitRow(
                        title = stringResource(R.string.setup_benefit_1_title),
                        description = stringResource(R.string.setup_benefit_1_desc),
                        palette = palette
                    )
                    BenefitRow(
                        title = stringResource(R.string.setup_benefit_2_title),
                        description = stringResource(R.string.setup_benefit_2_desc),
                        palette = palette
                    )
                    BenefitRow(
                        title = stringResource(R.string.setup_benefit_3_title),
                        description = stringResource(R.string.setup_benefit_3_desc),
                        palette = palette
                    )
                }

                Spacer(
                    modifier = Modifier
                        .weight(1f)
                        .defaultMinSize(minHeight = 28.dp)
                )

                // Pinned bottom Install pill + Skip for now
                InstallActionButton(
                    progress = progressUi,
                    palette = palette,
                    idleLabel = stringResource(R.string.setup_install_button),
                    installingLabel = stringResource(R.string.setup_installing_label),
                    readyLabel = stringResource(R.string.setup_ready_label),
                    onClick = {
                        if (!isInstalling && !isReady) {
                            LocalEnvironmentManager.launchInstall(
                                context = context,
                                authPreferences = authPreferences,
                                source = BootstrapSource.Auto
                            )
                        }
                    }
                )

                Spacer(modifier = Modifier.height(6.dp))

                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 48.dp)
                        .clip(RoundedCornerShape(24.dp))
                        .clickable(role = Role.Button, onClick = onSkip),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = stringResource(R.string.setup_skip_for_now),
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Normal,
                        color = palette.textSecondary,
                        maxLines = 1
                    )
                }
            }
        }
    }
}

@Composable
private fun InfoCircleButton(
    expanded: Boolean,
    palette: OnboardingPalette,
    onClick: () -> Unit
) {
    val aboutDesc = stringResource(R.string.setup_cd_about_file)
    val stateDesc = if (expanded) {
        stringResource(R.string.setup_state_expanded)
    } else {
        stringResource(R.string.setup_state_collapsed)
    }
    val visualSize = 28.dp
    val touchSize = 48.dp

    // Measure 28dp visually while expanding interactive touch target to 48x48dp
    Box(
        modifier = Modifier
            .layout { measurable, constraints ->
                val visualPx = visualSize.roundToPx()
                val touchPx = touchSize.roundToPx()
                val placeable = measurable.measure(
                    Constraints.fixed(width = touchPx, height = touchPx)
                )
                layout(visualPx, visualPx) {
                    placeable.placeRelative(
                        x = (visualPx - touchPx) / 2,
                        y = (visualPx - touchPx) / 2
                    )
                }
            }
            .clip(CircleShape)
            .clickable(role = Role.Button, onClick = onClick)
            .semantics {
                contentDescription = aboutDesc
                stateDescription = stateDesc
            },
        contentAlignment = Alignment.Center
    ) {
        Box(
            modifier = Modifier
                .size(visualSize)
                .clip(CircleShape)
                .background(palette.neutralFill)
                .border(0.5.dp, palette.borderStrong, CircleShape),
            contentAlignment = Alignment.Center
        ) {
            Text(
                text = "i",
                fontSize = 14.sp,
                fontWeight = FontWeight.Medium,
                color = palette.textSecondary
            )
        }
    }
}

@Composable
private fun BenefitRow(
    title: String,
    description: String,
    palette: OnboardingPalette
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.Top
    ) {
        Box(
            modifier = Modifier
                .padding(top = 8.dp)
                .size(6.dp)
                .clip(CircleShape)
                .background(palette.textPrimary)
        )
        Spacer(modifier = Modifier.width(14.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                fontSize = 15.sp,
                fontWeight = FontWeight.Medium,
                color = palette.textPrimary
            )
            Spacer(modifier = Modifier.height(2.dp))
            Text(
                text = description,
                fontSize = 13.sp,
                fontWeight = FontWeight.Normal,
                color = palette.textSecondary
            )
        }
    }
}

@Composable
private fun InstallActionButton(
    progress: WorkspaceInstallProgressUi,
    palette: OnboardingPalette,
    idleLabel: String,
    installingLabel: String,
    readyLabel: String,
    onClick: () -> Unit
) {
    val busy = progress.isActive || progress.isReady
    val animatedFraction by animateFloatAsState(
        targetValue = progress.fraction,
        animationSpec = tween(durationMillis = 160, easing = LinearEasing),
        label = "workspaceInstallFraction"
    )
    val shape = RoundedCornerShape(27.dp)

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(54.dp)
            .clip(shape)
            .background(palette.buttonFill)
            .semantics {
                role = Role.Button
                if (busy) disabled()
            }
            .then(
                if (!busy) {
                    Modifier.clickable(role = Role.Button, onClick = onClick)
                } else {
                    Modifier
                }
            ),
        contentAlignment = Alignment.Center
    ) {
        if (busy) {
            Box(
                modifier = Modifier
                    .fillMaxHeight()
                    .fillMaxWidth(fraction = animatedFraction.coerceIn(0f, 1f))
                    .align(Alignment.CenterStart)
                    .background(palette.buttonProgressFill)
            )
        }

        val labelPhase = when {
            progress.isReady -> 2
            progress.isActive -> 1
            else -> 0
        }

        AnimatedContent(
            targetState = labelPhase,
            transitionSpec = {
                fadeIn(tween(durationMillis = 180)) togetherWith fadeOut(tween(durationMillis = 140))
            },
            label = "installButtonLabelPhase"
        ) { phase ->
            when (phase) {
                2 -> {
                    Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        Text(
                            text = readyLabel,
                            fontSize = 15.sp,
                            fontWeight = FontWeight.Medium,
                            color = palette.onButton,
                            maxLines = 1
                        )
                    }
                }

                1 -> {
                    Row(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(horizontal = 22.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text(
                            text = installingLabel,
                            fontSize = 15.sp,
                            fontWeight = FontWeight.Medium,
                            color = palette.onButton,
                            maxLines = 1
                        )
                        Text(
                            text = WorkspaceInstallerProgress.formatActiveMetrics(progress),
                            fontSize = 13.5.sp,
                            fontWeight = FontWeight.Medium,
                            color = palette.onButton,
                            maxLines = 1,
                            style = TextStyle(fontFeatureSettings = "tnum")
                        )
                    }
                }

                else -> {
                    Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        Text(
                            text = idleLabel,
                            fontSize = 15.sp,
                            fontWeight = FontWeight.Medium,
                            color = palette.onButton,
                            maxLines = 1
                        )
                    }
                }
            }
        }
    }
}

/** 32-bit phone fallback matching the clean Aura AI onboarding aesthetic. */
@Composable
private fun UnsupportedDeviceScreen(
    palette: OnboardingPalette,
    showBackdrop: Boolean,
    isDark: Boolean,
    onContinue: () -> Unit
) {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .then(if (showBackdrop) Modifier.background(palette.surface) else Modifier)
    ) {
        if (showBackdrop) {
            AuraBackdrop(isDark = isDark)
        }

        Column(
            modifier = Modifier
                .fillMaxSize()
                .statusBarsPadding()
                .navigationBarsPadding()
                .padding(start = 22.dp, end = 22.dp, top = 28.dp, bottom = 20.dp)
        ) {
            Text(
                text = "Device compatibility",
                fontSize = 14.sp,
                color = palette.textSecondary
            )
            Spacer(modifier = Modifier.height(6.dp))
            AutoShrinkSingleLineText(
                text = "Not available on this phone",
                color = palette.textPrimary,
                maxFontSize = 30.sp,
                minFontSize = 26.sp,
                fontWeight = FontWeight.Medium,
                modifier = Modifier.fillMaxWidth()
            )
            Spacer(modifier = Modifier.height(12.dp))
            Text(
                text = "This device uses a 32-bit processor, so local execution is unavailable. You can still use Aura AI via a remote server or SSH.",
                fontSize = 14.sp,
                lineHeight = 21.sp,
                color = palette.textSecondary
            )
            Spacer(modifier = Modifier.weight(1f))
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(54.dp)
                    .clip(RoundedCornerShape(27.dp))
                    .background(palette.buttonFill)
                    .clickable(role = Role.Button, onClick = onContinue),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = stringResource(R.string.perm_continue),
                    fontSize = 15.sp,
                    fontWeight = FontWeight.Medium,
                    color = palette.onButton
                )
            }
        }
    }
}
