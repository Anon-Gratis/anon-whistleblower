package gratis.anon.whistle

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.TextWatcher
import android.text.method.LinkMovementMethod
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.setPadding
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : AppCompatActivity() {

    private lateinit var drafts: DraftStore
    private lateinit var attachments: AttachmentStore
    private lateinit var torStatus: TextView
    private lateinit var draftStatus: TextView
    private lateinit var submitButton: Button
    private lateinit var attachmentsContainer: LinearLayout
    private val fieldViews = HashMap<String, EditText>()
    private var unsubscribeTor: (() -> Unit)? = null

    private val voiceRecorder: VoiceRecorder by lazy { VoiceRecorder(cacheDir) }
    private val mainHandler = Handler(Looper.getMainLooper())
    private var recordDialog: AlertDialog? = null
    private var recordElapsedView: TextView? = null
    private val recordTicker = object : Runnable {
        override fun run() {
            if (voiceRecorder.isRunning) {
                recordElapsedView?.text =
                    getString(R.string.record_elapsed, voiceRecorder.elapsedSeconds())
                mainHandler.postDelayed(this, 500)
            }
        }
    }

    private val micPermission = registerForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        if (granted) startRecording() else toast(getString(R.string.record_permission_denied))
    }

    private val pickAttachments = registerForActivityResult(
        ActivityResultContracts.OpenMultipleDocuments(),
    ) { uris: List<Uri> ->
        if (uris.isEmpty()) return@registerForActivityResult
        // Read takes time (especially for cloud-backed Storage Access Framework
        // documents), and EXIF strip uses disk I/O — move it off the UI thread.
        lifecycleScope.launch {
            var failed = 0
            for (uri in uris) {
                val ok = withContext(Dispatchers.IO) { attachments.ingest(uri) != null }
                if (!ok) failed++
            }
            renderAttachments()
            if (failed > 0) toast(getString(R.string.attachment_ingest_failed))
            refreshSubmitEnabled()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // FLAG_SECURE — same pattern as Anon PGP / Mail / VPN. Blocks screenshots
        // + Recent Apps thumbnail. First-line defense against shoulder surfing.
        window.setFlags(WindowManager.LayoutParams.FLAG_SECURE, WindowManager.LayoutParams.FLAG_SECURE)

        setContentView(R.layout.activity_main)

        drafts = DraftStore(this)
        attachments = AttachmentStore(this)
        torStatus = findViewById(R.id.tor_status)
        draftStatus = findViewById(R.id.draft_status)
        submitButton = findViewById(R.id.btn_submit)
        attachmentsContainer = findViewById(R.id.attachments_list)

        buildForm()
        wireActions()
        observeTor()
        renderAttachments()
        refreshSubmitEnabled()
    }

    override fun onDestroy() {
        unsubscribeTor?.invoke()
        super.onDestroy()
    }

    override fun onResume() {
        super.onResume()
        // Gate ONLY in onResume — not in onCreate. onCreate→onStart→onResume run
        // synchronously on cold start, so onResume catches both cold-start and
        // resume-from-background with a single firing. Gating in onCreate AND
        // onResume would spawn two LockActivities back-to-back (PGP 0.3.5 bug).
        gateOnLock()
    }

    private fun gateOnLock() {
        val pinStore = PinStore(applicationContext)
        if (pinStore.hasPin() && AppLock.isLocked()) {
            startActivity(Intent(this, LockActivity::class.java))
        }
    }

    private fun observeTor() {
        unsubscribeTor = TorBridge.observe { status ->
            runOnUiThread {
                when (status) {
                    TorBridge.STATUS_ON -> {
                        torStatus.text = getString(R.string.tor_status_ready)
                        torStatus.setTextColor(ContextCompat.getColor(this, R.color.anon_green))
                    }
                    TorBridge.STATUS_OFF, TorBridge.STATUS_STOPPING -> {
                        torStatus.text = getString(R.string.tor_status_disconnected)
                        torStatus.setTextColor(ContextCompat.getColor(this, R.color.anon_red))
                    }
                    else -> {
                        torStatus.text = getString(R.string.tor_status_warming)
                        torStatus.setTextColor(ContextCompat.getColor(this, R.color.anon_red))
                    }
                }
                refreshSubmitEnabled()
            }
        }
    }

    private fun buildForm() {
        val container = findViewById<LinearLayout>(R.id.form_container)
        val mono = android.graphics.Typeface.MONOSPACE
        for (f in Questionnaire.FIELDS) {
            val label = TextView(this).apply {
                text = getString(f.labelRes) + if (f.required) "  *" else ""
                setTextColor(ContextCompat.getColor(context, R.color.anon_white))
                typeface = mono
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                letterSpacing = 0.08f
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply { topMargin = dp(14); bottomMargin = dp(4) }
            }
            val input = EditText(this).apply {
                setText(drafts.get(f.key))
                hint = getString(f.hintRes)
                setHintTextColor(ContextCompat.getColor(context, R.color.anon_mid))
                setTextColor(ContextCompat.getColor(context, R.color.anon_white))
                typeface = mono
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                setBackgroundColor(ContextCompat.getColor(context, R.color.anon_dim))
                setPadding(dp(10))
                if (f.multiLine) {
                    setSingleLine(false)
                    setLines(3)
                    inputType = android.text.InputType.TYPE_CLASS_TEXT or
                        android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE or
                        android.text.InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
                } else {
                    setSingleLine(true)
                    inputType = android.text.InputType.TYPE_CLASS_TEXT or
                        android.text.InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
                }
                addTextChangedListener(object : TextWatcher {
                    override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                    override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
                    override fun afterTextChanged(s: Editable?) {
                        drafts.set(f.key, s?.toString() ?: "")
                        refreshSubmitEnabled()
                    }
                })
            }
            fieldViews[f.key] = input
            container.addView(label)
            container.addView(input)
        }
    }

    private fun renderAttachments() {
        attachmentsContainer.removeAllViews()
        val mono = android.graphics.Typeface.MONOSPACE
        for (entry in attachments.snapshot()) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                setBackgroundColor(ContextCompat.getColor(context, R.color.anon_darker))
                setPadding(dp(10))
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply { bottomMargin = dp(6) }
                gravity = Gravity.CENTER_VERTICAL
            }

            val info = TextView(this).apply {
                val size = formatSize(entry.sizeBytes)
                val tag = when {
                    entry.voiceDistorted -> "  · ${getString(R.string.attachment_voice_distorted)}"
                    entry.exifStripped -> "  · ${getString(R.string.attachment_exif_stripped)}"
                    else -> ""
                }
                text = "▸ ${entry.displayName}\n  $size$tag"
                setTextColor(ContextCompat.getColor(context, R.color.anon_white))
                typeface = mono
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }
            row.addView(info)

            val remove = TextView(this).apply {
                text = getString(R.string.attachment_remove)
                setTextColor(ContextCompat.getColor(context, R.color.anon_red))
                typeface = mono
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                setPadding(dp(10), dp(4), dp(4), dp(4))
                isClickable = true
                isFocusable = true
                setOnClickListener {
                    attachments.remove(entry.id)
                    renderAttachments()
                    refreshSubmitEnabled()
                }
            }
            row.addView(remove)

            attachmentsContainer.addView(row)
        }
    }

    private fun wireActions() {
        findViewById<TextView>(R.id.security_link).setOnClickListener {
            startActivity(Intent(this, SecurityActivity::class.java))
        }
        findViewById<Button>(R.id.btn_attach).setOnClickListener {
            // "*/*" + EXTRA_MIME_TYPES gets a single picker that allows any
            // file but biases the UI toward common evidence formats. SAF gives
            // us scoped, per-file URI permission — we never hold a broad
            // READ_EXTERNAL_STORAGE grant.
            pickAttachments.launch(arrayOf("*/*"))
        }
        findViewById<Button>(R.id.btn_record).setOnClickListener { requestRecord() }
        findViewById<Button>(R.id.btn_panic).setOnClickListener { confirmPanic() }
        submitButton.setOnClickListener { confirmSubmit() }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (drafts.hasContent() || attachments.snapshot().isNotEmpty()) {
                    AlertDialog.Builder(this@MainActivity)
                        .setTitle("Leave with unsent draft?")
                        .setMessage("Your draft is saved encrypted on this device. Attached files are kept in the app's private cache. Both will still be here when you reopen the app. If this device is at risk of seizure, use PANIC to wipe instead.")
                        .setPositiveButton("Leave") { _, _ ->
                            isEnabled = false
                            this@MainActivity.onBackPressedDispatcher.onBackPressed()
                        }
                        .setNegativeButton("Stay") { d, _ -> d.dismiss() }
                        .show()
                } else {
                    isEnabled = false
                    this@MainActivity.onBackPressedDispatcher.onBackPressed()
                }
            }
        })
    }

    private fun requestRecord() {
        if (voiceRecorder.isRunning) return  // dialog already open and capturing
        val granted = ContextCompat.checkSelfPermission(
            this, Manifest.permission.RECORD_AUDIO,
        ) == PackageManager.PERMISSION_GRANTED
        if (granted) {
            startRecording()
        } else if (shouldShowRequestPermissionRationale(Manifest.permission.RECORD_AUDIO)) {
            AlertDialog.Builder(this)
                .setTitle(R.string.record_dialog_title)
                .setMessage(R.string.record_permission_required)
                .setPositiveButton(android.R.string.ok) { _, _ ->
                    micPermission.launch(Manifest.permission.RECORD_AUDIO)
                }
                .setNegativeButton(android.R.string.cancel, null)
                .show()
        } else {
            micPermission.launch(Manifest.permission.RECORD_AUDIO)
        }
    }

    private fun startRecording() {
        val elapsed = TextView(this).apply {
            text = getString(R.string.record_elapsed, 0)
            typeface = android.graphics.Typeface.MONOSPACE
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 22f)
            setTextColor(ContextCompat.getColor(this@MainActivity, R.color.anon_red))
            gravity = Gravity.CENTER
            setPadding(dp(8), dp(20), dp(8), dp(20))
        }
        recordElapsedView = elapsed

        val dialog = AlertDialog.Builder(this)
            .setTitle(R.string.record_dialog_title)
            .setMessage(R.string.record_dialog_subtitle)
            .setView(elapsed)
            .setCancelable(false)
            .setPositiveButton(R.string.record_stop, null)
            .setNegativeButton(R.string.record_discard, null)
            .create()
        dialog.show()
        // Wire after show() so taps don't auto-dismiss before our handlers run.
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener { stopRecording(attach = true) }
        dialog.getButton(AlertDialog.BUTTON_NEGATIVE).setOnClickListener { stopRecording(attach = false) }
        recordDialog = dialog

        voiceRecorder.start(object : VoiceRecorder.Listener {
            override fun onTick(seconds: Int) { /* UI ticker reads .elapsedSeconds() */ }
            override fun onFinished(file: java.io.File) {
                runOnUiThread {
                    // The attach/discard branch was decided in stopRecording()
                    // before the worker drained — we just honor the flag here.
                    if (pendingAttachFlag) {
                        attachments.ingestRawFile(
                            file = file,
                            displayName = file.name,
                            mimeType = "audio/wav",
                            voiceDistorted = true,
                        )
                    } else {
                        file.delete()
                    }
                    pendingAttachFlag = false
                    renderAttachments()
                    refreshSubmitEnabled()
                }
            }
            override fun onFailed(reason: String) {
                runOnUiThread {
                    recordDialog?.dismiss()
                    recordDialog = null
                    mainHandler.removeCallbacks(recordTicker)
                    toast(reason)
                }
            }
        })
        mainHandler.post(recordTicker)
    }

    // Set by stopRecording() before voiceRecorder.stop() so the recorder's
    // onFinished callback (which fires on the worker thread joining) knows
    // whether to attach the WAV or delete it.
    @Volatile private var pendingAttachFlag = false

    private fun stopRecording(attach: Boolean) {
        pendingAttachFlag = attach
        mainHandler.removeCallbacks(recordTicker)
        recordDialog?.dismiss()
        recordDialog = null
        // stop() joins the worker (≤1.5s) which then triggers onFinished →
        // ingest-or-delete. Do the stop off the UI thread to keep the
        // join from blocking the main looper if the worker is mid-read.
        lifecycleScope.launch(Dispatchers.IO) { voiceRecorder.stop() }
    }

    override fun onStop() {
        super.onStop()
        // If the activity is going away mid-recording, treat that as a
        // discard — we don't want an orphan WAV recording while the user
        // is in another app.
        if (voiceRecorder.isRunning) stopRecording(attach = false)
    }

    private fun confirmPanic() {
        AlertDialog.Builder(this)
            .setTitle(R.string.dialog_panic_title)
            .setMessage(R.string.dialog_panic_message)
            .setPositiveButton(R.string.dialog_panic_confirm) { _, _ ->
                drafts.clear()
                attachments.wipe()
                fieldViews.values.forEach { it.setText("") }
                renderAttachments()
                refreshSubmitEnabled()
                toast("Wiped.")
            }
            .setNegativeButton(R.string.dialog_panic_cancel, null)
            .show()
    }

    private fun confirmSubmit() {
        if (!TorBridge.isReady) {
            toast(getString(R.string.error_tor_not_ready))
            return
        }
        AlertDialog.Builder(this)
            .setTitle(R.string.dialog_submit_title)
            .setMessage(R.string.dialog_submit_message)
            .setPositiveButton(R.string.dialog_submit_confirm) { _, _ -> runSubmission() }
            .setNegativeButton(R.string.dialog_submit_cancel, null)
            .show()
    }

    /**
     * Pipeline (matches GlobaLeaksClient KDoc):
     *   /api/public → /api/auth/token → PoW(t1) → /api/auth/receiptauth
     *     → PoW(session.token) → upload each attachment → /submission → receipt
     *
     * Runs on Dispatchers.IO; we report progress + final receipt back on the main thread.
     */
    private fun runSubmission() {
        val progress = AlertDialog.Builder(this)
            .setTitle("// SUBMITTING…")
            .setMessage(getString(R.string.submitting_pow1))
            .setCancelable(false)
            .create()
        progress.show()

        val updateMsg: (String) -> Unit = { msg -> runOnUiThread { progress.setMessage(msg) } }

        lifecycleScope.launch {
            val result = runCatching {
                withContext(Dispatchers.IO) {
                    val client = GlobaLeaksClient(Config.TIP_ONION)
                    val cfg = client.fetchPublicConfig()

                    // Step 1+2: bypass token + PoW
                    updateMsg(getString(R.string.submitting_pow1))
                    val tok1 = client.requestToken()
                    val ans1 = client.solvePow(tok1)

                    // Step 3: trade bypass token for a whistleblower session
                    updateMsg(getString(R.string.submitting_session))
                    val session = client.openSession(tok1, ans1)

                    // Step 4: PoW for the session's nested token
                    val ans2 = client.solvePow(session.token)

                    // Step 5: upload attachments under the session
                    val files = attachments.snapshot()
                    files.forEachIndexed { i, e ->
                        updateMsg(getString(R.string.attachment_uploading, i + 1, files.size))
                        val ok = client.uploadAttachment(
                            session,
                            GlobaLeaksClient.Attachment(e.file, e.displayName, e.mimeType),
                        )
                        require(ok) { "attachment upload failed: ${e.displayName}" }
                    }

                    // Step 6: assemble + post the submission body
                    updateMsg(getString(R.string.submitting_payload))
                    val receipt = GlobaLeaksClient.generateReceipt()
                    val payload = SubmissionBuilder.build(drafts, cfg, receipt)
                    client.submit(session, ans2, payload)
                }
            }
            progress.dismiss()
            result.onSuccess { receipt -> onSubmissionSuccess(receipt) }
                .onFailure { t ->
                    Log.e(AnonWhistleApp.TAG, "submission failed", t)
                    AlertDialog.Builder(this@MainActivity)
                        .setTitle("// SUBMISSION FAILED")
                        .setMessage("${getString(R.string.error_submission_failed)}\n\n${t.javaClass.simpleName}: ${t.message}")
                        .setPositiveButton("OK", null)
                        .show()
                }
        }
    }

    private fun onSubmissionSuccess(receipt: String) {
        // Receipt is displayed ONCE in a non-cancellable dialog. We do not
        // persist it anywhere — the user is required to copy it offline.
        // Once the dialog dismisses, the in-memory string goes out of scope.
        val body = TextView(this).apply {
            text = "${getString(R.string.receipt_body)}\n\n$receipt"
            typeface = android.graphics.Typeface.MONOSPACE
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setTextColor(ContextCompat.getColor(this@MainActivity, R.color.anon_white))
            setPadding(dp(20))
            setTextIsSelectable(true)
            movementMethod = LinkMovementMethod.getInstance()
        }
        AlertDialog.Builder(this)
            .setTitle(R.string.receipt_title)
            .setView(body)
            .setCancelable(false)
            .setPositiveButton("I've saved it") { _, _ ->
                // Clear the draft + cached attachments now that the tip is
                // delivered. Receipt is the user's only handle — we deliberately
                // do not save it locally.
                drafts.clear()
                attachments.wipe()
                fieldViews.values.forEach { it.setText("") }
                renderAttachments()
                refreshSubmitEnabled()
            }
            .show()
    }

    private fun refreshSubmitEnabled() {
        val requiredFilled = Questionnaire.FIELDS
            .filter { it.required }
            .all { drafts.get(it.key).isNotBlank() }
        submitButton.isEnabled = requiredFilled && TorBridge.isReady
    }

    private fun formatSize(bytes: Long): String {
        if (bytes < 1024) return "$bytes B"
        if (bytes < 1024 * 1024) return "${bytes / 1024} KiB"
        return "%.1f MiB".format(bytes / (1024.0 * 1024.0))
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()
    private fun toast(s: String) { Toast.makeText(this, s, Toast.LENGTH_SHORT).show() }
}
