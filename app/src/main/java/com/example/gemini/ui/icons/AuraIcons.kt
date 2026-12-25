package com.example.gemini.ui.icons

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathFillType
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.path
import androidx.compose.ui.unit.dp

/**
 * Unified minimalist monochrome line-art icon registry for AuraAI.
 *
 * Visual DNA (matched across Settings, Sidebar, Home/Chat, Sheets & Dialogs):
 * - 24x24 viewport, balanced inside a 20x20 optical safe zone (2dp margin)
 * - Consistent 1.6f stroke weight, rounded caps and joins
 * - Hollow outlines first; tiny solid fills only for <= 1.5f micro-accents (dots/keyholes)
 * - Pure black primary ink (#111111) and muted grey secondary/chevron ink (#9E9E9E)
 */
object AuraIcons {
    val Ink: Color = Color(0xFF111111)
    val InkSoft: Color = Color(0xFF181818)
    val Muted: Color = Color(0xFF9E9E9E)

    private const val STROKE = 1.6f
    private val BlackFill = SolidColor(Color.Black)

    private inline fun icon(
        name: String,
        block: ImageVector.Builder.() -> Unit
    ): ImageVector = ImageVector.Builder(
        name = "Aura.$name",
        defaultWidth = 24.dp,
        defaultHeight = 24.dp,
        viewportWidth = 24f,
        viewportHeight = 24f
    ).apply(block).build()

    private fun ImageVector.Builder.outline(
        strokeWidth: Float = STROKE,
        block: androidx.compose.ui.graphics.vector.PathBuilder.() -> Unit
    ) {
        path(
            fill = null,
            stroke = BlackFill,
            strokeLineWidth = strokeWidth,
            strokeLineCap = StrokeCap.Round,
            strokeLineJoin = StrokeJoin.Round,
            pathFillType = PathFillType.NonZero,
            pathBuilder = block
        )
    }

    private fun ImageVector.Builder.dot(cx: Float, cy: Float, r: Float = 0.85f) {
        path(fill = BlackFill, stroke = null) {
            moveTo(cx - r, cy)
            arcTo(r, r, 0f, isMoreThanHalf = true, isPositiveArc = true, cx + r, cy)
            arcTo(r, r, 0f, isMoreThanHalf = true, isPositiveArc = true, cx - r, cy)
            close()
        }
    }

    // ------------------------------------------------------------------ Navigation & Chrome

    val ArrowBack: ImageVector by lazy {
        icon("ArrowBack") {
            outline {
                moveTo(14.5f, 5.5f)
                lineTo(8f, 12f)
                lineTo(14.5f, 18.5f)
            }
        }
    }

    val ChevronRight: ImageVector by lazy {
        icon("ChevronRight") {
            outline(1.5f) {
                moveTo(9.5f, 6.5f)
                lineTo(15f, 12f)
                lineTo(9.5f, 17.5f)
            }
        }
    }

    val ChevronDown: ImageVector by lazy {
        icon("ChevronDown") {
            outline(1.5f) {
                moveTo(6.5f, 9.5f)
                lineTo(12f, 15f)
                lineTo(17.5f, 9.5f)
            }
        }
    }

    val ChevronUp: ImageVector by lazy {
        icon("ChevronUp") {
            outline(1.5f) {
                moveTo(6.5f, 14.5f)
                lineTo(12f, 9f)
                lineTo(17.5f, 14.5f)
            }
        }
    }

    val Search: ImageVector by lazy {
        icon("Search") {
            outline {
                moveTo(10.8f, 4.2f)
                arcTo(6.6f, 6.6f, 0f, true, true, 10.79f, 4.2f)
                close()
                moveTo(15.6f, 15.6f)
                lineTo(20f, 20f)
            }
        }
    }

    val Close: ImageVector by lazy {
        icon("Close") {
            outline {
                moveTo(6.5f, 6.5f)
                lineTo(17.5f, 17.5f)
                moveTo(17.5f, 6.5f)
                lineTo(6.5f, 17.5f)
            }
        }
    }

    val Check: ImageVector by lazy {
        icon("Check") {
            outline {
                moveTo(5.5f, 12.5f)
                lineTo(10f, 17f)
                lineTo(18.8f, 7.5f)
            }
        }
    }

    val Plus: ImageVector by lazy {
        icon("Plus") {
            outline {
                moveTo(12f, 5.5f)
                lineTo(12f, 18.5f)
                moveTo(5.5f, 12f)
                lineTo(18.5f, 12f)
            }
        }
    }

    val MoreVert: ImageVector by lazy {
        icon("MoreVert") {
            dot(12f, 6f, 1.15f)
            dot(12f, 12f, 1.15f)
            dot(12f, 18f, 1.15f)
        }
    }

    val Settings: ImageVector by lazy {
        icon("Settings") {
            outline {
                moveTo(12f, 9f)
                arcTo(3f, 3f, 0f, true, true, 11.99f, 9f)
                close()
                moveTo(12f, 3.2f)
                lineTo(13.2f, 5.4f)
                lineTo(15.6f, 4.9f)
                lineTo(15.9f, 7.4f)
                lineTo(18.4f, 8.2f)
                lineTo(17.4f, 10.5f)
                lineTo(19.2f, 12f)
                lineTo(17.4f, 13.5f)
                lineTo(18.4f, 15.8f)
                lineTo(15.9f, 16.6f)
                lineTo(15.6f, 19.1f)
                lineTo(13.2f, 18.6f)
                lineTo(12f, 20.8f)
                lineTo(10.8f, 18.6f)
                lineTo(8.4f, 19.1f)
                lineTo(8.1f, 16.6f)
                lineTo(5.6f, 15.8f)
                lineTo(6.6f, 13.5f)
                lineTo(4.8f, 12f)
                lineTo(6.6f, 10.5f)
                lineTo(5.6f, 8.2f)
                lineTo(8.1f, 7.4f)
                lineTo(8.4f, 4.9f)
                lineTo(10.8f, 5.4f)
                close()
            }
        }
    }

    // ------------------------------------------------------------------ Category 1: Agents & Intelligence

    /** 4-point compass star inside a clean segmented/thin ring (Agents / Expert). */
    val Agents: ImageVector by lazy {
        icon("Agents") {
            outline(1.5f) {
                // Segmented subtle outer circle (4 clean arcs)
                moveTo(9f, 4.5f)
                arcTo(8f, 8f, 0f, false, false, 4.5f, 9f)
                moveTo(15f, 4.5f)
                arcTo(8f, 8f, 0f, false, true, 19.5f, 9f)
                moveTo(19.5f, 15f)
                arcTo(8f, 8f, 0f, false, true, 15f, 19.5f)
                moveTo(4.5f, 15f)
                arcTo(8f, 8f, 0f, false, false, 9f, 19.5f)
            }
            outline {
                // Crisp 4-point compass star
                moveTo(12f, 5.6f)
                lineTo(13.8f, 10.2f)
                lineTo(18.4f, 12f)
                lineTo(13.8f, 13.8f)
                lineTo(12f, 18.4f)
                lineTo(10.2f, 13.8f)
                lineTo(5.6f, 12f)
                lineTo(10.2f, 10.2f)
                close()
            }
            dot(12f, 12f, 0.8f)
        }
    }

