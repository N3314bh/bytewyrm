package app.libraryproxyreader.ui

import android.app.Activity
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.LayerDrawable
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import app.libraryproxyreader.AppState
import app.libraryproxyreader.UiMode
import app.libraryproxyreader.databinding.ActivityMainBinding

/**
 * Owns the app "chrome" around content: system-bar insets, immersive fullscreen, and the
 * auto-hiding toolbar / bottom bar while reading.
 *
 * @param isChapterNavLoading chrome stays visible while a chapter is loading.
 * @param onBarsRestored lets the reader re-evaluate its bars when they can be shown again.
 */
class ReaderChromeController(
    private val activity: Activity,
    private val binding: ActivityMainBinding,
    private val state: AppState,
    private val isChapterNavLoading: () -> Boolean,
    private val onBarsRestored: () -> Unit
) {
    var isFullscreen = false
        private set
    var readerChromeVisible = true
        private set
    private var isImeVisible = false
    private var blackBottomBar = false

    private val handler = Handler(Looper.getMainLooper())
    private val autoHideRunnable = Runnable {
        if (state.uiMode == UiMode.READER && !isFullscreen && !isChapterNavLoading()) {
            setReaderChromeVisible(false)
        }
    }

    private val isReading: Boolean get() = state.uiMode == UiMode.READER

    fun setup() {
        setupWindowInsets()
        binding.fabExitFullscreen.setOnClickListener { setFullscreen(false) }
    }

    fun release() {
        handler.removeCallbacksAndMessages(null)
    }

    fun updateSystemBarAppearance(isNightUi: Boolean) {
        val controller = WindowCompat.getInsetsController(activity.window, activity.window.decorView)
        controller.isAppearanceLightStatusBars = !isNightUi
        controller.isAppearanceLightNavigationBars = !isNightUi
        blackBottomBar = isNightUi
        if (isNightUi) {
            // True black, so AMOLED screens leave these pixels off.
            binding.bottomBar.setBackgroundColor(Color.BLACK)
            activity.window.navigationBarColor = Color.BLACK
        }
    }

    /** Paints the area behind the system navigation bar, which the root view only pads. */
    private fun blackStrip(height: Int) = LayerDrawable(arrayOf(ColorDrawable(Color.BLACK))).apply {
        setLayerGravity(0, Gravity.BOTTOM)
        setLayerHeight(0, height)
    }

    /** Single tap on the reader toggles the bars. */
    fun toggleReaderChrome() {
        if (isReading && !isFullscreen) {
            setReaderChromeVisible(!readerChromeVisible)
        }
    }

    /** The user started dragging the reader: get the bars out of the way. */
    fun hideForUserScroll() {
        if (isReading && !isFullscreen && readerChromeVisible) {
            setReaderChromeVisible(false)
        }
    }

    /** Restores fully visible, non-animated chrome when leaving the reader. */
    fun resetForNonReaderMode() {
        handler.removeCallbacks(autoHideRunnable)
        readerChromeVisible = true
        cancelAnimations()
        binding.appBar.alpha = 1f
        binding.bottomBar.alpha = 1f
        binding.bookProgressBar.alpha = 1f
        if (!isFullscreen) {
            binding.appBar.visibility = View.VISIBLE
        }
        updateBottomNavVisibility()
        updateContentContainerMargins()
    }

    fun setReaderChromeVisible(visible: Boolean, scheduleAutoHide: Boolean = visible) {
        readerChromeVisible = visible
        handler.removeCallbacks(autoHideRunnable)
        if (!isReading || isFullscreen) return

        cancelAnimations()
        if (visible) {
            binding.appBar.visibility = View.VISIBLE
            binding.bottomBar.visibility = View.VISIBLE
            onBarsRestored()
            binding.bookProgressBar.animate().alpha(1f).setDuration(FADE_MS).start()
            binding.appBar.animate().alpha(1f).setDuration(FADE_MS).start()
            binding.bottomBar.animate().alpha(1f).setDuration(FADE_MS).start()
            if (scheduleAutoHide) {
                handler.postDelayed(autoHideRunnable, AUTO_HIDE_DELAY_MS)
            }
        } else {
            fadeOutAndHide(binding.appBar)
            fadeOutAndHide(binding.bottomBar)
            fadeOutAndHide(binding.bookProgressBar)
        }
    }

    fun setFullscreen(enable: Boolean) {
        isFullscreen = enable
        val controller = WindowCompat.getInsetsController(activity.window, activity.window.decorView)
        if (enable) {
            binding.appBar.visibility = View.GONE
            updateBottomNavVisibility()
            binding.sessionBanner.visibility = View.GONE
            binding.bookProgressBar.visibility = View.GONE
            binding.fabExitFullscreen.visibility = View.VISIBLE
            controller.hide(WindowInsetsCompat.Type.systemBars())
            controller.systemBarsBehavior =
                WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        } else {
            binding.appBar.visibility = View.VISIBLE
            updateBottomNavVisibility()
            binding.fabExitFullscreen.visibility = View.GONE
            onBarsRestored()
            controller.show(WindowInsetsCompat.Type.systemBars())
        }
        updateContentContainerMargins()
    }

    fun updateBottomNavVisibility() {
        val hiddenByReaderChrome = isReading && !readerChromeVisible
        binding.bottomBar.visibility =
            if (isFullscreen || isImeVisible || hiddenByReaderChrome) View.GONE else View.VISIBLE
        updateContentContainerMargins()
    }

    /** The reader draws edge-to-edge under the bars; other screens sit between them. */
    fun updateContentContainerMargins() {
        val lp = binding.contentContainer.layoutParams as? ViewGroup.MarginLayoutParams ?: return
        val overlayMode = isReading || isFullscreen
        val desiredTop = when {
            overlayMode -> 0
            binding.topChrome.visibility == View.VISIBLE -> binding.topChrome.height
            else -> 0
        }
        val desiredBottom = when {
            overlayMode -> 0
            binding.bottomBar.visibility == View.VISIBLE -> binding.bottomChrome.height
            else -> 0
        }
        if (lp.topMargin != desiredTop || lp.bottomMargin != desiredBottom) {
            lp.topMargin = desiredTop
            lp.bottomMargin = desiredBottom
            binding.contentContainer.layoutParams = lp
        }
    }

    private fun setupWindowInsets() {
        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { view, insets ->
            val systemBars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
            val imeNowVisible = insets.isVisible(WindowInsetsCompat.Type.ime()) || ime.bottom > 0
            if (blackBottomBar) view.background = blackStrip(systemBars.bottom)
            view.setPadding(
                systemBars.left,
                systemBars.top,
                systemBars.right,
                maxOf(systemBars.bottom, ime.bottom)
            )
            if (isImeVisible != imeNowVisible) {
                isImeVisible = imeNowVisible
                updateBottomNavVisibility()
            }
            WindowInsetsCompat.CONSUMED
        }
        ViewCompat.requestApplyInsets(binding.root)
        val chromeLayoutListener = View.OnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            updateContentContainerMargins()
        }
        binding.topChrome.addOnLayoutChangeListener(chromeLayoutListener)
        binding.bottomChrome.addOnLayoutChangeListener(chromeLayoutListener)
    }

    private fun cancelAnimations() {
        binding.appBar.animate().cancel()
        binding.bottomBar.animate().cancel()
        binding.bookProgressBar.animate().cancel()
    }

    private fun fadeOutAndHide(view: View) {
        view.animate().alpha(0f).setDuration(FADE_MS).withEndAction {
            if (!readerChromeVisible && isReading) view.visibility = View.GONE
        }.start()
    }

    companion object {
        private const val FADE_MS = 180L
        private const val AUTO_HIDE_DELAY_MS = 2800L
    }
}
