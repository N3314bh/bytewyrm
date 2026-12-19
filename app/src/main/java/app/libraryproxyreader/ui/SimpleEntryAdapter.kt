package app.libraryproxyreader.ui

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import app.libraryproxyreader.databinding.ItemEntryBinding

data class EntryRow(
    val url: String,
    val title: String,
    val subtitle: String
)

class SimpleEntryAdapter(
    private val items: MutableList<EntryRow>,
    private val showDelete: Boolean,
    private val onClick: (EntryRow) -> Unit,
    private val onDelete: ((EntryRow) -> Unit)? = null
) : RecyclerView.Adapter<SimpleEntryAdapter.ViewHolder>() {

    class ViewHolder(val binding: ItemEntryBinding) : RecyclerView.ViewHolder(binding.root)

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
        val binding = ItemEntryBinding.inflate(
            LayoutInflater.from(parent.context), parent, false
        )
        return ViewHolder(binding)
    }

    override fun onBindViewHolder(holder: ViewHolder, position: Int) {
        val item = items[position]
        holder.binding.txtTitle.text = item.title
        holder.binding.txtMeta.text = item.subtitle
        holder.binding.root.setOnClickListener { onClick(item) }
        if (showDelete && onDelete != null) {
            holder.binding.btnDelete.visibility = View.VISIBLE
            holder.binding.btnDelete.setOnClickListener { onDelete.invoke(item) }
        } else {
            holder.binding.btnDelete.visibility = View.GONE
        }
    }

    override fun getItemCount(): Int = items.size

    fun replaceAll(newItems: List<EntryRow>) {
        items.clear()
        items.addAll(newItems)
        notifyDataSetChanged()
    }
}
