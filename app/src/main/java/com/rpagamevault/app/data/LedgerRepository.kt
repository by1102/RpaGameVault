package com.rpagamevault.app.data

import android.content.Context
import com.rpagamevault.app.model.GameRecord
import org.json.JSONArray
import java.io.File

class LedgerRepository(context: Context) {

    private val ledgerFile = File(context.filesDir, "game_ledger.json")

    fun loadAll(): MutableList<GameRecord> {
        if (!ledgerFile.exists()) return mutableListOf()
        return try {
            val text = ledgerFile.readText(Charsets.UTF_8)
            val arr = JSONArray(text)
            val list = mutableListOf<GameRecord>()
            for (i in 0 until arr.length()) {
                list.add(GameRecord.fromJson(arr.getJSONObject(i)))
            }
            list.sortedByDescending { it.installedAt }.toMutableList()
        } catch (_: Exception) {
            mutableListOf()
        }
    }

    fun upsert(record: GameRecord) {
        val list = loadAll()
        val existingIndex = list.indexOfFirst {
            (record.packageName.isNotBlank() && it.packageName == record.packageName) ||
                it.id == record.id
        }
        if (existingIndex >= 0) {
            list[existingIndex] = record
        } else {
            list.add(0, record)
        }
        saveAll(list)
    }

    fun removeById(id: String) {
        val list = loadAll().filterNot { it.id == id }
        saveAll(list)
    }

    private fun saveAll(list: List<GameRecord>) {
        val arr = JSONArray()
        list.forEach { arr.put(it.toJson()) }
        ledgerFile.writeText(arr.toString(2), Charsets.UTF_8)
    }
}