    /** Two interlocking outlined gears with a tiny 4-point sparkle top-right (Capabilities). */
    val Capabilities: ImageVector by lazy {
        icon("Capabilities") {
            outline(1.45f) {
                // Lower-left gear
                moveTo(9.5f, 12.2f)
                arcTo(2.1f, 2.1f, 0f, true, true, 9.49f, 12.2f)
                close()
                moveTo(9.5f, 9.3f)
                lineTo(9.5f, 10.1f)
                moveTo(9.5f, 18.5f)
                lineTo(9.5f, 19.3f)
                moveTo(4.5f, 14.3f)
                lineTo(5.3f, 14.3f)
                moveTo(13.7f, 14.3f)
                lineTo(14.5f, 14.3f)
                moveTo(6f, 10.8f)
                lineTo(6.6f, 11.4f)
                moveTo(12.4f, 17.2f)
                lineTo(13f, 17.8f)
                moveTo(6f, 17.8f)
                lineTo(6.6f, 17.2f)
                moveTo(12.4f, 11.4f)
                lineTo(13f, 10.8f)
            }
            outline(1.45f) {
                // Smaller upper-right gear
                moveTo(15.6f, 8.8f)
                arcTo(1.7f, 1.7f, 0f, true, true, 15.59f, 8.8f)
                close()
                moveTo(15.6f, 6.2f)
                lineTo(15.6f, 7.0f)
                moveTo(15.6f, 13.8f)
                lineTo(15.6f, 14.6f)
                moveTo(11.6f, 10.4f)
                lineTo(12.4f, 10.4f)
                moveTo(18.8f, 10.4f)
                lineTo(19.6f, 10.4f)
            }
            // Tiny 4-point sparkle top-right
            path(fill = BlackFill, stroke = null) {
                moveTo(19.2f, 3.0f)
                lineTo(19.8f, 4.7f)
                lineTo(21.5f, 5.3f)
                lineTo(19.8f, 5.9f)
                lineTo(19.2f, 7.6f)
                lineTo(18.6f, 5.9f)
                lineTo(16.9f, 5.3f)
                lineTo(18.6f, 4.7f)
                close()
            }
        }
    }

    /** Diagonal two-part electrical plug / connector outline (Connectors). */
    val Connectors: ImageVector by lazy {
        icon("Connectors") {
            outline {
                // Lower plug body
                moveTo(7.2f, 12.6f)
                lineTo(11.4f, 16.8f)
                lineTo(9.4f, 18.8f)
                curveTo(8.2f, 20f, 6.2f, 20f, 5.0f, 18.8f)
                curveTo(3.8f, 17.6f, 3.8f, 15.6f, 5.0f, 14.4f)
                close()
                moveTo(5.0f, 18.8f)
                lineTo(3.2f, 20.6f)
                // Upper socket body
                moveTo(16.8f, 11.4f)
                lineTo(12.6f, 7.2f)
                lineTo(14.6f, 5.2f)
                curveTo(15.8f, 4.0f, 17.8f, 4.0f, 19.0f, 5.2f)
                curveTo(20.2f, 6.4f, 20.2f, 8.4f, 19.0f, 9.6f)
                close()
                moveTo(19.0f, 5.2f)
                lineTo(20.8f, 3.4f)
                // Two tiny pins between plug & socket
                moveTo(9.4f, 13.0f)
                lineTo(11.6f, 10.8f)
                moveTo(11.0f, 14.6f)
                lineTo(13.2f, 12.4f)
            }
        }
    }

    /** Symmetrical brain outline with clean neural lines (Agent Memory & History). */
    val Memory: ImageVector by lazy {
        icon("Memory") {
            outline(1.5f) {
                // Center fissure
                moveTo(12f, 5.2f)
                lineTo(12f, 18.8f)
                // Left hemisphere
                moveTo(12f, 6.2f)
                curveTo(11.2f, 4.3f, 8.3f, 4.2f, 7.4f, 6.0f)
                curveTo(5.2f, 6.2f, 4.3f, 8.4f, 5.3f, 10.3f)
                curveTo(4.0f, 11.6f, 4.3f, 14.2f, 5.9f, 15.1f)
                curveTo(5.8f, 17.4f, 8.0f, 19.2f, 10.2f, 18.6f)
                curveTo(10.8f, 19.1f, 11.5f, 19.1f, 12f, 18.6f)
                // Right hemisphere
                moveTo(12f, 6.2f)
                curveTo(12.8f, 4.3f, 15.7f, 4.2f, 16.6f, 6.0f)
                curveTo(18.8f, 6.2f, 19.7f, 8.4f, 18.7f, 10.3f)
                curveTo(20.0f, 11.6f, 19.7f, 14.2f, 18.1f, 15.1f)
                curveTo(18.2f, 17.4f, 16.0f, 19.2f, 13.8f, 18.6f)
                curveTo(13.2f, 19.1f, 12.5f, 19.1f, 12f, 18.6f)
                // Inner neural creases
                moveTo(8.2f, 9.2f)
                curveTo(9.4f, 9.2f, 10.2f, 9.8f, 10.2f, 10.8f)
                moveTo(15.8f, 9.2f)
                curveTo(14.6f, 9.2f, 13.8f, 9.8f, 13.8f, 10.8f)
                moveTo(7.8f, 13.8f)
                curveTo(9.2f, 13.8f, 10.2f, 13.1f, 10.2f, 12.3f)
                moveTo(16.2f, 13.8f)
                curveTo(14.8f, 13.8f, 13.8f, 13.1f, 13.8f, 12.3f)
            }
        }
    }

    /** Rounded rectangular terminal frame containing `>_` (Commands & Instructions). */
    val Commands: ImageVector by lazy {
        icon("Commands") {
            outline {
                moveTo(5.8f, 5.2f)
                lineTo(18.2f, 5.2f)
                arcTo(2.4f, 2.4f, 0f, false, true, 20.6f, 7.6f)
                lineTo(20.6f, 16.4f)
                arcTo(2.4f, 2.4f, 0f, false, true, 18.2f, 18.8f)
                lineTo(5.8f, 18.8f)
                arcTo(2.4f, 2.4f, 0f, false, true, 3.4f, 16.4f)
                lineTo(3.4f, 7.6f)
                arcTo(2.4f, 2.4f, 0f, false, true, 5.8f, 5.2f)
                close()
                // Prompt `>_`
                moveTo(7.2f, 10.0f)
                lineTo(9.8f, 12.2f)
                lineTo(7.2f, 14.4f)
                moveTo(11.6f, 14.4f)
                lineTo(15.2f, 14.4f)
            }
        }
    }

    /** Rounded square keycap containing a crisp forward slash `/` (Slash Commands). */
    val SlashCommand: ImageVector by lazy {
        icon("SlashCommand") {
            outline {
                moveTo(6.8f, 4.4f)
                lineTo(17.2f, 4.4f)
                arcTo(2.4f, 2.4f, 0f, false, true, 19.6f, 6.8f)
                lineTo(19.6f, 17.2f)
                arcTo(2.4f, 2.4f, 0f, false, true, 17.2f, 19.6f)
                lineTo(6.8f, 19.6f)
                arcTo(2.4f, 2.4f, 0f, false, true, 4.4f, 17.2f)
                lineTo(4.4f, 6.8f)
                arcTo(2.4f, 2.4f, 0f, false, true, 6.8f, 4.4f)
                close()
                moveTo(13.8f, 8.2f)
                lineTo(10.2f, 15.8f)
            }
        }
    }

    // ------------------------------------------------------------------ Category 2 & 3: Voice, Teams, Alerts & Appearance

