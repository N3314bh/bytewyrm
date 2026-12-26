package app.libraryproxyreader

import android.content.Intent
import android.os.Bundle
import android.text.format.DateUtils
import android.view.View
import androidx.appcompat.app.AppCompatActivity
import androidx.recyclerview.widget.LinearLayoutManager
import app.libraryproxyreader.data.ReaderDatabase
import app.libraryproxyreader.databinding.ActivityListBinding
import app.libraryproxyreader.reader.ReaderSessionController
import app.libraryproxyreader.ui.EntryRow
import app.libraryproxyreader.ui.SimpleEntryAdapter

class BookmarksActivity : AppCompatActivity() {

    private lateinit var binding: ActivityListBinding
    private lateinit var db: ReaderDatabase
    private lateinit var adapter: SimpleEntryAdapter

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityListBinding.inflate(layoutInflater)
        setContentView(binding.root)

        db = ReaderDatabase(this)

        binding.toolbar.title = getString(R.string.title_bookmarks)
        binding.toolbar.setNavigationOnClickListener { finish() }
        binding.emptyView.text = getString(R.string.empty_bookmarks)

        adapter = SimpleEntryAdapter(
            items = mutableListOf(),
            showDelete = true,
            onClick = { row ->
                setResult(RESULT_OK, Intent().putExtra(MainActivity.EXTRA_OPEN_URL, row.url))
                finish()
            },
            onDelete = { row ->
                db.deleteBookmark(row.url)
                loadBookmarks()
            }
        )

        binding.recyclerView.layoutManager = LinearLayoutManager(this)
        binding.recyclerView.adapter = adapter
        loadBookmarks()
    }

    private fun loadBookmarks() {
        val rows = db.getBookmarks().filter { ReaderSessionController.isBookEntryUrl(it.url) }.map { bm ->
            val relTime = DateUtils.getRelativeTimeSpanString(bm.createdAt)
            val pct = if (bm.scrollPercent > 0) "${bm.scrollPercent}% read • " else ""
            EntryRow(
                url = bm.url,
                title = bm.title,
                subtitle = "$pct$relTime"
            )
        }
        adapter.replaceAll(rows)
        binding.emptyView.visibility = if (rows.isEmpty()) View.VISIBLE else View.GONE
    }
}
