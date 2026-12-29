package org.obhod.app

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/** Регионы из assets и настройки пользователя (SharedPreferences). Аналог core/state.py. */
class Store(private val context: Context) {
    private val prefs = context.getSharedPreferences("obhod", Context.MODE_PRIVATE)

    val regions: JSONObject by lazy {
        JSONObject(context.assets.open("regions.json").bufferedReader(Charsets.UTF_8).use { it.readText() })
    }

    /** Язык интерфейса; по умолчанию язык телефона, если он есть в I18n.LANGS, иначе английский. */
    var lang: String
        get() = prefs.getString("lang", null) ?: I18n.systemDefault()
        set(v) = prefs.edit().putString("lang", v).apply()

    var region: String
        get() = prefs.getString("region", "auto")!!
        set(v) = prefs.edit().putString("region", v).apply()

    /** Пусто — режим по умолчанию для региона. */
    var mode: String
        get() = prefs.getString("mode", "")!!
        set(v) = prefs.edit().putString("mode", v).apply()

    var keys: JSONArray
        get() = JSONArray(prefs.getString("keys", "[]"))
        set(v) = prefs.edit().putString("keys", v.toString()).apply()

    var selectedKey: Int
        get() = prefs.getInt("selected_key", 0)
        set(v) = prefs.edit().putInt("selected_key", v).apply()

    /** Пакеты приложений, которые ходят в сеть мимо VPN. */
    var bypassApps: Set<String>
        get() = prefs.getStringSet("bypass_apps", emptySet())!!.toSet()
        set(v) = prefs.edit().putStringSet("bypass_apps", v).apply()

    var dpiAll: Boolean
        get() = prefs.getBoolean("dpi_all", false)
        set(v) = prefs.edit().putBoolean("dpi_all", v).apply()

    fun strategyId(regionCode: String): String? = prefs.getString("strategy_$regionCode", null)
    fun setStrategyId(regionCode: String, id: String) = prefs.edit().putString("strategy_$regionCode", id).apply()

    fun regionCode(): String = if (region == "auto") Region.detect(context).first else region
    fun currentRegion(): JSONObject = regions.getJSONObject(regionCode())

    fun currentKey(): JSONObject? = keys.let { k -> if (selectedKey in 0 until k.length()) k.getJSONObject(selectedKey) else null }

    /** Выбор пользователя, если он выполним; иначе режим по умолчанию. */
    fun effectiveMode(): String {
        val r = currentRegion()
        var m = mode.ifEmpty { Config.defaultMode(r, keys.length() > 0) }
        if ((m == "dpi" || m == "hybrid") && !r.getBoolean("dpi_supported")) m = "vpn"
        if ((m == "vpn" || m == "hybrid") && keys.length() == 0 && r.getBoolean("dpi_supported")) m = "dpi"
        return m
    }

    fun strategy(): JSONObject? {
        val list = currentRegion().getJSONArray("strategies")
        if (list.length() == 0) return null
        val wanted = strategyId(regionCode())
        return (0 until list.length()).map { list.getJSONObject(it) }.firstOrNull { it.getString("id") == wanted } ?: list.getJSONObject(0)
    }

    /** Добавляет новые ключи и выбирает первый из найденных. Возвращает, сколько ключей оказались новыми. */
    fun addKeys(found: List<Keys.Key>, sub: String = ""): Int {
        val r = KeyList.add(keys, found, sub)
        keys = r.keys
        if (found.isNotEmpty()) selectedKey = r.selected
        return r.added
    }

    /** Заменяет ключи подписки свежими; выбранный ключ остаётся выбранным, если он ещё есть. */
    fun replaceSub(sub: String, found: List<Keys.Key>) {
        val r = KeyList.replaceSub(keys, selectedKey, sub, found)
        keys = r.keys
        selectedKey = r.selected
    }

    fun subs(): List<String> = keys.let { k -> (0 until k.length()).map { k.getJSONObject(it).optString("sub") } }.filter { it.isNotEmpty() }.distinct()

    fun deleteKey(index: Int) {
        val arr = keys
        if (index !in 0 until arr.length()) return
        arr.remove(index)
        val sel = selectedKey
        keys = arr
        selectedKey = if (index < sel) sel - 1 else sel.coerceAtMost((arr.length() - 1).coerceAtLeast(0))
    }
}

/** Операции со списком ключей без Android, чтобы их проверяли тесты. */
object KeyList {
    class Result(val keys: JSONArray, val selected: Int, val added: Int)

    private fun items(a: JSONArray) = (0 until a.length()).map { a.getJSONObject(it) }

    /** Один и тот же ключ — одна ссылка без имени; у ключей из JSON ссылки нет, сравниваем outbound. */
    private fun id(uri: String, outbound: JSONObject) = uri.substringBefore('#').ifEmpty { outbound.toString() }
    private fun id(o: JSONObject) = id(o.optString("uri"), o.getJSONObject("outbound"))
    private fun json(k: Keys.Key, sub: String) = JSONObject().put("name", k.name).put("uri", k.uri).put("outbound", k.outbound).put("sub", sub)

    fun add(keys: JSONArray, found: List<Keys.Key>, sub: String): Result {
        val list = items(keys).toMutableList()
        var selected = 0
        var added = 0
        found.forEachIndexed { n, k ->
            var i = list.indexOfFirst { id(it) == id(k.uri, k.outbound) }
            if (i < 0) {
                list += json(k, sub)
                i = list.size - 1
                added++
            } else if (sub.isNotEmpty()) {
                list[i] = json(k, sub)
            }
            if (n == 0) selected = i
        }
        return Result(JSONArray(list), selected, added)
    }

    fun replaceSub(keys: JSONArray, selected: Int, sub: String, found: List<Keys.Key>): Result {
        val old = items(keys)
        val chosen = old.getOrNull(selected)
        val fresh = found.distinctBy { id(it.uri, it.outbound) }.map { json(it, sub) }
        val at = old.indexOfFirst { it.optString("sub") == sub }.let { if (it < 0) old.size else it }
        val freshIds = fresh.map { id(it) }.toSet()
        fun keep(o: JSONObject) = o.optString("sub") != sub && id(o) !in freshIds
        val list = old.take(at).filter(::keep) + fresh + old.drop(at).filter(::keep)
        val i = chosen?.let { c -> list.indexOfFirst { id(it) == id(c) }.takeIf { it >= 0 }
            ?: list.indexOfFirst { it.optString("name") == c.optString("name") } } ?: 0
        return Result(JSONArray(list), i.coerceAtLeast(0), fresh.count { f -> old.none { id(it) == id(f) } })
    }
}
