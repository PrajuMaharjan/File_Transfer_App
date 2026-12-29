package com.prajumaharjan.filetransfer

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.json.Json
import java.io.File
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.CoroutineContext

data class SendProgress(
    val name: String,
    val sent: Long,
    val total: Long,
    val finished: Boolean = false,
    val failed: Boolean = false,
    val cancelled: Boolean = false,
    val waiting: Boolean = false
)

private val json = Json { ignoreUnknownKeys = true }

private fun requestOffer(host: String, port: Int, name: String, size: Long, profile: Profile, secret: String?): String {
    val c = URL("http://$host:$port/offer").openConnection() as HttpURLConnection
    try {
        c.requestMethod = "POST"
        c.doOutput = true
        c.connectTimeout = 5000
        c.readTimeout = 70_000
        c.setRequestProperty("Content-Type", "application/json")

        val ts = System.currentTimeMillis()
        val sig = if (secret != null)
            PairCrypto.sign(secret, PairCrypto.offerPayload(profile.id,name,size,ts)) else ""
        val body = json.encodeToString(
            OfferRequest.serializer(),
            OfferRequest(name, size, profile.id, profile.name, profile.avatar.name,ts,sig)
        )
        c.outputStream.use { it.write(body.toByteArray()) }
        return when (c.responseCode) {
            200 -> json.decodeFromString(
                OfferResponse.serializer(),
                c.inputStream.bufferedReader().readText()
            ).token
            403 -> error("Rejected by receiver")
            401 -> error("Pairing is no longer valid. Forget the device on both sides and pair again")
            else -> error("Server returned ${c.responseCode}")
        }
    } finally {
        c.disconnect()
    }
}

// Ask permission once for batch send
fun requestBatchOffer(host: String, port: Int, files: List<Pair<String,Long>>,
                      profile: Profile, pairs: PairStore?
): List<String>? {
    val secret = pairs?.let {st -> fetchHello(host,port)?.let{st.get(it.id)?.secret } }
    val c = URL("http://$host:$port/offer/batch").openConnection() as HttpURLConnection
    try {
        c.requestMethod = "POST"
        c.doOutput = true
        c.connectTimeout = 5000
        c.readTimeout = 70_000
        c.setRequestProperty("Content-Type","application/json")
        val ts = System.currentTimeMillis()
        val sig = if (secret != null) PairCrypto.sign(secret, PairCrypto.offerPayload(profile.id,files.joinToString("|") { it.first }, files.sumOf { it.second }, ts)) else ""
        val body = json.encodeToString(BatchOfferRequest.serializer(),
            BatchOfferRequest(files.map { BatchFile(it.first,it.second) },
                                                 profile.id, profile.name, profile.avatar.name, ts, sig
            )
        )
        c.outputStream.use{ it.write(body.toByteArray()) }
        return when (c.responseCode) {
            200 -> json.decodeFromString(BatchOfferResponse.serializer(), c.inputStream.bufferedReader().readText()).tokens
            404 -> null
            403 -> error("Rejected by receiver")
            401 -> error("Pairing is no longer valid. Forget the device on both sides and pair again")
            else -> error("Server returned ${c.responseCode}")
        }
    }finally {
        c.disconnect()
    }
}

class CancelledbyReceiver : Exception("Cancelled by receiver")

private fun receiverCancelled(host: String,port: Int, encodedName: String): Boolean{
    return try{
        val c = URL("http://$host:\$port/cancelled/\$encodedName").openConnection() as HttpURLConnection
        try {
            c.connectTimeout = 1000
            c.readTimeout = 1000
            c.responseCode == 200 && c.getInputStream().bufferedReader().readText() == "true"
        } finally {
            c.disconnect()
        }
    } catch (e: Exception){
        false
    }
}

private fun notifyCancel(host: String,port: Int, encodedName: String){
    try{
        val c = URL("http://$host:$port/cancel/$encodedName").openConnection() as HttpURLConnection
        try{
            c.connectTimeout = 1000
            c.requestMethod = "POST"
            c.readTimeout = 1000
            c.responseCode
        } finally {
            c.disconnect()
        }
    } catch (e: Exception){
    }
}

// Asks the receiver how many bytes of this file it already holds
private fun fetchResumeOffset(host: String, port: Int, encodedName: String, token: String, size: Long, sender: String): Long{
    return try {
        val c = URL("http://$host:$port/resume/$encodedName?size=$size&sender=$sender").openConnection() as HttpURLConnection
        try {
            c.connectTimeout = 2000
            c.readTimeout = 2000
            c.setRequestProperty("X-Token",token)
            if (c.responseCode == 200) {
                c.inputStream.bufferedReader().readText().trim().toLongOrNull() ?: 0L
            } else 0L
        } finally {
            c.disconnect()
        }
    } catch (e: Exception){
        0L
    }
}