    /** Outlined artist palette with micro-dots (Appearance & Look). */
    val Appearance: ImageVector by lazy {
        icon("Appearance") {
            outline(1.55f) {
                moveTo(12f, 4.0f)
                curveTo(7.6f, 4.0f, 4.0f, 7.6f, 4.0f, 12f)
                curveTo(4.0f, 16.4f, 7.6f, 20.0f, 12f, 20.0f)
                curveTo(13.5f, 20.0f, 14.5f, 19.0f, 14.5f, 17.7f)
                curveTo(14.5f, 17.0f, 14.2f, 16.4f, 13.8f, 15.9f)
                curveTo(13.4f, 15.4f, 13.7f, 14.6f, 14.4f, 14.6f)
                lineTo(16.6f, 14.6f)
                curveTo(18.6f, 14.6f, 20.0f, 13.1f, 20.0f, 11.2f)
                curveTo(20.0f, 7.2f, 16.4f, 4.0f, 12f, 4.0f)
                close()
            }
            dot(8.2f, 11.2f, 0.95f)
            dot(10.6f, 7.8f, 0.95f)
            dot(14.4f, 8.0f, 0.95f)
            dot(16.8f, 11.0f, 0.95f)
        }
    }

    /** Upright smartphone outline with tiny widget tiles inside (Home Screen). */
    val HomeScreen: ImageVector by lazy {
        icon("HomeScreen") {
            outline {
                moveTo(8.0f, 3.6f)
                lineTo(16.0f, 3.6f)
                arcTo(2.0f, 2.0f, 0f, false, true, 18.0f, 5.6f)
                lineTo(18.0f, 18.4f)
                arcTo(2.0f, 2.0f, 0f, false, true, 16.0f, 20.4f)
                lineTo(8.0f, 20.4f)
                arcTo(2.0f, 2.0f, 0f, false, true, 6.0f, 18.4f)
                lineTo(6.0f, 5.6f)
                arcTo(2.0f, 2.0f, 0f, false, true, 8.0f, 3.6f)
                close()
                // Tiny home indicator bar
                moveTo(10.2f, 17.6f)
                lineTo(13.8f, 17.6f)
            }
            // Tiny widget tiles inside
            dot(9.8f, 8.2f, 1.0f)
            dot(14.2f, 8.2f, 1.0f)
            dot(9.8f, 12.2f, 1.0f)
            dot(14.2f, 12.2f, 1.0f)
        }
    }

    /** Three clean outlined user silhouettes (Teams). */
    val Teams: ImageVector by lazy {
        icon("Teams") {
            outline(1.5f) {
                // Center person
                moveTo(12f, 7.2f)
                arcTo(2.4f, 2.4f, 0f, true, true, 11.99f, 7.2f)
                close()
                moveTo(7.4f, 18.6f)
                curveTo(7.4f, 15.8f, 9.4f, 14.0f, 12f, 14.0f)
                curveTo(14.6f, 14.0f, 16.6f, 15.8f, 16.6f, 18.6f)
                // Left person
                moveTo(6.8f, 9.0f)
                arcTo(1.8f, 1.8f, 0f, true, true, 6.79f, 9.0f)
                close()
                moveTo(3.4f, 18.0f)
                curveTo(3.4f, 16.0f, 4.7f, 14.7f, 6.6f, 14.5f)
                // Right person
                moveTo(17.2f, 9.0f)
                arcTo(1.8f, 1.8f, 0f, true, true, 17.19f, 9.0f)
                close()
                moveTo(20.6f, 18.0f)
                curveTo(20.6f, 16.0f, 19.3f, 14.7f, 17.4f, 14.5f)
            }
        }
    }

    /** Outlined microphone stand with two small curved sound-wave arcs top-right (Aura Voice). */
    val AuraVoice: ImageVector by lazy {
        icon("AuraVoice") {
            outline {
                // Mic capsule
                moveTo(11.0f, 4.4f)
                arcTo(2.6f, 2.6f, 0f, false, true, 13.6f, 7.0f)
                lineTo(13.6f, 11.4f)
                arcTo(2.6f, 2.6f, 0f, false, true, 8.4f, 11.4f)
                lineTo(8.4f, 7.0f)
                arcTo(2.6f, 2.6f, 0f, false, true, 11.0f, 4.4f)
                close()
                // Cradle arc + stand
                moveTo(5.8f, 11.4f)
                arcTo(5.2f, 5.2f, 0f, false, false, 16.2f, 11.4f)
                moveTo(11.0f, 16.6f)
                lineTo(11.0f, 19.8f)
                moveTo(8.2f, 19.8f)
                lineTo(13.8f, 19.8f)
            }
            outline(1.35f) {
                // Two subtle wave arcs top-right
                moveTo(16.2f, 5.6f)
                arcTo(3.2f, 3.2f, 0f, false, true, 16.2f, 9.4f)
                moveTo(18.5f, 4.0f)
                arcTo(5.8f, 5.8f, 0f, false, true, 18.5f, 10.8f)
            }
        }
    }

    /** Vertical equalizer/waveform lines with tiny horizontal slider dot below (Speech & Dictation). */
    val Speech: ImageVector by lazy {
        icon("Speech") {
            outline {
                moveTo(5.0f, 9.4f)
                lineTo(5.0f, 12.6f)
                moveTo(8.5f, 6.2f)
                lineTo(8.5f, 15.2f)
                moveTo(12.0f, 4.4f)
                lineTo(12.0f, 16.2f)
                moveTo(15.5f, 7.2f)
                lineTo(15.5f, 14.4f)
                moveTo(19.0f, 9.4f)
                lineTo(19.0f, 12.6f)
                // Horizontal slider track below
                moveTo(5.0f, 19.0f)
                lineTo(19.0f, 19.0f)
            }
            dot(10.5f, 19.0f, 1.4f)
        }
    }

    /** Clean shield outline with small centered padlock inside (System Authorizations). */
    val ShieldLock: ImageVector by lazy {
        icon("ShieldLock") {
            outline {
                moveTo(12f, 3.6f)
                lineTo(19.0f, 6.5f)
                lineTo(19.0f, 11.4f)
                curveTo(19.0f, 15.8f, 16.0f, 18.9f, 12f, 20.5f)
                curveTo(8.0f, 18.9f, 5.0f, 15.8f, 5.0f, 11.4f)
                lineTo(5.0f, 6.5f)
                close()
                // Padlock shackle
                moveTo(10.2f, 11.2f)
                lineTo(10.2f, 9.8f)
                arcTo(1.8f, 1.8f, 0f, false, true, 13.8f, 9.8f)
                lineTo(13.8f, 11.2f)
                // Padlock body
                moveTo(9.4f, 11.2f)
                lineTo(14.6f, 11.2f)
                arcTo(0.8f, 0.8f, 0f, false, true, 15.4f, 12.0f)
                lineTo(15.4f, 14.6f)
                arcTo(0.8f, 0.8f, 0f, false, true, 14.6f, 15.4f)
                lineTo(9.4f, 15.4f)
                arcTo(0.8f, 0.8f, 0f, false, true, 8.6f, 14.6f)
                lineTo(8.6f, 12.0f)
                arcTo(0.8f, 0.8f, 0f, false, true, 9.4f, 11.2f)
                close()
            }
            dot(12f, 13.3f, 0.65f)
        }
    }

