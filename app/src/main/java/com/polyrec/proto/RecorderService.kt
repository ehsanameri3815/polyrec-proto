package com.polyrec.proto

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ContentValues
import android.content.Intent
import android.content.pm.ServiceInfo
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.media.MediaRecorder
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Environment
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import android.util.Log
import android.view.WindowManager
import androidx.core.app.NotificationCompat
import androidx.core.content.IntentCompat
import java.nio.ByteBuffer
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/**
 * FEASIBILITY PROTOTYPE (Phase 1). Records screen (H.264) + microphone (AAC) into
 * Movies/PolyRec/*.mp4 via MediaStore. Purpose: run it next to Google Meet screen sharing
 * and watch Logcat (tag PolyRecProto) to see whether either session is dropped.
 *
 * Not handled yet: rotation, pause, capability detection, recovery, system audio.
 */
class RecorderService : Service() {

    companion object {
        const val ACTION_START = "com.polyrec.proto.START"
        const val ACTION_STOP = "com.polyrec.proto.STOP"
        const val EXTRA_CODE = "code"
        const val EXTRA_DATA = "data"
        private const val TAG = "PolyRecProto"
        private const val CHANNEL_ID = "rec"
        private const val NOTIF_ID = 1
        private const val SAMPLE_RATE = 44_100
        private const val VIDEO = 0
        private const val AUDIO = 1
    }

    private val active = AtomicBoolean(false)
    private val stopping = AtomicBoolean(false)
    @Volatile private var running = false

    private var projection: MediaProjection? = null
    private var projectionCallback: MediaProjection.Callback? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var videoEncoder: MediaCodec? = null
    private var audioEncoder: MediaCodec? = null
    private var audioRecord: AudioRecord? = null
    private var videoThread: Thread? = null
    private var audioThread: Thread? = null

