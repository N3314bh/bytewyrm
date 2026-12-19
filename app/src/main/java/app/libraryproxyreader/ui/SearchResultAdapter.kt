package app.libraryproxyreader.ui

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import app.libraryproxyreader.databinding.ItemSearchResultBinding
import app.libraryproxyreader.reader.SearchResultItem

class SearchResultAdapter(
    private val items: MutableList<SearchResultItem> = mutableListOf(),
    private val onClick: (SearchResultItem) -> Unit
) : RecyclerView.Adapter<SearchResultAdapter.ViewHolder>() {

    class ViewHolder(val binding: ItemSearchResultBinding) : RecyclerView.ViewHolder(binding.root)

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
        val binding = ItemSearchResultBinding.inflate(
            LayoutInflater.from(parent.context), parent, false
        )
        return ViewHolder(binding)
    }

    override fun onBindViewHolder(holder: ViewHolder, position: Int) {
        val item = items[position]
        val b = holder.binding
        val formatLabel = item.format.replace("-", " ").ifBlank { "book" }
        b.txtFormatBadge.text = formatLabel
        b.txtYear.text = item.year
        b.txtYear.visibility = if (item.year.isNotBlank()) View.VISIBLE else View.GONE
        b.txtTitle.text = item.title
        b.txtMeta.text = item.metaSummary
        b.txtMeta.visibility = if (item.metaSummary.isNotBlank()) View.VISIBLE else View.GONE
        if (item.description.isNotBlank()) {
            b.txtDescription.text = item.description
            b.txtDescription.visibility = View.VISIBLE
        } else {
            b.txtDescription.visibility = View.GONE
        }
        b.root.setOnClickListener { onClick(item) }
        BookCoverLoader.load(b.imgCover, item.url, item.coverUrl)
    }

    override fun getItemCount(): Int = items.size

    fun replaceAll(newItems: List<SearchResultItem>) {
        items.clear()
        items.addAll(newItems)
        notifyDataSetChanged()
    }

    fun appendAll(moreItems: List<SearchResultItem>) {
        if (moreItems.isEmpty()) return
        val start = items.size
        items.addAll(moreItems)
        notifyItemRangeInserted(start, moreItems.size)
    }
}
