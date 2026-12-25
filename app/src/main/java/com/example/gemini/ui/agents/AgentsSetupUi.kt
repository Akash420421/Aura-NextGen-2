package com.example.gemini.ui.agents

import android.content.Context
import android.content.ContextWrapper
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.outlined.Bolt
import androidx.compose.material.icons.outlined.CloudQueue
import androidx.compose.material.icons.outlined.Code
import androidx.compose.material.icons.outlined.Language
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.Key
import androidx.compose.material.icons.outlined.KeyboardArrowDown
import androidx.compose.material.icons.outlined.KeyboardArrowUp
import androidx.compose.material.icons.outlined.Psychology
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.outlined.Terminal
import androidx.compose.material.icons.outlined.WorkspacePremium
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.example.gemini.R
import com.example.gemini.domain.model.AgentKind
import com.example.gemini.ui.components.accent
import com.example.gemini.ui.components.bouncyVerticalScroll
import com.example.gemini.ui.components.label
import com.example.gemini.ui.icons.AuraIcons
import com.example.gemini.ui.settings.SettingsRowGroup
import com.example.gemini.ui.settings.SettingsRowItem
import com.example.gemini.ui.settings.SettingsSection

/**
 * Single source of truth for constants, fixed colors, animations, and legacy gating
 * on the final "Pick your agents" onboarding screen & Settings -> Agents.
 */
object PickAgentsSpec {
    const val SHOW_LEGACY_AGENTS: Boolean = false

    val ScreenColor = Color(0xFFF5F5FA)
    val CardColor = Color(0xFFFFFFFF)
    val ContinueButtonColor = Color(0xFFFFFFFF)
    val InkColor = Color(0xFF111111)
    val OnInkColor = Color(0xFFFFFFFF)
    val TextPrimaryColor = Color(0xFF1A1A1A)
    val TextSecondaryColor = Color(0xFF666666)
    val TextMutedColor = Color(0xFF8A8A8A)
    val BorderColor = Color(0xFF000000).copy(alpha = 0.10f)
    val BorderStrongColor = Color(0xFF000000).copy(alpha = 0.28f)

    val MaxContentWidth: Dp = 460.dp
    val MinHorizontalPadding: Dp = 20.dp
    const val HORIZONTAL_PADDING_FRACTION: Float = 0.055f

    val TopInsetPadding: Dp = 12.dp
    val GridGap: Dp = 14.dp
    val ShadowClearance: Dp = 10.dp
    val CardCornerRadius: Dp = 20.dp
    val CardBorderWidth: Dp = 1.5.dp
    val CardSelectedLift: Dp = (-2).dp

    val CheckIndicatorSize: Dp = 22.dp
    val CheckIconSize: Dp = 13.dp
    val CheckBorderWidth: Dp = 1.5.dp

    val ContinueHeight: Dp = 54.dp
    val ContinueRadius: Dp = 27.dp
    val ContinueTopGap: Dp = 24.dp
    val ContinueBottomExtra: Dp = 12.dp

    val CardShadowUnselected: Dp = 6.dp
    val CardShadowSelected: Dp = 12.dp
    val ContinueShadowDisabled: Dp = 4.dp
    val ContinueShadowEnabled: Dp = 8.dp

    const val TITLE_MAX_SP: Float = 32f
    const val TITLE_MIN_SP: Float = 24f

    const val CHECK_ANIM_MS: Int = 180
    const val CARD_ANIM_MS: Int = 220
    const val BUTTON_ANIM_MS: Int = 200
    const val CARD_PRESS_SCALE: Float = 0.98f
}

private data class AgentCardOption(
    val agent: AgentKind,
    val nameRes: Int,
    val descRes: Int,
    val icon: ImageVector
)

private val VISIBLE_AGENT_OPTIONS = listOf(
    AgentCardOption(
        agent = AgentKind.AGY,
        nameRes = R.string.pick_agent_expert_name,
        descRes = R.string.pick_agent_expert_desc,
        icon = AuraIcons.Agents
    ),
    AgentCardOption(
        agent = AgentKind.CODEX,
        nameRes = R.string.pick_agent_intelligent_name,
        descRes = R.string.pick_agent_intelligent_desc,
        icon = Icons.Outlined.Psychology
    ),
    AgentCardOption(
        agent = AgentKind.OPENCODE,
        nameRes = R.string.pick_agent_free_name,
        descRes = R.string.pick_agent_free_desc,
        icon = AuraIcons.Cloud
    ),
    AgentCardOption(
        agent = AgentKind.API_KEY,
        nameRes = R.string.pick_agent_apikey_name,
        descRes = R.string.pick_agent_apikey_desc,
        icon = AuraIcons.Key
    )
)

