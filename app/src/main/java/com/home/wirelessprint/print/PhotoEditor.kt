package com.home.wirelessprint.print

import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.home.wirelessprint.databinding.RowPhotoBinding
import com.home.wirelessprint.scan.DocumentScanProcessor
import kotlinx.coroutines.*
import java.util.Collections

fun AppCompatActivity.editPhotos(initial: List<Photo>, save: (List<Photo>) -> Unit) {
    val scope = CoroutineScope(lifecycleScope.coroutineContext + SupervisorJob(lifecycleScope.coroutineContext[Job]))
    val items = initial.toMutableList()
    val list = RecyclerView(this).apply {
        layoutManager = LinearLayoutManager(context)
        adapter = PhotoAdapter(items, scope)
    }
    MaterialAlertDialogBuilder(this)
        .setTitle("整理图片")
        .setView(list)
        .setNegativeButton("取消", null)
        .setPositiveButton("应用") { _, _ -> if (initial != items) save(items.toList()) }
        .setOnDismissListener { scope.cancel() }
        .show()
}

private class PhotoAdapter(val items: MutableList<Photo>, val scope: CoroutineScope) :
    RecyclerView.Adapter<PhotoAdapter.Holder>() {

    class Holder(val row: RowPhotoBinding) : RecyclerView.ViewHolder(row.root) {
        var load: Job? = null
    }

    override fun getItemCount() = items.size
    override fun onCreateViewHolder(parent: ViewGroup, type: Int) =
        Holder(RowPhotoBinding.inflate(LayoutInflater.from(parent.context), parent, false))

    override fun onViewRecycled(holder: Holder) {
        holder.load?.cancel()
        holder.row.thumb.setImageDrawable(null)
    }

    override fun onBindViewHolder(holder: Holder, index: Int) = with(holder.row) {
        val photo = items[index]
        val context = root.context.applicationContext
        position.text = (index + 1).toString()
        earlier.isEnabled = index > 0
        later.isEnabled = index < items.lastIndex
        remove.isEnabled = itemCount > 1
        thumb.setImageDrawable(null)
        thumb.rotation = photo.turns * 90f
        holder.load?.cancel()
        holder.load = scope.launch {
            val bitmap = withContext(Dispatchers.IO) { DocumentScanProcessor.loadBitmap(context, photo.uri, 192) }
            if (bitmap != null) thumb.setImageBitmap(bitmap) else position.text = "!"
        }
        fun move(delta: Int) {
            val at = holder.bindingAdapterPosition
            if (at !in items.indices || at + delta !in items.indices) return
            Collections.swap(items, at, at + delta)
            notifyItemRangeChanged(minOf(at, at + delta), 2)
        }
        earlier.setOnClickListener { move(-1) }
        later.setOnClickListener { move(1) }
        rotate.setOnClickListener {
            val at = holder.bindingAdapterPosition
            if (at in items.indices) {
                items[at] = items[at].rotated()
                notifyItemChanged(at)
            }
        }
        remove.setOnClickListener {
            val at = holder.bindingAdapterPosition
            if (at in items.indices && items.size > 1) {
                items.removeAt(at)
                notifyItemRemoved(at)
                notifyItemRangeChanged(0, items.size)
            }
        }
    }
}
