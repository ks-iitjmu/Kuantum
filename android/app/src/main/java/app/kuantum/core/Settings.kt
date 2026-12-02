package app.kuantum.core

import android.content.Context
import androidx.core.content.edit
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

enum class ThemeMode { SYSTEM, LIGHT, DARK }

/** Non-secret UI preferences. */
class Settings(context: Context) {
    private val prefs = context.getSharedPreferences("kuantum.settings", Context.MODE_PRIVATE)

    private val _themeMode = MutableStateFlow(
        runCatching { ThemeMode.valueOf(prefs.getString("theme", null)!!) }.getOrDefault(ThemeMode.SYSTEM),
    )
    val themeMode: StateFlow<ThemeMode> = _themeMode.asStateFlow()

    private val _dynamicColor = MutableStateFlow(prefs.getBoolean("dynamic_color", false))
    val dynamicColor: StateFlow<Boolean> = _dynamicColor.asStateFlow()

    /** Show our online status and last seen to contacts (and, in return, see theirs). */
    private val _showPresence = MutableStateFlow(prefs.getBoolean("show_presence", true))
    val showPresence: StateFlow<Boolean> = _showPresence.asStateFlow()

    fun setShowPresence(show: Boolean) {
        _showPresence.value = show
        prefs.edit { putBoolean("show_presence", show) }
    }

    fun setThemeMode(mode: ThemeMode) {
        _themeMode.value = mode
        prefs.edit { putString("theme", mode.name) }
    }

    fun setDynamicColor(enabled: Boolean) {
        _dynamicColor.value = enabled
        prefs.edit { putBoolean("dynamic_color", enabled) }
    }
}
