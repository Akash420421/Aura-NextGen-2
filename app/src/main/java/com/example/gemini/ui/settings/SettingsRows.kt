package com.example.gemini.ui.settings

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.gemini.ui.components.bouncyVerticalScroll
import com.example.gemini.ui.icons.AuraIcons

/**
 * One row of a settings list: a clean standalone monochrome icon, the title, an optional short value
 * on the right (with a status dot when [valueColor] is set) and a chevron.
 */
class SettingsRowItem(
    val icon: ImageVector,
    val tint: Color,
    val title: String,
    val value: String? = null,
    val valueColor: Color? = null,
    val iconRes: Int? = null,
    val onClick: () -> Unit
)

/** A categorized section with muted label and rounded white card group. */
data class SettingsCategoryGroup(
    val title: String,
    val items: List<SettingsRowItem>
)

@Composable
fun SettingsCategorizedList(
    categories: List<SettingsCategoryGroup>,
    cardBg: Color,
    modifier: Modifier = Modifier,
    scrollState: ScrollState = rememberScrollState(),
    headerContent: (@Composable () -> Unit)? = null
) {
    Column(
        modifier.fillMaxSize()
            .bouncyVerticalScroll(scrollState)
            .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(20.dp)
    ) {
        headerContent?.invoke()
        categories.filter { it.items.isNotEmpty() }.forEach { cat ->
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = cat.title,
                    fontSize = 13.5.sp,
                    fontWeight = FontWeight.Bold,
                    color = Color(0xFF1A1C1F),
                    modifier = Modifier.padding(start = 8.dp)
                )
                SettingsRowGroup(cat.items, cardBg)
            }
        }
    }
}

/** A page of settings rows: rounded white groups with generous spacing; empty groups are skipped. */
@Composable
fun SettingsRowList(
    groups: List<List<SettingsRowItem>>,
    cardBg: Color,
    modifier: Modifier = Modifier,
    scrollState: ScrollState = rememberScrollState()
) {
    // iOS-style bounce, also when the page is short and cannot scroll
    Column(
        modifier.fillMaxSize()
            .bouncyVerticalScroll(scrollState)
            .padding(horizontal = 16.dp, vertical = 16.dp),
        verticalArrangement = Arrangement.spacedBy(18.dp)
    ) {
        groups.filter { it.isNotEmpty() }.forEach { SettingsRowGroup(it, cardBg) }
    }
}

/** Rows in one soft 3D elevated card (OLED-layered in dark mode), split by whisper-thin dividers after the icon. */
@Composable
fun SettingsRowGroup(items: List<SettingsRowItem>, cardBg: Color) {
    val isDark = com.example.gemini.theme.isAppInDarkTheme()
    val shape = RoundedCornerShape(20.dp)
    Surface(
        shape = shape,
        color = com.example.gemini.theme.AppColors.card,
        shadowElevation = if (isDark) 0.dp else 2.5.dp,
        tonalElevation = 0.dp,
        border = BorderStroke(if (isDark) 0.8.dp else 0.6.dp, com.example.gemini.theme.AppColors.border),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(Modifier.fillMaxWidth()) {
            items.forEachIndexed { i, item ->
                SettingsRow(item)
                if (i < items.lastIndex) {
                    HorizontalDivider(
                        modifier = Modifier.padding(start = 58.dp, end = 16.dp),
                        thickness = 0.6.dp,
                        color = com.example.gemini.theme.AppColors.border
                    )
                }
            }
        }
    }
}

@Composable
private fun SettingsRow(item: SettingsRowItem) {
    Row(
        Modifier
            .fillMaxWidth()
            .clickable(onClick = item.onClick)
            .heightIn(min = 58.dp)
            .padding(start = 16.dp, end = 14.dp, top = 13.dp, bottom = 13.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            Modifier.size(26.dp),
            contentAlignment = Alignment.Center
        ) {
            if (item.iconRes != null) {
                Icon(painterResource(item.iconRes), null, tint = AuraIcons.Ink, modifier = Modifier.size(22.dp))
            } else {
                Icon(item.icon, null, tint = AuraIcons.Ink, modifier = Modifier.size(22.dp))
            }
        }
        Spacer(Modifier.width(16.dp))
        Text(
            item.title, fontSize = 15.sp, fontWeight = FontWeight.Normal, color = com.example.gemini.theme.AppColors.onBackground,
            maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f)
        )
        if (!item.value.isNullOrBlank()) {
            Spacer(Modifier.width(8.dp))
            if (item.valueColor != null) {
                Box(Modifier.size(7.dp).clip(CircleShape).background(item.valueColor))
                Spacer(Modifier.width(6.dp))
            }
            Text(
                item.value, fontSize = 13.sp, color = AuraIcons.Muted,
                maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.widthIn(max = 150.dp)
            )
        }
        Icon(
            AuraIcons.ChevronRight, null,
            tint = AuraIcons.Muted, modifier = Modifier.padding(start = 6.dp).size(20.dp)
        )
    }
}
