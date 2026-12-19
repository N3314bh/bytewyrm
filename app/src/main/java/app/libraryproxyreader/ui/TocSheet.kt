package app.libraryproxyreader.ui

import android.app.Activity
import androidx.recyclerview.widget.LinearLayoutManager
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import app.libraryproxyreader.databinding.BottomSheetTocBinding
import app.libraryproxyreader.reader.TocEntry

/** Bottom sheet listing a book's table of contents, scrolled to the active chapter. */
object TocSheet {

    fun show(
        activity: Activity,
        entries: List<TocEntry>,
        activeIndex: Int,
        subtitle: CharSequence,
        onSelect: (TocEntry) -> Unit
    ) {
        val sheet = BottomSheetDialog(activity)
        val sheetBinding = BottomSheetTocBinding.inflate(activity.layoutInflater)
        sheet.setContentView(sheetBinding.root)

        sheetBinding.tocSubtitle.text = subtitle
        sheetBinding.btnCloseToc.setOnClickListener { sheet.dismiss() }

        val layoutManager = LinearLayoutManager(activity)
        sheetBinding.recyclerToc.layoutManager = layoutManager
        val tocAdapter = TocAdapter(
            entries = entries,
            activeIndex = activeIndex,
            onSelect = { entry ->
                sheet.dismiss()
                onSelect(entry)
            }
        )
        sheetBinding.recyclerToc.adapter = tocAdapter

        val maxHeight = (activity.resources.displayMetrics.heightPixels * 0.72f).toInt()
        sheetBinding.recyclerToc.layoutParams = sheetBinding.recyclerToc.layoutParams.apply {
            height = maxHeight
        }
        sheet.behavior.state = BottomSheetBehavior.STATE_EXPANDED
        sheet.behavior.skipCollapsed = true

        if (activeIndex >= 0) {
            val visiblePos = tocAdapter.getVisiblePositionForEntry(activeIndex)
            if (visiblePos >= 0) {
                sheetBinding.recyclerToc.post {
                    layoutManager.scrollToPositionWithOffset(visiblePos, activity.dp(100f))
                }
            }
        }
        sheet.show()
    }
}
