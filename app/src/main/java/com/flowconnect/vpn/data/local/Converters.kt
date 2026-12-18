package com.flowconnect.vpn.data.local

import androidx.room.TypeConverter
import com.flowconnect.vpn.data.model.ProtocolType
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken

class Converters {
    private val gson = Gson()

    @TypeConverter
    fun fromStringList(value: List<String>?): String {
        return gson.toJson(value ?: emptyList<String>())
    }

    @TypeConverter
    fun toStringList(value: String?): List<String> {
        if (value.isNullOrBlank()) return emptyList()
        val type = object : TypeToken<List<String>>() {}.type
        return runCatching { gson.fromJson<List<String>>(value, type) }.getOrDefault(emptyList())
    }

    @TypeConverter
    fun fromProtocolType(protocol: ProtocolType): String = protocol.name

    @TypeConverter
    fun toProtocolType(value: String): ProtocolType {
        return runCatching { ProtocolType.valueOf(value) }.getOrDefault(ProtocolType.UNKNOWN)
    }
}
