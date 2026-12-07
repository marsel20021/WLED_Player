package com.marsel.wledplayer.skip.sources

import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import kotlin.math.roundToLong

/** Помощники для разбора ответов источников: нужны всем трём, поэтому в одном месте. */
internal object SourcesJson {

    fun objectOrNull(json: String): JSONObject? = try {
        JSONObject(json)
    } catch (e: JSONException) {
        null
    }

    /**
     * Корень ответа. У части сервисов данные лежат внутри "data" — если ожидаемых полей
     * на верхнем уровне нет, заглядываем туда.
     */
    fun root(json: String, vararg keys: String): JSONObject? {
        val o = objectOrNull(json) ?: return null
        if (keys.any { o.has(it) }) return o
        return o.optJSONObject("data") ?: o
    }

    /** Поле бывает объектом или массивом объектов — приводим к списку. */
    fun items(root: JSONObject, key: String): List<JSONObject> {
        val v = root.opt(key)
        return when (v) {
            is JSONObject -> listOf(v)
            is JSONArray -> (0 until v.length()).mapNotNull { v.optJSONObject(it) }
            else -> emptyList()
        }
    }

    /** Число в миллисекундах. null — поля нет или оно не число. */
    fun JSONObject.longOrNull(key: String): Long? {
        if (!has(key) || isNull(key)) return null
        val d = optDouble(key, Double.NaN)
        return if (d.isNaN()) null else d.roundToLong()
    }

    /** Число в секундах, переведённое в миллисекунды. */
    fun JSONObject.secondsToMs(key: String): Long? {
        if (!has(key) || isNull(key)) return null
        val d = optDouble(key, Double.NaN)
        return if (d.isNaN()) null else (d * 1000).roundToLong()
    }

    /** Время: сначала пробуем точное поле в миллисекундах, потом поле в секундах. */
    fun JSONObject.timeMs(msKey: String, secKey: String): Long? =
        longOrNull(msKey) ?: secondsToMs(secKey)
}
