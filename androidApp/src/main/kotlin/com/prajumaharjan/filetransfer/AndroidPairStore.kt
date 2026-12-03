package com.prajumaharjan.filetransfer

import android.content.Context
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json

class AndroidPairStore(context : Context) : PairStore {
    private val prefs = context.getSharedPreferences("pairs", Context.MODE_PRIVATE)
    private val json = Json { ignoreUnknownKeys = true }
    private val ser = ListSerializer(PairedDevice.serializer())

    @Synchronized
    override fun all(): List<PairedDevice> = try {
        json.decodeFromString(ser, prefs.getString("list","[]") ?: "[]")
    } catch (e: Exception) {
        emptyList()
    }

    @Synchronized
    override fun save(device: PairedDevice) = write(all().filter { it.id != device.id } + device)

    @Synchronized
    override fun remove(id: String) = write(all().filter { it.id != id })

    private fun write(list: List<PairedDevice>) {
        prefs.edit().putString("list",json.encodeToString(ser,list)).apply()
    }
}