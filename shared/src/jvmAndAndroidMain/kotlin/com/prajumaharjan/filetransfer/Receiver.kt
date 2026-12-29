 package com.prajumaharjan.filetransfer

import io.ktor.http.*
import io.ktor.serialization.kotlinx.json.*
import io.ktor.server.application.*
import io.ktor.server.cio.*
import io.ktor.server.engine.*
import io.ktor.server.plugins.contentnegotiation.*
import io.ktor.server.request.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import io.ktor.utils.io.*
import kotlin.math.abs
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.coroutines.delay
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.launch
import java.io.IOException
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

 @Serializable
 data class HelloResponse(val name: String, val id: String = "", val avatar: String = "GREY")

 @Serializable
 data class OfferRequest(
     val name: String,
     val size: Long,
     val senderId: String = "",
     val senderName: String = "",
     val senderAvatar: String = "GREY",
     val ts: Long = 0,
     val sig: String = "",
     val trusted: Boolean=false
 )

 @Serializable
 data class OfferResponse(val token: String)

 @Serializable
 data class BatchFile(val name: String, val size: Long)

 @Serializable
 data class BatchOfferRequest(
     val files: List<BatchFile>,
     val senderId: String = "",
     val senderName: String = "",
     val senderAvatar: String = "GREY",
     val ts: Long = 0,
     val sig: String = ""
 )

 @Serializable
 data class BatchOfferResponse(val tokens: List<String>)
 data class TransferProgress(   val name : String,
                                val received : Long,
                                val total : Long,
                                val finished : Boolean = false,
                                val failed : Boolean = false,
                                val cancelled : Boolean = false,
                                val id : String = ""
 )

 class TransferCancelled : Exception("Cancelled")

// Where incoming files are written.
 interface FileSink {
    // Bytes already held for this key
    fun partialLength(key: String): Long

    // Opens the partial file
    fun open(key: String, name: String, append: Boolean): java.io.OutputStream

    // Turns the partial file into the final file
    fun commit(key: String, name: String)

    // Deletes the partial file
    fun discard(key: String)

    // Deletes old partial files
    fun purgeOld(maxAgeMs: Long) {}
 }


 class DirFileSink(private val dir: File) : FileSink {
     private val parts = File(dir,".partial")
     init { dir.mkdirs(); parts.mkdirs(); purgeOld(7L * 24 *3600 * 1000) }
     private fun part(key: String) = File(parts, "$key.part")
     override fun partialLength(key: String): Long =part(key).let { if(it.exists()) it.length() else 0L}
     override fun open(key:String,name: String,append: Boolean): java.io.OutputStream =
         FileOutputStream(part(key),append)
     override fun commit(key: String, name: String) {
        val src = part(key)
        val dst = File(dir,name)
        if (dst.exists()) dst.delete()
        if (!src.renameTo(dst)){
            src.copyTo(dst, overwrite = true)
            src.delete()
        }
     }
     override fun discard(key: String) { part(key).delete() }
     override fun purgeOld(maxAgeMs: Long) {
        val now = System.currentTimeMillis()
        parts.listFiles()?.filter { now - it.lastModified() > maxAgeMs }?.forEach { it.delete() }
     }
 }

// Identifies one partial file from the same sender
private fun partKey(sender: String, name: String, total: Long): String =
    MessageDigest.getInstance("SHA-256").digest("$sender|$name|$total".toByteArray())
        .take(8).joinToString("") { "%02x".format(it) }

 private class PendingPair(
     val name: String,
     val secret: String,
     val decision: CompletableDeferred<Boolean>
 )

