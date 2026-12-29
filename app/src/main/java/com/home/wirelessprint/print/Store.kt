package com.home.wirelessprint.print

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.*

data class Printer(val name: String, val address: String)
data class Record(val label: String, val detail: String, val queue: String, val id: Int, val state: Int = 0) {
    val finished get() = state in 7..9
    val status get() = when (state) {
        3 -> "等待打印"
        4 -> "已挂起"
        5 -> "正在处理"
        6 -> "处理暂停"
        7 -> "已取消"
        8 -> "已中止"
        9 -> "队列已完成"
        else -> "已提交"
    }
}

class Store(context: Context) {
    val prefs = context.getSharedPreferences("wireless_print_prefs", Context.MODE_PRIVATE)
    val printer get() = prefs.getString("printer_label", null) ?: "Samsung M2020"
    val address get() = runCatching { PrinterAddress(prefs.getString("server_url", null) ?: DEFAULT_QUEUE) }.getOrNull()
    val mono get() = prefs.getBoolean("pref_monochrome", true)
    val fill get() = prefs.getBoolean("pref_fill_page", false)
    val landscape get() = prefs.getBoolean("pref_landscape", false)
    fun printers(): List<Printer> {
        val saved = JSONArray(prefs.getString("printers", "[]"))
        val entries = (0 until saved.length()).map { i ->
            val row = saved.getJSONObject(i)
            Printer(row.getString("name"), row.getString("address"))
        }
        val active = address?.let { Printer(printer, it.ipp) }
        return (listOfNotNull(active) + entries).distinctBy { it.address }
    }

    private fun saveList(list: List<Printer>) {
        val rows = JSONArray()
        list.forEach { rows.put(JSONObject().put("name", it.name).put("address", it.address)) }
        prefs.edit().putString("printer_label", list.first().name)
            .putString("server_url", list.first().address)
            .putString("printers", rows.toString()).apply()
    }

    fun setPrinter(name: String, addr: PrinterAddress) {
        val active = Printer(name.ifBlank { addr.http.path.substringAfterLast('/') }, addr.ipp)
        saveList(listOf(active) + printers().filterNot { it.address == addr.ipp })
    }

    fun removePrinter(ipp: String) {
        val remaining = printers().filterNot { it.address == ipp }
        if (remaining.isNotEmpty()) saveList(remaining)
    }

    fun history(): List<Record> {
        val list = JSONArray(prefs.getString("jobs", "[]"))
        val recent = (0 until list.length()).map {
            val row = list.getJSONObject(it)
            Record(row.getString("label"), row.getString("detail"), row.getString("queue"), row.getInt("id"), row.optInt("state", 0))
        }
        val old = prefs.getString("print_history", "").orEmpty().lines().filter { it.isNotBlank() }
        return (recent + old.map { Record("旧版记录", it, "", 0) }).take(10)
    }

    fun update(job: Record, state: Int): Boolean {
        if (state !in 3..9) return false
        val list = JSONArray(prefs.getString("jobs", "[]"))
        for (index in 0 until list.length()) {
            val row = list.getJSONObject(index)
            if (job.id != row.getInt("id") || job.queue != row.getString("queue")) continue
            if (row.optInt("state") in 7..9 || row.optInt("state") == state) return false
            row.put("state", state)
            prefs.edit().putString("jobs", list.toString()).apply()
            return true
        }
        return false
    }

    fun clear() = prefs.edit().remove("jobs").remove("print_history").apply()

    fun record(label: String, queue: String, id: Int?) {
        val time = SimpleDateFormat("MM-dd HH:mm", Locale.CHINA).format(Date())
        val jobs = JSONArray()
        jobs.put(JSONObject().put("label", label).put("detail", "$time  ·  $printer")
            .put("queue", queue).put("id", id ?: 0))
        val old = JSONArray(prefs.getString("jobs", "[]"))
        repeat(minOf(9, old.length())) { jobs.put(old.get(it)) }
        prefs.edit().putString("jobs", jobs.toString()).apply()
    }
}
