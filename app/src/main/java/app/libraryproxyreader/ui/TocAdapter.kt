package app.libraryproxyreader.ui

import android.graphics.Typeface
import android.util.TypedValue
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.RecyclerView
import app.libraryproxyreader.R
import app.libraryproxyreader.databinding.ItemTocEntryBinding
import app.libraryproxyreader.reader.TocEntry

class TocAdapter(
    private val entries: List<TocEntry>,
    private val activeIndex: Int,
    private val onSelect: (TocEntry) -> Unit
) : RecyclerView.Adapter<TocAdapter.ViewHolder>() {

    private val hasChildrenFlags: BooleanArray = BooleanArray(entries.size) { i ->
        i + 1 < entries.size && entries[i + 1].depth > entries[i].depth
    }

    private val expandedIndices = mutableSetOf<Int>()
    private val visibleIndices = mutableListOf<Int>()

    init {
        // Auto-expand the ancestor chain of the active item so the user sees where they are.
        if (activeIndex in entries.indices) {
            var targetDepth = entries[activeIndex].depth
            for (i in activeIndex - 1 downTo 0) {
                if (targetDepth <= 0) break
                val d = entries[i].depth
                if (d < targetDepth) {
                    if (hasChildrenFlags[i]) {
                        expandedIndices.add(i)
                    }
                    targetDepth = d
                }
            }
        }
        rebuildVisibleIndices()
    }

    private fun rebuildVisibleIndices() {
        visibleIndices.clear()
        var i = 0
        while (i < entries.size) {
            val depth = entries[i].depth
            visibleIndices.add(i)
            if (hasChildrenFlags[i] && i !in expandedIndices) {
                var j = i + 1
                while (j < entries.size && entries[j].depth > depth) {
                    j++
                }
                i = j
            } else {
                i++
            }
        }
    }

    fun getVisiblePositionForEntry(entryIndex: Int): Int {
        return visibleIndices.indexOf(entryIndex)
    }

    private fun hasActiveDescendant(parentEntryIndex: Int): Boolean {
        if (activeIndex !in entries.indices || activeIndex <= parentEntryIndex) return false
        val parentDepth = entries[parentEntryIndex].depth
        for (i in parentEntryIndex + 1 until entries.size) {
            if (entries[i].depth <= parentDepth) return false
            if (i == activeIndex) return true
        }
        return false
    }

    private fun toggleExpand(entryIndex: Int) {
        val adapterPos = visibleIndices.indexOf(entryIndex)
        if (adapterPos < 0 || !hasChildrenFlags[entryIndex]) return

        val wasExpanded = entryIndex in expandedIndices
        val previousVisible = visibleIndices.toList()
        if (wasExpanded) {
            expandedIndices.remove(entryIndex)
        } else {
            expandedIndices.add(entryIndex)
        }
        rebuildVisibleIndices()

        // Animate just the inserted/removed slice right below the toggled row.
        val countDiff = visibleIndices.size - previousVisible.size
        notifyItemChanged(adapterPos)
        if (countDiff > 0) {
            notifyItemRangeInserted(adapterPos + 1, countDiff)
        } else if (countDiff < 0) {
            notifyItemRangeRemoved(adapterPos + 1, -countDiff)
        }
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
        val binding = ItemTocEntryBinding.inflate(
            LayoutInflater.from(parent.context), parent, false
        )
        return ViewHolder(binding)
    }

    override fun onBindViewHolder(holder: ViewHolder, position: Int) {
        val entryIndex = visibleIndices[position]
        val entry = entries[entryIndex]
        val isActive = entryIndex == activeIndex
        val hasChildren = hasChildrenFlags[entryIndex]
        val isExpanded = entryIndex in expandedIndices
        val isCollapsedActiveParent = hasChildren && !isExpanded && hasActiveDescendant(entryIndex)
        val ctx = holder.itemView.context

        holder.binding.tocEntryTitle.text = entry.title
        holder.binding.tocEntryTitle.setTextSize(
            TypedValue.COMPLEX_UNIT_SP,
            when {
                entry.depth >= 2 -> 13f
                entry.depth == 1 -> 14f
                else -> 15f
            }
        )

        val indentStep = (18f * ctx.resources.displayMetrics.density).toInt()
        val indentPx = (entry.depth.coerceAtMost(3)) * indentStep
        val content = holder.binding.tocItemContent
        content.setPaddingRelative(
            indentPx,
            content.paddingTop,
            content.paddingEnd,
            content.paddingBottom
        )

        val toggle = holder.binding.tocExpandToggle
        if (hasChildren) {
            toggle.visibility = View.VISIBLE
            val targetRotation = if (isExpanded) 0f else -90f
            toggle.animate().cancel()
            toggle.rotation = targetRotation
            toggle.contentDescription = if (isExpanded) {
                "Collapse ${entry.title}"
            } else {
                "Expand ${entry.title}"
            }
            toggle.setOnClickListener {
                toggleExpand(entryIndex)
            }
        } else {
            toggle.visibility = View.GONE
            toggle.setOnClickListener(null)
        }

        if (isActive || isCollapsedActiveParent) {
            val activeBg = ContextCompat.getColor(ctx, R.color.toc_active_bg)
            content.setBackgroundColor(activeBg)
            holder.binding.tocActiveBar.visibility = View.VISIBLE
            holder.binding.tocCurrentBadge.visibility = if (isActive) View.VISIBLE else View.GONE
            holder.binding.tocEntryTitle.setTextColor(ContextCompat.getColor(ctx, R.color.oreilly_red))
            holder.binding.tocEntryTitle.setTypeface(null, Typeface.BOLD)
        } else {
            content.setBackgroundColor(android.graphics.Color.TRANSPARENT)
            holder.binding.tocActiveBar.visibility = View.INVISIBLE
            holder.binding.tocCurrentBadge.visibility = View.GONE
            val typed = TypedValue()
            val attr = if (entry.depth > 0) {
                com.google.android.material.R.attr.colorOnSurfaceVariant
            } else {
                com.google.android.material.R.attr.colorOnSurface
            }
            ctx.theme.resolveAttribute(attr, typed, true)
            holder.binding.tocEntryTitle.setTextColor(typed.data)
            holder.binding.tocEntryTitle.setTypeface(null, Typeface.NORMAL)
        }

        val dividerParams = holder.binding.tocDivider.layoutParams as ViewGroup.MarginLayoutParams
        val baseMargin = (20f * ctx.resources.displayMetrics.density).toInt()
        dividerParams.marginStart = if (entry.depth > 0) baseMargin + indentPx else baseMargin
        holder.binding.tocDivider.layoutParams = dividerParams
        holder.binding.tocDivider.visibility =
            if (position == visibleIndices.lastIndex) View.GONE else View.VISIBLE

        holder.binding.tocItemRoot.setOnClickListener { onSelect(entry) }
    }

    override fun getItemCount(): Int = visibleIndices.size

    class ViewHolder(val binding: ItemTocEntryBinding) : RecyclerView.ViewHolder(binding.root)
}
