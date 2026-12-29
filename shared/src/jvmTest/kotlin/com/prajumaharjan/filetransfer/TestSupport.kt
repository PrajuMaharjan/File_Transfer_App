package com.prajumaharjan.filetransfer

import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.net.ServerSocket
import java.util.concurrent.ConcurrentHashMap

// Asks the OS for an unused port.
fun freePort(): Int = ServerSocket(0).use { it.localPort }

class TestClock(@Volatile var now: Long = System.currentTimeMillis()) : () -> Long{
    override fun invoke(): Long = now
}

// PairStore held in memory
class MemoryPairStore : PairStore {
    private val map = ConcurrentHashMap<String, PairedDevice>()
    override fun all() : List<PairedDevice> = map.values.toList()
    override fun save(device: PairedDevice) { map[device.id] = device }
    override fun remove(id: String) { map.remove(id) }
}

// FileSink held in memory
class MemorySink : FileSink {
    private val parts = ConcurrentHashMap<String, ByteArrayOutputStream>()
    val files = ConcurrentHashMap<String, ByteArray>()

    // Bytes held for resume; server thread. 0 if unknown
    override fun partialLength(key: String): Long = parts[key]?.size()?.toLong() ?: 0L

    // Opens a partial for upload
    override fun open(key: String, name: String, append: Boolean): OutputStream{
        if (!append) parts.remove(key)
        return parts.getOrPut(key) { ByteArrayOutputStream() }
    }

    // Publishes the finished file
    override fun commit(key: String, name: String) {
        files[name] = parts.remove(key)!!.toByteArray()
    }

    // Drops a partial
    override fun discard(key: String) {
        parts.remove(key)
    }
}