package com.bitchat.android.ui.linkz

import androidx.compose.ui.graphics.Color

/**
 * Per-chat background presets (Chat Info → Background, WeChat-style).
 * WeChat offers preset wallpapers, album, and camera; Linkz ships
 * muted solid presets only — local display choice, never synced.
 * Colors are chosen to sit behind both bubble fills (green own,
 * surface incoming) in light and dark mode.
 */
data class LinkzBackgroundPreset(
    val id: String,
    val label: String,
    val color: Color
)

val LINKZ_BACKGROUND_PRESETS: List<LinkzBackgroundPreset> = listOf(
    LinkzBackgroundPreset("mist", "Mist", Color(0xFFE8EEF2)),
    LinkzBackgroundPreset("sage", "Sage", Color(0xFFE3EBDD)),
    LinkzBackgroundPreset("sand", "Sand", Color(0xFFF2E9D8)),
    LinkzBackgroundPreset("rose", "Rose", Color(0xFFF3E2E0)),
    LinkzBackgroundPreset("lavender", "Lavender", Color(0xFFE6E2F0)),
    LinkzBackgroundPreset("slate", "Slate", Color(0xFF3A4149)),
    LinkzBackgroundPreset("forest", "Forest", Color(0xFF2E4038)),
    LinkzBackgroundPreset("ink", "Ink", Color(0xFF23272E))
)

/** Preset for a stored id, or null for the theme default background. */
fun linkzBackgroundPreset(presetId: String?): LinkzBackgroundPreset? =
    LINKZ_BACKGROUND_PRESETS.firstOrNull { it.id == presetId }
