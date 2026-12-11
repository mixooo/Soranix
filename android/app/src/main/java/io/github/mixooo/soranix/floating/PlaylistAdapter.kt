package io.github.mixooo.soranix.floating

import android.content.Context
import android.graphics.Typeface
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.TextView
import io.github.mixooo.soranix.R

/** The playlist under the floating player: "n. Artist - Title" and the length, the playing song in white. */
class PlaylistAdapter(context: Context) : BaseAdapter() {

    data class Row(val label: String, val time: String)

    private class Holder(val title: TextView, val time: TextView)

    private val inflater = LayoutInflater.from(context)
    private val normal = context.getColor(R.color.sx_accent)
    private val playing = context.getColor(R.color.sx_text)
    private var rows: List<Row> = emptyList()

    var current: Int = -1
        set(value) {
            if (value != field) {
                field = value
                notifyDataSetChanged()
            }
        }

    fun submit(newRows: List<Row>) {
        if (newRows == rows) return
        rows = newRows
        notifyDataSetChanged()
    }

    override fun getCount(): Int = rows.size

    override fun getItem(position: Int): Row = rows[position]

    override fun getItemId(position: Int): Long = position.toLong()

    override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
        val view = convertView ?: inflater.inflate(R.layout.item_track, parent, false).also {
            it.tag = Holder(it.findViewById(R.id.track_title), it.findViewById(R.id.track_time))
        }
        val holder = view.tag as Holder
        val row = rows[position]
        val isCurrent = position == current
        val color = if (isCurrent) playing else normal
        holder.title.text = view.context.getString(R.string.playlist_row, position + 1, row.label)
        holder.title.setTextColor(color)
        holder.title.setTypeface(null, if (isCurrent) Typeface.BOLD else Typeface.NORMAL)
        holder.time.text = row.time
        holder.time.setTextColor(color)
        return view
    }
}
