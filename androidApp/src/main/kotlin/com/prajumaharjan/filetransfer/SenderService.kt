package com.prajumaharjan.filetransfer

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.os.Build
import android.os.IBinder
import android.content.pm.ServiceInfo
import android.net.Uri
import androidx.core.app.ServiceCompat
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlin.coroutines.cancellation.CancellationException

object SenderHub {
    var sending by mutableStateOf(false)
    var transfer by mutableStateOf<SendProgress?>(null)
    var unreachable by mutableStateOf(false)
    var logs = mutableStateListOf<String>()
    var queue by mutableStateOf<String?>(null)
}

class SenderService : Service() {
    companion object {
        const val ACTION_CANCEL = "com.prajumaharjan.filetransfer.SEND_CANCEL"
        const val EXTRA_IP = "ip"
        const val EXTRA_PORT = "port"
        private const val CH_OFFER = "offers"

        private const val CH_SEND = "sending"
        private const val ID_SEND = 4
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var job: Job? =  null
    private var idx = 1
    private var count = 1

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if(intent?.action == ACTION_CANCEL){
            job?.cancel()
            return START_NOT_STICKY
        }
        val uris: List<Uri> = buildList {
            intent?.clipData?.let { c -> for (i in 0 until c.itemCount) c.getItemAt(i).uri?.let { add(it) } }
        }
        val ip = intent?.getStringExtra(EXTRA_IP) ?: ""
        val port = intent?.getIntExtra(EXTRA_PORT, 8080) ?: 8080
        val profile = AndroidProfileStore(this).load()

        createChannel()
        val first = notification(null)
        if (Build.VERSION.SDK_INT >= 29) {
            ServiceCompat.startForeground(this, ID_SEND, first, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(ID_SEND, first)
        }

        if (uris.isEmpty() || profile == null || job?.isActive == true) {
            if (job?.isActive != true) { SenderHub.sending = false; stopSelf() }
            return START_NOT_STICKY
        }

        val nm = getSystemService(NotificationManager::class.java)

        // Send files one by one inside one foreground service
        job = scope.launch {
            var ok = 0
            var last: SendProgress? = null
            var failMsg: String? = null
            count = uris.size
            try {
                val batch = if (uris.size>1) runCatching {
                    requestBatchOffer(
                        ip,port,uris.map {queryMeta(this@SenderService,it) },
                        profile, AndroidPairStore(this@SenderService)
                    )
                } else null
                val batchError = batch?.exceptionOrNull()
                if (batchError != null){
                    failMsg = "Failed: ${batchError.message}"
                    SenderHub.logs.add(failMsg)
                    if(batchError is Exception && isUnreachable(batchError)) SenderHub.unreachable = true
                } else{
                    val tokens = batch?.getOrNull()
                    for ((i,uri) in uris.withIndex()) {
                        idx = i+1
                        count = uris.size
                        SenderHub.queue = if (count > 1) "File $idx of $count" else null
                        var lastPct = -2
                        try {
                            val done = uploadFile(this@SenderService, uri, ip, port, profile, tokens?.get(i), coroutineContext) { p ->
                                last = p
                                SenderHub.transfer = p
                                val pct = if (p.total > 0) (p.sent * 100 / p.total).toInt() else -1
                                if (pct != lastPct || p.waiting) {
                                    lastPct = pct
                                    nm.notify(ID_SEND, notification(p))
                                }
                            }
                            ok++
                            SenderHub.logs.add("Sent ${done.name} (${formatBytes(done.sent)})")
                        } catch (e: CancellationException) {
                            SenderHub.logs.add("Cancelled")
                            throw e
                        } catch (e: CancelledbyReceiver) {
                            SenderHub.logs.add("Cancelled by receiver")
                        } catch (e: Exception) {
                            SenderHub.logs.add("Failed: ${e.message}")
                            if (isUnreachable(e)) { SenderHub.unreachable = true; break }
                        }
                    }
                }
            } catch (e: CancellationException) {

            }

            SenderHub.queue = null
            SenderHub.sending = false
            stopForeground(Service.STOP_FOREGROUND_DETACH)
            val summary = failMsg ?: if (count > 1) "Send $ok of $count files" else null
            nm.notify(ID_SEND, notification(last, ended = true, summary = summary))
            stopSelf()
        }
        return START_NOT_STICKY
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT < 26) return
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CH_SEND, "Sending", NotificationManager.IMPORTANCE_LOW)
        )
    }

    private fun notification(p: SendProgress?, ended: Boolean = false, summary: String? = null): Notification {
        val done = p != null && (p.finished || p.failed || p.cancelled)
        val active = p != null && !done
        val title = when {
            p == null -> "Starting transfer"
            p.waiting -> "Waiting for approval: ${p.name}"
            p.cancelled -> "Cancelled: ${p.name}"
            p.failed -> "Failed: ${p.name}"
            p.finished -> "Sent: ${p.name}"
            else -> "Sending ${p.name}"
        }
        val prefix = if (count > 1 && !ended) "$idx/$count " else ""

        val b = NotificationCompat.Builder(this, CH_SEND)
            .setSmallIcon(if (active || p == null) android.R.drawable.stat_sys_upload else android.R.drawable.stat_sys_upload_done)
            .setContentTitle(summary ?: (prefix + title))
            .setContentIntent(
                PendingIntent.getActivity(
                    this, 0,
                    Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
                    PendingIntent.FLAG_IMMUTABLE
                )
            )
        if (ended) {
            b.setOngoing(false).setAutoCancel(true)
        } else {
            b.setOngoing(true)
            if (p != null && !p.waiting && active) {
                b.setProgress(100, if (p.total > 0) (p.sent * 100 / p.total).toInt() else 0, p.total <= 0)
            } else if (p == null || p.waiting) {
                b.setProgress(0, 0, true)
            }
            b.addAction(
                0, "Cancel",
                PendingIntent.getService(
                    this, 5,
                    Intent(this, SenderService::class.java).setAction(ACTION_CANCEL),
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
                )
            )
        }
        return b.build()
    }

    override fun onDestroy() {
        SenderHub.sending = false
        scope.cancel()
        super.onDestroy()
    }
}