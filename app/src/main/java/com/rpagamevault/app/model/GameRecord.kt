package com.rpagamevault.app.model

import org.json.JSONObject

data class GameRecord(
    val id: String,
    val name: String,
    val packageName: String,
    val dataDirPath: String,
    val tempApkPath: String,
    val installedAt: Long,
    val notes: String = ""
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("name", name)
        put("packageName", packageName)
        put("dataDirPath", dataDirPath)
        put("tempApkPath", tempApkPath)
        put("installedAt", installedAt)
        put("notes", notes)
    }

    companion object {
        fun fromJson(obj: JSONObject): GameRecord = GameRecord(
            id = obj.optString("id"),
            name = obj.optString("name"),
            packageName = obj.optString("packageName"),
            dataDirPath = obj.optString("dataDirPath"),
            tempApkPath = obj.optString("tempApkPath"),
            installedAt = obj.optLong("installedAt", System.currentTimeMillis()),
            notes = obj.optString("notes", "")
        )
    }
}
