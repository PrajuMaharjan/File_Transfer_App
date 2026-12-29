package com.prajumaharjan.filetransfer

data class Timeouts(
    val offerWaitMs: Long = 60_000,
    val stallMs: Long = 10_000,
    val sliceMs: Long = 1_000,
    val watchdogMs: Long = 15_000,
    val watchdogTickMs: Long = 1_000,
    val pruneMs: Long = 5_000,
    val stuckTickMs: Long = 1_000,
    val scanAfterMs: Long = 5_000,
    val stuckMs: Long = 15_000,
)
