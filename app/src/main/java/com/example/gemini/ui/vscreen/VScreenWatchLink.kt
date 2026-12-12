package com.example.gemini.ui.vscreen

import android.content.Intent
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.gemini.data.vscreen.VScreen

/** On an android_* tool card while the virtual screen runs: "Watch" opens its live preview. */
@Composable
fun VScreenWatchLink() {
    val state by VScreen.state.collectAsState()
    if (!state.running) return
    val context = LocalContext.current
    Text(
        "Watch",
        fontSize = 11.sp,
        fontWeight = FontWeight.SemiBold,
        color = MaterialTheme.colorScheme.primary,
        modifier = Modifier
            .padding(horizontal = 4.dp)
            .clip(RoundedCornerShape(4.dp))
            .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.1f))
            .clickable { context.startActivity(Intent(context, VScreenActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
            .padding(horizontal = 6.dp, vertical = 2.dp)
    )
}
