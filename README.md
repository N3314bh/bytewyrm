# Bytewyrm (Android)

> **Unofficial wrapper:** Not affiliated with, endorsed by, or sponsored by O'Reilly Media. Requires your own active public library subscription that includes O'Reilly access.

A native Android (Kotlin + Material 3 + WebView) wrapper designed specifically for **public library O'Reilly subscriptions** accessed through EZproxy, OpenAthens, Gale, ProQuest, or direct library portals.

## Features

- **Persistent Library Login & Seamless Auto-Login**: Saves cookies across app restarts (including third-party SSO cookies), detects expired sessions, automatically redirects back to your library portal, and can auto-fill & submit your login form using credentials stored encrypted on-device (`EncryptedSharedPreferences` / Android Keystore). Includes loop protection (max 2 attempts per 30s), strict host restriction (only fills your configured portal/proxy domains, never third-party sites), and automatically pauses if a CAPTCHA or 2FA/OTP check appears so you can finish it manually.
- **Reader Mode Enhancements**: Live bottom sheet to customize **Theme** (`Site`, `Light`, `Sepia`, `Dark`), **Font** (`Default`, `Serif`, `Sans`, `Mono`), **Font Size** (`75%–160%`), **Line Height** (`1.2x–2.2x`), **Side Margins** (`0–64px`), **Clean Reader Mode** (hides cookie prompts/promo banners), and **Keep Screen On**.
- **Reading Progress, Bookmarks & History**: Automatically tracks scroll percentage per chapter in a local SQLite database, restores scroll position when you revisit a page, and provides dedicated **Bookmarks** and **History** screens. Single books can be removed from history without losing their bookmarks.
- **Background Sign-In**: **Log in** signs you in without leaving the current screen, and says what went wrong if it fails. Manual login is always available.
- **Faster Chapter Loading (experimental, off by default)**: Fetches chapter files directly after checking that they match the normal page. Turn it on in **Settings**.
- **Math Rendering**: Shows LaTeX formulas in tables, equations and text, using a bundled copy of [KaTeX](https://katex.org) (MIT license).
- **Mobile-Friendly Navigation & Fullscreen**: Compact bottom bar (`Home`, `TOC`, `Search`, `Reader`, `More`) plus true immersive fullscreen reading mode with a floating exit pill.

## Build & Run

### Command Line
Needs JDK 17 or 21, and the Android SDK (set `ANDROID_HOME`, or `sdk.dir` in `local.properties`).
```bash
./gradlew assembleDebug
```
The compiled APK is output to:
`app/build/outputs/apk/debug/app-debug.apk`

To install onto a connected Android device with USB debugging enabled:
```bash
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

### Android Studio
1. Open the cloned repository folder in **Android Studio**.
2. Let Gradle sync (create `local.properties` pointing `sdk.dir` to your Android SDK if Android Studio doesn't generate it automatically).
3. Connect an Android device (API 26+) or start an emulator, then press **Run**.

### First-Run Setup
1. Enter your public library's O'Reilly portal URL (e.g., `https://ezproxy.yourlibrary.org/login?url=https://learning.oreilly.com`).
2. To enable seamless auto-login: open **More → Settings → Auto-Login**, save your library card / username & PIN / password (stored encrypted via Android Keystore), and toggle **Enable seamless auto-login** on. If your library uses non-standard form fields, you can also set custom CSS selectors there.

## Project Layout

- `app/src/main/java/app/libraryproxyreader/MainActivity.kt` — lifecycle, controller wiring, UI-mode switching (`setUiMode`), central URL router (`openUrl`), toolbar/bottom-nav/overflow actions.
- `app/src/main/java/app/libraryproxyreader/EngineEventRouter.kt` — hidden WebView clients + JS bridge; routes page/bridge events to the controllers.
- `app/src/main/java/app/libraryproxyreader/auth/AuthController.kt` — library sign-in gate, prompts, portal setup, auto-login loop protection, session capability check.
- `app/src/main/java/app/libraryproxyreader/ui/` — `ReaderController` (native reader, continuous scroll, prefetch, TOC, progress), `ReaderChromeController` (insets, fullscreen, auto-hiding bars), `SearchController`, `LibraryHomeController`, `ReaderSettingsSheet`, `TocSheet`.
- `app/src/main/java/app/libraryproxyreader/web/HiddenEngine.kt` — engine WebView config, hidden-load bookkeeping, full-page chapter navigation; `EnginePage` (page classification), `EngineRequestFilter` (tracker/asset blocking).
- `app/src/main/java/app/libraryproxyreader/util/` — `UrlUtils`, `DeepLinks`.
- `app/src/main/java/app/libraryproxyreader/web/ReaderScriptInjector.kt` — Injected CSS/JS for themes, typography, clutter hiding, scroll tracking/restore, TOC/search triggers, and session-expiry detection.
- `app/src/main/java/app/libraryproxyreader/web/ReaderBridge.kt` — `@JavascriptInterface` bridge for scroll progress and session alerts.
- `app/src/main/java/app/libraryproxyreader/data/` — `ReaderPreferences.kt`, `ReaderDatabase.kt` (SQLite), and `ReaderModels.kt`.
- `app/src/main/java/app/libraryproxyreader/` — `BookmarksActivity.kt`, `HistoryActivity.kt`, `SettingsActivity.kt`.

## License

Copyright (C) 2026 N3314bh. Licensed under [GPL v3](LICENSE): share a modified version, share its source.