    /** Minimalist clean bell outline with subtle soundwave ticks (Notifications & Haptics). */
    val Bell: ImageVector by lazy {
        icon("Bell") {
            outline {
                moveTo(12f, 4.0f)
                curveTo(8.7f, 4.0f, 6.4f, 6.4f, 6.4f, 9.8f)
                lineTo(6.4f, 13.4f)
                lineTo(4.8f, 16.0f)
                lineTo(19.2f, 16.0f)
                lineTo(17.6f, 13.4f)
                lineTo(17.6f, 9.8f)
                curveTo(17.6f, 6.4f, 15.3f, 4.0f, 12f, 4.0f)
                close()
                moveTo(10.0f, 18.4f)
                arcTo(2.2f, 2.2f, 0f, false, false, 14.0f, 18.4f)
            }
            outline(1.35f) {
                moveTo(4.2f, 7.6f)
                curveTo(3.4f, 8.6f, 3.4f, 10.2f, 4.2f, 11.2f)
                moveTo(19.8f, 7.6f)
                curveTo(20.6f, 8.6f, 20.6f, 10.2f, 19.8f, 11.2f)
            }
        }
    }

    // ------------------------------------------------------------------ Category 4 & 5: Device, Workspace & System

    /** Two stacked horizontal rounded server-rack bars with micro-dots on left (Servers). */
    val Servers: ImageVector by lazy {
        icon("Servers") {
            outline {
                // Top rack
                moveTo(5.2f, 5.2f)
                lineTo(18.8f, 5.2f)
                arcTo(1.8f, 1.8f, 0f, false, true, 20.6f, 7.0f)
                lineTo(20.6f, 9.4f)
                arcTo(1.8f, 1.8f, 0f, false, true, 18.8f, 11.2f)
                lineTo(5.2f, 11.2f)
                arcTo(1.8f, 1.8f, 0f, false, true, 3.4f, 9.4f)
                lineTo(3.4f, 7.0f)
                arcTo(1.8f, 1.8f, 0f, false, true, 5.2f, 5.2f)
                close()
                // Bottom rack
                moveTo(5.2f, 13.4f)
                lineTo(18.8f, 13.4f)
                arcTo(1.8f, 1.8f, 0f, false, true, 20.6f, 15.2f)
                lineTo(20.6f, 17.6f)
                arcTo(1.8f, 1.8f, 0f, false, true, 18.8f, 19.4f)
                lineTo(5.2f, 19.4f)
                arcTo(1.8f, 1.8f, 0f, false, true, 3.4f, 17.6f)
                lineTo(3.4f, 15.2f)
                arcTo(1.8f, 1.8f, 0f, false, true, 5.2f, 13.4f)
                close()
            }
            dot(6.8f, 8.2f, 0.85f)
            dot(6.8f, 16.4f, 0.85f)
            outline(1.35f) {
                moveTo(11.6f, 8.2f)
                lineTo(17.2f, 8.2f)
                moveTo(11.6f, 16.4f)
                lineTo(17.2f, 16.4f)
            }
        }
    }

    /** Overlapping desktop monitor outline paired with a small smartphone outline (Connect to PC). */
    val ConnectPc: ImageVector by lazy {
        icon("ConnectPc") {
            outline {
                moveTo(13.2f, 16.6f)
                lineTo(4.8f, 16.6f)
                arcTo(1.6f, 1.6f, 0f, false, true, 3.2f, 15.0f)
                lineTo(3.2f, 6.8f)
                arcTo(1.6f, 1.6f, 0f, false, true, 4.8f, 5.2f)
                lineTo(17.4f, 5.2f)
                arcTo(1.6f, 1.6f, 0f, false, true, 19.0f, 6.8f)
                lineTo(19.0f, 9.0f)
                // Stand
                moveTo(7.4f, 19.4f)
                lineTo(12.2f, 19.4f)
                moveTo(9.8f, 16.6f)
                lineTo(9.8f, 19.4f)
                // Overlapping phone
                moveTo(16.2f, 10.6f)
                lineTo(19.6f, 10.6f)
                arcTo(1.4f, 1.4f, 0f, false, true, 21.0f, 12.0f)
                lineTo(21.0f, 18.2f)
                arcTo(1.4f, 1.4f, 0f, false, true, 19.6f, 19.6f)
                lineTo(16.2f, 19.6f)
                arcTo(1.4f, 1.4f, 0f, false, true, 14.8f, 18.2f)
                lineTo(14.8f, 12.0f)
                arcTo(1.4f, 1.4f, 0f, false, true, 16.2f, 10.6f)
                close()
            }
            dot(17.9f, 17.6f, 0.55f)
        }
    }

    /** Single minimalist outlined puzzle piece (WebView Extensions / Custom Plugins). */
    val Plugin: ImageVector by lazy {
        icon("Plugin") {
            outline(1.55f) {
                moveTo(9.6f, 6.8f)
                curveTo(9.6f, 5.1f, 10.7f, 4.0f, 12.0f, 4.0f)
                curveTo(13.3f, 4.0f, 14.4f, 5.1f, 14.4f, 6.8f)
                lineTo(17.6f, 6.8f)
                arcTo(1.4f, 1.4f, 0f, false, true, 19.0f, 8.2f)
                lineTo(19.0f, 11.2f)
                curveTo(20.5f, 11.2f, 21.4f, 12.1f, 21.4f, 13.4f)
                curveTo(21.4f, 14.7f, 20.5f, 15.6f, 19.0f, 15.6f)
                lineTo(19.0f, 18.4f)
                arcTo(1.4f, 1.4f, 0f, false, true, 17.6f, 19.8f)
                lineTo(6.4f, 19.8f)
                arcTo(1.4f, 1.4f, 0f, false, true, 5.0f, 18.4f)
                lineTo(5.0f, 15.2f)
                curveTo(6.5f, 15.2f, 7.4f, 14.3f, 7.4f, 13.0f)
                curveTo(7.4f, 11.7f, 6.5f, 10.8f, 5.0f, 10.8f)
                lineTo(5.0f, 8.2f)
                arcTo(1.4f, 1.4f, 0f, false, true, 6.4f, 6.8f)
                close()
            }
        }
    }

    /** Two pin/node circles linked by a curved git-path line (Project Checkpoints). */
    val Checkpoints: ImageVector by lazy {
        icon("Checkpoints") {
            outline {
                moveTo(7.0f, 6.8f)
                arcTo(2.2f, 2.2f, 0f, true, true, 6.99f, 6.8f)
                close()
                moveTo(17.0f, 17.2f)
                arcTo(2.2f, 2.2f, 0f, true, true, 16.99f, 17.2f)
                close()
                moveTo(7.0f, 9.0f)
                lineTo(7.0f, 18.8f)
                moveTo(9.2f, 6.8f)
                lineTo(13.2f, 6.8f)
                curveTo(15.6f, 6.8f, 17.0f, 8.2f, 17.0f, 10.6f)
                lineTo(17.0f, 15.0f)
            }
        }
    }

