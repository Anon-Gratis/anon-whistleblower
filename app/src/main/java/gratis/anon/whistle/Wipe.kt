package gratis.anon.whistle

import android.content.Context
import java.io.File

/**
 * Shared panic-wipe logic, callable from both [MainActivity] (the visible
 * "PANIC · WIPE" button) and [LockActivity] (the lock-screen "WIPE EVERYTHING"
 * link the user can hit when they're being coerced at the unlock prompt).
 *
 * What gets nuked:
 *   - Drafts (encrypted SharedPreferences `anon_whistle_drafts`)
 *   - Staged file attachments (cacheDir/attachments/)
 *   - Staged voice notes (cacheDir/voicememos/)
 *   - Optionally the PIN itself (lock-screen panic only) so the app looks
 *     like a fresh install — no "this user had a PIN configured" signal.
 *
 * Receipts are NEVER persisted in the first place (display-once dialog), so
 * there's nothing to wipe for them.
 *
 * What is NOT touched:
 *   - The server-side submission, if you already sent one. The portal has it.
 *   - The Keystore master key (we let Android decide when to evict it; the
 *     ciphertext is gone so it's effectively dead either way).
 */
object Wipe {

    /**
     * @param clearPin true when triggered from the lock screen — wipe the
     *                 PIN so the app appears unconfigured on next launch.
     *                 false when triggered from the in-app PANIC button —
     *                 the user has explicitly chosen to keep the lock.
     */
    fun nuke(context: Context, clearPin: Boolean) {
        // Drafts. DraftStore takes a Context so we instantiate ad-hoc.
        runCatching { DraftStore(context).clear() }

        // Cached files. We don't need an AttachmentStore instance — we
        // know the directories. listFiles() copes with non-existence by
        // returning null, so the safe-call chain handles a fresh install.
        runCatching {
            File(context.cacheDir, "attachments").listFiles()?.forEach { runCatching { it.delete() } }
        }
        runCatching {
            File(context.cacheDir, "voicememos").listFiles()?.forEach { runCatching { it.delete() } }
        }

        if (clearPin) {
            runCatching { PinStore(context).clearPin() }
            AppLock.markUnlocked()
        }
    }
}
