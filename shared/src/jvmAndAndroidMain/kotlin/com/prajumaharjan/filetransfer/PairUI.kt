package com.prajumaharjan.filetransfer

import androidx.compose.foundation.layout.Column
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Switch
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

// Holds the UI state. Used by both androidApp and desktopApp
class PairFlow(private val scope: CoroutineScope, private val store: PairStore) {
    var session by mutableStateOf<PairSession?>(null)
    var message by mutableStateOf<String?>(null)
    var working by mutableStateOf(false)
    var version by mutableIntStateOf(0)
    private var target: Device? = null

    // Contact the other device and display the code
    fun start(d: Device, me: Profile) {
        if (working || session != null) return
        target = d
        message = null
        working = true
        scope.launch {
            try {
                session = withContext(Dispatchers.IO) { pairStart(d.host, d.port, me) }
            } catch (e: Exception) {
                message = "Pairing failed: ${e.message}"
            }
            working = false
        }
    }

    // Confirm whether the code matches and save the pairing.
    // Only waits for 70 seconds
    fun confirm(me: Profile) {
        val s = session ?: return
        val d = target ?: return
        working = true
        scope.launch {
            try {
                withContext(Dispatchers.IO) { pairConfirm(s, d.host, d.port, me, store) }
                message = "Paired with ${s.peerName}"
                version++
            } catch (e: Exception) {
                message = "Pairing failed: ${e.message}"
            }
            session = null
            working = false
        }
    }

    // Closes the dialog without saving.
    // The other device is not told explicitly, receives a timeout
    fun cancel() {
        session = null
        message = null
    }
}

// Shows the pairing request message(code and "do they match") and the final result message
@Composable
fun PairInitiatorDialog(flow: PairFlow, me: Profile){
    val s = flow.session
    if (s != null) {
        AlertDialog(
            onDismissRequest = { if (!flow.working) flow.cancel() },
            title = { Text("Pair with ${s.peerName}") },
            text = {
                Column {
                    Text(s.code, style = MaterialTheme.typography.headlineMedium)
                    Text(
                        if (flow.working) "Waiting for the other device to accept..."
                        else "Check that the other device shows the same code."
                    )
                }
            },
            confirmButton = {
                Button(enabled = !flow.working, onClick = { flow.confirm(me) }) { Text("Codes match") }
            },
            dismissButton = {
                TextButton(enabled = !flow.working, onClick = { flow.cancel() }) { Text("Cancel") }
            }
        )
    }
    val m = flow.message
    if (m != null && s == null) {
        AlertDialog(
            onDismissRequest = { flow.message = null },
            text = { Text(m) },
            confirmButton = { TextButton(onClick = { flow.message = null }) { Text("OK") } }
        )
    }
}

// (receiver side) Shows the pairing request message(code and "do they match") and the final result message
@Composable
fun PairPromptDialog(req: PairRequest, onAnswer: (Boolean) -> Unit) {
    AlertDialog(
        onDismissRequest = { onAnswer(false) },
        title = { Text("${req.name} wants to pair") },
        text = {
            Column {
                Text(req.code, style = MaterialTheme.typography.headlineMedium)
                Text("Accept only if the other device shows the same code.")
            }
        },
        confirmButton = {
            Button(onClick = { onAnswer(true) }) { Text("Codes match") }
        },
        dismissButton = {
            TextButton(onClick = { onAnswer(false) }) { Text("Reject") }
        }
    )
}

// Lists every paired device with an "Always Accept" switch and forget pairing option
@Composable
fun PairedDevicesDialog(store: PairStore,onChanged:()->Unit,onClose:()->Unit){
    var list by remember { mutableStateOf(store.all()) }
    AlertDialog(
        onDismissRequest = onClose,
        title = { Text("Paired devices") },
        text = {
            if (list.isEmpty()) {
                Text("No paired devices yet.")
            } else {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    list.forEach {p->
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Text(p.name)
                                Text("Always accept", style = MaterialTheme.typography.bodySmall)
                            }
                            Switch(
                                checked = p.alwaysAccept,
                                onCheckedChange = {
                                    store.save(p.copy(alwaysAccept = it))
                                    list = store.all(); onChanged()
                                }
                            )
                            TextButton(onClick = {
                                store.remove(p.id)
                                list = store.all(); onChanged()
                            }) { Text("Forget") }
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onClose) { Text("Close") } }
    )
}