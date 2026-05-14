package gratis.anon.whistle

import android.app.Activity
import android.app.Application
import android.os.Bundle
import android.util.Log
import android.view.WindowManager
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner

class AnonWhistleApp : Application() {

    override fun onCreate() {
        super.onCreate()
        TorBridge.start(this)

        // App-lock wiring (matches Anon PGP 0.3.6 / Anon Mail 0.8.5):
        //   - If a PIN is configured, the very first activity must route to LockActivity.
        //   - Background → foreground transitions check the grace period and re-lock
        //     past it.
        //   - FLAG_SECURE is applied to every activity at creation time, regardless of
        //     lock state, so Recent Apps + screenshots are always denied.
        if (PinStore(this).hasPin()) AppLock.lockOnProcessStart()

        ProcessLifecycleOwner.get().lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onStop(owner: LifecycleOwner) {
                AppLock.onAppBackgrounded()
            }
            override fun onStart(owner: LifecycleOwner) {
                AppLock.onAppForegrounded(PinStore(this@AnonWhistleApp).hasPin())
            }
        })

        registerActivityLifecycleCallbacks(object : ActivityLifecycleCallbacks {
            override fun onActivityCreated(a: Activity, b: Bundle?) {
                a.window.setFlags(
                    WindowManager.LayoutParams.FLAG_SECURE,
                    WindowManager.LayoutParams.FLAG_SECURE,
                )
            }
            override fun onActivityStarted(a: Activity) {}
            override fun onActivityResumed(a: Activity) {}
            override fun onActivityPaused(a: Activity) {}
            override fun onActivityStopped(a: Activity) {}
            override fun onActivitySaveInstanceState(a: Activity, o: Bundle) {}
            override fun onActivityDestroyed(a: Activity) {}
        })

        Log.d(TAG, "AnonWhistleBlower app onCreate complete")
    }

    companion object {
        const val TAG = "AnonWhistle"
    }
}
