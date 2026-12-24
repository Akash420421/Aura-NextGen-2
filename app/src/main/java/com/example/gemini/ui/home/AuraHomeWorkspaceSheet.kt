package com.example.gemini.ui.home

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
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
import androidx.compose.material.icons.automirrored.outlined.KeyboardArrowRight
import androidx.compose.material.icons.outlined.*
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.gemini.R
import com.example.gemini.data.github.GitHubManager
import com.example.gemini.theme.isAppInDarkTheme
import com.example.gemini.ui.components.AppToastHelper
import com.example.gemini.ui.components.ChatToastType
import kotlinx.coroutines.launch

/**
 * Compact Environment + Project pill strip shown directly above the empty chat composer
 * (modeled after Akash's video2 reference, with Aura names: "Cloud" / "Local Device" & "No project").
 */
@Composable
fun AuraWorkspaceQuickChips(
    isCloudMode: Boolean,
    projectLabel: String?,
    onClickEnvironment: () -> Unit,
    onClickProject: () -> Unit,
    modifier: Modifier = Modifier
) {
    val isDark = isAppInDarkTheme()
    val chipBg = if (isDark) Color(0xFF161619) else Color(0xFFF3F4F6)
    val chipBorder = if (isDark) Color(0x22FFFFFF) else Color(0x12000000)
    val chipFg = if (isDark) Color(0xFFE4E4E7) else Color(0xFF27272A)

    Row(
        modifier = modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.Start),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Surface(
            onClick = onClickEnvironment,
            shape = RoundedCornerShape(50),
            color = chipBg,
            border = BorderStroke(0.7.dp, chipBorder)
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 11.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(5.dp)
            ) {
                Icon(
                    imageVector = if (isCloudMode) Icons.Outlined.Cloud else Icons.Outlined.Smartphone,
                    contentDescription = null,
                    tint = chipFg,
                    modifier = Modifier.size(14.dp)
                )
                Text(
                    text = if (isCloudMode) "Cloud" else "Local Device",
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Medium,
                    color = chipFg,
                    maxLines = 1
                )
                Icon(
                    imageVector = Icons.Outlined.KeyboardArrowDown,
                    contentDescription = null,
                    tint = chipFg.copy(alpha = 0.65f),
                    modifier = Modifier.size(14.dp)
                )
            }
        }

        Surface(
            onClick = onClickProject,
            shape = RoundedCornerShape(50),
            color = chipBg,
            border = BorderStroke(0.7.dp, chipBorder)
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 11.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(5.dp)
            ) {
                Icon(
                    imageVector = if (projectLabel.isNullOrBlank()) Icons.Outlined.CreateNewFolder else Icons.Outlined.FolderOpen,
                    contentDescription = null,
                    tint = chipFg,
                    modifier = Modifier.size(14.dp)
                )
                Text(
                    text = projectLabel?.takeIf { it.isNotBlank() } ?: "No project",
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Medium,
                    color = chipFg,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.widthIn(max = 160.dp)
                )
                Icon(
                    imageVector = Icons.Outlined.KeyboardArrowDown,
                    contentDescription = null,
                    tint = chipFg.copy(alpha = 0.65f),
                    modifier = Modifier.size(14.dp)
                )
            }
        }
    }
}

