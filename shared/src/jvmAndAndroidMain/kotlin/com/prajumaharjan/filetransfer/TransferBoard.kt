package com.prajumaharjan.filetransfer

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import java.util.concurrent.ConcurrentHashMap

private fun TransferProgress.ended() = finished || failed || cancelled

// Holds every incoming transfer by id, each with its own progress and cancel.
// cancelId is shared between the apps and sent to Receiver
class TransferBoard {
    val items = mutableStateMapOf<String, TransferProgress>()
    var last by mutableStateOf<TransferProgress?>(null)

    // Ids of cancelled transfers
    val cancelIds: MutableSet<String> = ConcurrentHashMap.newKeySet()

    fun report(p : TransferProgress){
        synchronized(this){
            items[p.id] = p
            last = p
            if(items.size > 8) {
                val drop = items.keys.filter { items[it]?.ended() == true && it != p.id }
                                .take(items.size - 8)
                drop.forEach { items.remove(it) }
            }
        }
    }

    // Clear completed rows
    fun clearEnded(){
        synchronized(this){
            items.keys.toList().forEach { k -> if (items[k]?.ended() == true) items.remove(k) }
        }
    }

    fun sorted(): List<TransferProgress> = items.values.sortedBy { it.name }
    fun hasEnded(): Boolean = items.values.any { it.ended() }
}