// Reads and discards n bytes.
private fun skipFully(inp: InputStream, n: Long): Boolean {
    var left = n
    while (left > 0) {
        val s = inp.skip(left)
        if (s > 0) left -= s else { if (inp.read() < 0) return false; left-- }
    }
    return true
}

fun sendFile(
    file: File,
    host: String,
    port: Int,
    profile: Profile,
    pairs: PairStore?,
    preToken: String?,
    ctx: CoroutineContext,
    timeouts: Timeouts = Timeouts(),
    onProgress: (SendProgress) -> Unit
): SendProgress = sendStream(
    file.name, file.length(),{ file.inputStream() },
    host,port,profile,pairs, preToken,ctx,timeouts,onProgress
)

fun sendStream(
    name: String,
    size: Long,
    open: ()-> InputStream?,
    host: String,
    port: Int,
    profile: Profile,
    pairs: PairStore?,
    preToken: String?,
    ctx: CoroutineContext,
    timeouts: Timeouts = Timeouts(),
    onProgress: (SendProgress) -> Unit
): SendProgress {
    onProgress(SendProgress(name,0,size, waiting = true))

    // Use token from batch offer or the one outgoing file
    val token = preToken ?: run {
        val secret = pairs?.let { st -> fetchHello(host, port)?.let { st.get(it.id)?.secret } }
        try {
            requestOffer(host, port, name, size, profile, secret)
        } catch (e: Exception) {
            onProgress(SendProgress(name, 0, size, failed = true))
            throw e
        }
    }

    val encoded = URLEncoder.encode(name,"UTF-8").replace("+","%20")
    val offset = if (size > 0) fetchResumeOffset(host, port, encoded, token, size, profile.id) else 0L
    var sent = offset
    var lastEmit = 0L
    var lastPoll = System.nanoTime()
    val lastMove= AtomicLong(System.nanoTime())
    val stalled = AtomicBoolean(false)
    val finished = AtomicBoolean(false)
    var watchDog: Thread? = null
    val conn = URL("http://$host:$port/upload/$encoded").openConnection() as HttpURLConnection
    try {
        conn.requestMethod = "PUT"
        conn.setRequestProperty("X-Token", token)
        conn.setRequestProperty("X-Offset", offset.toString())
        conn.setRequestProperty("X-Sender", profile.id)
        conn.doOutput = true
        conn.connectTimeout = 5000
        if (size >= 0) conn.setFixedLengthStreamingMode(size - offset)
        else conn.setChunkedStreamingMode(64 * 1024)
        conn.readTimeout=30_000

        watchDog = Thread {
            while(!finished.get()) {
                try { Thread.sleep(timeouts.watchdogMs) } catch (e: InterruptedException) { return@Thread }
                if(System.nanoTime() - lastMove.get() > timeouts.watchdogMs * 1_000_000L) {
                    stalled.set(true)
                    runCatching { conn.disconnect() }
                    return@Thread
                }
            }
        }.apply { isDaemon = true; start() }

        val input = open() ?: error("Cannot open file")
        input.use { inp ->
            if (offset > 0 && !skipFully(inp, offset)) error("The file changed since the last attempt.")
            conn.outputStream.use { out ->
                val buf = ByteArray(64 * 1024)
                while (true) {
                    ctx.ensureActive()
                    val n = inp.read(buf)
                    if (n < 0) break
                    out.write(buf, 0, n)
                    sent += n
                    lastMove.set(System.nanoTime())
                    val now = System.nanoTime()
                    if (now - lastPoll > 500_000_000L){
                        lastPoll = now
                        if (receiverCancelled(host,port,encoded)) throw CancelledbyReceiver()
                    }
                    if (now - lastEmit > 100_000_000L) {
                        lastEmit = now
                        onProgress(SendProgress(name, sent, size))
                    }
                }
            }
        }

        finished.set(true)
        conn.readTimeout = 120_000
        val code = conn.responseCode
        if (code == 499) throw CancelledbyReceiver()
        if (code == 412) error("The partial file on the receiver changed. Send the file again.")
        if (code != 200) error("Server returned $code")
        val done = SendProgress(name, sent, size, finished = true)
        onProgress(done)
        return done
    } catch (e: CancellationException) {
        notifyCancel(host,port,encoded)
        onProgress(SendProgress(name, sent, size, cancelled = true))
        throw e
    } catch (e: CancelledbyReceiver) {
        onProgress(SendProgress(name, sent, size, cancelled = true))
        throw e
    }
    catch (e: Exception) {
        onProgress(SendProgress(name, sent, size, failed = true))
        throw if (stalled.get()) IOException("Connection lost (no data moved for ${timeouts.watchdogMs / 1000} s)") else e
    } finally {
        finished.set(true)
        watchDog?.interrupt()
        conn.disconnect()
    }
}

