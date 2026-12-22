package com.zaka.livecast.overlay

import org.json.JSONArray
import org.json.JSONObject

object JsonUtil {
    fun mapToJson(map: Map<*, *>): String = JSONObject(map as Map<*, *>).toString()

    fun anyToJson(value: Any?): Any? = when (value) {
        is Map<*, *> -> JSONObject(value)
        is List<*> -> JSONArray(value)
        else -> value
    }
}