private val DSH_AGENT_OPTION = AgentCardOption(
    agent = AgentKind.DSH,
    nameRes = R.string.pick_agent_dsh_name,
    descRes = R.string.pick_agent_dsh_desc,
    icon = AuraIcons.Commands
)

private val ZCODE_AGENT_OPTION = AgentCardOption(
    agent = AgentKind.ZCODE,
    nameRes = R.string.pick_agent_zcode_name,
    descRes = R.string.pick_agent_zcode_desc,
    icon = AuraIcons.Bolt
)

private val LEGACY_AGENT_OPTIONS = listOf(
    AgentCardOption(
        agent = AgentKind.CLAUDE,
        nameRes = R.string.pick_agent_expert_name,
        descRes = R.string.pick_agent_expert_desc,
        icon = AuraIcons.Code
    )
)

data class AgentConfigRow(
    val agent: AgentKind,
    val section: SettingsSection,
    val title: String,
    val icon: ImageVector,
    val tint: Color,
    val value: String? = null,
    val valueColor: Color? = null
)

/**
 * Shared agent selector used by Settings -> Agents with the same clean names and descriptions.
 */
@Composable
fun AgentSelector(
    selected: Set<AgentKind>,
    onSelect: (Set<AgentKind>) -> Unit,
    modifier: Modifier = Modifier,
    allowEmpty: Boolean = false
) {
    val options = if (PickAgentsSpec.SHOW_LEGACY_AGENTS) {
        VISIBLE_AGENT_OPTIONS + DSH_AGENT_OPTION + ZCODE_AGENT_OPTION + LEGACY_AGENT_OPTIONS
    } else {
        VISIBLE_AGENT_OPTIONS + DSH_AGENT_OPTION + ZCODE_AGENT_OPTION
    }
    val cardShape = RoundedCornerShape(20.dp)
    Column(modifier, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Surface(
            shape = cardShape,
            color = Color.White,
            border = BorderStroke(0.9.dp, Color(0xFFE8E8E6)),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(modifier = Modifier.fillMaxWidth()) {
                options.forEachIndexed { idx, option ->
                    val title = stringResource(option.nameRes)
                    val desc = stringResource(option.descRes)
                    val isOn = option.agent in selected
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable(role = Role.Checkbox) {
                                val next = if (isOn) selected - option.agent else selected + option.agent
                                if (allowEmpty || next.isNotEmpty()) onSelect(next)
                            }
                            .padding(horizontal = 16.dp, vertical = 14.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Box(Modifier.size(26.dp), contentAlignment = Alignment.Center) {
                            Icon(option.icon, contentDescription = null, tint = AuraIcons.Ink, modifier = Modifier.size(22.dp))
                        }
                        Spacer(Modifier.width(14.dp))
                        Column(Modifier.weight(1f)) {
                            Text(
                                title,
                                fontSize = 15.5.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = AuraIcons.Ink,
                                maxLines = 1
                            )
                            Text(
                                desc,
                                fontSize = 12.5.sp,
                                lineHeight = 17.sp,
                                color = AuraIcons.Muted,
                                maxLines = 2
                            )
                        }
                        Spacer(Modifier.width(10.dp))
                        Box(
                            Modifier
                                .size(22.dp)
                                .clip(RoundedCornerShape(7.dp))
                                .background(if (isOn) AuraIcons.Ink else Color.Transparent)
                                .border(
                                    width = 1.5.dp,
                                    color = if (isOn) AuraIcons.Ink else Color(0xFFC7C7C4),
                                    shape = RoundedCornerShape(7.dp)
                                ),
                            contentAlignment = Alignment.Center
                        ) {
                            if (isOn) {
                                Icon(
                                    imageVector = AuraIcons.Check,
                                    contentDescription = null,
                                    tint = Color.White,
                                    modifier = Modifier.size(14.dp)
                                )
                            }
                        }
                    }
                    if (idx < options.lastIndex) {
                        androidx.compose.material3.HorizontalDivider(
                            thickness = 0.7.dp,
                            color = Color(0xFFF0F0EE),
                            modifier = Modifier.padding(start = 56.dp, end = 16.dp)
                        )
                    }
                }
            }
        }
        val visibleCount = options.count { it.agent in selected }
        if (visibleCount > 1) {
            Text(
                "With several agents on, pick the agent for each new chat on the empty chat screen.",
                fontSize = 11.5.sp,
                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.55f),
                modifier = Modifier.padding(horizontal = 4.dp)
            )
        }
    }
}

