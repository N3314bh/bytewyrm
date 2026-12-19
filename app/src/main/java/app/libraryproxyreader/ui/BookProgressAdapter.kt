package app.libraryproxyreader.ui

import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import app.libraryproxyreader.databinding.ItemProgressCardBinding

data class BookProgressRow(
    val url: String,
    val title: String,
    val subtitle: String,
    val progressPercent: Int
)

class BookProgressAdapter(
    private val items: MutableList<BookProgressRow> = mutableListOf(),
    private val onClick: (BookProgressRow) -> Unit
) : RecyclerView.Adapter<BookProgressAdapter.ViewHolder>() {

    class ViewHolder(val binding: ItemProgressCardBinding) : RecyclerView.ViewHolder(binding.root)

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
        val binding = ItemProgressCardBinding.inflate(
            LayoutInflater.from(parent.context), parent, false
        )
        return ViewHolder(binding)
    }

    override fun onBindViewHolder(holder: ViewHolder, position: Int) {
        val item = items[position]
        val pct = item.progressPercent.coerceIn(0, 100)
        holder.binding.txtCardTitle.text = item.title
        holder.binding.txtCardSubtitle.text = item.subtitle
        holder.binding.progressCard.progress = pct
        holder.binding.txtProgressPercent.text = "$pct%"
        BookCoverLoader.load(holder.binding.imgBookCover, item.url)
        holder.binding.root.setOnClickListener { onClick(item) }
    }

    override fun getItemCount(): Int = items.size

    fun replaceAll(newItems: List<BookProgressRow>) {
        items.clear()
        items.addAll(newItems)
        notifyDataSetChanged()
    }
}
