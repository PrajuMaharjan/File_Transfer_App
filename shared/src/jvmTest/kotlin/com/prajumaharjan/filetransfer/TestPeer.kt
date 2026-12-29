package com.prajumaharjan.filetransfer

class TestPeer (
    name: String = "Peer",
    timeouts: Timeouts = Timeouts(),
    clock: () -> Long = System::currentTimeMillis,
    accept: suspend (OfferRequest) -> Boolean = { true }
) : AutoCloseable {

    val port = freePort()
    val profile = Profile(name = name,id = "id-$name", avatar = AvatarColor.GREY)
    val sink = MemorySink()
    val pairs = MemoryPairStore()
    val board = TransferBoard()

    private val server = startReceiver(
        port = port,sink = sink, profile = profile, pairStore = pairs,
        onPair = { true }, cancelIds = board.cancelIds,
        onProgress = board::report, onOffer = accept,
        timeouts = timeouts, clock = clock, onLog = { println("[$name] $it") }
    )

    // Waits for 5 seconds for the server to answer
    fun  awaitReady(): HelloResponse{
        repeat(50){
            fetchHello("127.0.0.1",port)?.let { return it }
            Thread.sleep(100)
        }
        error("Server did not start on port $port")
    }

    // Stops the server at once
    override fun close() {
        server.stop(0,0)
    }
}