    private var muxer: MediaMuxer? = null
    private var pfd: ParcelFileDescriptor? = null
    private var outputUri: Uri? = null
    private val muxLock = Any()
    private val muxReady = CountDownLatch(1)
    private val trackIndex = intArrayOf(-1, -1)
    private val lastPtsUs = longArrayOf(-1, -1)
    private var baseUs = 0L
    private val videoSamples = AtomicInteger()
    private val audioSamples = AtomicInteger()

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START ->
                if (active.compareAndSet(false, true)) startRecording(intent)
                else Log.w(TAG, "Start ignored: a session is already active")
            ACTION_STOP -> stopRecording(null)
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        stopRecording("service destroyed")
        super.onDestroy()
    }

    // ---------------------------------------------------------------- start

    @SuppressLint("MissingPermission") // RECORD_AUDIO is requested by MainActivity before starting.
    private fun startRecording(intent: Intent) {
        createChannel()
        // The foreground service MUST be running (with the mediaProjection type) before
        // getMediaProjection() is called on Android 14+.
        startForeground(
            NOTIF_ID, buildNotification(),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION or
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
        )

        val code = intent.getIntExtra(EXTRA_CODE, 0)
        val data = IntentCompat.getParcelableExtra(intent, EXTRA_DATA, Intent::class.java)
        if (data == null) {
            stopRecording("missing projection data")
            return
        }

        try {
            baseUs = System.nanoTime() / 1000
            val bounds = getSystemService(WindowManager::class.java).maximumWindowMetrics.bounds
            val scale = minOf(1f, 1920f / maxOf(bounds.width(), bounds.height()))
            val w = (bounds.width() * scale).toInt() and 1.inv() // encoders need even sizes
            val h = (bounds.height() * scale).toInt() and 1.inv()
            val dpi = resources.configuration.densityDpi
            Log.i(TAG, "Capture size ${w}x$h @ ${dpi}dpi")

            openOutput()
            muxer = MediaMuxer(pfd!!.fileDescriptor, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)

            // --- video encoder (hardware AVC when the device provides it) ---
            val vFormat = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, w, h).apply {
                setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                setInteger(MediaFormat.KEY_BIT_RATE, 4_000_000)
                setInteger(MediaFormat.KEY_FRAME_RATE, 30)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2)
            }
            val vEnc = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
            vEnc.configure(vFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            val inputSurface = vEnc.createInputSurface()
            vEnc.start()
            videoEncoder = vEnc
            Log.i(TAG, "Video encoder: ${vEnc.name}")

            // --- audio: mic -> AAC ---
            val aFormat = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, SAMPLE_RATE, 1).apply {
                setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                setInteger(MediaFormat.KEY_BIT_RATE, 96_000)
                setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16_384)
            }
            val aEnc = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
            aEnc.configure(aFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            aEnc.start()
            audioEncoder = aEnc
            val minBuf = AudioRecord.getMinBufferSize(
                SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT
            )
            audioRecord = AudioRecord(
                MediaRecorder.AudioSource.MIC, SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, minBuf * 4
            )
            check(audioRecord!!.state == AudioRecord.STATE_INITIALIZED) { "AudioRecord not initialized" }

            // --- projection: callback MUST be registered before createVirtualDisplay (Android 14+) ---
            val mpm = getSystemService(MediaProjectionManager::class.java)
            val p = mpm.getMediaProjection(code, data)
            val cb = object : MediaProjection.Callback() {
                override fun onStop() {
                    // Fires when the user, the system or ANOTHER APP (e.g. Meet) ends our projection.
                    Log.w(TAG, "MediaProjection.onStop() at ${(System.nanoTime() / 1000 - baseUs) / 1_000_000}s")
                    stopRecording("MediaProjection stopped (user/system/another app)")
                }
            }
            p.registerCallback(cb, Handler(Looper.getMainLooper()))
            projection = p
            projectionCallback = cb
            virtualDisplay = p.createVirtualDisplay(
                "PolyRecProto", w, h, dpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, inputSurface, null, null
            )

            running = true
            videoThread = thread(name = "video-drain") { drain(vEnc, VIDEO, untilEos = true) }
            audioThread = thread(name = "audio-pump") { audioLoop() }
            RecState.set("RECORDING → Movies/PolyRec (${w}x$h, ${vEnc.name})")
        } catch (t: Throwable) {
            Log.e(TAG, "Start failed", t)
            stopRecording("start failed: ${t.message}")
        }
    }

    private fun openOutput() {
        val name = "PolyRecProto_" +
            SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date()) + ".mp4"
        val values = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, name)
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            put(MediaStore.Video.Media.RELATIVE_PATH, Environment.DIRECTORY_MOVIES + "/PolyRec")
            put(MediaStore.Video.Media.IS_PENDING, 1)
        }
        val uri = contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
            ?: error("MediaStore insert failed")
        outputUri = uri
        pfd = contentResolver.openFileDescriptor(uri, "rw") ?: error("openFileDescriptor failed")
    }

    // ------------------------------------------------------------ encoding

    private fun audioLoop() {
        val rec = audioRecord ?: return
        val enc = audioEncoder ?: return
        try {
            rec.startRecording()
            var totalSamples = 0L
            var startUs = -1L
            var eosQueued = false
            while (!eosQueued) {
                val idx = enc.dequeueInputBuffer(10_000)
                if (idx >= 0) {
                    val buf = enc.getInputBuffer(idx)!!
                    buf.clear()
                    val nowUs = System.nanoTime() / 1000
                    if (running) {
                        val n = rec.read(buf, minOf(buf.remaining(), 4096))
                        if (n > 0) {
                            if (startUs < 0) startUs = nowUs
                            // PTS derived from sample count -> gapless audio clock.
                            val pts = startUs + totalSamples * 1_000_000L / SAMPLE_RATE
                            totalSamples += n / 2
                            enc.queueInputBuffer(idx, 0, n, pts, 0)
                        } else if (n < 0) {
                            Log.e(TAG, "AudioRecord.read error $n")
                            enc.queueInputBuffer(idx, 0, 0, nowUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            eosQueued = true
                        } else {
                            enc.queueInputBuffer(idx, 0, 0, nowUs, 0)
                        }
                    } else {
                        enc.queueInputBuffer(idx, 0, 0, nowUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                        eosQueued = true
                    }
                }
                drain(enc, AUDIO, untilEos = false)
            }
            drain(enc, AUDIO, untilEos = true)
        } catch (t: Throwable) {
            Log.e(TAG, "Audio loop failed", t)
        } finally {
            runCatching { rec.stop() }
        }
    }

    /** Pulls encoded buffers and forwards them to the muxer. Returns on EOS (or when idle if !untilEos). */
    private fun drain(codec: MediaCodec, kind: Int, untilEos: Boolean) {
        val info = MediaCodec.BufferInfo()
        while (true) {
            val i = try {
                codec.dequeueOutputBuffer(info, if (untilEos) 10_000 else 0)
            } catch (e: IllegalStateException) {
                return
            }
            when {
                i == MediaCodec.INFO_TRY_AGAIN_LATER -> if (!untilEos) return
                i == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> onFormatChanged(codec, kind)
                i >= 0 -> {
                    val buf = codec.getOutputBuffer(i)
                    val isConfig = info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0
                    if (buf != null && info.size > 0 && !isConfig) writeSample(kind, buf, info)
                    codec.releaseOutputBuffer(i, false)
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) return
                }
            }
        }
    }

    private fun onFormatChanged(codec: MediaCodec, kind: Int) {
        synchronized(muxLock) {
            val m = muxer ?: return
            trackIndex[kind] = m.addTrack(codec.outputFormat)
            if (trackIndex[VIDEO] >= 0 && trackIndex[AUDIO] >= 0) {
                m.start() // muxer starts only once both tracks are known
                muxReady.countDown()
            }
        }
    }

    private fun writeSample(kind: Int, buf: ByteBuffer, info: MediaCodec.BufferInfo) {
        // Wait (bounded) until the other track has registered so no early keyframe is lost.
        if (muxReady.count > 0 && !muxReady.await(2, TimeUnit.SECONDS)) return
        synchronized(muxLock) {
            val m = muxer ?: return
            var pts = info.presentationTimeUs - baseUs
            if (pts < 0) pts = 0
            if (pts <= lastPtsUs[kind]) pts = lastPtsUs[kind] + 1 // muxer needs increasing PTS per track
            lastPtsUs[kind] = pts
            info.presentationTimeUs = pts
            buf.position(info.offset)
            buf.limit(info.offset + info.size)
            m.writeSampleData(trackIndex[kind], buf, info)
            if (kind == VIDEO) videoSamples.incrementAndGet() else audioSamples.incrementAndGet()
        }
    }

    // ---------------------------------------------------------------- stop

    /** Idempotent. [note] is a reason when the stop was not requested by the user. */
    private fun stopRecording(note: String?) {
        if (!stopping.compareAndSet(false, true)) return
        RecState.set("Finalizing…" + (note?.let { " ($it)" } ?: ""))
        running = false
        thread(name = "finalize") {
            runCatching { videoEncoder?.signalEndOfInputStream() }
            runCatching { audioThread?.join(3000) }
            runCatching { videoThread?.join(3000) }
            runCatching { virtualDisplay?.release() }
            runCatching { videoEncoder?.stop() }
            runCatching { videoEncoder?.release() }
            runCatching { audioEncoder?.stop() }
            runCatching { audioEncoder?.release() }
            runCatching { audioRecord?.release() }

            var ok = muxReady.count == 0L
            if (ok) {
                try {
                    muxer?.stop()
                } catch (e: Exception) {
                    Log.e(TAG, "muxer.stop failed", e)
                    ok = false
                }
            }
            runCatching { muxer?.release() }
            runCatching { pfd?.close() }

            outputUri?.let { uri ->
                if (ok) {
                    val v = ContentValues().apply { put(MediaStore.Video.Media.IS_PENDING, 0) }
                    contentResolver.update(uri, v, null, null)
                } else {
                    contentResolver.delete(uri, null, null)
                }
            }

            projectionCallback?.let { runCatching { projection?.unregisterCallback(it) } }
            runCatching { projection?.stop() }

            val summary = "video=${videoSamples.get()} audio=${audioSamples.get()} samples"
            Log.i(TAG, "Finished ok=$ok $summary note=$note")
            RecState.set(
                (if (ok) "SAVED in Movies/PolyRec ($summary)" else "FAILED – no usable file") +
                    (note?.let { " – $it" } ?: "")
            )
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    // -------------------------------------------------------- notification

    private fun createChannel() {
        val ch = NotificationChannel(CHANNEL_ID, "Recording", NotificationManager.IMPORTANCE_LOW)
        getSystemService(NotificationManager::class.java).createNotificationChannel(ch)
    }

    private fun buildNotification(): Notification {
        val stop = PendingIntent.getService(
            this, 0,
            Intent(this, RecorderService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.presence_video_online)
            .setContentTitle("PolyRec prototype is recording")
            .setOngoing(true)
            .addAction(0, "Stop", stop)
            .build()
    }
}
