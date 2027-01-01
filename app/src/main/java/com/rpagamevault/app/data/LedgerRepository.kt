package com.rpagamevault.app.data

import android.content.Context
import com.rpagamevault.app.model.GameRecord
import org.json.JSONArray
import java.io.File

class LedgerRepository(context: Context) {

    private val ledgerFile = File(context.filesDir, "game_ledger.json")
    private val ioLock = Any()

    fun loadAll(): MutableList<GameRecord> = synchronized(ioLock) {
        loadAllLocked()
    }

    fun upsert(record: GameRecord) = synchronized(ioLock) {
        val list = loadAllLocked()
        val existingIndex = list.indexOfFirst {
            (record.packageName.isNotBlank() && it.packageName == record.packageName) ||
                it.id == record.id
        }
        if (existingIndex >= 0) {
            val old = list[existingIndex]
            list[existingIndex] = record.copy(
                id = old.id.ifBlank { record.id },
                pinned = record.pinned || old.pinned,
                lastPlayedAt = maxOf(record.lastPlayedAt, old.lastPlayedAt),
                launchCount = maxOf(record.launchCount, old.launchCount)
            )
        } else {
            list.add(0, record)
        }
        saveAllLocked(list)
    }

    fun upsertAll(records: List<GameRecord>): Int = synchronized(ioLock) {
        if (records.isEmpty()) return@synchronized 0
        val list = loadAllLocked()
        var added = 0
        for (record in records) {
            val existingIndex = list.indexOfFirst {
                (record.packageName.isNotBlank() && it.packageName == record.packageName) ||
                    it.id == record.id
            }
            if (existingIndex < 0) {
                list.add(record)
                added++
            }
        }
        if (added > 0) {
            saveAllLocked(list)
        }
        added
    }

    fun removeById(id: String) = synchronized(ioLock) {
        val list = loadAllLocked().filterNot { it.id == id }
        saveAllLocked(list)
    }

    fun togglePin(id: String): Boolean = synchronized(ioLock) {
        val list = loadAllLocked()
        val idx = list.indexOfFirst { it.id == id }
        if (idx < 0) return@synchronized false
        val updated = list[idx].copy(pinned = !list[idx].pinned)
        list[idx] = updated
        saveAllLocked(list)
        updated.pinned
    }

    fun recordLaunch(id: String) = synchronized(ioLock) {
        val list = loadAllLocked()
        val idx = list.indexOfFirst { it.id == id }
        if (idx < 0) return@synchronized
        val old = list[idx]
        list[idx] = old.copy(
            lastPlayedAt = System.currentTimeMillis(),
            launchCount = old.launchCount + 1
        )
        saveAllLocked(list)
    }

    private fun loadAllLocked(): MutableList<GameRecord> {
        if (!ledgerFile.exists()) return mutableListOf()
        return try {
            val text = ledgerFile.readText(Charsets.UTF_8)
            val arr = JSONArray(text)
            val list = mutableListOf<GameRecord>()
            for (i in 0 until arr.length()) {
                list.add(GameRecord.fromJson(arr.getJSONObject(i)))
            }
            list.sortedWith(
                compareByDescending<GameRecord> { it.pinned }
                    .thenByDescending { it.lastPlayedAt }
                    .thenByDescending { it.installedAt }
            ).toMutableList()
        } catch (_: Exception) {
            mutableListOf()
        }
    }

    private fun saveAllLocked(list: List<GameRecord>) {
        val arr = JSONArray()
        list.forEach { arr.put(it.toJson()) }
        val payload = arr.toString(2)
        val tmpFile = File(ledgerFile.parentFile, "${ledgerFile.name}.tmp")
        try {
            tmpFile.writeText(payload, Charsets.UTF_8)
            if (!tmpFile.renameTo(ledgerFile)) {
                ledgerFile.writeText(payload, Charsets.UTF_8)
                tmpFile.delete()
            }
        } catch (_: Exception) {
            tmpFile.delete()
            ledgerFile.writeText(payload, Charsets.UTF_8)
        }
    }
}
