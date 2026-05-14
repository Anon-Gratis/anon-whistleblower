package gratis.anon.whistle

import android.os.Bundle
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity

/**
 * Full-screen unlock gate. Shown by [MainActivity] whenever the user has a
 * PIN configured and [AppLock.isLocked] is true. Can't be dismissed by the
 * back button — moveTaskToBack pushes the app to background instead of
 * bypassing the unlock.
 *
 * Includes a panic-wipe link at the bottom: tap it under coercion and
 * everything goes — drafts, attachments, voice notes, and the PIN config
 * itself. The app then looks like a fresh install on next launch.
 */
class LockActivity : AppCompatActivity() {

    private lateinit var pinField: EditText
    private lateinit var unlockBtn: Button
    private lateinit var biometricBtn: Button
    private lateinit var errorText: TextView
    private lateinit var panicWipeLink: TextView
    private lateinit var pinStore: PinStore

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.setFlags(WindowManager.LayoutParams.FLAG_SECURE, WindowManager.LayoutParams.FLAG_SECURE)
        setContentView(R.layout.activity_lock)

        pinStore = PinStore(applicationContext)

        pinField = findViewById(R.id.pinField)
        unlockBtn = findViewById(R.id.unlockBtn)
        biometricBtn = findViewById(R.id.biometricBtn)
        errorText = findViewById(R.id.errorText)
        panicWipeLink = findViewById(R.id.panicWipeLink)

        unlockBtn.setOnClickListener { attemptPinUnlock() }
        pinField.setOnEditorActionListener { _, _, _ -> attemptPinUnlock(); true }
        panicWipeLink.setOnClickListener { confirmPanicWipe() }

        if (pinStore.isBiometricEnabled() && BiometricHelper.isAvailable(applicationContext)) {
            biometricBtn.visibility = View.VISIBLE
            biometricBtn.setOnClickListener { promptBiometric() }
            // Auto-prompt so the user doesn't have to tap.
            biometricBtn.post { promptBiometric() }
        }
    }

    @Suppress("OVERRIDE_DEPRECATION")
    override fun onBackPressed() {
        // Don't let the user dismiss the lock screen.
        moveTaskToBack(true)
    }

    private fun attemptPinUnlock() {
        val pin = pinField.text.toString().toCharArray()
        if (pin.isEmpty()) return
        val ok = pinStore.verifyPin(pin)
        pin.fill('0')
        pinField.text.clear()
        if (ok) {
            unlock()
        } else {
            errorText.text = getString(R.string.lock_error_incorrect)
            errorText.visibility = View.VISIBLE
        }
    }

    private fun promptBiometric() {
        BiometricHelper.prompt(
            this,
            title = getString(R.string.lock_biometric_title),
            subtitle = getString(R.string.lock_biometric_subtitle),
            onSuccess = { unlock() },
            onFail = { _, _ ->
                // Either user cancelled or biometric failed; PIN path is still
                // available below. The prompt already communicated the failure
                // — no extra UI shouting needed.
            },
        )
    }

    /**
     * Coercion-resistant wipe: clears drafts, attachment cache, voice notes,
     * AND the PIN itself. Next launch boots straight into the form with no
     * "this used to have a PIN" residue.
     */
    private fun confirmPanicWipe() {
        AlertDialog.Builder(this)
            .setTitle(R.string.lock_panic_title)
            .setMessage(R.string.lock_panic_message)
            .setPositiveButton(R.string.lock_panic_confirm) { _, _ ->
                Wipe.nuke(applicationContext, clearPin = true)
                // markUnlocked() is already called inside Wipe.nuke when
                // clearPin=true. Finish to let MainActivity resume.
                finish()
            }
            .setNegativeButton(R.string.lock_panic_cancel, null)
            .show()
    }

    private fun unlock() {
        AppLock.markUnlocked()
        // Just finish — MainActivity (already in the back stack with content
        // inflated) will resume underneath and see AppLock.isLocked()==false.
        finish()
    }
}
