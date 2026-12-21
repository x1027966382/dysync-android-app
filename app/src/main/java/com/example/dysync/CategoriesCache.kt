package com.example.dysync

import android.content.Context
import androidx.preference.PreferenceManager
import org.json.JSONArray
import org.json.JSONObject

/**
 * 风格分类本地缓存（stale-while-revalidate）：
 * 启动先用上次的 chips 立刻显示，/api/categories 后台刷新成功再覆盖并回写。
 * 按服务器地址分别存，切换服务器互不串扰；数量差几条无所谓，不挡首屏。
 */
object CategoriesCacheCodec {

    private const val VERSION = 1

    fun encode(result: CategoriesResult, savedAtMs: Long): String {
        val items = JSONArray()
        result.items.forEach { item ->
            items.put(JSONObject().put("name", item.name).put("count", item.count))
        }
        return JSONObject()
            .put("v", VERSION)
            .put("savedAt", savedAtMs)
            .put("total", result.total)
            .put("categorized", result.categorized)
            .put("items", items)
            .toString()
    }

    /** 解析缓存；损坏/版本不符/无有效条目一律返回 null（当作没缓存）。 */
    fun decode(raw: String?): CategoriesResult? {
        if (raw.isNullOrBlank()) return null
        val root = runCatching { JSONObject(raw) }.getOrNull() ?: return null
        if (root.optInt("v", -1) != VERSION) return null
        val arr = root.optJSONArray("items") ?: return null
        val items = (0 until arr.length()).mapNotNull { i ->
            arr.optJSONObject(i)?.let {
                StyleCategory(
                    name = it.optString("name").trim(),
                    count = it.optInt("count", 0).coerceAtLeast(0)
                )
            }?.takeIf { it.name.isNotBlank() }
        }
        if (items.isEmpty()) return null
        return CategoriesResult(
            items = items,
            total = root.optInt("total", 0).coerceAtLeast(0),
            categorized = root.optInt("categorized", 0).coerceAtLeast(0)
        )
    }
}

object CategoriesCacheStore {

    private fun key(baseUrl: String) = "style_categories_cache_$baseUrl"

    fun load(context: Context, baseUrl: String): CategoriesResult? =
        CategoriesCacheCodec.decode(
            PreferenceManager.getDefaultSharedPreferences(context)
                .getString(key(baseUrl), null)
        )

    fun save(context: Context, baseUrl: String, result: CategoriesResult) {
        if (result.items.isEmpty()) {
            clear(context, baseUrl)
            return
        }
        PreferenceManager.getDefaultSharedPreferences(context).edit()
            .putString(
                key(baseUrl),
                CategoriesCacheCodec.encode(result, System.currentTimeMillis())
            )
            .apply()
    }

    fun clear(context: Context, baseUrl: String) {
        PreferenceManager.getDefaultSharedPreferences(context).edit()
            .remove(key(baseUrl))
            .apply()
    }
}
