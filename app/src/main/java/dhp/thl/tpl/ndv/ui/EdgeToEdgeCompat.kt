package dhp.thl.tpl.ndv.ui

import android.app.Activity
import android.content.res.Configuration
import android.os.Build
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsControllerCompat

/**
 * Edge-to-edge without the deprecated window APIs (`setStatusBarColor`, `setNavigationBarColor`,
 * `LAYOUT_IN_DISPLAY_CUTOUT_MODE_*`) that `androidx.activity.enableEdgeToEdge` calls internally and Play flags
 * for Android 15+. Transparent bars and the display-cutout mode come from the activity themes instead
 * (`android:statusBarColor`, `android:navigationBarColor`, `android:windowLayoutInDisplayCutoutMode`);
 * this only draws behind the system bars and sets light / dark bar icons from the current night mode.
 */
object EdgeToEdgeCompat {
    fun enable(activity: Activity) {
        val window = activity.window
        WindowCompat.setDecorFitsSystemWindows(window, false)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            window.isNavigationBarContrastEnforced = false
        }
        val dark = (activity.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES
        WindowInsetsControllerCompat(window, window.decorView).apply {
            isAppearanceLightStatusBars = !dark
            isAppearanceLightNavigationBars = !dark
        }
    }
}
