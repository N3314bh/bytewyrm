package app.libraryproxyreader.data

import android.content.Context
import android.content.SharedPreferences
import androidx.preference.PreferenceManager
import app.libraryproxyreader.AppNightMode
import app.libraryproxyreader.ReaderFont
import app.libraryproxyreader.ReaderTextAlign
import app.libraryproxyreader.ReaderTheme

class ReaderPreferences(context: Context) {

    private val prefs: SharedPreferences =
        PreferenceManager.getDefaultSharedPreferences(context.applicationContext)

    var libraryPortalUrl: String
        get() = prefs.getString(KEY_PORTAL_URL, "")?.trim().orEmpty()
        set(value) = prefs.edit().putString(KEY_PORTAL_URL, value.trim()).apply()

    var extraAllowedDomains: String
        get() = prefs.getString(KEY_EXTRA_DOMAINS, "")?.trim().orEmpty()
        set(value) = prefs.edit().putString(KEY_EXTRA_DOMAINS, value.trim()).apply()

    val fastChapterFetchEnabled: Boolean
        get() = prefs.getBoolean("fast_chapter_fetch", false)

    var lastUrl: String
        get() = prefs.getString(KEY_LAST_URL, "").orEmpty()
        set(value) = prefs.edit().putString(KEY_LAST_URL, value).apply()

    var lastOreillyOrigin: String
        get() = prefs.getString(KEY_LAST_OREILLY_ORIGIN, "").orEmpty()
        set(value) = prefs.edit().putString(KEY_LAST_OREILLY_ORIGIN, value).apply()

    var lastPortalHost: String
        get() = prefs.getString(KEY_LAST_PORTAL_HOST, "").orEmpty()
        set(value) = prefs.edit().putString(KEY_LAST_PORTAL_HOST, value.lowercase()).apply()

    var isSessionVerified: Boolean
        get() = if (prefs.contains(KEY_SESSION_VERIFIED)) {
            prefs.getBoolean(KEY_SESSION_VERIFIED, false)
        } else {
            lastOreillyOrigin.isNotBlank()
        }
        set(value) = prefs.edit().putBoolean(KEY_SESSION_VERIFIED, value).apply()

    var restoreLastPage: Boolean
        get() = prefs.getBoolean(KEY_RESTORE_LAST_PAGE, true)
        set(value) = prefs.edit().putBoolean(KEY_RESTORE_LAST_PAGE, value).apply()

    var keepScreenOn: Boolean
        get() = prefs.getBoolean(KEY_KEEP_SCREEN_ON, true)
        set(value) = prefs.edit().putBoolean(KEY_KEEP_SCREEN_ON, value).apply()

    var hideClutter: Boolean
        get() = prefs.getBoolean(KEY_HIDE_CLUTTER, true)
        set(value) = prefs.edit().putBoolean(KEY_HIDE_CLUTTER, value).apply()

    var appNightMode: AppNightMode
        get() = AppNightMode.fromKey(prefs.getString(KEY_APP_NIGHT_MODE, AppNightMode.SYSTEM.key))
        set(value) = prefs.edit().putString(KEY_APP_NIGHT_MODE, value.key).apply()

    var readerTheme: ReaderTheme
        get() = ReaderTheme.fromKey(prefs.getString(KEY_THEME, ReaderTheme.SITE.key))
        set(value) = prefs.edit().putString(KEY_THEME, value.key).apply()

    var readerFont: ReaderFont
        get() = ReaderFont.fromKey(prefs.getString(KEY_FONT, ReaderFont.DEFAULT.key))
        set(value) = prefs.edit().putString(KEY_FONT, value.key).apply()

    var readerTextAlign: ReaderTextAlign
        get() = ReaderTextAlign.fromKey(prefs.getString(KEY_TEXT_ALIGN, ReaderTextAlign.ORIGINAL.key))
        set(value) = prefs.edit().putString(KEY_TEXT_ALIGN, value.key).apply()

    var readerHyphenation: Boolean
        get() = prefs.getBoolean(KEY_HYPHENATION, true)
        set(value) = prefs.edit().putBoolean(KEY_HYPHENATION, value).apply()

    var fontSizePercent: Int
        get() = prefs.getInt(KEY_FONT_SIZE, 100).coerceIn(75, 160)
        set(value) = prefs.edit().putInt(KEY_FONT_SIZE, value.coerceIn(75, 160)).apply()

