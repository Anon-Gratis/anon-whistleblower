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
        // Override the AAR's default 9050 BEFORE the service starts. TorService
        // reads its socksPort static field when generating torrc, so this must
        // happen pre-bindService. See SOCKS_PORT KDoc for the cross-app plan.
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