/**
 * Final onboarding screen ("Pick your agents"):
 * Clean flat light layout on #F5F5FA with soft elevated cards and zero steps after it.
 */
@Composable
fun PickAgentsScreen(
    initialSelection: Set<AgentKind> = emptySet(),
    showBackdrop: Boolean = true,
    onContinue: (Set<AgentKind>) -> Unit
) {
    val visibleSet = remember { VISIBLE_AGENT_OPTIONS.map { it.agent }.toSet() }
    var selectedNames by rememberSaveable {
        mutableStateOf(initialSelection.filter { it in visibleSet }.map { it.name }.toSet())
    }
    val selected = remember(selectedNames) {
        selectedNames.mapNotNull { AgentKind.fromStoredName(it) }.toSet()
    }

    val safeInsets = WindowInsets.safeDrawing.asPaddingValues()
    val statusTop = WindowInsets.statusBars.asPaddingValues().calculateTopPadding()
    val navBottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()

    BoxWithConstraints(
        modifier = Modifier
            .fillMaxSize()
            .then(if (showBackdrop) Modifier.background(PickAgentsSpec.ScreenColor) else Modifier)
    ) {
        val screenWidth = maxWidth
        val screenHeight = maxHeight
        val isCompact = screenWidth < 340.dp || screenHeight < 640.dp

        val horizPad = maxOf(
            PickAgentsSpec.MinHorizontalPadding,
            screenWidth * PickAgentsSpec.HORIZONTAL_PADDING_FRACTION
        )
        val topGap = maxOf(statusTop, safeInsets.calculateTopPadding()) +
            if (isCompact) 9.dp else PickAgentsSpec.TopInsetPadding
        val bottomPad = maxOf(navBottom, safeInsets.calculateBottomPadding()) + PickAgentsSpec.ContinueBottomExtra
        val titleBottomGap = if (isCompact) 9.dp else 12.dp
        val gridTopGap = if (isCompact) 24.dp else 32.dp
        val buttonTopGap = if (isCompact) 18.dp else PickAgentsSpec.ContinueTopGap

        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(
                    start = safeInsets.calculateLeftPadding(androidx.compose.ui.unit.LayoutDirection.Ltr)
                        .let { maxOf(it, 0.dp) },
                    end = safeInsets.calculateRightPadding(androidx.compose.ui.unit.LayoutDirection.Ltr)
                        .let { maxOf(it, 0.dp) }
                ),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            // Centered max 460dp column for phones, tablets, and landscape
            Column(
                modifier = Modifier
                    .widthIn(max = PickAgentsSpec.MaxContentWidth)
                    .fillMaxWidth()
                    .weight(1f)
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f)
                        .verticalScroll(rememberScrollState())
                        .padding(horizontal = horizPad)
                ) {
                    Spacer(Modifier.height(topGap))

                    Text(
                        text = stringResource(R.string.pick_agents_eyebrow),
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Normal,
                        fontFamily = FontFamily.SansSerif,
                        color = PickAgentsSpec.TextSecondaryColor
                    )

                    Spacer(Modifier.height(if (isCompact) 4.dp else 6.dp))

                    AutoShrinkTitleText(
                        text = stringResource(R.string.pick_agents_title),
                        maxSp = PickAgentsSpec.TITLE_MAX_SP,
                        minSp = PickAgentsSpec.TITLE_MIN_SP,
                        color = PickAgentsSpec.TextPrimaryColor
                    )

                    Spacer(Modifier.height(titleBottomGap))

                    Text(
                        text = stringResource(R.string.pick_agents_subtitle),
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Normal,
                        fontFamily = FontFamily.SansSerif,
                        lineHeight = 21.sp,
                        color = PickAgentsSpec.TextSecondaryColor
                    )

                    Spacer(Modifier.height(gridTopGap - PickAgentsSpec.ShadowClearance))

                    // 10dp shadow clearance around the 2x2 grid so elevated black shadows never clip
                    BoxWithConstraints(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = PickAgentsSpec.ShadowClearance)
                    ) {
                        val cardMinHeight = ((maxWidth - PickAgentsSpec.GridGap) / 2f).coerceAtLeast(110.dp)
                        val rows = VISIBLE_AGENT_OPTIONS.chunked(2)
                        Column(
                            verticalArrangement = Arrangement.spacedBy(PickAgentsSpec.GridGap),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            rows.forEach { rowOptions ->
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .height(IntrinsicSize.Max),
                                    horizontalArrangement = Arrangement.spacedBy(PickAgentsSpec.GridGap)
                                ) {
                                    rowOptions.forEach { option ->
                                        val isSelected = option.agent in selected
                                        PickAgentCard(
                                            option = option,
                                            isSelected = isSelected,
                                            isCompact = isCompact,
                                            minHeight = cardMinHeight,
                                            modifier = Modifier
                                                .weight(1f)
                                                .fillMaxHeight(),
                                            onToggle = {
                                                val next = if (isSelected) {
                                                    selectedNames - option.agent.name
                                                } else {
                                                    selectedNames + option.agent.name
                                                }
                                                selectedNames = next
                                            }
                                        )
                                    }
                                    if (rowOptions.size == 1) {
                                        Spacer(Modifier.weight(1f))
                                    }
                                }
                            }
                        }
                    }

                    Spacer(Modifier.height(4.dp))
                }

                // Pinned bottom opaque Continue button (never translucent, never filled black)
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = horizPad)
                ) {
                    Spacer(Modifier.height(buttonTopGap))
                    PickAgentsContinueButton(
                        enabled = selected.isNotEmpty(),
                        onClick = { if (selected.isNotEmpty()) onContinue(selected) }
                    )
                    Spacer(Modifier.height(bottomPad))
                }
            }
        }
    }
}

