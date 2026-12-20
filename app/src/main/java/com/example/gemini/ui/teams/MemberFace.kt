package com.example.gemini.ui.teams

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Bolt
import androidx.compose.material.icons.outlined.Code
import androidx.compose.material.icons.outlined.Explore
import androidx.compose.material.icons.outlined.Psychology
import androidx.compose.material.icons.outlined.RocketLaunch
import androidx.compose.material.icons.outlined.Shield
import androidx.compose.material.icons.outlined.SmartToy
import androidx.compose.material.icons.outlined.WorkspacePremium
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.gemini.data.teams.Member
import com.example.gemini.data.teams.MemberLook

/** A member's state as its face's ring shows it (docs/teams/02-runtime.md § Member states). */
enum class FaceState { READY, WORKING, CANT_WORK, PAUSED }

/** Avatar styles available for team members. */
val MEMBER_AVATARS = listOf("SPARK", "BOT", "CODE", "SEARCH", "BOLT", "SHIELD", "ROCKET", "STAR")

private val AVATAR_PALETTES = listOf(
    Color(0xFFDBEAFE) to Color(0xFF1D4ED8),
    Color(0xFFD1FAE5) to Color(0xFF047857),
    Color(0xFFFEF3C7) to Color(0xFFB45309),
    Color(0xFFFCE7F3) to Color(0xFFBE185D),
    Color(0xFFEDE9FE) to Color(0xFF6D28D9),
    Color(0xFFE0F2FE) to Color(0xFF0369A1),
)

private fun avatarIcon(key: String) = when (key.uppercase()) {
    "BOT", "KITSU" -> Icons.Outlined.Psychology
    "CODE", "BEEP" -> Icons.Outlined.Code
    "SEARCH", "FROST" -> Icons.Outlined.Explore
    "BOLT", "MOCHI" -> Icons.Outlined.Bolt
    "SHIELD", "CINDER" -> Icons.Outlined.Shield
    "ROCKET", "MIST" -> Icons.Outlined.RocketLaunch
    "STAR", "LOTL" -> Icons.Outlined.WorkspacePremium
    else -> Icons.Outlined.SmartToy
}

/** A still face: the member's badge or emoji on its colour. Decoration only for TalkBack. */
@Composable
fun MemberFace(member: Member, size: Dp, state: FaceState = FaceState.READY, modifier: Modifier = Modifier) {
    val ring = when (state) {
        FaceState.WORKING -> MaterialTheme.colorScheme.primary
        FaceState.CANT_WORK -> Color(0xFF9CA3AF)
        FaceState.PAUSED -> Color(0xFF9CA3AF).copy(alpha = 0.5f)
        FaceState.READY -> Color.Transparent
    }
    Box(
        modifier
            .size(size)
            .clip(CircleShape)
            .background(MaterialTheme.colorScheme.surfaceVariant)
            .border(2.dp, ring, CircleShape)
            .clearAndSetSemantics { },
        contentAlignment = Alignment.Center
    ) {
        FaceArt(member.look, size, member.name)
        if (state == FaceState.CANT_WORK) {
            Box(Modifier.align(Alignment.BottomEnd).size(size / 3.2f).clip(CircleShape).background(Color(0xFFF59E0B)), contentAlignment = Alignment.Center) {
                Text("!", fontSize = (size.value / 5).sp, color = Color.White)
            }
        }
    }
}

@Composable
fun FaceArt(look: MemberLook, size: Dp, name: String) {
    if (look.kind == "emoji" && look.emoji.isNotBlank()) {
        Text(look.emoji, fontSize = (size.value * 0.5f).sp)
        return
    }
    if (look.pet.equals("PACK", ignoreCase = true)) {
        Text(name.take(1).uppercase(), fontSize = (size.value * 0.45f).sp)
        return
    }
    val (bg, fg) = AVATAR_PALETTES[look.colorSet.coerceAtLeast(0) % AVATAR_PALETTES.size]
    Box(
        Modifier.size(size).clip(CircleShape).background(bg),
        contentAlignment = Alignment.Center
    ) {
        Icon(
            imageVector = avatarIcon(look.pet),
            contentDescription = null,
            tint = fg,
            modifier = Modifier.size(size * 0.56f)
        )
    }
}

fun faceStateOf(memberId: String, paused: Boolean, working: Boolean, healthOk: Boolean) = when {
    paused -> FaceState.PAUSED
    working -> FaceState.WORKING
    !healthOk -> FaceState.CANT_WORK
    else -> FaceState.READY
}
