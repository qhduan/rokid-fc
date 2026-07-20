package com.risenav.rokid.fc

import android.content.Context
import android.net.Uri
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * ROM 游戏库存储：记录上传的 .nes 文件（标题 + 文件路径）。
 */
class RomStore(context: Context) {

    data class Rom(val uri: String, val title: String)

    private val prefs = context.getSharedPreferences("roms", Context.MODE_PRIVATE)

    companion object {
        private const val KEY_ROMS = "rom_list"
    }

    fun load(): MutableList<Rom> {
        val result = mutableListOf<Rom>()
        try {
            val array = JSONArray(prefs.getString(KEY_ROMS, "[]") ?: "[]")
            for (i in 0 until array.length()) {
                val obj = array.getJSONObject(i)
                result.add(Rom(obj.getString("uri"), obj.getString("title")))
            }
        } catch (e: Exception) { }
        return result
    }

    fun add(uri: String, title: String) {
        val list = load()
        list.removeAll { it.uri == uri }
        list.add(0, Rom(uri, title))   // 最近玩的排最前
        save(list)
    }

    fun remove(uri: String) {
        val list = load()
        list.removeAll { it.uri == uri }
        save(list)
    }

    private fun save(list: List<Rom>) {
        val array = JSONArray()
        list.forEach { array.put(JSONObject().put("uri", it.uri).put("title", it.title)) }
        prefs.edit().putString(KEY_ROMS, array.toString()).apply()
    }
}
