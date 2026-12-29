package com.prajumaharjan.filetransfer

import android.content.Context
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.Manifest
import android.content.ClipData
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.ContextCompat
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.Alignment
import kotlin.coroutines.CoroutineContext

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)

        setContent {
            val store =  remember { AndroidProfileStore(this@MainActivity) }
            var profile by remember { mutableStateOf(store.load()) }
            var editing by remember { mutableStateOf(false) }
            val current = profile

            if (current == null || editing){
                ProfileSetupScreen(
                    initial = current,
                    onDone = {
                        store.save(it); profile = it; editing = false
                        if(ReceiverHub.running) startService(
                            Intent(this@MainActivity, ReceiverService::class.java)
                                .setAction(ReceiverService.ACTION_REFRESH)
                        )
                    },
                    onCancel = if (current != null) ({ editing = false}) else null
                )
            } else {
                SenderScreen(current,onEditProfile = {editing = true})
            }
        }
    }


}

private fun startReceiverService(context: Context){
    ContextCompat.startForegroundService(context, Intent(context, ReceiverService::class.java))
}

private fun stopReceiverService(context: Context){
    context.startService(
        Intent(context, ReceiverService::class.java).setAction(ReceiverService.ACTION_STOP)
    )
}

@Composable
fun SenderScreen(profile: Profile, onEditProfile:()->Unit) {
    val context=LocalContext.current
    val scope=rememberCoroutineScope()
    var ip by remember { mutableStateOf("") }
    var port by remember { mutableIntStateOf(8080) }
    val deviceList = remember { DeviceList(scope) }
    val devices = deviceList.devices
    var discoveryStatus by remember { mutableStateOf("Starting discovery") }
    val pairStore = remember { AndroidPairStore(context) }
    val pairFlow = remember { PairFlow(scope, pairStore) }
    var showPaired by remember { mutableStateOf(false) }

    DisposableEffect(Unit) {
        val discovery = NsDiscovery(context)
        discovery.start(
            onFound = { d -> deviceList.onFound(d, profile.id) },
            onLost = { n -> deviceList.onLost(n) },
            onStatus = { discoveryStatus = it }
        )
        onDispose { discovery.stop() }
    }

    var showHotspot by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { deviceList.runPruner() }
    LaunchedEffect(Unit) { deviceList.runStuckWatcher(profile.id) }

    // Multi select picker, sends files as ClipData which grants the service permission to read them after the app is backgrounded
    val picker=rememberLauncherForActivityResult(
        ActivityResultContracts.OpenMultipleDocuments()
    ) { uris: List<Uri> ->
        if (uris.isNotEmpty() && !SenderHub.sending) {
            SenderHub.sending = true
            SenderHub.transfer = null
            SenderHub.unreachable = false
            val clip = ClipData.newRawUri("files",uris[0])
            uris.drop(1).forEach { clip.addItem(ClipData.Item(it)) }
            val i = Intent(context, SenderService::class.java)
                .putExtra(SenderService.EXTRA_IP, ip.trim())
                .putExtra(SenderService.EXTRA_PORT, port)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            i.clipData = clip
            ContextCompat.startForegroundService(context,i)
        }
    }

    val notifPermission = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { startReceiverService(context) }

    val hotspotPermission = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { ok->if(ok) HotspotManager.start(context) else HotspotManager.error="Permission denied" }

    Column(Modifier
            .fillMaxSize()
            .safeDrawingPadding()
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ){
        ReceiverHub.pending?.let { (offer, decision) ->
            AlertDialog(
                onDismissRequest = { decision.complete(false) },
                title = { Text(if (offer.trusted) "Incoming file ✓ Trusted" else "Incoming file") },
                text = { Text("${offer.senderName.ifBlank { "Someone" }} wants to send ${offer.name} (${formatBytes(offer.size)}). Accept?") },
                confirmButton = { Button(onClick = { decision.complete(true) }) { Text("Accept") } },
                dismissButton = { TextButton(onClick = { decision.complete(false) }) { Text("Reject") } }
            )
        }

        ReceiverHub.pairPrompt?.let { (req, d) -> PairPromptDialog(req) { d.complete(it) } }
        PairInitiatorDialog(pairFlow, profile)

        Text("Send to a device",style= MaterialTheme.typography.headlineSmall)
        TextButton(onClick = onEditProfile) { Text("Edit profile (${profile.name})") }
        TextButton(onClick = { showPaired = true }) { Text("Paired devices") }
        if (showPaired) PairedDevicesDialog(pairStore, { pairFlow.version++ }) { showPaired = false }

        Row(verticalAlignment = Alignment.CenterVertically){
            Text("Receive files", Modifier.weight(1f))
            Switch(
                checked = ReceiverHub.running,
                onCheckedChange = { on ->
                    if(on){
                        if(Build.VERSION.SDK_INT >= 33 &&
                            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS)
                            != PackageManager.PERMISSION_GRANTED
                        ) notifPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
                        else startReceiverService(context)
                    }else stopReceiverService(context)
                }
            )
        }

        if (Build.VERSION.SDK_INT >= 26) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Hotspot (for networks that block devices)", Modifier.weight(1f))
                Switch(
                    checked = HotspotManager.info != null || HotspotManager.starting,
                    onCheckedChange = { on ->
                        if (!on) HotspotManager.stop() else {
                            val perm = if (Build.VERSION.SDK_INT >= 33) Manifest.permission.NEARBY_WIFI_DEVICES
                            else Manifest.permission.ACCESS_FINE_LOCATION
                            if (ContextCompat.checkSelfPermission(context, perm) == PackageManager.PERMISSION_GRANTED)
                                HotspotManager.start(context)
                            else hotspotPermission.launch(perm)
                        }
                    }
                )
            }
            HotspotPanel()
        }

        ReceiverHub.board.sorted().forEach { t ->
            ReceiveCard(t) { ReceiverHub.board.cancelIds.add(t.id) }
        }

        if(ReceiverHub.board.hasEnded()) {
            TextButton(onClick = { ReceiverHub.board.clearEnded() }) { Text("Clear finished") }
        }

        Text("Nearby devices",style= MaterialTheme.typography.titleSmall)
        if(devices.isEmpty()) Text("Searching...")
        Text(discoveryStatus, style = MaterialTheme.typography.bodySmall)

        // Show hotspot option after 15s of nothing found
        ConnectionHint(deviceList.stuck || SenderHub.unreachable) { showHotspot = true }
        if (showHotspot) HotspotInfoDialog { showHotspot = false }

        devices.forEach { d ->
            val paired = (pairFlow.version + ReceiverHub.pairVersion).let { pairStore.get(d.id) != null }
            Row(verticalAlignment = Alignment.CenterVertically) {
                OutlinedButton(
                    onClick = { ip = d.host; port = d.port },
                    modifier = Modifier.weight(1f)
                ) {
                    Avatar(d.displayName, d.avatar, 28.dp)
                    Spacer(Modifier.width(8.dp))
                    Text("${d.displayName} (${d.host})")
                }
                Spacer(Modifier.width(8.dp))
                if (paired) Text("✓ Paired")
                else TextButton(enabled = !pairFlow.working, onClick = { pairFlow.start(d, profile) }) { Text("Pair") }
            }
        }

        OutlinedTextField(
            value = ip,
            onValueChange = { ip = it; port = 8080 },
            label={Text("Device IP address (e.g. 192.168.1.23)")},
            singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
            modifier = Modifier.fillMaxWidth()
        )

        Button(onClick = {picker.launch(arrayOf("*/*"))},
                enabled=!SenderHub.sending && ip.isNotBlank()
        ){
            Text("Pick files and send")
        }

        val t= SenderHub.transfer
        SenderHub.queue?.let { Text(it) }
        if(t==null){
            Text("Pick a device above (or enter its IP), then pick a file")
        }else{
            SendCard(t) {
                context.startService(
                    Intent(context, SenderService::class.java).setAction(SenderService.ACTION_CANCEL))
            }
        }
    }
}

// Reads the display name and size of a picked file.
fun queryMeta(context: Context, uri:Uri): Pair<String, Long>{
    var name = "file"
    var size = -1L
    context.contentResolver.query(uri,null,null,null,null)?.use{ c ->
        if (c.moveToFirst()){
            val n = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            val s = c.getColumnIndex(OpenableColumns.SIZE)
            if (n >= 0) name = c.getString(n)
            if (s >= 0 && !c.isNull(s)) size = c.getLong(s)
        }
    }
    return name to size
}

// Sends the file
fun uploadFile(context: Context,
               uri:Uri,
               ip: String,
               port: Int,
               profile: Profile,
               token: String?,
               ctx: CoroutineContext,
               onProgress:(SendProgress)->Unit
): SendProgress {
    var (name,size)=queryMeta(context,uri)

    return sendStream(
        name, size, { context.contentResolver.openInputStream(uri) },
        ip, port, profile, AndroidPairStore(context), token, ctx, onProgress = onProgress
    )
}