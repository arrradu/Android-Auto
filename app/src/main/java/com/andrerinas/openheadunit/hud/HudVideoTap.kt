package com.andrerinas.openheadunit.hud

import android.content.Context
import android.media.MediaCodec
import android.media.MediaFormat
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.view.Surface
import com.andrerinas.openheadunit.App
import com.andrerinas.openheadunit.aap.protocol.messages.VideoFocusEvent
import com.andrerinas.openheadunit.connection.CommManager
import com.andrerinas.openheadunit.decoder.video.VideoDecoder
import com.andrerinas.openheadunit.utils.AppLog
import java.util.concurrent.atomic.AtomicInteger

/**
 * A second way out for the phone's picture, for a head-up display.
 *
 * The projection activity shows the stream in its own window, and when that window is covered the
 * picture, and normally the stream, stop. A head-up display has to keep showing the route whatever
 * is on the main screen. So while a consumer is attached, every complete access unit is also handed
 * here and decoded a second time, by a decoder of its own, straight into the consumer's surface.
 * Nothing here depends on the activity or on the main decoder.
 *
 * Idle, this costs one volatile read per access unit.
 */
object HudVideoTap {

    interface Listener {
        fun onState(connected: Boolean, width: Int, height: Int, rendering: Boolean, mime: String)
    }

    /** Whether a consumer is attached. While true, a covered projection must keep video focus. */
    @Volatile
    var active = false
        private set

    private const val TAG = "HudVideoTap"
    private const val MAX_PENDING = 40
    private const val MAX_INPUT_BYTES = 4 * 1024 * 1024
    private const val FOCUS_GAP_MS = 400L

    private val lock = Any()
    private var thread: HandlerThread? = null
    private var handler: Handler? = null
    private var appContext: Context? = null
    private var surface: Surface? = null
    private var listener: Listener? = null

    // Everything below is touched only on the tap thread.
    private var codec: MediaCodec? = null
    private var mime = ""
    private var waitingForKeyframe = true
    private var cachedConfig: ByteArray? = null
    private var width = 0
    private var height = 0
    private var rendered = 0L
    private var keyframeAttempts = 0
    private val info = MediaCodec.BufferInfo()

    private val pending = AtomicInteger(0)
    @Volatile private var overflowed = false