    /** Diagonal minimalist wrench paired with a tiny diagnostic pulse line (Troubleshoot). */
    val Troubleshoot: ImageVector by lazy {
        icon("Troubleshoot") {
            outline {
                moveTo(15.2f, 4.6f)
                curveTo(13.2f, 5.0f, 11.9f, 6.8f, 12.2f, 8.8f)
                lineTo(5.4f, 15.6f)
                curveTo(4.4f, 16.6f, 4.4f, 18.2f, 5.4f, 19.2f)
                curveTo(6.4f, 20.2f, 8.0f, 20.2f, 9.0f, 19.2f)
                lineTo(15.8f, 12.4f)
                curveTo(17.8f, 12.7f, 19.6f, 11.4f, 20.0f, 9.4f)
                lineTo(17.2f, 10.6f)
                lineTo(15.4f, 8.8f)
                lineTo(16.6f, 6.0f)
                close()
            }
            outline(1.35f) {
                moveTo(4.0f, 8.4f)
                lineTo(6.2f, 8.4f)
                lineTo(7.3f, 6.0f)
                lineTo(8.7f, 10.2f)
                lineTo(9.8f, 8.4f)
                lineTo(11.4f, 8.4f)
            }
        }
    }

    /** Circle outline with centered lowercase `i` (About & Info). */
    val Info: ImageVector by lazy {
        icon("Info") {
            outline {
                moveTo(12f, 4.0f)
                arcTo(8.0f, 8.0f, 0f, true, true, 11.99f, 4.0f)
                close()
                moveTo(12f, 11.2f)
                lineTo(12f, 16.0f)
            }
            dot(12f, 8.0f, 0.9f)
        }
    }

    /** Crisp minimalist curly braces `{ }` (Developer Options). */
    val Developer: ImageVector by lazy {
        icon("Developer") {
            outline {
                moveTo(9.0f, 5.2f)
                curveTo(7.4f, 5.2f, 6.8f, 6.0f, 6.8f, 7.6f)
                lineTo(6.8f, 10.2f)
                curveTo(6.8f, 11.2f, 6.0f, 11.8f, 4.8f, 12.0f)
                curveTo(6.0f, 12.2f, 6.8f, 12.8f, 6.8f, 13.8f)
                lineTo(6.8f, 16.4f)
                curveTo(6.8f, 18.0f, 7.4f, 18.8f, 9.0f, 18.8f)
                moveTo(15.0f, 5.2f)
                curveTo(16.6f, 5.2f, 17.2f, 6.0f, 17.2f, 7.6f)
                lineTo(17.2f, 10.2f)
                curveTo(17.2f, 11.2f, 18.0f, 11.8f, 19.2f, 12.0f)
                curveTo(18.0f, 12.2f, 17.2f, 12.8f, 17.2f, 13.8f)
                lineTo(17.2f, 16.4f)
                curveTo(17.2f, 18.0f, 16.6f, 18.8f, 15.0f, 18.8f)
            }
        }
    }

    /** Minimal smartphone outline with a small terminal/gear glyph (Device Tools / ADB). */
    val DeviceTools: ImageVector by lazy {
        icon("DeviceTools") {
            outline {
                moveTo(7.8f, 3.8f)
                lineTo(14.8f, 3.8f)
                arcTo(1.8f, 1.8f, 0f, false, true, 16.6f, 5.6f)
                lineTo(16.6f, 18.4f)
                arcTo(1.8f, 1.8f, 0f, false, true, 14.8f, 20.2f)
                lineTo(7.8f, 20.2f)
                arcTo(1.8f, 1.8f, 0f, false, true, 6.0f, 18.4f)
                lineTo(6.0f, 5.6f)
                arcTo(1.8f, 1.8f, 0f, false, true, 7.8f, 3.8f)
                close()
                moveTo(9.8f, 17.6f)
                lineTo(12.8f, 17.6f)
                moveTo(9.0f, 9.0f)
                lineTo(11.4f, 11.0f)
                lineTo(9.0f, 13.0f)
                moveTo(12.0f, 13.0f)
                lineTo(14.0f, 13.0f)
            }
        }
    }

    /** Outlined hand-tap / touch-ripple icon (Android Automation). */
    val TouchTap: ImageVector by lazy {
        icon("TouchTap") {
            outline(1.5f) {
                // Ripple arcs at fingertip
                moveTo(8.2f, 5.8f)
                arcTo(3.6f, 3.6f, 0f, false, true, 14.2f, 5.8f)
                // Finger + palm
                moveTo(11.2f, 6.8f)
                lineTo(11.2f, 13.4f)
                moveTo(11.2f, 6.8f)
                arcTo(1.4f, 1.4f, 0f, false, true, 14.0f, 6.8f)
                lineTo(14.0f, 11.2f)
                lineTo(17.2f, 12.2f)
                curveTo(18.2f, 12.5f, 18.8f, 13.5f, 18.6f, 14.6f)
                lineTo(17.6f, 19.0f)
                lineTo(9.8f, 19.0f)
                lineTo(6.8f, 14.2f)
                curveTo(6.3f, 13.4f, 7.2f, 12.2f, 8.2f, 12.6f)
                lineTo(11.2f, 14.0f)
            }
        }
    }

    /** Minimalist geometric outlined bug/circuit beetle (REA · Reverse Engineering). */
    val Bug: ImageVector by lazy {
        icon("Bug") {
            outline(1.5f) {
                // Body
                moveTo(12f, 7.2f)
                curveTo(14.6f, 7.2f, 16.4f, 9.2f, 16.4f, 12.4f)
                curveTo(16.4f, 16.0f, 14.6f, 18.8f, 12f, 18.8f)
                curveTo(9.4f, 18.8f, 7.6f, 16.0f, 7.6f, 12.4f)
                curveTo(7.6f, 9.2f, 9.4f, 7.2f, 12f, 7.2f)
                close()
                // Head & center line
                moveTo(9.8f, 7.6f)
                arcTo(2.2f, 2.2f, 0f, false, true, 14.2f, 7.6f)
                moveTo(12f, 10.6f)
                lineTo(12f, 18.6f)
                moveTo(8.0f, 11.2f)
                lineTo(16.0f, 11.2f)
                // Legs
                moveTo(4.6f, 9.6f)
                lineTo(7.6f, 10.6f)
                moveTo(4.0f, 13.4f)
                lineTo(7.4f, 13.4f)
                moveTo(5.0f, 17.4f)
                lineTo(8.2f, 16.2f)
                moveTo(19.4f, 9.6f)
                lineTo(16.4f, 10.6f)
                moveTo(20.0f, 13.4f)
                lineTo(16.6f, 13.4f)
                moveTo(19.0f, 17.4f)
                lineTo(15.8f, 16.2f)
            }
        }
    }

    // ------------------------------------------------------------------ Shared App-Wide Line-Art Icons

    val Camera: ImageVector by lazy {
        icon("Camera") {
            outline {
                moveTo(4.2f, 8.6f)
                arcTo(1.8f, 1.8f, 0f, false, true, 6.0f, 6.8f)
                lineTo(8.2f, 6.8f)
                lineTo(9.5f, 4.8f)
                lineTo(14.5f, 4.8f)
                lineTo(15.8f, 6.8f)
                lineTo(18.0f, 6.8f)
                arcTo(1.8f, 1.8f, 0f, false, true, 19.8f, 8.6f)
                lineTo(19.8f, 17.4f)
                arcTo(1.8f, 1.8f, 0f, false, true, 18.0f, 19.2f)
                lineTo(6.0f, 19.2f)
                arcTo(1.8f, 1.8f, 0f, false, true, 4.2f, 17.4f)
                close()
                moveTo(12f, 9.6f)
                arcTo(3.2f, 3.2f, 0f, true, true, 11.99f, 9.6f)
                close()
            }
        }
    }