@Composable
private fun AutoShrinkTitleText(
    text: String,
    maxSp: Float,
    minSp: Float,
    color: Color
) {
    var fontSizeSp by remember(text, maxSp) { mutableFloatStateOf(maxSp) }
    Text(
        text = text,
        fontSize = fontSizeSp.sp,
        fontWeight = FontWeight.Medium,
        fontFamily = FontFamily.SansSerif,
        lineHeight = (fontSizeSp * 1.15f).sp,
        maxLines = 1,
        color = color,
        onTextLayout = { result ->
            if (result.didOverflowWidth && fontSizeSp > minSp) {
                fontSizeSp = (fontSizeSp - 1.5f).coerceAtLeast(minSp)
            }
        }
    )
}

@Composable
private fun PickAgentCard(
    option: AgentCardOption,
    isSelected: Boolean,
    isCompact: Boolean,
    minHeight: Dp,
    modifier: Modifier = Modifier,
    onToggle: () -> Unit
) {
    val name = stringResource(option.nameRes)
    val desc = stringResource(option.descRes)
    val selectedStateLabel = stringResource(
        if (isSelected) R.string.pick_agents_state_selected else R.string.pick_agents_state_unselected
    )

    val selectedAccent = Color(0xFF2F6FED)
    val selectedCardBg = Color(0xFFF1F5FF)
    val unselectedBorder = Color(0x14000000)

    val interactionSource = remember { MutableInteractionSource() }
    val isPressed by interactionSource.collectIsPressedAsState()

    val cardBgColor by animateColorAsState(
        targetValue = if (isSelected) selectedCardBg else PickAgentsSpec.CardColor,
        animationSpec = tween(PickAgentsSpec.CARD_ANIM_MS),
        label = "cardBgColor"
    )
    val borderColor by animateColorAsState(
        targetValue = if (isSelected) selectedAccent.copy(alpha = 0.45f) else unselectedBorder,
        animationSpec = tween(PickAgentsSpec.CARD_ANIM_MS),
        label = "cardBorderColor"
    )
    val shadowElevation by animateDpAsState(
        targetValue = if (isSelected) 2.dp else 1.dp,
        animationSpec = tween(PickAgentsSpec.CARD_ANIM_MS),
        label = "cardShadowElevation"
    )
    val density = LocalDensity.current
    val liftPx by animateFloatAsState(
        targetValue = if (isSelected) with(density) { PickAgentsSpec.CardSelectedLift.toPx() } else 0f,
        animationSpec = tween(PickAgentsSpec.CARD_ANIM_MS),
        label = "cardLift"
    )
    val pressScale by animateFloatAsState(
        targetValue = if (isPressed) PickAgentsSpec.CARD_PRESS_SCALE else 1f,
        animationSpec = tween(120),
        label = "cardPressScale"
    )
    val checkScale by animateFloatAsState(
        targetValue = if (isSelected) 1f else 0.6f,
        animationSpec = tween(PickAgentsSpec.CHECK_ANIM_MS),
        label = "checkScale"
    )
    val checkAlpha by animateFloatAsState(
        targetValue = if (isSelected) 1f else 0f,
        animationSpec = tween(PickAgentsSpec.CHECK_ANIM_MS),
        label = "checkAlpha"
    )

    val shape = RoundedCornerShape(PickAgentsSpec.CardCornerRadius)
    val iconSize = if (isCompact) 28.dp else 32.dp
    val cardPadding = if (isCompact) 14.dp else 16.dp
    val descSize = if (isCompact) 12.sp else 12.5.sp
    val descLineHeight = if (isCompact) 16.sp else 17.sp

    Box(
        modifier = modifier
            .defaultMinSize(minHeight = minHeight)
            .graphicsLayer {
                translationY = liftPx
                scaleX = pressScale
                scaleY = pressScale
            }
            .shadow(
                elevation = shadowElevation,
                shape = shape,
                clip = false,
                ambientColor = Color.Black.copy(alpha = 0.08f),
                spotColor = if (isSelected) selectedAccent.copy(alpha = 0.16f) else Color.Black.copy(alpha = 0.08f)
            )
            .clip(shape)
            .background(cardBgColor)
            .border(1.dp, borderColor, shape)
            .semantics(mergeDescendants = true) {
                role = Role.Checkbox
                stateDescription = selectedStateLabel
                contentDescription = "$name, $desc, $selectedStateLabel"
            }
            .clickable(
                interactionSource = interactionSource,
                indication = null,
                onClick = onToggle
            )
            .padding(cardPadding)
    ) {
        Column(modifier = Modifier.fillMaxSize()) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.Top
            ) {
                Icon(
                    imageVector = option.icon,
                    contentDescription = null,
                    tint = if (isSelected) selectedAccent else PickAgentsSpec.TextPrimaryColor,
                    modifier = Modifier.size(iconSize)
                )

                // Check circle: light outline when unselected; #2F6FED circle + rounded check when selected
                Box(
                    modifier = Modifier
                        .size(PickAgentsSpec.CheckIndicatorSize)
                        .clip(CircleShape)
                        .then(
                            if (isSelected) {
                                Modifier
                            } else {
                                Modifier.border(
                                    PickAgentsSpec.CheckBorderWidth,
                                    Color(0x26000000),
                                    CircleShape
                                )
                            }
                        ),
                    contentAlignment = Alignment.Center
                ) {
                    if (checkAlpha > 0.01f) {
                        Box(
                            modifier = Modifier
                                .fillMaxSize()
                                .graphicsLayer {
                                    alpha = checkAlpha
                                    scaleX = checkScale
                                    scaleY = checkScale
                                }
                                .clip(CircleShape)
                                .background(selectedAccent),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Check,
                                contentDescription = null,
                                tint = PickAgentsSpec.OnInkColor,
                                modifier = Modifier.size(PickAgentsSpec.CheckIconSize)
                            )
                        }
                    }
                }
            }

            Spacer(Modifier.height(if (isCompact) 11.dp else 14.dp))

            Text(
                text = name,
                fontSize = 16.sp,
                fontWeight = FontWeight.Medium,
                fontFamily = FontFamily.SansSerif,
                color = PickAgentsSpec.TextPrimaryColor
            )

            Spacer(Modifier.height(3.dp))

            Text(
                text = desc,
                fontSize = descSize,
                fontWeight = FontWeight.Normal,
                fontFamily = FontFamily.SansSerif,
                lineHeight = descLineHeight,
                color = PickAgentsSpec.TextSecondaryColor
            )

            Spacer(Modifier.weight(1f))
        }
    }
}

