package com.prajumaharjan.filetransfer

import kotlin.test.Test
import kotlin.test.assertEquals

class HelloTest {
    // Returns the receiver's profile
    @Test
    fun helloReturnsProfile(){
        TestPeer(name = "Alpha").use { peer ->
            val hello = peer.awaitReady()
            assertEquals("Alpha",hello.name)
            assertEquals("id-Alpha",hello.id)
            assertEquals("GREY",hello.avatar)
        }
    }
}