    val Gallery: ImageVector by lazy {
        icon("Gallery") {
            outline {
                moveTo(5.8f, 4.8f)
                lineTo(18.2f, 4.8f)
                arcTo(2.0f, 2.0f, 0f, false, true, 20.2f, 6.8f)
                lineTo(20.2f, 17.2f)
                arcTo(2.0f, 2.0f, 0f, false, true, 18.2f, 19.2f)
                lineTo(5.8f, 19.2f)
                arcTo(2.0f, 2.0f, 0f, false, true, 3.8f, 17.2f)
                lineTo(3.8f, 6.8f)
                arcTo(2.0f, 2.0f, 0f, false, true, 5.8f, 4.8f)
                close()
                moveTo(4.6f, 16.4f)
                lineTo(9.4f, 11.6f)
                lineTo(13.2f, 15.2f)
                lineTo(15.6f, 13.0f)
                lineTo(19.4f, 16.8f)
            }
            dot(8.4f, 8.8f, 1.15f)
        }
    }

    val FileDoc: ImageVector by lazy {
        icon("FileDoc") {
            outline {
                moveTo(7.0f, 4.0f)
                lineTo(13.8f, 4.0f)
                lineTo(18.4f, 8.6f)
                lineTo(18.4f, 18.2f)
                arcTo(1.8f, 1.8f, 0f, false, true, 16.6f, 20.0f)
                lineTo(7.0f, 20.0f)
                arcTo(1.8f, 1.8f, 0f, false, true, 5.2f, 18.2f)
                lineTo(5.2f, 5.8f)
                arcTo(1.8f, 1.8f, 0f, false, true, 7.0f, 4.0f)
                close()
                moveTo(13.6f, 4.2f)
                lineTo(13.6f, 8.8f)
                lineTo(18.2f, 8.8f)
                moveTo(8.6f, 13.0f)
                lineTo(15.0f, 13.0f)
                moveTo(8.6f, 16.2f)
                lineTo(13.0f, 16.2f)
            }
        }
    }

    val Mic: ImageVector by lazy {
        icon("Mic") {
            outline {
                moveTo(12f, 4.2f)
                arcTo(2.7f, 2.7f, 0f, false, true, 14.7f, 6.9f)
                lineTo(14.7f, 11.4f)
                arcTo(2.7f, 2.7f, 0f, false, true, 9.3f, 11.4f)
                lineTo(9.3f, 6.9f)
                arcTo(2.7f, 2.7f, 0f, false, true, 12f, 4.2f)
                close()
                moveTo(6.6f, 11.4f)
                arcTo(5.4f, 5.4f, 0f, false, false, 17.4f, 11.4f)
                moveTo(12f, 16.8f)
                lineTo(12f, 20.0f)
                moveTo(9.0f, 20.0f)
                lineTo(15.0f, 20.0f)
            }
        }
    }

    val Send: ImageVector by lazy {
        icon("Send") {
            outline {
                moveTo(12f, 19.0f)
                lineTo(12f, 5.4f)
                moveTo(6.8f, 10.6f)
                lineTo(12f, 5.2f)
                lineTo(17.2f, 10.6f)
            }
        }
    }

    val Stop: ImageVector by lazy {
        icon("Stop") {
            outline {
                moveTo(8.2f, 6.8f)
                lineTo(15.8f, 6.8f)
                arcTo(1.4f, 1.4f, 0f, false, true, 17.2f, 8.2f)
                lineTo(17.2f, 15.8f)
                arcTo(1.4f, 1.4f, 0f, false, true, 15.8f, 17.2f)
                lineTo(8.2f, 17.2f)
                arcTo(1.4f, 1.4f, 0f, false, true, 6.8f, 15.8f)
                lineTo(6.8f, 8.2f)
                arcTo(1.4f, 1.4f, 0f, false, true, 8.2f, 6.8f)
                close()
            }
        }
    }

    val Pause: ImageVector by lazy {
        icon("Pause") {
            outline {
                moveTo(9.0f, 6.2f)
                lineTo(9.0f, 17.8f)
                moveTo(15.0f, 6.2f)
                lineTo(15.0f, 17.8f)
            }
        }
    }

    val Play: ImageVector by lazy {
        icon("Play") {
            outline {
                moveTo(8.0f, 5.8f)
                lineTo(18.0f, 12.0f)
                lineTo(8.0f, 18.2f)
                close()
            }
        }
    }

    val Swap: ImageVector by lazy {
        icon("Swap") {
            outline {
                moveTo(6.0f, 9.0f)
                lineTo(18.0f, 9.0f)
                moveTo(14.8f, 5.8f)
                lineTo(18.0f, 9.0f)
                lineTo(14.8f, 12.2f)
                moveTo(18.0f, 15.0f)
                lineTo(6.0f, 15.0f)
                moveTo(9.2f, 11.8f)
                lineTo(6.0f, 15.0f)
                lineTo(9.2f, 18.2f)
            }
        }
    }

    val Copy: ImageVector by lazy {
        icon("Copy") {
            outline {
                moveTo(9.2f, 8.4f)
                lineTo(17.6f, 8.4f)
                arcTo(1.6f, 1.6f, 0f, false, true, 19.2f, 10.0f)
                lineTo(19.2f, 18.4f)
                arcTo(1.6f, 1.6f, 0f, false, true, 17.6f, 20.0f)
                lineTo(9.2f, 20.0f)
                arcTo(1.6f, 1.6f, 0f, false, true, 7.6f, 18.4f)
                lineTo(7.6f, 10.0f)
                arcTo(1.6f, 1.6f, 0f, false, true, 9.2f, 8.4f)
                close()
                moveTo(5.6f, 15.6f)
                lineTo(5.6f, 6.2f)
                arcTo(1.8f, 1.8f, 0f, false, true, 7.4f, 4.4f)
                lineTo(15.6f, 4.4f)
            }
        }
    }

    val Edit: ImageVector by lazy {
        icon("Edit") {
            outline {
                moveTo(5.2f, 18.8f)
                lineTo(6.0f, 14.8f)
                lineTo(15.4f, 5.4f)
                arcTo(1.7f, 1.7f, 0f, false, true, 17.8f, 5.4f)
                lineTo(18.6f, 6.2f)
                arcTo(1.7f, 1.7f, 0f, false, true, 18.6f, 8.6f)
                lineTo(9.2f, 18.0f)
                close()
                moveTo(14.0f, 6.8f)
                lineTo(17.2f, 10.0f)
            }
        }
    }

    val Share: ImageVector by lazy {
        icon("Share") {
            outline {
                moveTo(12f, 14.2f)
                lineTo(12f, 4.2f)
                moveTo(8.2f, 8.0f)
                lineTo(12f, 4.2f)
                lineTo(15.8f, 8.0f)
                moveTo(6.0f, 12.2f)
                lineTo(6.0f, 18.0f)
                arcTo(1.8f, 1.8f, 0f, false, false, 7.8f, 19.8f)
                lineTo(16.2f, 19.8f)
                arcTo(1.8f, 1.8f, 0f, false, false, 18.0f, 18.0f)
                lineTo(18.0f, 12.2f)
            }
        }
    }