@Composable
private fun PickAgentsContinueButton(
    enabled: Boolean,
    onClick: () -> Unit
) {
    val accent = Color(0xFF2F6FED)
    val labelText = stringResource(
        if (enabled) R.string.pick_agents_continue_enabled else R.string.pick_agents_continue_disabled
    )
    val interactionSource = remember { MutableInteractionSource() }
    val isPressed by interactionSource.collectIsPressedAsState()

    val labelColor by animateColorAsState(
        targetValue = if (enabled) accent else PickAgentsSpec.TextMutedColor,
        animationSpec = tween(PickAgentsSpec.BUTTON_ANIM_MS),
        label = "continueLabelColor"
    )
    val borderColor by animateColorAsState(
        targetValue = if (enabled) accent.copy(alpha = 0.45f) else Color(0x14000000),
        animationSpec = tween(PickAgentsSpec.BUTTON_ANIM_MS),
        label = "continueBorderColor"
    )
    val bgColor by animateColorAsState(
        targetValue = if (enabled) Color(0xFFF1F5FF) else PickAgentsSpec.ContinueButtonColor,
        animationSpec = tween(PickAgentsSpec.BUTTON_ANIM_MS),
        label = "continueBgColor"
    )
    val shadowElevation by animateDpAsState(
        targetValue = if (enabled) 2.dp else 0.dp,
        animationSpec = tween(PickAgentsSpec.BUTTON_ANIM_MS),
        label = "continueShadowElevation"
    )
    val density = LocalDensity.current
    val pressOffsetPx by animateFloatAsState(
        targetValue = if (enabled && isPressed) with(density) { 1.dp.toPx() } else 0f,
        animationSpec = tween(90),
        label = "continuePressOffset"
    )

    val shape = RoundedCornerShape(PickAgentsSpec.ContinueRadius)

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(PickAgentsSpec.ContinueHeight)
            .graphicsLayer { translationY = pressOffsetPx }
            .shadow(
                elevation = shadowElevation,
                shape = shape,
                clip = false,
                ambientColor = Color.Black.copy(alpha = 0.08f),
                spotColor = accent.copy(alpha = 0.14f)
            )
            .clip(shape)
            .background(bgColor)
            .border(1.dp, borderColor, shape)
            .semantics {
                role = Role.Button
                contentDescription = labelText
                if (!enabled) disabled()
            }
            .clickable(
                enabled = enabled,
                interactionSource = interactionSource,
                indication = null,
                onClick = onClick
            ),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = labelText,
            fontSize = 15.sp,
            fontWeight = FontWeight.Medium,
            fontFamily = FontFamily.SansSerif,
            color = labelColor,
            maxLines = 1
        )
    }
}

