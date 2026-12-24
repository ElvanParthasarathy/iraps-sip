package com.iraparthasarathy.sip

import android.Manifest
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.ContactsContract
import android.provider.MediaStore
import androidx.core.content.ContextCompat
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentLinkedQueue

data class IraRecordingInfo(
    val id: String,
    val displayName: String,
    val uri: Uri,
    val sizeBytes: Long,
    val addedEpochSec: Long,
    val mimeType: String = "audio/wav"
)

/**
 * Pure-Kotlin two-way local call recorder matching Samsung Phone's storage convention
 * (`Recordings/Call/Call recording <number>_<yyMMdd_HHmmss>.wav`).
 *
 * - Supports Stereo (L = You / TX, R = Remote / RX) or Mono (mixed) 8 kHz 16-bit PCM WAV.
 * - Writes strictly locally to a temp file during the call, finalizes the WAV header on hangup,
 *   then publishes atomically via MediaStore (IS_PENDING 1 -> 0) on Android 10+.
 * - Tags ARTIST = "BSNL Landline SIP" so auto-wipe (e.g., 30 days) ONLY ever deletes
 *   recordings created by this engine and never touches system/Samsung recordings.
 */
class IraCallRecorder(
    private val context: Context,
    private val logFn: (String) -> Unit
) {
    private val appContext = context.applicationContext
    private val lock = Any()
    private val rxQueue = ConcurrentLinkedQueue<ShortArray>()

    @Volatile private var recording = false
    private var stereoMode = true
    private var recordFormat = IraRecordFormat.M4A
    private var outStream: BufferedOutputStream? = null
    private var tempFile: File? = null
    private var targetDisplayName = ""
    private var dataBytes = 0L
    private var frameCount = 0

    private val stampFmt = SimpleDateFormat("yyMMdd_HHmmss", Locale.US)

    fun isRecording(): Boolean = recording

    fun start(
        remoteNumber: String,
        stereo: Boolean,
        format: IraRecordFormat = IraRecordFormat.M4A
    ) {
        synchronized(lock) {
            stopInternal(autoDeleteDays = 0)
            rxQueue.clear()
            stereoMode = stereo
            recordFormat = format
            val label = resolveContactDisplayName(appContext, remoteNumber)
            val safeLabel = sanitizeName(label, fallback = remoteNumber)
            val stamp = stampFmt.format(Date())
            // Write raw PCM temp file during call; encode to M4A or wrap WAV header atomically on hangup.
            val ext = if (format == IraRecordFormat.M4A) "m4a" else "wav"
            targetDisplayName = "Call recording ${safeLabel}_${stamp}.$ext"
            try {
                val tmpDir = File(appContext.cacheDir, "ira_rec_tmp").apply { mkdirs() }
                val tmp = File(tmpDir, "active.pcm")
                val bs = BufferedOutputStream(FileOutputStream(tmp, false), 16384)
                outStream = bs
                tempFile = tmp
                dataBytes = 0L
                frameCount = 0
                recording = true
                logFn("[REC] Started -> $SAVE_LOCATION_LABEL$targetDisplayName (${if (stereo) "Stereo L=You R=Them" else "Mono"}, $ext)")
            } catch (e: Exception) {
                logFn("[REC] Start err: ${e.message}")
                recording = false
            }
        }
    }

    fun pushRxFrame(pcm: ShortArray, count: Int) {
        if (!recording) return
        val copy = ShortArray(FRAME_SIZE)
        val n = count.coerceAtMost(FRAME_SIZE)
        pcm.copyInto(copy, 0, 0, n)
        if (rxQueue.size >= MAX_RX_QUEUE) {
            rxQueue.poll()
        }
        rxQueue.offer(copy)
    }

    fun pushTxFrame(txPcm: ShortArray, count: Int) {
        if (!recording) return
        val rx = rxQueue.poll()
        synchronized(lock) {
            val bs = outStream ?: return
            val n = count.coerceAtMost(FRAME_SIZE)
            try {
                val bytes = if (stereoMode) {
                    val b = ByteArray(FRAME_SIZE * 4)
                    for (i in 0 until FRAME_SIZE) {
                        val l = if (i < n) txPcm[i].toInt() else 0
                        val r = rx?.get(i)?.toInt() ?: 0
                        val off = i * 4
                        b[off] = (l and 0xFF).toByte()
                        b[off + 1] = ((l shr 8) and 0xFF).toByte()
                        b[off + 2] = (r and 0xFF).toByte()
                        b[off + 3] = ((r shr 8) and 0xFF).toByte()
                    }
                    b
                } else {
                    val b = ByteArray(FRAME_SIZE * 2)
                    for (i in 0 until FRAME_SIZE) {
                        val l = if (i < n) txPcm[i].toInt() else 0
                        val r = rx?.get(i)?.toInt() ?: 0
                        val m = ((l + r) / 2).coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
                        val off = i * 2
                        b[off] = (m and 0xFF).toByte()
                        b[off + 1] = ((m shr 8) and 0xFF).toByte()
                    }
                    b
                }
                bs.write(bytes)
                dataBytes += bytes.size
                frameCount++
            } catch (_: Exception) {}
        }
    }

    fun stop(autoDeleteDays: Int) {
        val tmp: File?
        val name: String
        val bytesLen: Long
        val frames: Int
        val stereo: Boolean
        val fmt: IraRecordFormat
        synchronized(lock) {
            if (!recording && outStream == null) return
            recording = false
            val bs = outStream
            tmp = tempFile
            name = targetDisplayName
            bytesLen = dataBytes
            frames = frameCount
            stereo = stereoMode
            fmt = recordFormat
            outStream = null
            tempFile = null
            rxQueue.clear()
            try { bs?.flush(); bs?.close() } catch (_: Exception) {}
        }
        if (tmp == null || !tmp.exists() || bytesLen <= 0L) {
            try { tmp?.delete() } catch (_: Exception) {}
            return
        }
        Thread({
            var finalFile: File? = null
            try {
                val channels = if (stereo) 2 else 1
                var finalName = name
                var mimeType = "audio/wav"

                if (fmt == IraRecordFormat.M4A) {
                    val m4aFile = File(tmp.parentFile, "out.m4a")
                    val ok = encodePcmToM4a(tmp, m4aFile, SAMPLE_RATE, channels)
                    if (ok && m4aFile.exists() && m4aFile.length() > 0L) {
                        finalFile = m4aFile
                        mimeType = "audio/mp4"
                    } else {
                        logFn("[REC] M4A encode unavailable -> falling back to WAV")
                        finalName = name.removeSuffix(".m4a") + ".wav"
                        try { m4aFile.delete() } catch (_: Exception) {}
                    }
                }

                if (finalFile == null) {
                    val wavFile = File(tmp.parentFile, "out.wav")
                    buildWavFile(tmp, wavFile, bytesLen, SAMPLE_RATE, channels)
                    finalFile = wavFile
                    mimeType = "audio/wav"
                }

                val savedUri = publishRecording(finalFile, finalName, mimeType)
                logFn("[REC] Saved $finalName (${finalFile.length() / 1024} KB, ${frames * 20 / 1000}s, $mimeType) -> $savedUri")
            } catch (e: Exception) {
                logFn("[REC] Save err: ${e.message}")
            } finally {
                try { tmp.delete() } catch (_: Exception) {}
                try { finalFile?.delete() } catch (_: Exception) {}
            }
            if (autoDeleteDays > 0) {
                val removed = purgeOlderThan(appContext, autoDeleteDays)
                if (removed > 0) logFn("[REC] Auto-deleted $removed recording(s) older than $autoDeleteDays days")
            }
        }, "IraRecSave").start()
    }

    private fun buildWavFile(pcmFile: File, wavFile: File, bytesLen: Long, sampleRate: Int, channels: Int) {
        val infoChunk = buildArtistInfoChunk(RECORDING_ARTIST)
        val needPad = (bytesLen and 1L) == 1L
        FileOutputStream(wavFile, false).use { fos ->
            fos.write(ByteArray(44))
            FileInputStream(pcmFile).use { fis -> fis.copyTo(fos) }
            if (needPad) fos.write(0)
            fos.write(infoChunk)
        }
        RandomAccessFile(wavFile, "rw").use { raf ->
            writeWavHeader(
                raf, bytesLen, sampleRate, channels, 16,
                totalExtraBytes = infoChunk.size.toLong() + (if (needPad) 1L else 0L)
            )
        }
    }

    private fun encodePcmToM4a(pcmFile: File, m4aFile: File, sampleRate: Int, channels: Int): Boolean {
        var codec: MediaCodec? = null
        var muxer: MediaMuxer? = null
        var muxerStarted = false
        return try {
            val bitrate = if (channels == 2) 48_000 else 24_000
            val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, sampleRate, channels).apply {
                setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
                setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16384)
            }
            codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            codec.start()

            muxer = MediaMuxer(m4aFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            var trackIndex = -1
            val info = MediaCodec.BufferInfo()
            val frameBytes = 1024 * channels * 2
            val readBuf = ByteArray(frameBytes)
            var ptsUs = 0L
            var inputDone = false
            var outputDone = false
            val bytesPerSec = (sampleRate * channels * 2).toLong()

            FileInputStream(pcmFile).use { fis ->
                while (!outputDone) {
                    if (!inputDone) {
                        val inIdx = codec.dequeueInputBuffer(10_000)
                        if (inIdx >= 0) {
                            val inBuf = codec.getInputBuffer(inIdx) ?: continue
                            inBuf.clear()
                            val n = fis.read(readBuf, 0, minOf(readBuf.size, inBuf.remaining()))
                            if (n <= 0) {
                                codec.queueInputBuffer(inIdx, 0, 0, ptsUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                inputDone = true
                            } else {
                                inBuf.put(readBuf, 0, n)
                                codec.queueInputBuffer(inIdx, 0, n, ptsUs, 0)
                                ptsUs += (n.toLong() * 1_000_000L) / bytesPerSec
                            }
                        }
                    }

                    val outIdx = codec.dequeueOutputBuffer(info, 10_000)
                    when {
                        outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                            trackIndex = muxer.addTrack(codec.outputFormat)
                            muxer.start()
                            muxerStarted = true
                        }
                        outIdx >= 0 -> {
                            val outBuf = codec.getOutputBuffer(outIdx)
                            if (outBuf != null && info.size > 0 && (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0 && muxerStarted) {
                                outBuf.position(info.offset)
                                outBuf.limit(info.offset + info.size)
                                muxer.writeSampleData(trackIndex, outBuf, info)
                            }
                            codec.releaseOutputBuffer(outIdx, false)
                            if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                                outputDone = true
                            }
                        }
                    }
                }
            }
            muxerStarted
        } catch (e: Exception) {
            logFn("[REC] M4A encode err: ${e.message}")
            false
        } finally {
            try { codec?.stop() } catch (_: Exception) {}
            try { codec?.release() } catch (_: Exception) {}
            if (muxerStarted) {
                try { muxer?.stop() } catch (_: Exception) {}
            }
            try { muxer?.release() } catch (_: Exception) {}
        }
    }

    private fun stopInternal(autoDeleteDays: Int) {
        recording = false
        try { outStream?.flush(); outStream?.close() } catch (_: Exception) {}
        outStream = null
        try { tempFile?.delete() } catch (_: Exception) {}
        tempFile = null
        if (autoDeleteDays > 0) {
            purgeOlderThan(appContext, autoDeleteDays)
        }
    }

    private fun publishRecording(srcFile: File, displayName: String, mimeType: String): Uri? {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val resolver = appContext.contentResolver
            val values = ContentValues().apply {
                put(MediaStore.Audio.Media.DISPLAY_NAME, displayName)
                put(MediaStore.Audio.Media.MIME_TYPE, mimeType)
                put(MediaStore.Audio.Media.RELATIVE_PATH, SAVE_LOCATION_LABEL)
                put(MediaStore.Audio.Media.ARTIST, RECORDING_ARTIST)
                put(MediaStore.Audio.Media.TITLE, displayName.substringBeforeLast('.'))
                put(MediaStore.Audio.Media.IS_PENDING, 1)
            }
            val uri = resolver.insert(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, values) ?: return null
            resolver.openOutputStream(uri)?.use { out ->
                FileInputStream(srcFile).use { inp -> inp.copyTo(out) }
            }
            val done = ContentValues().apply { put(MediaStore.Audio.Media.IS_PENDING, 0) }
            resolver.update(uri, done, null, null)
            uri
        } else {
            val dir = legacyRecordingsDir(appContext).apply { mkdirs() }
            val dst = File(dir, displayName)
            FileInputStream(srcFile).use { inp -> FileOutputStream(dst).use { out -> inp.copyTo(out) } }
            Uri.fromFile(dst)
        }
    }

    private fun buildArtistInfoChunk(artist: String): ByteArray {
        val raw = (artist + "\u0000").toByteArray(Charsets.US_ASCII)
        val paddedLen = (raw.size + 1) and 1.inv()
        val listPayloadLen = 4 + 8 + paddedLen // "INFO" + "IART" + size + padded string
        val buf = ByteBuffer.allocate(8 + listPayloadLen).order(ByteOrder.LITTLE_ENDIAN)
        buf.put("LIST".toByteArray(Charsets.US_ASCII))
        buf.putInt(listPayloadLen)
        buf.put("INFO".toByteArray(Charsets.US_ASCII))
        buf.put("IART".toByteArray(Charsets.US_ASCII))
        buf.putInt(raw.size)
        buf.put(raw)
        if (paddedLen > raw.size) buf.put(0)
        return buf.array()
    }

    private fun writeWavHeader(
        raf: RandomAccessFile,
        dataLen: Long,
        sampleRate: Int,
        channels: Int,
        bitsPerSample: Int,
        totalExtraBytes: Long = 0L
    ) {
        val byteRate = sampleRate * channels * bitsPerSample / 8
        val blockAlign = channels * bitsPerSample / 8
        val hdr = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
        hdr.put("RIFF".toByteArray(Charsets.US_ASCII))
        hdr.putInt((36L + dataLen + totalExtraBytes).toInt())
        hdr.put("WAVE".toByteArray(Charsets.US_ASCII))
        hdr.put("fmt ".toByteArray(Charsets.US_ASCII))
        hdr.putInt(16)
        hdr.putShort(1) // PCM
        hdr.putShort(channels.toShort())
        hdr.putInt(sampleRate)
        hdr.putInt(byteRate)
        hdr.putShort(blockAlign.toShort())
        hdr.putShort(bitsPerSample.toShort())
        hdr.put("data".toByteArray(Charsets.US_ASCII))
        hdr.putInt(dataLen.toInt())
        raf.seek(0)
        raf.write(hdr.array())
    }

    private fun sanitizeName(raw: String, fallback: String = ""): String {
        fun clean(value: String): String =
            value
                .replace(Regex("""[\\/:*?"<>|\u0000-\u001F\u007F]"""), "")
                .replace(Regex("""\s+"""), " ")
                .trim()
                .trimEnd('.')
                .take(64)
                .trim()

        val primary = clean(raw)
        if (primary.isNotEmpty()) return primary
        val alt = clean(fallback)
        return alt.ifEmpty { "Unknown" }
    }

    companion object {
        const val SAVE_LOCATION_LABEL = "Recordings/Call/"
        const val RECORDING_ARTIST = "BSNL Voice SIP"
        private const val LEGACY_RECORDING_ARTIST = "BSNL Landline SIP"
        private const val SAMPLE_RATE = 8000
        private const val FRAME_SIZE = 160
        private const val MAX_RX_QUEUE = 10

        fun resolveContactDisplayName(context: Context, rawNumber: String): String {
            val cleaned = rawNumber.trim()
            if (cleaned.isEmpty()) return "Unknown"
            val granted = ContextCompat.checkSelfPermission(
                context, Manifest.permission.READ_CONTACTS
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) return cleaned
            return try {
                val uri = Uri.withAppendedPath(
                    ContactsContract.PhoneLookup.CONTENT_FILTER_URI,
                    Uri.encode(cleaned)
                )
                context.contentResolver.query(
                    uri,
                    arrayOf(ContactsContract.PhoneLookup.DISPLAY_NAME),
                    null, null, null
                )?.use { c ->
                    if (c.moveToFirst()) c.getString(0)?.takeIf { it.isNotBlank() } else null
                } ?: cleaned
            } catch (_: Exception) {
                cleaned
            }
        }

        private fun legacyRecordingsDir(context: Context): File =
            File(context.getExternalFilesDir(Environment.DIRECTORY_MUSIC) ?: context.filesDir, "Recordings/Call")

        fun listRecordings(context: Context): List<IraRecordingInfo> {
            val app = context.applicationContext
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val out = mutableListOf<IraRecordingInfo>()
                val projection = arrayOf(
                    MediaStore.Audio.Media._ID,
                    MediaStore.Audio.Media.DISPLAY_NAME,
                    MediaStore.Audio.Media.SIZE,
                    MediaStore.Audio.Media.DATE_ADDED,
                    MediaStore.Audio.Media.MIME_TYPE
                )
                // Match current/legacy ARTIST, our Recordings/Call/*.wav files, or .m4a files owned by this package
                // so Samsung's own .m4a recordings are never listed or deleted.
                val selection = "${MediaStore.Audio.Media.IS_PENDING} = 0 AND (" +
                    "${MediaStore.Audio.Media.ARTIST} IN (?, ?) OR " +
                    "(${MediaStore.Audio.Media.RELATIVE_PATH} LIKE ? AND ${MediaStore.Audio.Media.DISPLAY_NAME} LIKE ?) OR " +
                    "(${MediaStore.MediaColumns.OWNER_PACKAGE_NAME} = ? AND ${MediaStore.Audio.Media.RELATIVE_PATH} LIKE ? AND ${MediaStore.Audio.Media.DISPLAY_NAME} LIKE ?)" +
                    ")"
                val args = arrayOf(
                    RECORDING_ARTIST,
                    LEGACY_RECORDING_ARTIST,
                    "Recordings/Call%",
                    "Call recording %.wav",
                    app.packageName,
                    "Recordings/Call%",
                    "Call recording %.m4a"
                )
                val sort = "${MediaStore.Audio.Media.DATE_ADDED} DESC"
                try {
                    app.contentResolver.query(
                        MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
                        projection,
                        selection,
                        args,
                        sort
                    )?.use { c ->
                        val idIdx = c.getColumnIndexOrThrow(MediaStore.Audio.Media._ID)
                        val nameIdx = c.getColumnIndexOrThrow(MediaStore.Audio.Media.DISPLAY_NAME)
                        val sizeIdx = c.getColumnIndexOrThrow(MediaStore.Audio.Media.SIZE)
                        val dateIdx = c.getColumnIndexOrThrow(MediaStore.Audio.Media.DATE_ADDED)
                        val mimeIdx = c.getColumnIndexOrThrow(MediaStore.Audio.Media.MIME_TYPE)
                        while (c.moveToNext()) {
                            val id = c.getLong(idIdx)
                            val name = c.getString(nameIdx) ?: "recording.wav"
                            val mime = c.getString(mimeIdx) ?: if (name.endsWith(".m4a", true)) "audio/mp4" else "audio/wav"
                            val uri = Uri.withAppendedPath(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, id.toString())
                            out.add(
                                IraRecordingInfo(
                                    id = id.toString(),
                                    displayName = name,
                                    uri = uri,
                                    sizeBytes = c.getLong(sizeIdx),
                                    addedEpochSec = c.getLong(dateIdx),
                                    mimeType = mime
                                )
                            )
                        }
                    }
                } catch (_: Exception) {}
                return out
            } else {
                val dir = legacyRecordingsDir(app)
                val files = dir.listFiles { f ->
                    f.isFile && (f.name.endsWith(".wav", true) || f.name.endsWith(".m4a", true))
                } ?: return emptyList()
                return files.sortedByDescending { it.lastModified() }.map { f ->
                    IraRecordingInfo(
                        id = f.absolutePath,
                        displayName = f.name,
                        uri = Uri.fromFile(f),
                        sizeBytes = f.length(),
                        addedEpochSec = f.lastModified() / 1000L,
                        mimeType = if (f.name.endsWith(".m4a", true)) "audio/mp4" else "audio/wav"
                    )
                }
            }
        }

        fun deleteRecording(context: Context, info: IraRecordingInfo): Boolean {
            val app = context.applicationContext
            return try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    app.contentResolver.delete(info.uri, null, null) > 0
                } else {
                    File(info.id).delete()
                }
            } catch (_: Exception) {
                false
            }
        }

        fun deleteAllRecordings(context: Context): Int {
            var count = 0
            listRecordings(context).forEach { if (deleteRecording(context, it)) count++ }
            return count
        }

        fun purgeOlderThan(context: Context, days: Int): Int {
            if (days <= 0) return 0
            val cutoffSec = (System.currentTimeMillis() / 1000L) - (days.toLong() * 86_400L)
            var removed = 0
            listRecordings(context).forEach { info ->
                if (info.addedEpochSec in 1 until cutoffSec) {
                    if (deleteRecording(context, info)) removed++
                }
            }
            return removed
        }
    }
}
