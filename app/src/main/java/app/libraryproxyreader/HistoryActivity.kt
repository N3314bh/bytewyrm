package app.libraryproxyreader

import android.content.Intent
import android.os.Bundle
import android.text.format.DateUtils
import android.view.View
import androidx.appcompat.app.AppCompatActivity
import androidx.recyclerview.widget.LinearLayoutManager
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import app.libraryproxyreader.data.ReaderDatabase
import app.libraryproxyreader.databinding.ActivityListBinding
import app.libraryproxyreader.reader.ReaderSessionController
import app.libraryproxyreader.ui.BookProgressAdapter
import app.libraryproxyreader.ui.BookProgressRow
import app.libraryproxyreader.ui.confirmRemoveFromHistory

class HistoryActivity : AppCompatActivity() {

    private lateinit var binding: ActivityListBinding
    private lateinit var db: ReaderDatabase
    private lateinit var adapter: BookProgressAdapter

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityListBinding.inflate(layoutInflater)
        setContentView(binding.root)

        db = ReaderDatabase(this)
        // Clean up any older non-book or duplicate same-book rows.
        db.pruneHistoryToUniqueBooks()

        binding.toolbar.title = getString(R.string.title_history)
        binding.toolbar.setNavigationOnClickListener { finish() }
        binding.toolbar.menu.add(getString(R.string.action_clear_history)).apply {
            setOnMenuItemClickListener {
                confirmClearHistory()
                true
            }
        }
        binding.emptyView.text = getString(R.string.empty_history)

        adapter = BookProgressAdapter(
            onClick = { row ->
                val data = Intent()
                    .putExtra(MainActivity.EXTRA_OPEN_URL, row.url)
                    .putExtra(MainActivity.EXTRA_SHOW_BOOK_PAGE, true)
                setResult(RESULT_OK, data)
                finish()
            },
            onDelete = { row ->
                confirmRemoveFromHistory(row.title) {
                    db.deleteHistoryForBook(row.url)
                    loadHistory()
                }
            }
        )

        val padH = (16 * resources.displayMetrics.density).toInt()
        val padV = (12 * resources.displayMetrics.density).toInt()
        binding.recyclerView.setPadding(padH, padV, padH, padV)
        binding.recyclerView.clipToPadding = false
        binding.recyclerView.layoutManager = LinearLayoutManager(this)
        binding.recyclerView.adapter = adapter
        loadHistory()
    }

    private fun loadHistory() {
        val seenBooks = mutableSetOf<String>()
        val rows = db.getHistory()
            .filter { ReaderSessionController.isBookEntryUrl(it.url) }
            .filter { seenBooks.add(ReaderSessionController.extractBookKey(it.url)) }
            .map { entry ->
                val relTime = DateUtils.getRelativeTimeSpanString(entry.lastVisitedAt)
                val overallPct = db.getOverallBookProgress(entry.url, entry.scrollPercent)
                BookProgressRow(
                    url = entry.url,
                    title = ReaderSessionController.historyDisplayTitle(entry.title, entry.url),
                    subtitle = relTime.toString(),
                    progressPercent = overallPct
                )
            }
        adapter.replaceAll(rows)
        binding.emptyView.visibility = if (rows.isEmpty()) View.VISIBLE else View.GONE
    }

    private fun confirmClearHistory() {
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.action_clear_history)
            .setMessage("Remove all locally stored reading history?")
            .setPositiveButton(R.string.clear) { _, _ ->
                db.clearHistory()
                loadHistory()
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }
}
