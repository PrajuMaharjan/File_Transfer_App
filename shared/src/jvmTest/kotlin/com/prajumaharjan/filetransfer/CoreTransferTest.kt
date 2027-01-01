package com.prajumaharjan.filetransfer

import java.io.File
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlinx.coroutines.awaitCancellation

class CoreTransferTest {
    private val me = Profile(id = "id-sender", name = "Sender", avatar = AvatarColor.GREY)

    // Makes a temp file of random bytes; test thread. Throws if the disk write fails.
    private fun tempFile(bytes: Int): File =
        File.createTempFile("my photo (1) ", ".bin").apply {
            deleteOnExit()
            writeBytes(Random.nextBytes(bytes))
        }

    // Sends one file to the peer; blocks the test thread. Throws on reject or transfer failure.
    private fun send(peer: TestPeer, file: File, token: String? = null) =
        sendFile(file, "127.0.0.1", peer.port, me, null, token, EmptyCoroutineContext) {}

    // Offer plus upload keeps every byte; guards the main flow. Fails on any difference.
    @Test
    fun fileArrivesIntact() {
        TestPeer().use { peer ->
            peer.awaitReady()
            val file = tempFile(3_000_000)
            assertTrue(send(peer, file).finished)
            assertContentEquals(file.readBytes(), peer.sink.files[file.name])
        }
    }

    // Zero-byte files still arrive; edge case. Fails if nothing is committed.
    @Test
    fun emptyFileArrives() {
        TestPeer().use { peer ->
            peer.awaitReady()
            val file = tempFile(0)
            send(peer, file)
            assertEquals(0, peer.sink.files[file.name]?.size)
        }
    }

    // A rejected offer stores nothing. Fails if the sender does not get the rejection.
    @Test
    fun rejectedOfferSendsNothing() {
        TestPeer(accept = { false }).use { peer ->
            peer.awaitReady()
            val e = assertFailsWith<IllegalStateException> { send(peer, tempFile(100)) }
            assertEquals("Rejected by receiver", e.message)
            assertTrue(peer.sink.files.isEmpty())
        }
    }

    // No answer counts as reject; uses a short wait instead of 60 s.
    @Test
    fun unansweredOfferTimesOut() {
        TestPeer(timeouts = Timeouts(offerWaitMs = 300), accept = { awaitCancellation() }).use { peer ->
            peer.awaitReady()
            val e = assertFailsWith<IllegalStateException> { send(peer, tempFile(100)) }
            assertEquals("Rejected by receiver", e.message)
        }
    }

    // A token works for one upload only. Fails if a second upload is allowed.
    @Test
    fun tokenWorksOnce() {
        TestPeer().use { peer ->
            peer.awaitReady()
            val file = tempFile(100)
            val token = requestBatchOffer(
                "127.0.0.1", peer.port, listOf(file.name to file.length()), me, null
            )!!.single()
            send(peer, file, token)
            assertFails { send(peer, file, token) }
        }
    }
}