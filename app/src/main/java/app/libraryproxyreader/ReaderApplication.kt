package app.libraryproxyreader

import android.app.Application
import android.webkit.CookieManager
import androidx.appcompat.app.AppCompatDelegate
import app.libraryproxyreader.data.ReaderPreferences

class ReaderApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        // Apply persisted whole-app Day/Night mode before any Activity inflates.
        val prefs = ReaderPreferences(this)
        AppCompatDelegate.setDefaultNightMode(prefs.appNightMode.delegateMode)
        // Ensure cookies persist across app restarts for library proxy sessions.
        CookieManager.getInstance().setAcceptCookie(true)
    }
}
