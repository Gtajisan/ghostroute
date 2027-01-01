package dev.ghostroute.app.ui

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import dev.ghostroute.app.R

data class Row(
    val title: String,
    val subtitle: String = "",
    val accent: Boolean = false
)

class RowAdapter(
    private val onClick: (Int) -> Unit,
    private val onLongClick: (Int) -> Unit = {}
) : RecyclerView.Adapter<RowAdapter.VH>() {

    private var items: List<Row> = emptyList()

    fun submit(rows: List<Row>) {
        items = rows
        notifyDataSetChanged()
    }

    override fun getItemCount(): Int = items.size

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val view = LayoutInflater.from(parent.context).inflate(R.layout.item_row, parent, false)
        return VH(view)
    }

    override fun onBindViewHolder(holder: VH, position: Int) {
        val row = items[position]
        holder.title.text = row.title
        holder.subtitle.text = row.subtitle
        holder.title.setTextColor(
            if (row.accent) holder.itemView.context.getColor(R.color.accent)
            else holder.itemView.context.getColor(R.color.text)
        )
        holder.itemView.setOnClickListener { onClick(holder.bindingAdapterPosition) }
        holder.itemView.setOnLongClickListener {
            onLongClick(holder.bindingAdapterPosition)
            true
        }
    }

    class VH(view: View) : RecyclerView.ViewHolder(view) {
        val title: TextView = view.findViewById(R.id.rowTitle)
        val subtitle: TextView = view.findViewById(R.id.rowSubtitle)
    }
}
