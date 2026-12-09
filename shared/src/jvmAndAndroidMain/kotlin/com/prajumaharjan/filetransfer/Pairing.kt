package com.prajumaharjan.filetransfer

import kotlinx.serialization.Serializable
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.spec.ECGenParameterSpec
import java.security.spec.X509EncodedKeySpec
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import javax.crypto.KeyAgreement

@Serializable
data class PairedDevice(
    val id: String,
    val name: String,
    val secret: String,          // hex, 32 random bytes, shared by both sides
    val alwaysAccept: Boolean = false
)

interface PairStore {
    fun all(): List<PairedDevice>
    fun get(id: String): PairedDevice? = all().firstOrNull { it.id == id }
    fun save(device: PairedDevice)
    fun remove(id: String)
}

object PairCrypto {
    private val rng = SecureRandom()

    private fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it) }

    fun newSecret(): String = hex(ByteArray(32).also { rng.nextBytes(it) })

    fun newNonce(): String = hex(ByteArray(16).also { rng.nextBytes(it) })

    fun sign(secretHex: String, message: String): String {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(secretHex.toByteArray(Charsets.UTF_8), "HmacSHA256"))
        return hex(mac.doFinal(message.toByteArray(Charsets.UTF_8)))
    }

    fun verify(secretHex: String, message: String, signature: String): Boolean =
        MessageDigest.isEqual(
            sign(secretHex, message).toByteArray(Charsets.UTF_8),
            signature.toByteArray(Charsets.UTF_8)
        )

    // 4-digit code both screens show;
    fun pairCode(nonceA: String, nonceB: String): String {
        val d = MessageDigest.getInstance("SHA-256").digest((nonceA + nonceB).toByteArray(Charsets.UTF_8))
        val n = ((d[0].toInt() and 0xFF) shl 8 or (d[1].toInt() and 0xFF)) % 10000
        return n.toString().padStart(4, '0')
    }

    // what an offer signature covers; ts stops old offers being replayed
    fun offerPayload(senderId: String, name: String, size: Long, ts: Long): String =
        "$senderId\n$name\n$size\n$ts"

    private fun unhex(s: String): ByteArray =
        ByteArray(s.length / 2) { s.substring(it * 2, it * 2 + 2).toInt(16).toByte() }

    fun newKeyPair(): KeyPair {
        val g = KeyPairGenerator.getInstance("EC")
        g.initialize(ECGenParameterSpec("secp256r1"))
        return g.generateKeyPair()
    }

    fun publicHex(kp: KeyPair): String = hex(kp.public.encoded)

    fun deriveSecret(kp: KeyPair, peerPubHex: String, idA: String, idB: String): String {
        val peer = KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(unhex(peerPubHex)))
        val ka = KeyAgreement.getInstance("ECDH")
        ka.init(kp.private)
        ka.doPhase(peer, true)
        val md = MessageDigest.getInstance("SHA-256")
        md.update(ka.generateSecret())
        md.update(listOf(idA, idB).sorted().joinToString("|").toByteArray(Charsets.UTF_8))
        return hex(md.digest())
    }

    fun codeFromSecret(secret: String): String {
        val d = MessageDigest.getInstance("SHA-256").digest(("code:" + secret).toByteArray(Charsets.UTF_8))
        val n = (((d[0].toInt() and 0xFF) shl 16) or ((d[1].toInt() and 0xFF) shl 8) or (d[2].toInt() and 0xFF)) % 1_000_000
        return n.toString().padStart(6, '0')
    }
}

@Serializable data class PairStartRequest(val id: String, val name: String, val pub: String)
@Serializable data class PairStartResponse(val id: String, val name: String, val pub: String)
@Serializable data class PairConfirmRequest(val id: String)

data class PairRequest(val id: String, val name: String, val code: String)