// Checks the HMAC signature of an offer from a paired sender.
// Returns (paired device or null, ok).
private fun verifySender(pairStore: PairStore, seenSigs: MutableSet<String>,
                         senderId: String, ts: Long, sig: String, payload: String, now: Long
) : Pair<PairedDevice?,Boolean>{
    val paired = pairStore.get(senderId)?.takeIf { sig.isNotBlank() } ?: return null to true
    val fresh = abs(now - ts) < 10 * 60 *1000L
    if(!fresh || !PairCrypto.verify(paired.secret,payload,sig) || !seenSigs.add(sig)) return paired to false
    if(seenSigs.size>1000) seenSigs.clear()
    return paired to true
}

 fun startReceiver(
     port : Int = 8080,
     sink : FileSink,
     profile: Profile,
     pairStore: PairStore,
     onPair: suspend(PairRequest) -> Boolean,
     onPaired: () -> Unit = {},
     cancelIds : MutableSet<String>,
     onProgress : (TransferProgress) -> Unit,
     onOffer : suspend (OfferRequest) -> Boolean,
     timeouts: Timeouts = Timeouts(),
     clock: () -> Long = System::currentTimeMillis,
     onLog : (String) -> Unit
 ) : EmbeddedServer<*,*> {

     val tokens = ConcurrentHashMap<String, String>()
     val cancelledNames = ConcurrentHashMap.newKeySet<String>()
     val senderCancelled = ConcurrentHashMap.newKeySet<String>()
     val seenSigs = ConcurrentHashMap.newKeySet<String>()
     val active = ConcurrentHashMap.newKeySet<String>()
     val offerLock = Mutex()
     val pending = ConcurrentHashMap<String, PendingPair>()
     val pairScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

     return embeddedServer(CIO, port = port, host = "0.0.0.0") {
         install(ContentNegotiation) { json() }
         routing {

             get("/hello") {
                 call.respond(HelloResponse(profile.name, profile.id, profile.avatar.name))
             }

             get("/cancelled/{name}") {
                 val n = File(call.parameters["name"] ?: "").name
                 call.respondText(if (cancelledNames.contains(n)) "true" else "false")
             }

             post("/cancel/{name}") {
                 senderCancelled.add(File(call.parameters["name"] ?: "").name)
                 call.respond(HttpStatusCode.OK)
             }

             get("/resume/{name}"){
                 val n = File(call.parameters["name"] ?: "").name
                 val token = call.request.headers["X-Token"]
                 if (token == null || tokens[token] != n){
                     call.respond(HttpStatusCode.Unauthorized); return@get
                 }
                 val size = call.request.queryParameters["size"]?.toLongOrNull() ?: -1L
                 val sender = call.request.queryParameters["sender"] ?: ""
                 val have = if(size>0) sink.partialLength(partKey(sender,n,size)) else 0L
                 call.respondText(if(have in 1 until size) have.toString() else "0")
             }

             post("/offer") {
                 val raw = call.receive<OfferRequest>()
                 val safeName = File(raw.name).name
                 val paired = pairStore.get(raw.senderId)?.takeIf { raw.sig.isNotBlank() }

                 if(paired != null){
                     val fresh = abs(clock() - raw.ts) < 10 * 60 *1000L
                     val valid = raw.sig.isNotBlank() && fresh &&
                             PairCrypto.verify(
                                 paired.secret,
                                 PairCrypto.offerPayload(raw.senderId,raw.name,raw.size,raw.ts),
                                 raw.sig
                             )
                     if (!valid || !seenSigs.add(raw.sig)){
                         onLog("Rejected offer with bad signature from ${paired.name}")
                         call.respond(HttpStatusCode.Unauthorized)
                         return@post
                     }
                     if(seenSigs.size > 1000) seenSigs.clear()
                     onLog("Trusted offer from ${paired.name}")
                 }

                 val offer = raw.copy(
                     name = safeName,
                     senderName = paired?.name ?: raw.senderName,
                     trusted = paired != null,
                     sig = ""
                 )


                 // Counts as rejected if not accepted within 60 seconds
                 val accepted = if (paired?.alwaysAccept == true) true
                                else (withTimeoutOrNull(timeouts.offerWaitMs.milliseconds) { offerLock.withLock { onOffer(offer) } } ?: false)

                 if (accepted) {
                     val token = UUID.randomUUID().toString()
                     tokens[token] = safeName
                     onLog("Accepted $safeName")
                     call.respond(OfferResponse(token))
                 } else {
                     onLog("Rejected $safeName")
                     call.respond(HttpStatusCode.Forbidden)
                 }
             }

            // One accept decision for all incoming files
            post("/offer/batch"){
                val raw = call.receive<BatchOfferRequest>()
                if(raw.files.isEmpty() || raw.files.size > 200){
                    call.respond(HttpStatusCode.BadRequest); return@post
                }
                val rawTotal = raw.files.sumOf {it.size}
                val (paired,ok) = verifySender( pairStore, seenSigs,raw.senderId,raw.ts,raw.sig,
                    PairCrypto.offerPayload(raw.senderId,raw.files.joinToString ("|") {it.name},rawTotal,raw.ts),clock())
                if(!ok){
                    onLog("Rejected batch with bad signature from ${paired?.name}")
                    call.respond(HttpStatusCode.Unauthorized); return@post
                }
                val names = raw.files.map { File(it.name).name.ifBlank { "unnamed" } }
                val offer = OfferRequest(
                    name = "${names.size} files",
                    size = raw.files.sumOf{maxOf(it.size,0L)},
                    senderId = raw.senderId,
                    senderName = paired?.name ?: raw.senderName,
                    senderAvatar = raw.senderAvatar,
                    trusted = paired != null
                )
                val accepted = if (paired?.alwaysAccept == true) true
                               else (withTimeoutOrNull(timeouts.offerWaitMs.milliseconds) {offerLock.withLock {onOffer(offer) } } ?: false)
                if(accepted){
                    val issued = names.map{n -> UUID.randomUUID().toString().also{tokens[it] = n } }
                    onLog("Accepted ${names.size} files")
                    call.respond(BatchOfferResponse(issued))
                }else{
                    onLog("Rejected ${names.size} files")
                    call.respond(HttpStatusCode.Forbidden)
                }
            }

             post("/pair/start") {
                 val req = call.receive<PairStartRequest>()

                 if(req.id.isBlank() || req.id == profile.id){
                     call.respond(HttpStatusCode.BadRequest); return@post
                 }

                 if(pending.size >= 5 && !pending.containsKey(req.id)){
                     call.respond(HttpStatusCode.TooManyRequests); return@post
                 }

                 val kp = PairCrypto.newKeyPair()
                 val secret = try {
                     PairCrypto.deriveSecret(kp,req.pub,req.id,profile.id)
                 }catch (e: Exception){
                     call.respond(HttpStatusCode.BadRequest); return@post
                 }

                 val name = req.name.trim().take(Profile.MAX_NAME)
                 val code = PairCrypto.codeFromSecret(secret)
                 val p = PendingPair(name,secret, CompletableDeferred())
                 pending.put(req.id,p)?.decision?.complete(false)
                 pairScope.launch {
                     val ok = withTimeoutOrNull(60.seconds) { onPair(PairRequest(req.id,name,code)) } ?: false
                     p.decision.complete(ok)
                     delay(70_000)
                     pending.remove(req.id,p)
                 }
                 call.respond(PairStartResponse(profile.id,profile.name, PairCrypto.publicHex(kp)))
             }

             post("/pair/confirm") {
                 val req = call.receive<PairConfirmRequest>()
                 val p = pending[req.id]
                 if(p == null){
                     call.respond(HttpStatusCode.NotFound); return@post
                 }
                 val ok = withTimeoutOrNull(65.seconds) { p.decision.await() } ?: false
                 pending.remove(req.id,p)
                 if(ok){
                     pairStore.save(PairedDevice(req.id,p.name,p.secret))
                     onPaired()
                     call.respond(HttpStatusCode.OK)
                 }else{
                     call.respond(HttpStatusCode.Forbidden)
                 }
             }

             put("/upload/{name}") {
                 val safeName = File(call.parameters["name"] ?: "unnamed").name
                 val token = call.request.headers["X-Token"]
                 if (token == null || tokens.remove(token) != safeName) {
                     call.respond(HttpStatusCode.Unauthorized)
                     return@put
                 }
                 val offset = call.request.headers["X-Offset"]?.toLongOrNull() ?: 0L
                 val sender = call.request.headers["X-Sender"] ?: ""
                 val len = call.request.contentLength() ?: -1L
                 val total = if (len>=0) offset + len else -1L
                 val key = partKey(sender, safeName, total)
                 if(offset > 0 && offset != sink.partialLength(key)){
                     call.respond(HttpStatusCode.PreconditionFailed)
                     return@put
                 }
                 if (!active.add(safeName)) {
                     call.respond(HttpStatusCode.Conflict)
                     return@put
                 }
                 val tid: String = token
                 cancelledNames.remove(safeName)
                 val channel = call.receiveChannel()

                 var received = offset
                 var lastEmit = 0L
                 var stalledMs = 0L

                 fun progress(finished: Boolean = false, failed: Boolean = false, cancelled: Boolean = false)
                 = TransferProgress(safeName, received, total, finished, failed, cancelled, tid)
                 try {
                     withContext(Dispatchers.IO) {
                         sink.open(key,safeName,offset > 0).use { out ->
                             val buf = ByteArray(64 * 1024)
                             while (true) {
                                 if (cancelIds.contains(tid)) throw TransferCancelled()
                                 val n = withTimeoutOrNull(timeouts.sliceMs.milliseconds){
                                     channel.readAvailable(buf, 0, buf.size)
                                 }
                                 if(n == null){
                                     stalledMs += timeouts.sliceMs
                                     if(stalledMs >= timeouts.stallMs) throw IOException("Connection stalled")
                                     continue
                                 }
                                 stalledMs = 0
                                 if (n < 0) break
                                 out.write(buf, 0, n)
                                 received += n
                                 val now = System.nanoTime()
                                 if (now - lastEmit > 100_000_000L) {
                                     lastEmit = now
                                     onProgress(progress())
                                 }
                             }
                             if (total >= 0 && received < total) throw IOException("Connection lost")
                         }
                     }
                     sink.commit(key,safeName)
                     onProgress(progress(finished = true))
                     onLog("Received $safeName ($received bytes)")
                     call.respond(HttpStatusCode.OK)
                 } catch (e: TransferCancelled) {
                     sink.discard(key)
                     cancelledNames.add(safeName)
                     senderCancelled.remove(safeName)
                     onProgress(progress(cancelled = true))
                     onLog("Cancelled $safeName")
                     call.respond(HttpStatusCode(499,"Cancelled"))
                 } catch (e: Exception) {
                     delay(500.milliseconds)
                     val bySender = senderCancelled.remove(safeName)
                     if (bySender || total < 0) sink.discard(key)
                     if(bySender){
                         onProgress(progress(cancelled = true))
                         onLog("Cancelled by sender: $safeName")
                     }else{
                         onProgress(progress(failed = true))
                         onLog("Failed $safeName: ${e.message}" + (if (total >= 0) "(send again to resume)" else ""))
                     }
                     runCatching { call.respond(HttpStatusCode.InternalServerError) }
                 } finally {
                     active.remove(safeName)
                     cancelIds.remove(tid)
                 }
             }
         }
     }.start(wait = false)
 }