    /** The consumer's surface replaces any earlier one. False when this Android cannot do it. */
    fun attach(context: Context, target: Surface, l: Listener): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return false
        detach()
        synchronized(lock) {
            appContext = context.applicationContext
            surface = target
            listener = l
            val t = HandlerThread("hud-video-tap").also { it.start() }
            thread = t
            handler = Handler(t.looper)
            active = true
        }
        AppLog.i("$TAG: a consumer attached")
        handler?.post {
            waitingForKeyframe = true
            keyframeAttempts = 0
            rendered = 0
            notifyState()
        }
        handler?.postDelayed(keyframeTick, 300)
        return true
    }

    fun detach() {
        val h: Handler?
        val t: HandlerThread?
        val s: Surface?
        synchronized(lock) {
            if (!active && thread == null) return
            active = false
            h = handler
            t = thread
            s = surface
            handler = null
            thread = null
            surface = null
            listener = null
        }
        AppLog.i("$TAG: the consumer detached")
        h?.removeCallbacksAndMessages(null)
        h?.post {
            releaseCodec()
            cachedConfig = null
            try {
                s?.release()
            } catch (ignored: Throwable) {
            }
        }
        t?.quitSafely()
    }

    /** Called on the video thread with one whole access unit. Must not block. */
    fun onAccessUnit(buffer: ByteArray, offset: Int, size: Int, codecType: VideoDecoder.CodecType) {
        if (!active) return
        val h = handler ?: return
        if (pending.get() >= MAX_PENDING) {
            // The display's decoder fell behind. Dropping a frame from the middle would smear the
            // picture until the next keyframe, so drop everything up to one instead.
            overflowed = true
            return
        }
        val copy = buffer.copyOfRange(offset, offset + size)
        val type = codecType.mimeType
        pending.incrementAndGet()
        h.post {
            pending.decrementAndGet()
            feed(copy, type)
        }
    }

    /** The session ended; whatever comes next starts from a keyframe. */
    fun onSessionReset() {
        if (!active) return
        handler?.post {
            releaseCodec()
            cachedConfig = null
            waitingForKeyframe = true
            keyframeAttempts = 0
            notifyState()
        }
    }

    // ------------------------------------------------------------------ tap thread

    private fun feed(unit: ByteArray, type: String) {
        if (!active) return
        try {
            val hevc = type == "video/hevc"
            val scan = scan(unit, hevc)
            if (scan and HAS_PARAMS != 0 && scan and HAS_KEY == 0) cachedConfig = unit

            if (overflowed) {
                overflowed = false
                AppLog.w("$TAG: fell behind, restarting at the next keyframe")
                releaseCodec()
                waitingForKeyframe = true
            }
            if (codec != null && type != mime) {
                releaseCodec()
                waitingForKeyframe = true
            }

            if (waitingForKeyframe || codec == null) {
                if (scan and HAS_KEY == 0) return
                if (!startCodec(type)) return
                if (scan and HAS_PARAMS == 0) cachedConfig?.let { queue(it, MediaCodec.BUFFER_FLAG_CODEC_CONFIG) }
                waitingForKeyframe = false
                keyframeAttempts = 0
            }
            queue(unit, 0)
            drain()
            handler?.removeCallbacks(drainLater)
            handler?.postDelayed(drainLater, 15)
        } catch (t: Throwable) {
            AppLog.w("$TAG: decoder failed (${t.javaClass.simpleName}: ${t.message}), waiting for a keyframe")
            releaseCodec()
            waitingForKeyframe = true
            handler?.removeCallbacks(keyframeTick)
            handler?.postDelayed(keyframeTick, 1000)
        }
    }

    /** Frames still inside the decoder when the phone stops sending, as it does on a still map. */
    private val drainLater = object : Runnable {
        private var rounds = 0
        override fun run() {
            if (!active || codec == null) return
            try {
                val before = rendered
                drain()
                rounds = if (rendered != before) 0 else rounds + 1
                if (rounds < 4) handler?.postDelayed(this, 25) else rounds = 0
            } catch (t: Throwable) {
                rounds = 0
            }
        }
    }

    private fun startCodec(type: String): Boolean {
        releaseCodec()
        val target = surface
        if (target == null || !target.isValid) {
            AppLog.w("$TAG: the consumer's surface is gone")
            return false
        }
        val main = appContext?.let { App.provide(it).videoDecoder }
        val w = main?.videoWidth?.takeIf { it > 0 } ?: 1920
        val h = main?.videoHeight?.takeIf { it > 0 } ?: 1080
        val format = MediaFormat.createVideoFormat(type, w, h)
        format.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, MAX_INPUT_BYTES)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) format.setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
        val created = MediaCodec.createDecoderByType(type)
        created.configure(format, target, null, 0)
        created.start()
        codec = created
        mime = type
        AppLog.i("$TAG: second decoder started (${created.name}, $type, ${w}x$h)")
        return true
    }

    private fun queue(unit: ByteArray, flags: Int) {
        val c = codec ?: return
        var index = -1
        var tries = 0
        while (index < 0 && tries < 25) {
            index = c.dequeueInputBuffer(20_000)
            if (index < 0) drain()
            tries++
        }
        if (index < 0) throw IllegalStateException("no input buffer in half a second")
        val input = c.getInputBuffer(index) ?: throw IllegalStateException("input buffer $index is null")
        if (input.capacity() < unit.size) {
            c.queueInputBuffer(index, 0, 0, System.nanoTime() / 1000, 0)
            throw IllegalStateException("access unit of ${unit.size} bytes does not fit")
        }
        input.clear()
        input.put(unit)
        c.queueInputBuffer(index, 0, unit.size, System.nanoTime() / 1000, flags)
    }

    private fun drain() {
        val c = codec ?: return
        while (true) {
            val index = c.dequeueOutputBuffer(info, 0)
            if (index >= 0) {
                c.releaseOutputBuffer(index, true)
                rendered++
                if (rendered == 1L) notifyState()
            } else if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                val f = c.outputFormat
                var w = f.getInteger(MediaFormat.KEY_WIDTH)
                var h = f.getInteger(MediaFormat.KEY_HEIGHT)
                if (f.containsKey("crop-right") && f.containsKey("crop-left")) {
                    w = f.getInteger("crop-right") - f.getInteger("crop-left") + 1
                }
                if (f.containsKey("crop-bottom") && f.containsKey("crop-top")) {
                    h = f.getInteger("crop-bottom") - f.getInteger("crop-top") + 1
                }
                if (w != width || h != height) {
                    width = w
                    height = h
                    AppLog.i("$TAG: picture is ${w}x$h")
                    notifyState()
                }
            } else if (index == MediaCodec.INFO_TRY_AGAIN_LATER) {
                return
            }
        }
    }

    private fun releaseCodec() {
        val c = codec ?: return
        codec = null
        rendered = 0
        try {
            c.stop()
        } catch (ignored: Throwable) {
        }
        try {
            c.release()
        } catch (ignored: Throwable) {
        }
    }

    private fun notifyState() {
        val l = listener ?: return
        val connected = try {
            appContext?.let { App.provide(it).commManager.isConnected } ?: false
        } catch (t: Throwable) {
            false
        }
        try {
            l.onState(connected, width, height, rendered > 0, mime)
        } catch (t: Throwable) {
            AppLog.w("$TAG: the consumer did not take a state update: ${t.message}")
        }
    }

    /**
     * Asks the phone for a keyframe while the display has no picture.
     *
     * Android Auto sends one on its own only about once a minute and has no request for it; giving
     * video focus up and taking it back is what makes the phone start the stream afresh. Where a
     * cycle cannot be started (no video service yet, or one already under way), a plain gain is
     * sent, which also brings the stream back if the phone had been told to stop.
     */
    private val keyframeTick = object : Runnable {
        override fun run() {
            if (!active) return
            val h = handler ?: return
            if (waitingForKeyframe) {
                val cm = appContext?.let { App.provide(it).commManager }
                if (cm != null && cm.connectionState.value is CommManager.ConnectionState.TransportStarted &&
                    !cm.isProjectionVideoFocusSuppressed
                ) {
                    keyframeAttempts++
                    val cycle = cm.releaseVideoFocusForKeyframe()
                    if (cycle != null) {
                        AppLog.i("$TAG: no picture yet, cycling video focus for a keyframe (attempt $keyframeAttempts)")
                        h.postDelayed({ cm.retakeVideoFocusForKeyframe(cycle) }, FOCUS_GAP_MS)
                    } else {
                        AppLog.i("$TAG: no picture yet, asking for video focus (attempt $keyframeAttempts)")
                        cm.send(VideoFocusEvent(gain = true, unsolicited = true))
                    }
                }
            }
            h.postDelayed(this, if (keyframeAttempts < 3) 4000L else 20000L)
        }
    }

    // ------------------------------------------------------------------ stream reading

    private const val HAS_PARAMS = 1
    private const val HAS_KEY = 2

    /** Which kinds of NAL unit an Annex B access unit holds: parameter sets, a keyframe, both. */
    internal fun scan(unit: ByteArray, hevc: Boolean): Int {
        var found = 0
        var i = 0
        val end = unit.size - 3
        while (i < end) {
            if (unit[i].toInt() == 0 && unit[i + 1].toInt() == 0 && unit[i + 2].toInt() == 1) {
                val header = unit[i + 3].toInt() and 0xFF
                if (hevc) {
                    val type = (header shr 1) and 0x3F
                    if (type in 32..34) found = found or HAS_PARAMS
                    if (type in 16..23) found = found or HAS_KEY
                } else {
                    val type = header and 0x1F
                    if (type == 7 || type == 8) found = found or HAS_PARAMS
                    if (type == 5) found = found or HAS_KEY
                }
                if (found == HAS_PARAMS or HAS_KEY) return found
                i += 4
            } else {
                i++
            }
        }
        return found
    }
}