    val Trash: ImageVector by lazy {
        icon("Trash") {
            outline {
                moveTo(5.2f, 7.2f)
                lineTo(18.8f, 7.2f)
                moveTo(9.2f, 7.2f)
                lineTo(9.2f, 5.2f)
                arcTo(1.2f, 1.2f, 0f, false, true, 10.4f, 4.0f)
                lineTo(13.6f, 4.0f)
                arcTo(1.2f, 1.2f, 0f, false, true, 14.8f, 5.2f)
                lineTo(14.8f, 7.2f)
                moveTo(7.2f, 7.2f)
                lineTo(8.0f, 18.4f)
                arcTo(1.6f, 1.6f, 0f, false, false, 9.6f, 19.8f)
                lineTo(14.4f, 19.8f)
                arcTo(1.6f, 1.6f, 0f, false, false, 16.0f, 18.4f)
                lineTo(16.8f, 7.2f)
                moveTo(10.4f, 11.2f)
                lineTo(10.4f, 16.0f)
                moveTo(13.6f, 11.2f)
                lineTo(13.6f, 16.0f)
            }
        }
    }

    val Archive: ImageVector by lazy {
        icon("Archive") {
            outline {
                moveTo(4.0f, 5.4f)
                lineTo(20.0f, 5.4f)
                arcTo(1.2f, 1.2f, 0f, false, true, 21.2f, 6.6f)
                lineTo(21.2f, 8.6f)
                arcTo(1.2f, 1.2f, 0f, false, true, 20.0f, 9.8f)
                lineTo(4.0f, 9.8f)
                arcTo(1.2f, 1.2f, 0f, false, true, 2.8f, 8.6f)
                lineTo(2.8f, 6.6f)
                arcTo(1.2f, 1.2f, 0f, false, true, 4.0f, 5.4f)
                close()
                moveTo(5.0f, 9.8f)
                lineTo(5.0f, 17.8f)
                arcTo(1.8f, 1.8f, 0f, false, false, 6.8f, 19.6f)
                lineTo(17.2f, 19.6f)
                arcTo(1.8f, 1.8f, 0f, false, false, 19.0f, 17.8f)
                lineTo(19.0f, 9.8f)
                moveTo(10.0f, 13.4f)
                lineTo(14.0f, 13.4f)
            }
        }
    }

    val Folder: ImageVector by lazy {
        icon("Folder") {
            outline {
                moveTo(3.8f, 7.2f)
                arcTo(1.8f, 1.8f, 0f, false, true, 5.6f, 5.4f)
                lineTo(9.4f, 5.4f)
                lineTo(11.4f, 7.8f)
                lineTo(18.4f, 7.8f)
                arcTo(1.8f, 1.8f, 0f, false, true, 20.2f, 9.6f)
                lineTo(20.2f, 17.4f)
                arcTo(1.8f, 1.8f, 0f, false, true, 18.4f, 19.2f)
                lineTo(5.6f, 19.2f)
                arcTo(1.8f, 1.8f, 0f, false, true, 3.8f, 17.4f)
                close()
            }
        }
    }

    val Clock: ImageVector by lazy {
        icon("Clock") {
            outline {
                moveTo(12f, 4.0f)
                arcTo(8.0f, 8.0f, 0f, true, true, 11.99f, 4.0f)
                close()
                moveTo(12f, 7.8f)
                lineTo(12f, 12.2f)
                lineTo(15.2f, 14.0f)
            }
        }
    }

    val User: ImageVector by lazy {
        icon("User") {
            outline {
                moveTo(12f, 6.2f)
                arcTo(3.2f, 3.2f, 0f, true, true, 11.99f, 6.2f)
                close()
                moveTo(5.8f, 19.4f)
                curveTo(5.8f, 16.0f, 8.4f, 14.2f, 12f, 14.2f)
                curveTo(15.6f, 14.2f, 18.2f, 16.0f, 18.2f, 19.4f)
            }
        }
    }

    val Power: ImageVector by lazy {
        icon("Power") {
            outline {
                moveTo(12f, 4.2f)
                lineTo(12f, 11.0f)
                moveTo(7.4f, 6.8f)
                arcTo(7.0f, 7.0f, 0f, true, false, 16.6f, 6.8f)
            }
        }
    }

    val Fork: ImageVector by lazy {
        icon("Fork") {
            outline {
                moveTo(7.0f, 6.2f)
                arcTo(1.8f, 1.8f, 0f, true, true, 6.99f, 6.2f)
                close()
                moveTo(17.0f, 6.2f)
                arcTo(1.8f, 1.8f, 0f, true, true, 16.99f, 6.2f)
                close()
                moveTo(12.0f, 17.8f)
                arcTo(1.8f, 1.8f, 0f, true, true, 11.99f, 17.8f)
                close()
                moveTo(7.0f, 8.0f)
                curveTo(7.0f, 11.6f, 12.0f, 11.2f, 12.0f, 16.0f)
                moveTo(17.0f, 8.0f)
                curveTo(17.0f, 11.6f, 12.0f, 11.2f, 12.0f, 16.0f)
            }
        }
    }

    val Key: ImageVector by lazy {
        icon("Key") {
            outline {
                moveTo(8.2f, 10.6f)
                arcTo(3.6f, 3.6f, 0f, true, true, 8.19f, 10.6f)
                close()
                moveTo(11.6f, 13.0f)
                lineTo(20.0f, 13.0f)
                lineTo(20.0f, 16.0f)
                moveTo(16.6f, 13.0f)
                lineTo(16.6f, 15.6f)
            }
        }
    }

    val Cloud: ImageVector by lazy {
        icon("Cloud") {
            outline {
                moveTo(7.4f, 18.0f)
                lineTo(17.2f, 18.0f)
                arcTo(3.4f, 3.4f, 0f, false, false, 17.8f, 11.3f)
                arcTo(5.0f, 5.0f, 0f, false, false, 8.2f, 10.4f)
                arcTo(3.8f, 3.8f, 0f, false, false, 7.4f, 18.0f)
                close()
            }
        }
    }

    val Refresh: ImageVector by lazy {
        icon("Refresh") {
            outline {
                moveTo(18.6f, 10.0f)
                arcTo(7.0f, 7.0f, 0f, false, false, 6.2f, 8.2f)
                moveTo(5.6f, 5.0f)
                lineTo(6.0f, 8.6f)
                lineTo(9.4f, 8.0f)
                moveTo(5.4f, 14.0f)
                arcTo(7.0f, 7.0f, 0f, false, false, 17.8f, 15.8f)
                moveTo(18.4f, 19.0f)
                lineTo(18.0f, 15.4f)
                lineTo(14.6f, 16.0f)
            }
        }
    }

    val Globe: ImageVector by lazy {
        icon("Globe") {
            outline {
                moveTo(12f, 4.0f)
                arcTo(8.0f, 8.0f, 0f, true, true, 11.99f, 4.0f)
                close()
                moveTo(4.2f, 12.0f)
                lineTo(19.8f, 12.0f)
                moveTo(12f, 4.0f)
                curveTo(14.8f, 6.8f, 14.8f, 17.2f, 12f, 20.0f)
                curveTo(9.2f, 17.2f, 9.2f, 6.8f, 12f, 4.0f)
            }
        }
    }

    val Code: ImageVector by lazy {
        icon("Code") {
            outline {
                moveTo(9.0f, 7.5f)
                lineTo(4.5f, 12.0f)
                lineTo(9.0f, 16.5f)
                moveTo(15.0f, 7.5f)
                lineTo(19.5f, 12.0f)
                lineTo(15.0f, 16.5f)
            }
        }
    }

