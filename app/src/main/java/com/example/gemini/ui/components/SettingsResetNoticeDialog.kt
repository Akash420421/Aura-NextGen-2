package com.example.gemini.ui.components

import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.window.DialogProperties

/**
 * Shown once after the settings DataStore file was found damaged and rebuilt
 * ([com.example.gemini.data.preferences.AuthPreferences.rebuildSettings]): what happened,
 * what came back, and what reset to defaults.
 */
@Composable
fun SettingsResetNoticeDialog(onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(dismissOnClickOutside = false),
        containerColor = com.example.gemini.theme.AppColors.card,
        titleContentColor = com.example.gemini.theme.AppColors.onBackground,
        textContentColor = com.example.gemini.theme.AppColors.textSecondary,
        title = { Text("Settings were reset", fontWeight = FontWeight.Bold) },
        text = {
            Text(
                "Aura AI's settings file on this phone was damaged (for example, if the phone shut down while saving) and had to be rebuilt. " +
                    "Server settings, local tools status, and terminal preferences were restored from backup; other toggles and model choices returned to defaults."
            )
        },
        confirmButton = {
            Button(
                onClick = onDismiss,
                colors = ButtonDefaults.buttonColors(
                    containerColor = com.example.gemini.theme.AppColors.onBackground,
                    contentColor = com.example.gemini.theme.AppColors.background
                )
            ) {
                Text("OK", fontWeight = FontWeight.SemiBold)
            }
        }
    )
}
