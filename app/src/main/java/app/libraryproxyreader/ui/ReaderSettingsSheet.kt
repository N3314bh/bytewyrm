package app.libraryproxyreader.ui

import android.app.Activity
import androidx.appcompat.app.AppCompatDelegate
import com.google.android.material.bottomsheet.BottomSheetDialog
import app.libraryproxyreader.AppNightMode
import app.libraryproxyreader.ReaderFont
import app.libraryproxyreader.ReaderTextAlign
import app.libraryproxyreader.ReaderTheme
import app.libraryproxyreader.data.ReaderPreferences
import app.libraryproxyreader.databinding.BottomSheetReaderSettingsBinding

/** Live reader customisation sheet: app theme, reader theme, font, sizing, alignment and toggles. */
object ReaderSettingsSheet {

    /**
     * @param onStyleChanged called after any preference that affects reader rendering changes.
     * @param onKeepScreenOnChanged called after the keep-screen-on toggle changes.
     */
    fun show(
        activity: Activity,
        prefs: ReaderPreferences,
        onStyleChanged: () -> Unit,
        onKeepScreenOnChanged: () -> Unit
    ) {
        val dialog = BottomSheetDialog(activity)
        val sheet = BottomSheetReaderSettingsBinding.inflate(activity.layoutInflater)
        dialog.setContentView(sheet.root)

        when (prefs.appNightMode) {
            AppNightMode.LIGHT -> sheet.groupAppNightMode.check(sheet.btnAppThemeDay.id)
            AppNightMode.DARK -> sheet.groupAppNightMode.check(sheet.btnAppThemeNight.id)
            AppNightMode.SYSTEM -> sheet.groupAppNightMode.check(sheet.btnAppThemeSystem.id)
        }
        sheet.groupAppNightMode.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked) return@addOnButtonCheckedListener
            val nextMode = when (checkedId) {
                sheet.btnAppThemeDay.id -> AppNightMode.LIGHT
                sheet.btnAppThemeNight.id -> AppNightMode.DARK
                else -> AppNightMode.SYSTEM
            }
            if (nextMode != prefs.appNightMode) {
                prefs.appNightMode = nextMode
                dialog.dismiss()
                AppCompatDelegate.setDefaultNightMode(nextMode.delegateMode)
            }
        }

        when (prefs.readerTheme) {
            ReaderTheme.SITE -> sheet.groupTheme.check(sheet.btnThemeSite.id)
            ReaderTheme.LIGHT -> sheet.groupTheme.check(sheet.btnThemeLight.id)
            ReaderTheme.SEPIA -> sheet.groupTheme.check(sheet.btnThemeSepia.id)
            ReaderTheme.DARK -> sheet.groupTheme.check(sheet.btnThemeDark.id)
        }
        sheet.groupTheme.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked) return@addOnButtonCheckedListener
            prefs.readerTheme = when (checkedId) {
                sheet.btnThemeLight.id -> ReaderTheme.LIGHT
                sheet.btnThemeSepia.id -> ReaderTheme.SEPIA
                sheet.btnThemeDark.id -> ReaderTheme.DARK
                else -> ReaderTheme.SITE
            }
            onStyleChanged()
        }

        when (prefs.readerFont) {
            ReaderFont.DEFAULT -> sheet.groupFont.check(sheet.btnFontDefault.id)
            ReaderFont.SERIF -> sheet.groupFont.check(sheet.btnFontSerif.id)
            ReaderFont.SANS -> sheet.groupFont.check(sheet.btnFontSans.id)
            ReaderFont.MONO -> sheet.groupFont.check(sheet.btnFontMono.id)
        }
        sheet.groupFont.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked) return@addOnButtonCheckedListener
            prefs.readerFont = when (checkedId) {
                sheet.btnFontSerif.id -> ReaderFont.SERIF
                sheet.btnFontSans.id -> ReaderFont.SANS
                sheet.btnFontMono.id -> ReaderFont.MONO
                else -> ReaderFont.DEFAULT
            }
            onStyleChanged()
        }

        sheet.sliderFontSize.value = prefs.fontSizePercent.toFloat()
        sheet.txtFontSizeValue.text = "${prefs.fontSizePercent}%"
        sheet.sliderFontSize.addOnChangeListener { _, value, _ ->
            val pct = value.toInt()
            prefs.fontSizePercent = pct
            sheet.txtFontSizeValue.text = "$pct%"
            onStyleChanged()
        }

        sheet.sliderLineHeight.value = prefs.lineHeightPercent.toFloat()
        sheet.txtLineHeightValue.text = formatLineHeight(prefs.lineHeightPercent)
        sheet.sliderLineHeight.addOnChangeListener { _, value, _ ->
            val pct = value.toInt()
            prefs.lineHeightPercent = pct
            sheet.txtLineHeightValue.text = formatLineHeight(pct)
            onStyleChanged()
        }

        sheet.sliderMargins.value = prefs.sideMarginPx.toFloat()
        sheet.txtMarginValue.text = "${prefs.sideMarginPx}px"
        sheet.sliderMargins.addOnChangeListener { _, value, _ ->
            val px = value.toInt()
            prefs.sideMarginPx = px
            sheet.txtMarginValue.text = "${px}px"
            onStyleChanged()
        }

        sheet.switchHideClutter.isChecked = prefs.hideClutter
        sheet.switchHideClutter.setOnCheckedChangeListener { _, checked ->
            prefs.hideClutter = checked
            onStyleChanged()
        }

        sheet.switchKeepScreenOn.isChecked = prefs.keepScreenOn
        sheet.switchKeepScreenOn.setOnCheckedChangeListener { _, checked ->
            prefs.keepScreenOn = checked
            onKeepScreenOnChanged()
        }

        when (prefs.readerTextAlign) {
            ReaderTextAlign.ORIGINAL -> sheet.groupTextAlign.check(sheet.btnAlignOriginal.id)
            ReaderTextAlign.LEFT -> sheet.groupTextAlign.check(sheet.btnAlignLeft.id)
            ReaderTextAlign.CENTER -> sheet.groupTextAlign.check(sheet.btnAlignCenter.id)
            ReaderTextAlign.RIGHT -> sheet.groupTextAlign.check(sheet.btnAlignRight.id)
            ReaderTextAlign.JUSTIFY -> sheet.groupTextAlign.check(sheet.btnAlignJustify.id)
        }
        sheet.groupTextAlign.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked) return@addOnButtonCheckedListener
            prefs.readerTextAlign = when (checkedId) {
                sheet.btnAlignLeft.id -> ReaderTextAlign.LEFT
                sheet.btnAlignCenter.id -> ReaderTextAlign.CENTER
                sheet.btnAlignRight.id -> ReaderTextAlign.RIGHT
                sheet.btnAlignJustify.id -> ReaderTextAlign.JUSTIFY
                else -> ReaderTextAlign.ORIGINAL
            }
            onStyleChanged()
        }

        sheet.switchHyphenation.isChecked = prefs.readerHyphenation
        sheet.switchHyphenation.setOnCheckedChangeListener { _, checked ->
            prefs.readerHyphenation = checked
            onStyleChanged()
        }

        dialog.show()
    }

    private fun formatLineHeight(percent: Int): String = String.format("%.1fx", percent / 100f)
}