    val ChatBubble: ImageVector by lazy {
        icon("ChatBubble") {
            outline {
                moveTo(6.2f, 5.0f)
                lineTo(17.8f, 5.0f)
                arcTo(2.0f, 2.0f, 0f, false, true, 19.8f, 7.0f)
                lineTo(19.8f, 14.6f)
                arcTo(2.0f, 2.0f, 0f, false, true, 17.8f, 16.6f)
                lineTo(10.0f, 16.6f)
                lineTo(5.6f, 19.8f)
                lineTo(5.6f, 16.6f)
                arcTo(1.8f, 1.8f, 0f, false, true, 4.2f, 14.8f)
                lineTo(4.2f, 7.0f)
                arcTo(2.0f, 2.0f, 0f, false, true, 6.2f, 5.0f)
                close()
            }
        }
    }

    val Calendar: ImageVector by lazy {
        icon("Calendar") {
            outline {
                moveTo(5.6f, 6.4f)
                lineTo(18.4f, 6.4f)
                arcTo(1.8f, 1.8f, 0f, false, true, 20.2f, 8.2f)
                lineTo(20.2f, 18.0f)
                arcTo(1.8f, 1.8f, 0f, false, true, 18.4f, 19.8f)
                lineTo(5.6f, 19.8f)
                arcTo(1.8f, 1.8f, 0f, false, true, 3.8f, 18.0f)
                lineTo(3.8f, 8.2f)
                arcTo(1.8f, 1.8f, 0f, false, true, 5.6f, 6.4f)
                close()
                moveTo(8.2f, 4.2f)
                lineTo(8.2f, 7.2f)
                moveTo(15.8f, 4.2f)
                lineTo(15.8f, 7.2f)
                moveTo(3.8f, 10.6f)
                lineTo(20.2f, 10.6f)
            }
        }
    }

    val Location: ImageVector by lazy {
        icon("Location") {
            outline {
                moveTo(12f, 20.2f)
                curveTo(12f, 20.2f, 18.2f, 14.8f, 18.2f, 10.2f)
                arcTo(6.2f, 6.2f, 0f, true, false, 5.8f, 10.2f)
                curveTo(5.8f, 14.8f, 12f, 20.2f, 12f, 20.2f)
                close()
                moveTo(12f, 8.2f)
                arcTo(2.0f, 2.0f, 0f, true, true, 11.99f, 8.2f)
                close()
            }
        }
    }

    val Headset: ImageVector by lazy {
        icon("Headset") {
            outline {
                moveTo(5.2f, 13.0f)
                lineTo(5.2f, 12.0f)
                arcTo(6.8f, 6.8f, 0f, false, true, 18.8f, 12.0f)
                lineTo(18.8f, 13.0f)
                moveTo(5.2f, 12.6f)
                arcTo(1.8f, 1.8f, 0f, false, true, 7.0f, 14.4f)
                lineTo(7.0f, 16.2f)
                arcTo(1.8f, 1.8f, 0f, false, true, 5.2f, 18.0f)
                arcTo(1.8f, 1.8f, 0f, false, true, 3.4f, 16.2f)
                lineTo(3.4f, 14.4f)
                arcTo(1.8f, 1.8f, 0f, false, true, 5.2f, 12.6f)
                close()
                moveTo(18.8f, 12.6f)
                arcTo(1.8f, 1.8f, 0f, false, true, 20.6f, 14.4f)
                lineTo(20.6f, 16.2f)
                arcTo(1.8f, 1.8f, 0f, false, true, 18.8f, 18.0f)
                arcTo(1.8f, 1.8f, 0f, false, true, 17.0f, 16.2f)
                lineTo(17.0f, 14.4f)
                arcTo(1.8f, 1.8f, 0f, false, true, 18.8f, 12.6f)
                close()
                moveTo(18.8f, 18.0f)
                curveTo(18.8f, 19.6f, 16.8f, 20.4f, 13.6f, 20.4f)
            }
        }
    }

    val Bolt: ImageVector by lazy {
        icon("Bolt") {
            outline {
                moveTo(13.2f, 3.6f)
                lineTo(6.2f, 13.2f)
                lineTo(11.4f, 13.2f)
                lineTo(10.6f, 20.4f)
                lineTo(17.8f, 10.6f)
                lineTo(12.6f, 10.6f)
                close()
            }
        }
    }

    val Tune: ImageVector by lazy {
        icon("Tune") {
            outline {
                moveTo(4.6f, 7.6f)
                lineTo(19.4f, 7.6f)
                moveTo(4.6f, 12.0f)
                lineTo(19.4f, 12.0f)
                moveTo(4.6f, 16.4f)
                lineTo(19.4f, 16.4f)
            }
            dot(9.0f, 7.6f, 1.6f)
            dot(15.2f, 12.0f, 1.6f)
            dot(10.4f, 16.4f, 1.6f)
        }
    }

    val Spark: ImageVector by lazy {
        icon("Spark") {
            outline(1.5f) {
                moveTo(12f, 4.2f)
                lineTo(13.8f, 10.2f)
                lineTo(19.8f, 12f)
                lineTo(13.8f, 13.8f)
                lineTo(12f, 19.8f)
                lineTo(10.2f, 13.8f)
                lineTo(4.2f, 12f)
                lineTo(10.2f, 10.2f)
                close()
            }
        }
    }

    val Bookmark: ImageVector by lazy {
        icon("Bookmark") {
            outline {
                moveTo(7.2f, 4.4f)
                lineTo(16.8f, 4.4f)
                arcTo(1.6f, 1.6f, 0f, false, true, 18.4f, 6.0f)
                lineTo(18.4f, 19.6f)
                lineTo(12.0f, 15.6f)
                lineTo(5.6f, 19.6f)
                lineTo(5.6f, 6.0f)
                arcTo(1.6f, 1.6f, 0f, false, true, 7.2f, 4.4f)
                close()
            }
        }
    }

    val Phone: ImageVector by lazy {
        icon("Phone") {
            outline {
                moveTo(6.6f, 4.4f)
                lineTo(9.4f, 4.4f)
                lineTo(10.8f, 8.2f)
                lineTo(8.8f, 9.8f)
                curveTo(10.0f, 12.2f, 11.8f, 14.0f, 14.2f, 15.2f)
                lineTo(15.8f, 13.2f)
                lineTo(19.6f, 14.6f)
                lineTo(19.6f, 17.4f)
                arcTo(2.0f, 2.0f, 0f, false, true, 17.6f, 19.4f)
                curveTo(10.4f, 19.4f, 4.6f, 13.6f, 4.6f, 6.4f)
                arcTo(2.0f, 2.0f, 0f, false, true, 6.6f, 4.4f)
                close()
            }
        }
    }

    val BarChart: ImageVector by lazy {
        icon("BarChart") {
            outline {
                moveTo(5.2f, 19.2f)
                lineTo(18.8f, 19.2f)
                moveTo(7.4f, 19.2f)
                lineTo(7.4f, 13.0f)
                moveTo(12.0f, 19.2f)
                lineTo(12.0f, 7.8f)
                moveTo(16.6f, 19.2f)
                lineTo(16.6f, 10.6f)
            }
        }
    }

    val Pulse: ImageVector by lazy {
        icon("Pulse") {
            outline {
                moveTo(3.6f, 12.0f)
                lineTo(7.4f, 12.0f)
                lineTo(9.8f, 5.8f)
                lineTo(13.8f, 18.2f)
                lineTo(16.4f, 12.0f)
                lineTo(20.4f, 12.0f)
            }
        }
    }
}
