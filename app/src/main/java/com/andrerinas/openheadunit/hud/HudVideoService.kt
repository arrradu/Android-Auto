package com.andrerinas.openheadunit.hud

import android.app.Service
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.view.Surface
import com.andrerinas.openheadunit.utils.AppLog

/**
 * Lets one other app, signed with this app's key, receive the phone's picture on a surface of its
 * own. See docs/hud-video.md for the protocol.
 *
 * A Messenger, not AIDL, so the other app needs no file from this project: only the numbers below.
 */
class HudVideoService : Service() {

    companion object {
        const val MSG_ATTACH = 1
        const val MSG_DETACH = 2
        const val MSG_STATE = 100
        const val PROTOCOL = 1
    }

    private var client: Messenger? = null
    private var clientBinder: IBinder? = null
    private val death = IBinder.DeathRecipient { Handler(Looper.getMainLooper()).post { detach() } }

    private val incoming = Messenger(Handler(Looper.getMainLooper()) { msg ->
        when (msg.what) {
            MSG_ATTACH -> attach(msg)
            MSG_DETACH -> detach()
        }
        true
    })

    override fun onBind(intent: Intent?): IBinder = incoming.binder

    override fun onUnbind(intent: Intent?): Boolean {
        detach()
        return false
    }

    override fun onDestroy() {
        detach()
        super.onDestroy()
    }

    private fun attach(msg: Message) {
        val data = msg.data
        data.classLoader = Surface::class.java.classLoader
        @Suppress("DEPRECATION")
        val surface = data.getParcelable<Surface>("surface")
        val reply = msg.replyTo
        if (surface == null || !surface.isValid || reply == null) {
            AppLog.w("HudVideoService: attach without a usable surface or reply address")
            return
        }
        detach()
        client = reply
        clientBinder = reply.binder
        try {
            clientBinder?.linkToDeath(death, 0)
        } catch (t: Throwable) {
            client = null
            clientBinder = null
            return
        }
        val attached = HudVideoTap.attach(this, surface, object : HudVideoTap.Listener {
            override fun onState(connected: Boolean, width: Int, height: Int, rendering: Boolean, mime: String) {
                send(reply, connected, width, height, rendering, mime, supported = true)
            }
        })
        if (!attached) send(reply, false, 0, 0, false, "", supported = false)
    }

    private fun send(to: Messenger, connected: Boolean, width: Int, height: Int, rendering: Boolean,
                     mime: String, supported: Boolean) {
        val m = Message.obtain(null, MSG_STATE, width, height)
        m.data = Bundle().apply {
            putInt("protocol", PROTOCOL)
            putBoolean("supported", supported)
            putBoolean("connected", connected)
            putBoolean("rendering", rendering)
            putInt("width", width)
            putInt("height", height)
            putString("mime", mime)
        }
        try {
            to.send(m)
        } catch (t: Throwable) {
            // The consumer is gone; its death notice does the cleaning up.
        }
    }

    private fun detach() {
        try {
            clientBinder?.unlinkToDeath(death, 0)
        } catch (ignored: Throwable) {
        }
        client = null
        clientBinder = null
        HudVideoTap.detach()
    }
}
