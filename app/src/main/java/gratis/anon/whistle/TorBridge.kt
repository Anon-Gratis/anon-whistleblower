package gratis.anon.whistle

import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.ServiceConnection
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Log
import androidx.core.content.ContextCompat

/**
 * Owns the embedded Tor lifecycle and surfaces its bootstrap state.
 *
 * Underlying library: Guardian Project's tor-android (same one Anon XMPP /
 * Anon Mail / Anon Mumble use). It broadcasts the same
 *   org.torproject.android.intent.action.STATUS
 * actions Orbot does, so apps treat embedded Tor and Orbot uniformly.
 *
 * Why bindService instead of startForegroundService:
 *   The 5-second startForeground deadline on Android 14+ is uncatchable
 *   and crashes the app silently ~5-7s after launch on slow bootstraps.
 *   Binding keeps the service alive via JVM ref-counting; the AAR's manifest
 *   already declares the service so we don't need to.
 */
object TorBridge {

    const val ACTION_STATUS = "org.torproject.android.intent.action.STATUS"
    const val EXTRA_STATUS = "org.torproject.android.intent.extra.STATUS"

    const val STATUS_ON = "ON"
    const val STATUS_OFF = "OFF"
    const val STATUS_STARTING = "STARTING"
    const val STATUS_STOPPING = "STOPPING"

    /**
     * SOCKS5 host:port the embedded Tor binds to.
     *
     * Per-app port to avoid collisions when multiple Anon-Tor apps run on the
     * same device — they all embed info.guardianproject:tor-android which
     * defaults to 9050, so whichever app launches first wins the port and the
     * rest fail silently with EADDRINUSE (tor binary exits, never broadcasts
     * STATUS_ON, the host app blocks forever waiting on a circuit).
     *
     * Assignments (keep in sync with the other Anon-Tor apps):
     *   Anon XMPP        → 9050   (legacy default, unchanged)
     *   Anon Mail        → 9150
     *   Anon Mumble      → 9250
     *   Anon WhistleBlower → 9450   (this app)
     *   Anon Social      → 9550
     */
    const val SOCKS_HOST = "127.0.0.1"
    const val SOCKS_PORT = 9450

    @Volatile var status: String = "UNKNOWN"
        private set

    val isReady: Boolean get() = status == STATUS_ON

    private var connection: ServiceConnection? = null
    private var globalReceiver: BroadcastReceiver? = null
    private val listeners = mutableListOf<(String) -> Unit>()

    fun start(context: Context) {
        if (connection != null) return
        // Pre-write the user torrc with our per-app SOCKSPort BEFORE bindService.
        // tor-android's setDefaultProxyPorts() hardcodes "SOCKSPort 9050" (or
        // "auto" when 9050 is taken) into torrc-defaults and does NOT honor
        // TorService.socksPort — that field is a read-back populated by
        // getSocksPort(), not a config knob. Tor parses torrc AFTER
        // torrc-defaults and SOCKSPort directives are additive, so writing
        // "SOCKSPort 9450" to torrc opens our per-app port alongside whatever
        // the defaults gave us. (Diagnosed 2026-05-17 on Anon Social.)
        writeUserTorrc(context.applicationContext)
        // Set the static field too so anything that calls getSocksPort()
        // reads back our port rather than 0.
        org.torproject.jni.TorService.socksPort = SOCKS_PORT
        installStatusReceiver(context.applicationContext)
        // Defer the bind 2s so we don't race the activity's own startup work.
        Handler(Looper.getMainLooper()).postDelayed({
            try {
                val conn = object : ServiceConnection {
                    override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
                        Log.d(AnonWhistleApp.TAG, "embedded Tor bound: $name (SOCKS $SOCKS_PORT)")
                    }
                    override fun onServiceDisconnected(name: ComponentName?) {
                        Log.w(AnonWhistleApp.TAG, "embedded Tor disconnected: $name")
                    }
                }
                connection = conn
                val intent = Intent(context, org.torproject.jni.TorService::class.java)
                val ok = context.applicationContext.bindService(
                    intent, conn, Context.BIND_AUTO_CREATE
                )
                Log.d(AnonWhistleApp.TAG, "embedded Tor bindService -> $ok (SOCKS $SOCKS_PORT)")
            } catch (t: Throwable) {
                Log.e(AnonWhistleApp.TAG, "could not bind embedded Tor", t)
            }
        }, 2000L)
    }

    private fun writeUserTorrc(ctx: Context) {
        try {
            val torrc = org.torproject.jni.TorService.getTorrc(ctx)
            torrc.parentFile?.mkdirs()
            torrc.writeText("SOCKSPort $SOCKS_PORT\n")
            Log.d(AnonWhistleApp.TAG, "wrote user torrc → $torrc with SOCKSPort $SOCKS_PORT")
        } catch (t: Throwable) {
            Log.e(AnonWhistleApp.TAG, "failed to write user torrc", t)
        }
    }

    private fun installStatusReceiver(ctx: Context) {
        if (globalReceiver != null) return
        val r = object : BroadcastReceiver() {
            override fun onReceive(c: Context?, intent: Intent?) {
                val s = intent?.getStringExtra(EXTRA_STATUS) ?: return
                status = s
                synchronized(listeners) { listeners.toList() }.forEach { it(s) }
            }
        }
        globalReceiver = r
        ContextCompat.registerReceiver(
            ctx, r, IntentFilter(ACTION_STATUS), ContextCompat.RECEIVER_EXPORTED
        )
    }

    /** Subscribe; receives current status immediately + on every change. */
    fun observe(listener: (String) -> Unit): () -> Unit {
        synchronized(listeners) { listeners.add(listener) }
        listener(status)
        return { synchronized(listeners) { listeners.remove(listener) } }
    }
}
