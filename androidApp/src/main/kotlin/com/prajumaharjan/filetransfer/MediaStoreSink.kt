package com.prajumaharjan.filetransfer

import android.content.ContentValues
import android.content.Context
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream

// Incoming data goes to a partial file
// which is written to Downloads/FileTransfer once fully completed
class MediaStoreSink (private val context: Context) : FileSink {
    private val parts = File(context.filesDir,"partial").also { it.mkdirs() }
    init { purgeOld(7L * 24 * 3600 * 1000) }

    private fun part(key: String) = File(parts,"$key.part")

    override fun partialLength(key: String): Long = part(key).let {
        if (it.exists()) it.length() else 0L
    }

    override fun open(key: String, name: String, append: Boolean): OutputStream =
        FileOutputStream(part(key),append)

    override fun commit(key: String, name: String) {
        val src = part(key)
        if (Build.VERSION.SDK_INT >= 29){
            val values = ContentValues().apply{
                put(MediaStore.Downloads.DISPLAY_NAME, name)
                put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/FileTransfer")
                put(MediaStore.Downloads.IS_PENDING, 1)
            }
            val uri = context.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                ?: error("Cannot create file")
            try {
                (context.contentResolver.openOutputStream(uri) ?: error("Cannot open file")).use { out ->
                    src.inputStream().use { it.copyTo(out, 64 * 1024) }
                }
                val done = ContentValues()
                done.put(MediaStore.Downloads.IS_PENDING,0)
                context.contentResolver.update(uri, done, null, null)
            }catch (e: Exception){
                runCatching { context.contentResolver.delete(uri,null,null) }
                throw e
            }
        }else{
            val base = context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: context.filesDir
            val dir = File(base, "FileTransfer").also { it.mkdirs() }
            src.copyTo(File(dir,name), overwrite = true)
        }
        src.delete()
    }

    override fun discard(key: String) {
        part(key).delete()
    }

    override fun purgeOld(maxAgeMs: Long) {
        val now = System.currentTimeMillis()
        parts.listFiles()?.filter { now - it.lastModified() > maxAgeMs }?.forEach { it.delete() }
    }
}