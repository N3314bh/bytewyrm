package app.libraryproxyreader

import androidx.appcompat.app.AppCompatDelegate

data class BookmarkEntry(
    val id: Long = 0,
    val url: String,
    val title: String,
    val scrollPercent: Int,
    val createdAt: Long
)

data class HistoryEntry(
    val url: String,
    val title: String,
    val scrollPercent: Int,
    val lastVisitedAt: Long
)

enum class AppNightMode(val key: String, val delegateMode: Int) {
    SYSTEM("system", AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM),
    LIGHT("light", AppCompatDelegate.MODE_NIGHT_NO),
    DARK("dark", AppCompatDelegate.MODE_NIGHT_YES);

    companion object {
        fun fromKey(key: String?): AppNightMode =
            entries.firstOrNull { it.key == key } ?: SYSTEM
    }
}

enum class ReaderTheme(val key: String) {
    SITE("site"),
    LIGHT("light"),
    SEPIA("sepia"),
    DARK("dark");

    companion object {
        fun fromKey(key: String?): ReaderTheme =
            entries.firstOrNull { it.key == key } ?: SITE
    }
}

enum class ReaderFont(val key: String, val cssFamily: String) {
    DEFAULT("default", ""),
    SERIF("serif", "Georgia, 'Times New Roman', serif"),
    SANS("sans", "-apple-system, BlinkMacSystemFont, 'Roboto', 'Segoe UI', sans-serif"),
    MONO("mono", "'JetBrains Mono', 'Fira Code', Menlo, Consolas, monospace");

    companion object {
        fun fromKey(key: String?): ReaderFont =
            entries.firstOrNull { it.key == key } ?: DEFAULT
    }
}

enum class ReaderTextAlign(val key: String) {
    ORIGINAL("original"),
    LEFT("left"),
    CENTER("center"),
    RIGHT("right"),
    JUSTIFY("justify");

    companion object {
        fun fromKey(key: String?): ReaderTextAlign =
            entries.firstOrNull { it.key == key } ?: ORIGINAL
    }
}
