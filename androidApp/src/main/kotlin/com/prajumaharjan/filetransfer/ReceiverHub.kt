package com.prajumaharjan.filetransfer

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CompletableDeferred

object ReceiverHub {
    var running by mutableStateOf(false)
    var pending by mutableStateOf<Pair<OfferRequest, CompletableDeferred<Boolean>>?>(null)
    val board = TransferBoard()
    var logs = mutableStateListOf<String>()
    var pairPrompt by mutableStateOf<Pair<PairRequest, CompletableDeferred<Boolean>>?>(null)
    var pairVersion by mutableIntStateOf(0)
}