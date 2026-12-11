package com.prajumaharjan.filetransfer

import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption

class DesktopPairStore(private val file: File = File(System.getProperty("user.home"), ".filetransfer/pairs.json")) : PairStore {
    private val json = Json { ignoreUnknownKeys = true; prettyPrint = true }
    private val ser = ListSerializer(PairedDevice.serializer())

    @Synchronized
    override fun all(): List<PairedDevice> = try {
        if (file.exists()) json.decodeFromString(ser, file.readText()) else emptyList()
    } catch (e: Exception) {
        emptyList()
    }

    @Synchronized
    override fun save(device: PairedDevice) = write(all().filter { it.id != device.id } + device)

    @Synchronized
    override fun remove(id: String) = write(all().filter { it.id != id })

    private fun write(list: List<PairedDevice>) {
        file.parentFile.mkdirs()
        val tmp = File(file.parentFile, file.name + ".tmp")
        tmp.writeText(json.encodeToString(ser, list))
        Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING)
    }
}