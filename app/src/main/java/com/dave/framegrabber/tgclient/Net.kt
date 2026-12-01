package com.dave.framegrabber.tgclient

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import org.drinkless.tdlib.TdApi

/**
 * Is there internet, and is it Wi-Fi? For «заливать видео только по Wi-Fi» and for waiting for the
 * network instead of failing. Also tells Telegram (TDLib) about every change, so it reconnects at
 * once when the internet comes back.
 */
object Net {
    @Volatile var online = true; private set
    @Volatile var wifi = false; private set
    /** While a video waits for Wi-Fi on mobile internet, Telegram is told «no network» (pauses the upload). */
    @Volatile var heldOff = false; private set

    private const val PREFS = "publish"
    fun wifiOnly(ctx: Context) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean("wifiOnly", false)
    fun setWifiOnly(ctx: Context, on: Boolean) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean("wifiOnly", on).apply()

    private var cm: ConnectivityManager? = null

    fun install(ctx: Context) {
        val cm = ctx.getSystemService(ConnectivityManager::class.java) ?: return
        this.cm = cm
        read(cm, cm.activeNetwork)
        runCatching {
            cm.registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(n: Network) { read(cm, n); tellTelegram() }
                override fun onCapabilitiesChanged(n: Network, c: NetworkCapabilities) { val w = wifi; val o = online; set(c); if (w != wifi || o != online) tellTelegram() }
                // switching Wi-Fi ↔ mobile also «loses» the old one: ask what is there now
                override fun onLost(n: Network) { read(cm, cm.activeNetwork); tellTelegram() }
            })
        }
    }

    private fun read(cm: ConnectivityManager, n: Network?) {
        val c = n?.let { runCatching { cm.getNetworkCapabilities(it) }.getOrNull() }
        if (c == null) { online = false; wifi = false } else set(c)
    }

    private fun set(c: NetworkCapabilities) {
        online = c.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        wifi = c.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) || c.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
    }

    private fun type(): TdApi.NetworkType = when {
        heldOff || !online -> TdApi.NetworkTypeNone()
        wifi -> TdApi.NetworkTypeWiFi()
        else -> TdApi.NetworkTypeMobile()
    }

    /** Telegram reopens its connections on the new network right away. */
    fun tellTelegram() {
        if (Tg.state != Tg.State.READY) return
        Thread { runCatching { Tg.call(TdApi.SetNetworkType(type()), 10) } }.start()
    }

    /** Pause (true) / resume (false) Telegram's network while a video waits for Wi-Fi. */
    fun holdOff(on: Boolean) {
        if (heldOff == on) return
        heldOff = on
        runCatching { Tg.call(TdApi.SetNetworkType(type()), 10) }
    }

    /** Asked live (not only from the callbacks, which can come in a confusing order). */
    fun ok(needWifi: Boolean): Boolean {
        cm?.let { c -> runCatching { read(c, c.activeNetwork) } }
        return online && (!needWifi || wifi)
    }
}
