package io.github.mixooo.soranix.floating

import android.content.Context
import android.graphics.Typeface
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.TextView
import io.github.mixooo.soranix.R

/** The lyrics list: lines of lyrics (the one being sung lit), a message, or search results to pick from. */
class LyricsAdapter(context: Context) : BaseAdapter() {

    /** [detail] is only set for a search result. */
    data class Row(val text: String, val detail: String? = null)

    private class Holder(val text: TextView, val detail: TextView)

    private val inflater = LayoutInflater.from(context)
    private val normal = context.getColor(R.color.sx_accent)
    private val lit = context.getColor(R.color.sx_text)
    private var rows: List<Row> = emptyList()

    var current: Int = -1
        set(value) {
            if (value != field) {
                field = value
                notifyDataSetChanged()
            }
        }

    fun submit(newRows: List<Row>, currentRow: Int = -1) {
        rows = newRows
        current = currentRow
        notifyDataSetChanged()
    }

    override fun getCount(): Int = rows.size

    override fun getItem(position: Int): Row = rows[position]

    override fun getItemId(position: Int): Long = position.toLong()

    override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
        val view = convertView ?: inflater.inflate(R.layout.item_lyric, parent, false).also {
            it.tag = Holder(it.findViewById(R.id.lyric_text), it.findViewById(R.id.lyric_detail))
        }
        val holder = view.tag as Holder
        val row = rows[position]
        val isLit = position == current
        holder.text.text = row.text
        holder.text.setTextColor(if (isLit) lit else normal)
        holder.text.setTypeface(null, if (isLit || row.detail != null) Typeface.BOLD else Typeface.NORMAL)
        holder.detail.visibility = if (row.detail == null) View.GONE else View.VISIBLE
        holder.detail.text = row.detail
        return view
    }
}
