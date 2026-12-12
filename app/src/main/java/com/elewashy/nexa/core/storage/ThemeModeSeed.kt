package com.elewashy.nexa.core.storage

import android.content.Context
import androidx.compose.runtime.Immutable
import androidx.core.content.edit
import com.elewashy.nexa.core.theme.DEFAULT_THEME_COLOR_ARGB
import com.elewashy.nexa.ui.theme.AppThemeMode

/** Narrow immutable projection of the four theme preferences needed to render the app chrome. */
@Immutable
data class ThemeAppearance(
    val themeMode: Int = AppThemeMode.SYSTEM,
    val dynamicColor: Boolean = true,
    val pureBlack: Boolean = false,
    val selectedThemeColor: Int = DEFAULT_THEME_COLOR_ARGB,
)

/**
 * Synchronous SharedPreferences mirror for theme preferences so the first Compose frame renders
 * with the user's last selected appearance without blocking on DataStore IO.
 */
object ThemeModeSeed {

    private const val PREFS_NAME = "theme_prefs"
    private const val KEY_NIGHT_MODE = "night_mode"
    private const val KEY_DYNAMIC_COLOR = "dynamic_color"
    private const val KEY_PURE_BLACK = "pure_black"
    private const val KEY_SELECTED_THEME_COLOR = "selected_theme_color"

    fun readThemeAppearance(context: Context): ThemeAppearance {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return ThemeAppearance(
            themeMode = prefs.getInt(KEY_NIGHT_MODE, AppThemeMode.SYSTEM),
            dynamicColor = prefs.getBoolean(KEY_DYNAMIC_COLOR, true),
            pureBlack = prefs.getBoolean(KEY_PURE_BLACK, false),
            selectedThemeColor = prefs.getInt(KEY_SELECTED_THEME_COLOR, DEFAULT_THEME_COLOR_ARGB),
        )
    }

    fun mirrorAll(
        context: Context,
        themeMode: Int,
        dynamicColor: Boolean,
        pureBlack: Boolean,
        selectedThemeColor: Int,
    ) {
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit {
            putInt(KEY_NIGHT_MODE, themeMode)
            putBoolean(KEY_DYNAMIC_COLOR, dynamicColor)
            putBoolean(KEY_PURE_BLACK, pureBlack)
            putInt(KEY_SELECTED_THEME_COLOR, selectedThemeColor)
        }
    }

    fun mirrorThemeMode(context: Context, mode: Int) {
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit { putInt(KEY_NIGHT_MODE, mode) }
    }

    fun mirrorDynamicColor(context: Context, enabled: Boolean) {
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit { putBoolean(KEY_DYNAMIC_COLOR, enabled) }
    }

    fun mirrorPureBlack(context: Context, enabled: Boolean) {
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit { putBoolean(KEY_PURE_BLACK, enabled) }
    }

    fun mirrorSelectedThemeColor(context: Context, color: Int) {
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit { putInt(KEY_SELECTED_THEME_COLOR, color) }
    }
}
