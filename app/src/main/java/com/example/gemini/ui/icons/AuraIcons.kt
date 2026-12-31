package com.example.gemini.ui.icons

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.CallSplit
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.filled.ArrowUpward
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.PowerSettingsNew
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.outlined.AccountCircle
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.Archive
import androidx.compose.material.icons.outlined.AutoAwesome
import androidx.compose.material.icons.outlined.Bolt
import androidx.compose.material.icons.outlined.BookmarkBorder
import androidx.compose.material.icons.outlined.BugReport
import androidx.compose.material.icons.outlined.CalendarToday
import androidx.compose.material.icons.outlined.ChatBubbleOutline
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.CloudQueue
import androidx.compose.material.icons.outlined.Code
import androidx.compose.material.icons.outlined.Computer
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material.icons.outlined.DataUsage
import androidx.compose.material.icons.outlined.DataObject
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.Description
import androidx.compose.material.icons.outlined.DeveloperMode
import androidx.compose.material.icons.outlined.Dns
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material.icons.outlined.Extension
import androidx.compose.material.icons.outlined.Folder
import androidx.compose.material.icons.outlined.GraphicEq
import androidx.compose.material.icons.outlined.Groups
import androidx.compose.material.icons.outlined.HealthAndSafety
import androidx.compose.material.icons.outlined.History
import androidx.compose.material.icons.outlined.Hub
import androidx.compose.material.icons.outlined.Image
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.outlined.Key
import androidx.compose.material.icons.outlined.KeyboardArrowDown
import androidx.compose.material.icons.outlined.KeyboardArrowUp
import androidx.compose.material.icons.outlined.Language
import androidx.compose.material.icons.outlined.LocationOn
import androidx.compose.material.icons.outlined.Memory
import androidx.compose.material.icons.outlined.Notifications
import androidx.compose.material.icons.outlined.Palette
import androidx.compose.material.icons.outlined.PhoneAndroid
import androidx.compose.material.icons.outlined.PhonelinkSetup
import androidx.compose.material.icons.outlined.PhotoCamera
import androidx.compose.material.icons.outlined.RecordVoiceOver
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Schedule
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material.icons.outlined.Security
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.outlined.Share
import androidx.compose.material.icons.outlined.Speed
import androidx.compose.material.icons.outlined.SwapHoriz
import androidx.compose.material.icons.outlined.Terminal
import androidx.compose.material.icons.outlined.TouchApp
import androidx.compose.material.icons.outlined.Tune
import androidx.compose.material.icons.outlined.Widgets
import androidx.compose.material.icons.outlined.WorkspacePremium
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.HeadsetMic
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector

/**
 * Monochrome ink tokens & official Material icon aliases restoring AuraAI's original icon design
 * (replacing the custom hand-drawn vector paths).
 */
object AuraIcons {
    val Ink: Color get() = com.example.gemini.theme.AppColors.onBackground
    val InkSoft: Color get() = com.example.gemini.theme.AppColors.onBackground.copy(alpha = 0.90f)
    val Muted: Color get() = com.example.gemini.theme.AppColors.textSecondary

    // Navigation & Chrome
    val ArrowBack: ImageVector get() = Icons.AutoMirrored.Outlined.ArrowBack
    val ChevronRight: ImageVector get() = Icons.AutoMirrored.Filled.KeyboardArrowRight
    val ChevronDown: ImageVector get() = Icons.Outlined.KeyboardArrowDown
    val ChevronUp: ImageVector get() = Icons.Outlined.KeyboardArrowUp
    val Search: ImageVector get() = Icons.Outlined.Search
    val Close: ImageVector get() = Icons.Outlined.Close
    val Check: ImageVector get() = Icons.Rounded.Check
    val Plus: ImageVector get() = Icons.Outlined.Add
    val MoreVert: ImageVector get() = Icons.Default.MoreVert
    val Settings: ImageVector get() = Icons.Outlined.Settings

    // Category 1: Agents & Intelligence
    val Agents: ImageVector get() = Icons.Outlined.WorkspacePremium
    val Capabilities: ImageVector get() = Icons.Outlined.Tune
    val Connectors: ImageVector get() = Icons.Outlined.Hub
    val Memory: ImageVector get() = Icons.Outlined.Memory
    val Commands: ImageVector get() = Icons.Outlined.Terminal
    val SlashCommand: ImageVector get() = Icons.Outlined.DataObject