/**
 * Smooth bottom sheet to switch between Cloud and Local Device execution environments
 * (fresh Aura Material icons — no copied third-party icons).
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AuraEnvironmentSheet(
    isCloudMode: Boolean,
    onSelectCloud: (Boolean) -> Unit,
    onDismiss: () -> Unit
) {
    val isDark = isAppInDarkTheme()
    val sheetBg = if (isDark) Color(0xFF121215) else Color.White
    val textPrimary = if (isDark) Color(0xFFF4F4F5) else Color(0xFF111827)
    val textSecondary = if (isDark) Color(0xFFA1A1AA) else Color(0xFF6B7280)
    val accent = MaterialTheme.colorScheme.primary

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        containerColor = sheetBg,
        shape = RoundedCornerShape(topStart = 26.dp, topEnd = 26.dp)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(start = 18.dp, end = 18.dp, bottom = 20.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(
                    text = "Environment",
                    fontSize = 17.sp,
                    fontWeight = FontWeight.Bold,
                    color = textPrimary
                )
                IconButton(onClick = onDismiss, modifier = Modifier.size(34.dp)) {
                    Icon(Icons.Outlined.Close, contentDescription = "Close", tint = textSecondary)
                }
            }

            listOf(
                Triple(true, "Cloud", "Run tasks in remote cloud workspace") to Icons.Outlined.Cloud,
                Triple(false, "Local Device", "Run directly on this phone") to Icons.Outlined.Smartphone
            ).forEach { (meta, icon) ->
                val (cloudVal, label, sub) = meta
                val selected = isCloudMode == cloudVal
                Surface(
                    onClick = {
                        onSelectCloud(cloudVal)
                        onDismiss()
                    },
                    shape = RoundedCornerShape(16.dp),
                    color = if (selected) accent.copy(alpha = 0.10f) else (if (isDark) Color(0xFF1B1B1F) else Color(0xFFF7F7FA)),
                    border = BorderStroke(if (selected) 1.4.dp else 0.7.dp, if (selected) accent.copy(alpha = 0.7f) else (if (isDark) Color(0x1FFFFFFF) else Color(0x12000000))),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 13.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        Box(
                            modifier = Modifier
                                .size(38.dp)
                                .clip(RoundedCornerShape(11.dp))
                                .background(if (selected) accent.copy(alpha = 0.16f) else (if (isDark) Color(0xFF27272C) else Color(0xFFEBECEF))),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(icon, contentDescription = null, tint = if (selected) accent else textPrimary, modifier = Modifier.size(20.dp))
                        }
                        Column(modifier = Modifier.weight(1f)) {
                            Text(label, fontSize = 14.5.sp, fontWeight = FontWeight.SemiBold, color = textPrimary)
                            Text(sub, fontSize = 12.sp, color = textSecondary)
                        }
                        if (selected) {
                            Icon(Icons.Rounded.Check, contentDescription = "Selected", tint = accent, modifier = Modifier.size(20.dp))
                        }
                    }
                }
            }
        }
    }
}

private enum class QuickProjectPage { ROOT, GITHUB }

/**
 * Smooth animated Project picker sheet modeled on video2:
 * - Root: Fresh Workspace / Import GitHub Repo (no manual "Change branch" menu)
 * - GitHub page: live repos list from GitHubManager with search, radio select & Continue
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AuraProjectQuickSheet(
    isCloudMode: Boolean,
    onFreshWorkspace: () -> Unit,
    onProjectCloned: (String) -> Unit,
    onConnectGitHub: () -> Unit,
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val isDark = isAppInDarkTheme()
    val sheetBg = if (isDark) Color(0xFF121215) else Color.White
    val cardBg = if (isDark) Color(0xFF1B1B1F) else Color(0xFFF6F7FA)
    val textPrimary = if (isDark) Color(0xFFF4F4F5) else Color(0xFF111827)
    val textSecondary = if (isDark) Color(0xFFA1A1AA) else Color(0xFF6B7280)
    val dividerColor = if (isDark) Color(0x18FFFFFF) else Color(0x0F000000)
    val accent = MaterialTheme.colorScheme.primary

    var page by remember { mutableStateOf(QuickProjectPage.ROOT) }
    var search by remember { mutableStateOf("") }
    var selectedRepo by remember { mutableStateOf<GitHubManager.Repo?>(null) }
    var isCloning by remember { mutableStateOf(false) }

    val ghState by GitHubManager.state.collectAsState()
    LaunchedEffect(Unit) {
        GitHubManager.init(context)
        if (!ghState.signedIn) GitHubManager.refreshIfStale()
    }
    LaunchedEffect(page, ghState.signedIn) {
        if (page == QuickProjectPage.GITHUB && ghState.signedIn && !ghState.reposLoaded && !ghState.reposLoading) {
            GitHubManager.loadRepos()
        }
    }

    ModalBottomSheet(
        onDismissRequest = { if (!isCloning) onDismiss() },
        containerColor = sheetBg,
        shape = RoundedCornerShape(topStart = 26.dp, topEnd = 26.dp)
    ) {
        AnimatedContent(
            targetState = page,
            transitionSpec = {
                val forward = targetState == QuickProjectPage.GITHUB
                (slideInHorizontally(tween(220)) { if (forward) it / 3 else -it / 3 } + fadeIn(tween(180))) togetherWith
                    (slideOutHorizontally(tween(180)) { if (forward) -it / 3 else it / 3 } + fadeOut(tween(140)))
            },
            label = "aura_quick_project_page"
        ) { current ->
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .navigationBarsPadding()
                    .imePadding()
                    .padding(start = 18.dp, end = 18.dp, bottom = 20.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                // Header
                Box(modifier = Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                    if (current == QuickProjectPage.GITHUB) {
                        IconButton(
                            onClick = { page = QuickProjectPage.ROOT; search = "" },
                            modifier = Modifier
                                .align(Alignment.CenterStart)
                                .size(36.dp)
                        ) {
                            Icon(Icons.AutoMirrored.Outlined.ArrowBack, contentDescription = "Back", tint = textPrimary)
                        }
                    }
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Text(
                            text = if (current == QuickProjectPage.ROOT) "Project" else "Import GitHub Repo",
                            fontSize = 16.5.sp,
                            fontWeight = FontWeight.Bold,
                            color = textPrimary
                        )
                        Text(
                            text = if (isCloudMode) "Cloud" else "Local Device",
                            fontSize = 11.5.sp,
                            color = textSecondary
                        )
                    }
                    IconButton(
                        onClick = { if (!isCloning) onDismiss() },
                        modifier = Modifier
                            .align(Alignment.CenterEnd)
                            .size(36.dp)
                    ) {
                        Icon(Icons.Outlined.Close, contentDescription = "Close", tint = textSecondary)
                    }
                }

                // Search pill
                Surface(
                    shape = RoundedCornerShape(14.dp),
                    color = cardBg,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(42.dp)
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(horizontal = 12.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(Icons.Outlined.Search, contentDescription = null, tint = textSecondary, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(8.dp))
                        BasicTextField(
                            value = search,
                            onValueChange = { search = it },
                            singleLine = true,
                            textStyle = TextStyle(fontSize = 14.sp, lineHeight = 18.sp, color = textPrimary),
                            cursorBrush = SolidColor(textPrimary),
                            modifier = Modifier.weight(1f),
                            decorationBox = { inner ->
                                Box(contentAlignment = Alignment.CenterStart) {
                                    if (search.isEmpty()) {
                                        Text(
                                            text = if (current == QuickProjectPage.ROOT) "Search options..." else "Search repositories...",
                                            fontSize = 13.5.sp,
                                            color = textSecondary.copy(alpha = 0.72f)
                                        )
                                    }
                                    inner()
                                }
                            }
                        )
                    }
                }

                if (current == QuickProjectPage.ROOT) {
                    Text(
                        text = "NEW PROJECT",
                        fontSize = 11.sp,
                        fontWeight = FontWeight.SemiBold,
                        letterSpacing = 0.5.sp,
                        color = textSecondary,
                        modifier = Modifier.padding(horizontal = 4.dp)
                    )
                    Surface(
                        shape = RoundedCornerShape(18.dp),
                        color = cardBg,
                        border = BorderStroke(0.7.dp, if (isDark) Color(0x1FFFFFFF) else Color(0x10000000)),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(modifier = Modifier.fillMaxWidth()) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable {
                                        onDismiss()
                                        onFreshWorkspace()
                                    }
                                    .padding(horizontal = 14.dp, vertical = 14.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(12.dp)
                            ) {
                                Icon(Icons.Outlined.CreateNewFolder, contentDescription = null, tint = textPrimary, modifier = Modifier.size(21.dp))
                                Column(modifier = Modifier.weight(1f)) {
                                    Text("Fresh Workspace", fontSize = 14.5.sp, fontWeight = FontWeight.SemiBold, color = textPrimary)
                                    Text("Start clean in a new folder", fontSize = 12.sp, color = textSecondary)
                                }
                                Icon(Icons.AutoMirrored.Outlined.KeyboardArrowRight, contentDescription = null, tint = textSecondary, modifier = Modifier.size(19.dp))
                            }
                            HorizontalDivider(thickness = 0.6.dp, color = dividerColor, modifier = Modifier.padding(start = 47.dp, end = 14.dp))
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable {
                                        search = ""
                                        page = QuickProjectPage.GITHUB
                                    }
                                    .padding(horizontal = 14.dp, vertical = 14.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(12.dp)
                            ) {
                                Icon(
                                    painter = painterResource(R.drawable.ic_github_mark),
                                    contentDescription = null,
                                    tint = textPrimary,
                                    modifier = Modifier.size(20.dp)
                                )
                                Column(modifier = Modifier.weight(1f)) {
                                    Text("Import GitHub Repo", fontSize = 14.5.sp, fontWeight = FontWeight.SemiBold, color = textPrimary)
                                    Text(
                                        if (ghState.signedIn) "Pick from your connected repositories" else "Connect GitHub to select a repo",
                                        fontSize = 12.sp,
                                        color = textSecondary
                                    )
                                }
                                Icon(Icons.AutoMirrored.Outlined.KeyboardArrowRight, contentDescription = null, tint = textSecondary, modifier = Modifier.size(19.dp))
                            }
                        }
                    }
                } else {
                    // GitHub Repositories Page
                    if (!ghState.signedIn) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 24.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            Icon(
                                painter = painterResource(R.drawable.ic_github_mark),
                                contentDescription = null,
                                tint = textPrimary,
                                modifier = Modifier.size(40.dp)
                            )
                            Text("Connect your GitHub account", fontSize = 15.sp, fontWeight = FontWeight.Bold, color = textPrimary)
                            Text(
                                "Sign in once in Settings to browse and clone your repositories directly.",
                                fontSize = 12.5.sp,
                                color = textSecondary
                            )
                            Button(
                                onClick = {
                                    onDismiss()
                                    onConnectGitHub()
                                },
                                shape = RoundedCornerShape(50),
                                colors = ButtonDefaults.buttonColors(containerColor = accent, contentColor = Color.White)
                            ) {
                                Text("Connect GitHub", fontWeight = FontWeight.SemiBold)
                            }
                        }
                    } else if (ghState.reposLoading && ghState.repos.isEmpty()) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(180.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            CircularProgressIndicator(strokeWidth = 2.dp, color = accent)
                        }
                    } else {
                        val filteredRepos = remember(ghState.repos, search) {
                            val q = search.trim()
                            if (q.isEmpty()) ghState.repos
                            else ghState.repos.filter {
                                it.fullName.contains(q, ignoreCase = true) ||
                                    it.description.orEmpty().contains(q, ignoreCase = true)
                            }
                        }
                        LazyColumn(
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(max = 280.dp),
                            verticalArrangement = Arrangement.spacedBy(2.dp)
                        ) {
                            items(filteredRepos, key = { it.fullName }) { repo ->
                                val picked = selectedRepo?.fullName == repo.fullName
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clip(RoundedCornerShape(12.dp))
                                        .clickable { selectedRepo = repo }
                                        .padding(horizontal = 8.dp, vertical = 11.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                                ) {
                                    Icon(
                                        painter = painterResource(R.drawable.ic_github_mark),
                                        contentDescription = null,
                                        tint = textPrimary.copy(alpha = 0.85f),
                                        modifier = Modifier.size(18.dp)
                                    )
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(
                                            repo.fullName,
                                            fontSize = 13.5.sp,
                                            fontWeight = FontWeight.Medium,
                                            color = textPrimary,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                        if (!repo.description.isNullOrBlank()) {
                                            Text(
                                                repo.description,
                                                fontSize = 11.5.sp,
                                                color = textSecondary,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis
                                            )
                                        }
                                    }
                                    Box(
                                        modifier = Modifier
                                            .size(20.dp)
                                            .clip(CircleShape)
                                            .background(if (picked) accent else Color.Transparent)
                                            .border(
                                                width = 1.6.dp,
                                                color = if (picked) accent else textSecondary.copy(alpha = 0.45f),
                                                shape = CircleShape
                                            ),
                                        contentAlignment = Alignment.Center
                                    ) {
                                        if (picked) {
                                            Icon(Icons.Rounded.Check, contentDescription = null, tint = Color.White, modifier = Modifier.size(12.dp))
                                        }
                                    }
                                }
                            }
                        }

                        Button(
                            onClick = {
                                val target = selectedRepo ?: return@Button
                                isCloning = true
                                scope.launch {
                                    val res = GitHubManager.cloneNow(context, target.cloneUrl, null)
                                    isCloning = false
                                    res.onSuccess { clonedPath ->
                                        AppToastHelper.showToast("Opened ${target.name}", ChatToastType.SUCCESS)
                                        onProjectCloned(clonedPath)
                                        onDismiss()
                                    }.onFailure { err ->
                                        AppToastHelper.showToast(err.message ?: "Clone failed", ChatToastType.ERROR)
                                    }
                                }
                            },
                            enabled = selectedRepo != null && !isCloning,
                            shape = RoundedCornerShape(50),
                            colors = ButtonDefaults.buttonColors(containerColor = accent, contentColor = Color.White),
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(46.dp)
                        ) {
                            if (isCloning) {
                                CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp, color = Color.White)
                                Spacer(Modifier.width(8.dp))
                                Text("Cloning repository...")
                            } else {
                                Text(
                                    text = if (isCloudMode) "Continue in Cloud" else "Continue in Local Device",
                                    fontWeight = FontWeight.SemiBold
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}