    var lineHeightPercent: Int
        get() = prefs.getInt(KEY_LINE_HEIGHT, 150).coerceIn(120, 220)
        set(value) = prefs.edit().putInt(KEY_LINE_HEIGHT, value.coerceIn(120, 220)).apply()

    var sideMarginPx: Int
        get() = prefs.getInt(KEY_SIDE_MARGIN, 18).coerceIn(0, 64)
        set(value) = prefs.edit().putInt(KEY_SIDE_MARGIN, value.coerceIn(0, 64)).apply()

    var autoLoginEnabled: Boolean
        get() = prefs.getBoolean(KEY_AUTO_LOGIN_ENABLED, false)
        set(value) = prefs.edit().putBoolean(KEY_AUTO_LOGIN_ENABLED, value).apply()

    var autoLoginUserSelector: String
        get() = prefs.getString(KEY_AUTO_LOGIN_USER_SELECTOR, "")?.trim().orEmpty()
        set(value) = prefs.edit().putString(KEY_AUTO_LOGIN_USER_SELECTOR, value.trim()).apply()

    var autoLoginPassSelector: String
        get() = prefs.getString(KEY_AUTO_LOGIN_PASS_SELECTOR, "")?.trim().orEmpty()
        set(value) = prefs.edit().putString(KEY_AUTO_LOGIN_PASS_SELECTOR, value.trim()).apply()

    var autoLoginSubmitSelector: String
        get() = prefs.getString(KEY_AUTO_LOGIN_SUBMIT_SELECTOR, "")?.trim().orEmpty()
        set(value) = prefs.edit().putString(KEY_AUTO_LOGIN_SUBMIT_SELECTOR, value.trim()).apply()

    var hasConfiguredPortal: Boolean
        get() = libraryPortalUrl.isNotBlank()
        private set(_) {}

    fun allowedHosts(): Set<String> {
        val hosts = mutableSetOf(
            "learning.oreilly.com",
            "oreilly.com",
            "go.oreilly.com",
            "www.oreilly.com",
            "safari.oreilly.com",
            "openathens.net",
            "gale.com",
            "proquest.com",
            "bibliocommons.com"
        )
        extractHost(libraryPortalUrl)?.let { hosts.add(it) }
        extraAllowedDomains
            .split(",", ";", "\n", " ")
            .map { it.trim().lowercase() }
            .filter { it.isNotBlank() }
            .forEach { hosts.add(it.removePrefix("https://").removePrefix("http://").substringBefore("/")) }
        return hosts
    }

    private fun extractHost(url: String): String? = runCatching {
        android.net.Uri.parse(url).host?.lowercase()
    }.getOrNull()

    companion object {
        const val KEY_PORTAL_URL = "library_portal_url"
        const val KEY_EXTRA_DOMAINS = "extra_allowed_domains"
        const val KEY_LAST_URL = "last_url"
        const val KEY_LAST_OREILLY_ORIGIN = "last_oreilly_origin"
        const val KEY_LAST_PORTAL_HOST = "last_portal_host"
        const val KEY_SESSION_VERIFIED = "is_session_verified"
        const val KEY_RESTORE_LAST_PAGE = "restore_last_page"
        const val KEY_KEEP_SCREEN_ON = "keep_screen_on"
        const val KEY_HIDE_CLUTTER = "hide_clutter"
        const val KEY_APP_NIGHT_MODE = "app_night_mode"
        const val KEY_THEME = "reader_theme"
        const val KEY_FONT = "reader_font"
        const val KEY_TEXT_ALIGN = "reader_text_align"
        const val KEY_HYPHENATION = "reader_hyphenation"
        const val KEY_FONT_SIZE = "reader_font_size"
        const val KEY_LINE_HEIGHT = "reader_line_height"
        const val KEY_SIDE_MARGIN = "reader_side_margin"
        const val KEY_AUTO_LOGIN_ENABLED = "auto_login_enabled"
        const val KEY_AUTO_LOGIN_USER_SELECTOR = "auto_login_user_selector"
        const val KEY_AUTO_LOGIN_PASS_SELECTOR = "auto_login_pass_selector"
        const val KEY_AUTO_LOGIN_SUBMIT_SELECTOR = "auto_login_submit_selector"
    }
}
