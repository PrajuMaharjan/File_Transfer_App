package com.prajumaharjan.filetransfer

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import androidx.compose.runtime.snapshotFlow
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import io.ktor.server.engine.EmbeddedServer
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch


class ReceiverService : Service() {
    companion object {
        const val ACTION_ACCEPT = "com.prajumaharjan.filetransfer.ACCEPT"
        const val ACTION_REJECT = "com.prajumaharjan.filetransfer.REJECT"
        const val ACTION_STOP = "com.prajumaharjan.filetransfer.STOP"
        const val ACTION_REFRESH = "com.prajumaharjan.filetransfer.REFRESH"
        private const val CH_RUN = "receiving"
        private const val CH_OFFER = "offers"
        private const val ID_RUN = 1
        private const val ID_OFFER = 2
        private const val ID_PAIR = 6
    }

    private var started = false
    private var server: EmbeddedServer<*,*>? = null
    private var nsd: NsdManager? = null
    private var regListener: NsdManager.RegistrationListener? = null
    private var lock: WifiManager.MulticastLock? = null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_ACCEPT -> ReceiverHub.pending?.second?.complete(true)
            ACTION_REJECT -> ReceiverHub.pending?.second?.complete(false)
            ACTION_STOP -> stopSelf()
            ACTION_REFRESH -> restart()
            else -> startServer()
        }
        return START_NOT_STICKY
    }

    private fun startServer() {
        createChannels()
        if (Build.VERSION.SDK_INT >= 29) {
            ServiceCompat.startForeground(
                this, ID_RUN, runNotification(),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            )
        } else {
            startForeground(ID_RUN, runNotification())
        }

        if (started) return
        val profile = AndroidProfileStore(this).load()
        if (profile == null) {
            stopSelf(); return
        }
        started = true

        scope.launch(Dispatchers.IO) { bringUp(profile) }

        // Notification for someone wanting to send a file
        scope.launch {
            val nm = getSystemService(NotificationManager::class.java)
            snapshotFlow { ReceiverHub.pending }.collect { p ->
                if (p != null) nm.notify(ID_OFFER, offerNotification(p.first))
                else nm.cancel(ID_OFFER)
            }
        }

        // Notification for in-progress transfer
        scope.launch {
            val nm = getSystemService(NotificationManager::class.java)
            var lastPct = -1
            snapshotFlow { ReceiverHub.board.items.values.toList() }.collect { all ->
                if (all.isEmpty()) return@collect
                val active = all.filter { !(it.finished || it.failed || it.cancelled) }
                 val t = when {
                     active.size > 1 -> TransferProgress(
                         "${active.size} files",
                         active.sumOf { it.received },
                         active.sumOf { maxOf(it.total,0L) }
                     )
                     active.size == 1 -> active[0]
                     else -> ReceiverHub.board.last ?: return@collect
                 }
                 val pct = if(t.total > 0) (t.received * 100 / t.total).toInt() else -1
                if (active.isNotEmpty() && pct == lastPct) return@collect
                lastPct = pct
                nm.notify(ID_RUN, runNotification(t))
            }
        }

        // Notification for incoming pair request
        scope.launch {
            val nm = getSystemService(NotificationManager::class.java)
            snapshotFlow { ReceiverHub.pairPrompt }.collect { p ->
                if (p == null) nm.cancel(ID_PAIR)
                else nm.notify(
                    ID_PAIR,
                    NotificationCompat.Builder(this@ReceiverService, CH_OFFER)
                        .setSmallIcon(android.R.drawable.stat_sys_download)
                        .setContentTitle("${p.first.name} wants to pair")
                        .setContentText("Open the app to compare the code")
                        .setPriority(NotificationCompat.PRIORITY_HIGH)
                        .setContentIntent(openApp())
                        .setAutoCancel(true)
                        .build()
                )
            }
        }
    }

    private fun bringUp(profile: Profile) {
        try {
            server = startReceiver(
                port = 8080,
                sink = MediaStoreSink(this),
                profile = profile,
                pairStore = AndroidPairStore(this),
                onPair = { r ->
                    val d = CompletableDeferred<Boolean>()
                    ReceiverHub.pairPrompt = r to d
                    try { d.await() } finally { ReceiverHub.pairPrompt = null }
                },
                onPaired = { ReceiverHub.pairVersion++ },
                cancelIds = ReceiverHub.board.cancelIds,
                onProgress = { ReceiverHub.board.report(it) },
                onOffer = { offer ->
                    val decision = CompletableDeferred<Boolean>()
                    ReceiverHub.pending = offer to decision
                    try { decision.await() } finally { ReceiverHub.pending = null }
                },
                onLog = { ReceiverHub.logs.add(it) }
            )
            ReceiverHub.logs.add("Listening on port 8080")
            advertise(profile)
            ReceiverHub.running = true
        } catch (e: Exception) {
            ReceiverHub.logs.add("Receiver failed: ${e.message}")
            started = false
            stopSelf()
        }
    }

    private fun restart() {
        if (!started) return
        val p = AndroidProfileStore(this).load() ?: return
        scope.launch(Dispatchers.IO) {
            regListener?.let { runCatching { nsd?.unregisterService(it) } }
            regListener = null
            runCatching { server?.stop(300, 1000) }
            kotlinx.coroutines.delay(1000)
            bringUp(p)
        }
    }

    private fun advertise(profile: Profile){
        val wifi = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        if(lock==null) {
            lock = wifi.createMulticastLock("filetransfer").apply {
                setReferenceCounted(false)
                acquire()
            }
        }

        val info = NsdServiceInfo().apply {
            serviceName = "FT-" + profile.id.take(8)
            serviceType = "_filetransfer._tcp"
            port = 8080
            setAttribute("id",profile.id)
            setAttribute("dn",profile.name)
            setAttribute("av",profile.avatar.name)
        }
        val l = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(i: NsdServiceInfo) {
                ReceiverHub.logs.add("Advertising as ${i.serviceName}")
            }
            override fun onRegistrationFailed(i: NsdServiceInfo, code: Int) {
                ReceiverHub.logs.add("Advertising failed, code $code")
            }
            override fun onServiceUnregistered(i: NsdServiceInfo) {}
            override fun onUnregistrationFailed(i: NsdServiceInfo, code: Int) {}
        }
        regListener = l
        val m = getSystemService(Context.NSD_SERVICE) as NsdManager
        nsd = m
        m.registerService(info,NsdManager.PROTOCOL_DNS_SD, l)
    }
    private fun createChannels(){
        if (Build.VERSION.SDK_INT < 26) return
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CH_RUN, "Receiving", NotificationManager.IMPORTANCE_LOW)
        )
        nm.createNotificationChannel(
            NotificationChannel(CH_OFFER, "Incoming files", NotificationManager.IMPORTANCE_HIGH)
        )
    }

    private fun openApp(): PendingIntent = PendingIntent.getActivity(
        this,0,
        Intent(this,MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
        PendingIntent.FLAG_IMMUTABLE
    )

    private fun runNotification(t: TransferProgress? = null): Notification {
        val active = t != null && !t.finished && !t.failed && !t.cancelled
        val title = when {
            t == null -> "Ready to receive files"
            t.cancelled -> "Cancelled: ${t.name}"
            t.failed -> "Failed: ${t.name}"
            t.finished -> "Received: ${t.name}"
            else -> "Receiving ${t.name}"
        }

        return NotificationCompat.Builder(this, CH_RUN)
            .setSmallIcon(if (active) android.R.drawable.stat_sys_download else android.R.drawable.stat_sys_download_done)
            .setContentTitle(title)
            .apply {
                if (active && t != null) {
                    setProgress(100, if (t.total > 0) (t.received * 100 / t.total).toInt() else 0, t.total <= 0)
                }
            }
            .setContentIntent(openApp())
            .setOngoing(true)
            .addAction(
                0, "Stop",
                PendingIntent.getService(
                    this, 3,
                    Intent(this, ReceiverService::class.java).setAction(ACTION_STOP),
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
                )
            )
            .build()
    }

    private fun offerNotification(o: OfferRequest): Notification{
        fun act(a: String,code: Int) = PendingIntent.getService(
            this,code,
            Intent(this, ReceiverService::class.java).setAction(a),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return NotificationCompat.Builder(this,CH_OFFER)
                .setSmallIcon(android.R.drawable.stat_sys_download)
                .setContentTitle("${o.senderName.ifBlank { "Someone" }} wants to send a file")
                .setContentText("${o.name} (${o.size / 1024} KB)")
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setContentIntent(openApp())
                .setAutoCancel(true)
                .addAction(0,"Accept",act(ACTION_ACCEPT,1))
                .addAction(0,"Reject",act(ACTION_REJECT,2))
                .build()
    }

    override fun onDestroy() {
        ReceiverHub.running = false
        ReceiverHub.pending?.second?.complete(false)
        val l = regListener
        val m = nsd
        val s = server
        regListener = null
        server = null
        Thread{
            l?.let { runCatching { m?.unregisterService(it) } }
            runCatching { s?.stop(300, 1000) }
        }.start()

        val lk = lock
        android.os.Handler(android.os.Looper.getMainLooper())
            .postDelayed({ runCatching { lk?.release() } }, 1500)
        scope.cancel()
        super.onDestroy()
    }

    override fun onTaskRemoved(rootIntent:Intent?){
        stopSelf()
        super.onTaskRemoved(rootIntent)
    }
}