/** Settings → Agents: clean redesigned screen with "Pick your agents", "Add agent" dropdown, and "Your Agent Settings". */
@Composable
fun AgentsSettingsPage(
    enabled: Set<AgentKind>,
    isApplying: Boolean,
    onApply: (Set<AgentKind>) -> Unit,
    modifier: Modifier = Modifier,
    onOpenGlobalContext: (() -> Unit)? = null,
    onOpenAgentMemory: (() -> Unit)? = null,
    onOpenAgentSettings: () -> Unit = {},
    onNavigate: (SettingsSection) -> Unit = {},
    agentStatuses: List<AgentConfigRow> = emptyList()
) {
    val context = LocalContext.current
    LaunchedEffect(context) {
        com.example.gemini.data.agent.AgentSystemPrompts.init(context)
    }
    val baselineForDiff = if (PickAgentsSpec.SHOW_LEGACY_AGENTS) enabled else (enabled - AgentKind.CLAUDE)
    var selected by remember(enabled) { mutableStateOf(baselineForDiff) }
    var dropdownOpen by remember { mutableStateOf(false) }
    var confirm by remember { mutableStateOf(false) }
    val cardColor = com.example.gemini.theme.AppColors.card
    val cardBorder = BorderStroke(0.9.dp, MaterialTheme.colorScheme.onSurface.copy(alpha = 0.08f))
    val hasChanges = selected != baselineForDiff && selected.isNotEmpty()
    val selectedSummary = remember(selected) {
        val names = listOf(
            AgentKind.AGY to "Expert",
            AgentKind.CODEX to "Intelligent",
            AgentKind.OPENCODE to "Aura Free",
            AgentKind.API_KEY to "API key",
            AgentKind.DSH to "API IDE",
            AgentKind.ZCODE to "Open Aura IDE",
            AgentKind.CLAUDE to "Legacy"
        ).filter { it.first in selected }.map { it.second }
        if (names.isEmpty()) "None selected" else names.joinToString(", ")
    }

    Column(modifier.fillMaxSize().bouncyVerticalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 14.dp)) {
        Text(
            "Pick your agents",
            fontSize = 19.sp,
            fontWeight = FontWeight.Bold,
            color = AuraIcons.Ink,
            modifier = Modifier.padding(start = 4.dp)
        )
        Spacer(Modifier.height(12.dp))

        Surface(
            shape = RoundedCornerShape(20.dp),
            color = Color.White,
            border = BorderStroke(0.9.dp, Color(0xFFE8E8E6)),
            modifier = Modifier.fillMaxWidth()
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { dropdownOpen = !dropdownOpen }
                    .padding(horizontal = 16.dp, vertical = 16.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(
                    imageVector = AuraIcons.Plus,
                    contentDescription = null,
                    tint = AuraIcons.Ink,
                    modifier = Modifier.size(21.dp)
                )
                Spacer(Modifier.width(14.dp))
                Column(Modifier.weight(1f)) {
                    Text(
                        "Add agent",
                        fontSize = 15.5.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = AuraIcons.Ink
                    )
                    Spacer(Modifier.height(2.dp))
                    Text(
                        selectedSummary,
                        fontSize = 12.5.sp,
                        color = AuraIcons.Muted,
                        maxLines = 1
                    )
                }
                Icon(
                    imageVector = if (dropdownOpen) AuraIcons.ChevronUp else AuraIcons.ChevronDown,
                    contentDescription = if (dropdownOpen) "Collapse" else "Expand",
                    tint = AuraIcons.Muted,
                    modifier = Modifier.size(20.dp)
                )
            }
        }

        AnimatedVisibility(
            visible = dropdownOpen,
            enter = expandVertically() + fadeIn(),
            exit = shrinkVertically() + fadeOut()
        ) {
            Column(Modifier.padding(top = 12.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                AgentSelector(selected, { selected = it })
                Button(
                    onClick = {
                        if (hasChanges) confirm = true else dropdownOpen = false
                    },
                    enabled = !isApplying && (selected.isNotEmpty()),
                    shape = RoundedCornerShape(14.dp),
                    contentPadding = PaddingValues(vertical = 13.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    if (isApplying) {
                        CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp, color = Color.White)
                        Spacer(Modifier.width(10.dp))
                        Text("Restarting…")
                    } else {
                        Text(if (hasChanges) "Save & restart app" else "Done", fontWeight = FontWeight.SemiBold)
                    }
                }
            }
        }

        Spacer(Modifier.height(24.dp))
        Text(
            "Configure agents",
            fontSize = 13.sp,
            fontWeight = FontWeight.SemiBold,
            color = Color(0xFF6B7280),
            modifier = Modifier.padding(start = 8.dp, bottom = 8.dp)
        )
        Surface(
            onClick = {
                if (agentStatuses.isNotEmpty()) onOpenAgentSettings()
                else onNavigate(SettingsSection.ANTIGRAVITY)
            },
            shape = RoundedCornerShape(20.dp),
            color = Color.White,
            border = BorderStroke(0.9.dp, Color(0xFFE8E8E6)),
            modifier = Modifier.fillMaxWidth()
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 16.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(
                    imageVector = AuraIcons.Settings,
                    contentDescription = null,
                    tint = AuraIcons.Ink,
                    modifier = Modifier.size(22.dp)
                )
                Spacer(Modifier.width(16.dp))
                Column(Modifier.weight(1f)) {
                    Text(
                        "Your Agent Settings",
                        fontSize = 15.5.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = AuraIcons.Ink
                    )
                    Spacer(Modifier.height(2.dp))
                    Text(
                        "Manage your agents",
                        fontSize = 12.5.sp,
                        color = AuraIcons.Muted
                    )
                }
                Icon(
                    imageVector = AuraIcons.ChevronRight,
                    contentDescription = null,
                    tint = AuraIcons.Muted,
                    modifier = Modifier.size(18.dp)
                )
            }
        }
    }
    if (confirm) {
        AlertDialog(
            onDismissRequest = { confirm = false },
            title = { Text("Restart to apply?", fontWeight = FontWeight.Bold) },
            text = {
                Text(
                    "The local server stops and the app restarts with the new agents, so nothing of a turned-off agent keeps running. " +
                        "Replies in progress stop, and a chat of a turned-off agent is closed.",
                    fontSize = 13.5.sp
                )
            },
            confirmButton = {
                Button(onClick = {
                    confirm = false
                    onApply(selected)
                }) { Text("Restart app") }
            },
            dismissButton = { TextButton(onClick = { confirm = false }) { Text("Cancel") } }
        )
    }
}