    // Category 2 & 3: Voice, Teams, Alerts & Appearance
    val Appearance: ImageVector get() = Icons.Outlined.Palette
    val HomeScreen: ImageVector get() = Icons.Outlined.Widgets
    val Teams: ImageVector get() = Icons.Outlined.Groups
    val AuraVoice: ImageVector get() = Icons.Outlined.RecordVoiceOver
    val Speech: ImageVector get() = Icons.Outlined.GraphicEq
    val ShieldLock: ImageVector get() = Icons.Outlined.Security
    val Bell: ImageVector get() = Icons.Outlined.Notifications

    // Category 4 & 5: Device, Workspace & System
    val Servers: ImageVector get() = Icons.Outlined.Dns
    val ConnectPc: ImageVector get() = Icons.Outlined.Computer
    val Plugin: ImageVector get() = Icons.Outlined.Extension
    val Checkpoints: ImageVector get() = Icons.Outlined.History
    val Troubleshoot: ImageVector get() = Icons.Outlined.HealthAndSafety
    val Info: ImageVector get() = Icons.Outlined.Info
    val Developer: ImageVector get() = Icons.Outlined.DeveloperMode
    val DeviceTools: ImageVector get() = Icons.Outlined.PhonelinkSetup
    val TouchTap: ImageVector get() = Icons.Outlined.TouchApp
    val Bug: ImageVector get() = Icons.Outlined.BugReport

    // Media, Actions & Misc
    val Camera: ImageVector get() = Icons.Outlined.PhotoCamera
    val Gallery: ImageVector get() = Icons.Outlined.Image
    val FileDoc: ImageVector get() = Icons.Outlined.Description
    val Mic: ImageVector get() = Icons.Rounded.Mic
    val Send: ImageVector get() = Icons.Default.ArrowUpward
    val Stop: ImageVector get() = Icons.Default.Stop
    val Pause: ImageVector get() = Icons.Default.Pause
    val Play: ImageVector get() = Icons.Default.PlayArrow
    val Swap: ImageVector get() = Icons.Outlined.SwapHoriz
    val Copy: ImageVector get() = Icons.Outlined.ContentCopy
    val Edit: ImageVector get() = Icons.Outlined.Edit
    val Share: ImageVector get() = Icons.Outlined.Share
    val Trash: ImageVector get() = Icons.Outlined.DeleteOutline
    val Archive: ImageVector get() = Icons.Outlined.Archive
    val Folder: ImageVector get() = Icons.Outlined.Folder
    val Clock: ImageVector get() = Icons.Outlined.Schedule
    val User: ImageVector get() = Icons.Outlined.AccountCircle
    val Power: ImageVector get() = Icons.Default.PowerSettingsNew
    val Fork: ImageVector get() = Icons.AutoMirrored.Filled.CallSplit
    val Key: ImageVector get() = Icons.Outlined.Key
    val Cloud: ImageVector get() = Icons.Outlined.CloudQueue
    val Refresh: ImageVector get() = Icons.Outlined.Refresh
    val Globe: ImageVector get() = Icons.Outlined.Language
    val Code: ImageVector get() = Icons.Outlined.Code
    val ChatBubble: ImageVector get() = Icons.Outlined.ChatBubbleOutline
    val Calendar: ImageVector get() = Icons.Outlined.CalendarToday
    val Location: ImageVector get() = Icons.Outlined.LocationOn
    val Headset: ImageVector get() = Icons.Rounded.HeadsetMic
    val Bolt: ImageVector get() = Icons.Outlined.Bolt
    val Tune: ImageVector get() = Icons.Outlined.Tune
    val Spark: ImageVector get() = Icons.Outlined.AutoAwesome
    val Bookmark: ImageVector get() = Icons.Outlined.BookmarkBorder
    val Phone: ImageVector get() = Icons.Outlined.PhoneAndroid
    val BarChart: ImageVector get() = Icons.Outlined.DataUsage
    val Pulse: ImageVector get() = Icons.Outlined.Speed
}
