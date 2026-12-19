package app.libraryproxyreader.ui

import android.app.Activity
import android.content.Context
import android.content.res.Configuration
import android.view.View
import android.view.inputmethod.InputMethodManager
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import app.libraryproxyreader.AppNightMode
import app.libraryproxyreader.data.ReaderPreferences

fun Activity.showKeyboardFor(view: View) {
    view.requestFocus()
    view.post {
        WindowCompat.getInsetsController(window, view).show(WindowInsetsCompat.Type.ime())
    }
}

fun View.hideKeyboard() {
    context.getSystemService(InputMethodManager::class.java)
        ?.hideSoftInputFromWindow(windowToken, 0)
}

/** Whether the app is in night mode, honouring the user's in-app override. */
fun Context.isNightUi(prefs: ReaderPreferences): Boolean = when (prefs.appNightMode) {
    AppNightMode.DARK -> true
    AppNightMode.LIGHT -> false
    AppNightMode.SYSTEM ->
        (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
}

fun Context.dp(value: Float): Int = (value * resources.displayMetrics.density).toInt()