/** Per-agent custom system prompt editor stored in [AgentSystemPrompts]. */
@Composable
fun AgentSystemPromptEditorCard() {
    val savedPrompts by com.example.gemini.data.agent.AgentSystemPrompts.prompts.collectAsState()
    var selectedAgent by rememberSaveable { mutableStateOf(AgentKind.AGY) }
    val savedText = savedPrompts[selectedAgent].orEmpty()
    var draftText by remember(selectedAgent, savedText) { mutableStateOf(savedText) }
    val isDirty = draftText.trim() != savedText.trim()

    Surface(
        shape = RoundedCornerShape(20.dp),
        color = Color.White,
        border = BorderStroke(0.9.dp, Color(0xFFE8E8E6)),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = "Custom system prompt",
                    fontSize = 15.sp,
                    fontWeight = FontWeight.SemiBold
                )
                Text(
                    text = "Added to the first message of each new chat for the selected agent.",
                    fontSize = 12.sp,
                    lineHeight = 16.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                val supportedAgents = remember {
                    AgentKind.entries.filter {
                        it != AgentKind.API_KEY && (PickAgentsSpec.SHOW_LEGACY_AGENTS || it != AgentKind.CLAUDE)
                    }
                }
                supportedAgents.forEach { kind ->
                    val isChipSelected = kind == selectedAgent
                    val hasSaved = !savedPrompts[kind].isNullOrBlank()
                    val chipAccent = kind.accent()
                    FilterChip(
                        selected = isChipSelected,
                        onClick = { selectedAgent = kind },
                        label = {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(5.dp)
                            ) {
                                if (hasSaved) {
                                    Box(
                                        modifier = Modifier
                                            .size(6.dp)
                                            .clip(CircleShape)
                                            .background(chipAccent)
                                    )
                                }
                                Text(kind.label(), fontSize = 12.5.sp, maxLines = 1)
                            }
                        },
                        colors = FilterChipDefaults.filterChipColors(
                            selectedContainerColor = chipAccent.copy(alpha = 0.14f),
                            selectedLabelColor = chipAccent
                        ),
                        border = FilterChipDefaults.filterChipBorder(
                            enabled = true,
                            selected = isChipSelected,
                            selectedBorderColor = chipAccent.copy(alpha = 0.45f)
                        )
                    )
                }
            }
            OutlinedTextField(
                value = draftText,
                onValueChange = { draftText = it },
                placeholder = {
                    Text(
                        "Optional instructions for ${selectedAgent.label()} (e.g. tone, coding style, language)…",
                        fontSize = 13.sp
                    )
                },
                minLines = 3,
                maxLines = 8,
                shape = RoundedCornerShape(14.dp),
                modifier = Modifier.fillMaxWidth()
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                OutlinedButton(
                    onClick = {
                        com.example.gemini.data.agent.AgentSystemPrompts.clear(selectedAgent)
                        draftText = ""
                    },
                    enabled = draftText.isNotEmpty() || savedText.isNotEmpty(),
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.weight(1f)
                ) {
                    Icon(AuraIcons.Trash, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("Delete")
                }
                Button(
                    onClick = {
                        com.example.gemini.data.agent.AgentSystemPrompts.set(selectedAgent, draftText)
                    },
                    enabled = isDirty,
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.weight(1f)
                ) {
                    Icon(AuraIcons.Check, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("Update")
                }
            }
        }
    }
}

/** Shown while the server stops before the app restarts for a new agent selection. */
@Composable
fun AgentsApplyingDialog() {
    Dialog(onDismissRequest = {}, properties = DialogProperties(dismissOnBackPress = false, dismissOnClickOutside = false)) {
        Card(shape = RoundedCornerShape(20.dp), colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
            Row(Modifier.padding(horizontal = 22.dp, vertical = 18.dp), verticalAlignment = Alignment.CenterVertically) {
                CircularProgressIndicator(Modifier.size(22.dp), strokeWidth = 2.5.dp)
                Spacer(Modifier.width(14.dp))
                Column {
                    Text("Applying agents", fontWeight = FontWeight.SemiBold, fontSize = 15.sp)
                    Text("Stopping the local server, then restarting the app…", fontSize = 12.5.sp, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f))
                }
            }
        }
    }
}
