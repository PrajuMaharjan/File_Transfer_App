package com.prajumaharjan.filetransfer

import kotlinx.serialization.json.Json
import java.net.HttpURLConnection
import java.net.URL

class PairSession(
    val peerId: String,
    val peerName: String,
    val secret: String,
    val code: String
)

private val pj = Json { ignoreUnknownKeys = true }

private fun postJson(url: String, body: String, readMs: Int): Pair<Int, String> {
    val c = URL(url).openConnection() as HttpURLConnection
    try {
        c.requestMethod = "POST"
        c.doOutput = true
        c.connectTimeout = 5000
        c.readTimeout = readMs
        c.setRequestProperty("Content-Type", "application/json")
        c.outputStream.use { it.write(body.toByteArray()) }
        val status = c.responseCode
        val text = (if (status in 200..299) c.inputStream else c.errorStream)
            ?.bufferedReader()?.readText() ?: ""
        return status to text
    } finally {
        c.disconnect()
    }
}

// Show session.code on this device, and the other device should show the same code
fun pairStart(host: String, port: Int, profile: Profile): PairSession {
    val kp = PairCrypto.newKeyPair()
    val body = pj.encodeToString(
        PairStartRequest.serializer(),
        PairStartRequest(profile.id, profile.name, PairCrypto.publicHex(kp))
    )
    val (status, text) = postJson("http://$host:$port/pair/start", body, 10_000)
    if (status != 200) error("Pairing refused ($status)")
    val r = pj.decodeFromString(PairStartResponse.serializer(), text)
    val secret = PairCrypto.deriveSecret(kp, r.pub, profile.id, r.id)
    return PairSession(r.id, r.name, secret, PairCrypto.codeFromSecret(secret))
}

// Called after the user here confirms the codes match; waits for the other user
fun pairConfirm(s: PairSession, host: String, port: Int, profile: Profile, store: PairStore) {
    val body = pj.encodeToString(PairConfirmRequest.serializer(), PairConfirmRequest(profile.id))
    val (status, _) = postJson("http://$host:$port/pair/confirm", body, 70_000)
    when (status) {
        200 -> store.save(PairedDevice(s.peerId, s.peerName, s.secret))
        403 -> error("Pairing rejected on the other device")
        else -> error("Pairing failed ($status)")
    }
}