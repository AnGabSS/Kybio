package eu.kanade.tachiyomi.ui.base.delegate

import android.app.Activity
import eu.kanade.tachiyomi.R
import mihon.app.di.appGraph

interface ThemingDelegate {
    fun applyAppTheme(activity: Activity)

    companion object {
        fun getThemeResIds(isAmoled: Boolean): List<Int> {
            return if (isAmoled) listOf(R.style.ThemeOverlay_Tachiyomi_Amoled) else emptyList()
        }
    }
}

class ThemingDelegateImpl : ThemingDelegate {
    override fun applyAppTheme(activity: Activity) {
        val uiPreferences = activity.appGraph.uiPreferences
        ThemingDelegate.getThemeResIds(uiPreferences.themeDarkAmoled.get())
            .forEach(activity::setTheme)
    }
}
