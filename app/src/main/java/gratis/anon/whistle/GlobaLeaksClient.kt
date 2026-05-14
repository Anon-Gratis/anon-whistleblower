package gratis.anon.whistle

import android.util.Base64
import android.util.Log
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import org.bouncycastle.crypto.generators.Argon2BytesGenerator
import org.bouncycastle.crypto.params.Argon2Parameters
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.InetSocketAddress
import java.net.Proxy
import java.security.SecureRandom
import java.util.concurrent.TimeUnit

/**
 * Client for the GlobaLeaks whistleblower submission API.
 *
 * Submission requires a *whistleblower session*, not just a PoW-validated
 * token. The full handshake (verified against this GlobaLeaks build's
 * backend/globaleaks/handlers/auth/{__init__,token,receiptauth}.py
 * and /api/whistleblower/submission decorators) is:
 *
 *   1. POST /api/auth/token             → token1 = { id, salt }
 *   2. Solve Argon2id PoW for token1    → answer1
 *   3. POST /api/auth/receiptauth       → session = { id, role:'whistleblower',
 *      header X-Token: t1.id:a1                       token:{ id, salt } }
 *      body   {"receipt":""}            (empty receipt → initialize_submission_session)
 *   4. Solve Argon2id PoW for session.token → answer2
 *   5. (optional, repeatable) POST /api/whistleblower/submission/attachment
 *      header X-Session: session.id
 *      multipart: file=<bytes>          (server stashes into session.files)
 *   6. POST /api/whistleblower/submission
 *      header X-Session: session.id
 *      header X-Token:   t2.id:a2
 *      body   { context_id, receivers, identity_provided, answers, score,
 *               receipt:<client-generated 16-digit numeric> }
 *      → 201 Created, server attaches uploaded files automatically
 *
 * Receipt generation: the GlobaLeaks frontend generates a 16-digit numeric
 * receipt client-side via SecureRandom and sends it to the backend; the
 * backend stores only its hash. We must do the same — the receipt is the
 * source's only handle on the submission and we never get a chance to ask
 * the user to retype it.
 *
 * PoW algorithm (backend/globaleaks/utils/token.py — `Token.validate`):
 *   1. Decode the server-provided `salt` as base64 → 48 bytes; take first 16
 *      as the Argon2id salt.
 *   2. password = (id || answer).encode('utf-8')
 *   3. argon2id with opslimit=1, memlimit=1 MiB, hash_len=32
 *   4. Accept the answer if hash[31] == 0 (1-in-256 chance per attempt)
 */
class GlobaLeaksClient(private val onion: String) {

    private val baseUrl = "http://$onion"

    // Single OkHttp client routed through the embedded Tor SOCKS5 proxy.
    // Onion connections are encrypted end-to-end by Tor circuits; we use
    // http:// (not https://) because the .onion isn't expected to have a
    // valid TLS cert chain.
    private val http: OkHttpClient by lazy {
        val proxy = Proxy(Proxy.Type.SOCKS, InetSocketAddress(TorBridge.SOCKS_HOST, TorBridge.SOCKS_PORT))
        OkHttpClient.Builder()
            .proxy(proxy)
            .connectTimeout(120, TimeUnit.SECONDS)
            .readTimeout(120, TimeUnit.SECONDS)
            .writeTimeout(180, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .build()
    }

    /**
     * Fetches /api/public, parses out the context_id, receiver list, and
     * a label→fieldId map for the active questionnaire.
     */
    fun fetchPublicConfig(): PublicConfig {
        val req = Request.Builder().url("$baseUrl/api/public").get().build()
        http.newCall(req).execute().use { resp ->
            require(resp.isSuccessful) { "GET /api/public failed: ${resp.code}" }
            val body = resp.body?.string() ?: error("empty /api/public response")
            val root = JSONObject(body)
            val context = root.getJSONArray("contexts").getJSONObject(0)
            val contextId = context.getString("id")
            val receiverIds = context.getJSONArray("receivers").let { a ->
                (0 until a.length()).map { a.getString(it) }
            }
            val questionnaireId = context.getString("questionnaire_id")
            val labelToFieldId = HashMap<String, String>()
            val fieldIdToOptions = HashMap<String, List<Pair<String, String>>>()
            val questionnaires = root.getJSONArray("questionnaires")
            for (qi in 0 until questionnaires.length()) {
                val q = questionnaires.getJSONObject(qi)
                if (q.getString("id") != questionnaireId) continue
                val steps = q.getJSONArray("steps")
                for (si in 0 until steps.length()) {
                    val children = steps.getJSONObject(si).getJSONArray("children")
                    for (ci in 0 until children.length()) {
                        val f = children.getJSONObject(ci)
                        val fid = f.getString("id")
                        val label = f.optString("label", "")
                        labelToFieldId[label] = fid
                        val opts = f.optJSONArray("options")
                        if (opts != null) {
                            fieldIdToOptions[fid] = (0 until opts.length()).map {
                                val o = opts.getJSONObject(it)
                                o.getString("id") to o.optString("label", "")
                            }
                        }
                    }
                }
            }
            return PublicConfig(contextId, receiverIds, labelToFieldId, fieldIdToOptions)
        }
    }

    /** POST /api/auth/token → server returns the PoW challenge. */
    fun requestToken(): TokenChallenge {
        val req = Request.Builder()
            .url("$baseUrl/api/auth/token")
            .post("{}".toRequestBody(JSON))
            .build()
        http.newCall(req).execute().use { resp ->
            require(resp.isSuccessful) { "POST /api/auth/token failed: ${resp.code}" }
            val root = JSONObject(resp.body?.string() ?: error("empty token response"))
            return TokenChallenge(root.getString("id"), root.getString("salt"))
        }
    }

    /**
     * Step 3 of the handshake: trade a PoW-validated bypass token for a real
     * whistleblower session. Posting `{"receipt":""}` to /api/auth/receiptauth
     * hits the `else` branch in ReceiptAuthHandler.post() and calls
     * initialize_submission_session(), which mints a session with
     * role='whistleblower' and a fresh nested PoW token.
     */
    fun openSession(token: TokenChallenge, answer: String): WhistleSession {
        val req = Request.Builder()
            .url("$baseUrl/api/auth/receiptauth")
            .header("X-Token", "${token.id}:$answer")
            .post(JSONObject().put("receipt", "").toString().toRequestBody(JSON))
            .build()
        http.newCall(req).execute().use { resp ->
            val raw = resp.body?.string() ?: ""
            require(resp.isSuccessful) { "POST /api/auth/receiptauth failed: ${resp.code} ${raw.take(160)}" }
            val root = JSONObject(raw)
            val tokRoot = root.getJSONObject("token")
            return WhistleSession(
                id = root.getString("id"),
                role = root.getString("role"),
                token = TokenChallenge(tokRoot.getString("id"), tokRoot.getString("salt")),
            )
        }
    }

    /**
     * Solves the Argon2id PoW. Tries `answer` strings "1", "2", "3", ...
     * until the resulting 32-byte hash has byte[31] == 0.
     *
     * On a Pixel 6, this averages ~1.5s. We expose a tick callback so the
     * UI can show progress without spinning a spinner-with-no-info.
     */
    fun solvePow(challenge: TokenChallenge, onTick: (attempt: Int) -> Unit = {}): String {
        val saltBytes = Base64.decode(challenge.salt, Base64.DEFAULT).copyOfRange(0, 16)
        val idBytes = challenge.id.toByteArray(Charsets.UTF_8)
        val params = Argon2Parameters.Builder(Argon2Parameters.ARGON2_id)
            .withVersion(Argon2Parameters.ARGON2_VERSION_13)
            .withSalt(saltBytes)
            .withIterations(1)
            .withMemoryAsKB(1024)        // 1 MiB == 1024 KiB (matches backend opslimit/memlimit)
            .withParallelism(1)
            .build()
        val gen = Argon2BytesGenerator()
        val out = ByteArray(32)
        var n = 0
        while (true) {
            n++
            if (n % 32 == 0) onTick(n)
            val ans = n.toString().toByteArray(Charsets.UTF_8)
            val password = idBytes + ans
            gen.init(params)        // re-init because Argon2BytesGenerator caches state
            gen.generateBytes(password, out)
            if (out[31].toInt() == 0) return n.toString()
            if (n > 200_000) error("PoW didn't converge in 200k attempts; server difficulty likely changed.")
        }
    }

    /**
     * Uploads one attachment to the open whistleblower session. The server
     * stashes the encrypted file into session.files; when the submission
     * POST runs, db_create_submission iterates that list and links each
     * file to the new InternalTip.
     *
     * Multipart field name `file` is what the SPA uses (see
     * chunk-63KUTTFN.js: `fileUploadUrl="api/whistleblower/submission/attachment"`).
     */
    fun uploadAttachment(session: WhistleSession, attachment: Attachment): Boolean {
        val mediaType = attachment.mimeType.toMediaTypeOrNull()
            ?: "application/octet-stream".toMediaType()
        val body = MultipartBody.Builder()
            .setType(MultipartBody.FORM)
            .addFormDataPart("file", attachment.fileName, attachment.file.asRequestBody(mediaType))
            .build()
        val req = Request.Builder()
            .url("$baseUrl/api/whistleblower/submission/attachment")
            .header("X-Session", session.id)
            .post(body)
            .build()
        http.newCall(req).execute().use { resp ->
            val raw = resp.body?.string() ?: ""
            Log.d(AnonWhistleApp.TAG, "attachment upload (${attachment.fileName}) code=${resp.code} body=${raw.take(160)}")
            return resp.isSuccessful
        }
    }

    /**
     * POSTs the final submission body with both session + PoW headers.
     * The `receipt` field in the payload was generated client-side and is
     * the user's only handle on the tip — we return it back to the caller
     * to display in a one-shot dialog.
     */
    fun submit(session: WhistleSession, answer: String, payload: JSONObject): String {
        val receipt = payload.optString("receipt", "")
        require(receipt.isNotEmpty()) { "submit() called with empty receipt — caller must generate one" }
        val req = Request.Builder()
            .url("$baseUrl/api/whistleblower/submission")
            .header("X-Session", session.id)
            .header("X-Token", "${session.token.id}:$answer")
            .post(payload.toString().toRequestBody(JSON))
            .build()
        http.newCall(req).execute().use { resp ->
            val raw = resp.body?.string() ?: ""
            Log.d(AnonWhistleApp.TAG, "submission response code=${resp.code} body=${raw.take(200)}")
            require(resp.isSuccessful) { "submission rejected: ${resp.code} ${raw.take(200)}" }
            // Server doesn't return the receipt — it only stores receipt_hash.
            // The receipt we hand back is the client-generated one we just POSTed.
            return receipt
        }
    }

    companion object {
        private val JSON = "application/json".toMediaTypeOrNull()

        /** GlobaLeaks-format 16-digit numeric receipt, generated with SecureRandom. */
        fun generateReceipt(): String {
            val rng = SecureRandom()
            val sb = StringBuilder(16)
            repeat(16) { sb.append(rng.nextInt(10)) }
            return sb.toString()
        }
    }

    data class TokenChallenge(val id: String, val salt: String)

    data class WhistleSession(val id: String, val role: String, val token: TokenChallenge)

    /** Caller hands us a local file (post-EXIF-strip for images) with display name + mime. */
    data class Attachment(val file: File, val fileName: String, val mimeType: String)

    data class PublicConfig(
        val contextId: String,
        val receiverIds: List<String>,
        val labelToFieldId: Map<String, String>,
        val fieldIdToOptions: Map<String, List<Pair<String, String>>>,
    )
}

/**
 * Builds the GlobaLeaks /api/whistleblower/submission JSON from the local
 * draft + the server-side PublicConfig.
 *
 * Local question keys map to server field labels via [LABEL_MAP]. Selectbox
 * fields need an option-id, not free text — we match the user's input
 * (case-insensitive, contains) against the option labels to pick one.
 */
object SubmissionBuilder {

    /** Local key → exact label string as served by /api/public. Hardcoded for
     *  the Default questionnaire; if you change the questionnaire on the
     *  server, this map needs to update. */
    private val LABEL_MAP = mapOf(
        "summary"             to "Please summarize your report in a few words.",
        "detail"              to "Describe your report in detail.",
        "where"               to "Where did the facts happen?",
        "when"                to "When did the facts happen?",
        "involvement"         to "How are you involved in the reported facts?",
        "evidence_yn"         to "Do you have evidence to support your report?",
        "evidence_desc"       to "Please describe the evidence in detail.",
        "reported_elsewhere"  to "Have you reported the facts to other organizations and/or individuals?",
        "reported_who"        to "Please list the organizations and/or individuals you have informed about these facts.",
        "other_outcome"       to "Have these organizations investigated your claims? If so, what was the outcome?",
        "desired_outcome"     to "What is the outcome you want to achieve with our support?",
    )

    /**
     * @param receipt 16-digit numeric receipt generated by GlobaLeaksClient.generateReceipt().
     *                The server hashes it and stores only the hash; we must keep the
     *                cleartext to display to the user once.
     */
    fun build(drafts: DraftStore, cfg: GlobaLeaksClient.PublicConfig, receipt: String): JSONObject {
        val answers = JSONObject()
        for ((localKey, label) in LABEL_MAP) {
            val raw = drafts.get(localKey).trim()
            if (raw.isEmpty()) continue
            // Find server field id by exact label match, falling back to a prefix match
            // (server labels sometimes get edited; this keeps us slightly robust).
            val fid = cfg.labelToFieldId[label]
                ?: cfg.labelToFieldId.entries.firstOrNull { it.key.startsWith(label.take(30)) }?.value
                ?: continue

            val opts = cfg.fieldIdToOptions[fid]
            val value: String = if (opts != null && opts.isNotEmpty()) {
                // Selectbox: match user input against an option label (case-insensitive contains).
                val rawLow = raw.lowercase()
                opts.firstOrNull { rawLow.contains(it.second.lowercase().take(15)) }?.first ?: opts[0].first
            } else {
                raw
            }
            val arr = JSONArray()
            val cell = JSONObject().put("value", value)
            arr.put(cell)
            answers.put(fid, arr)
        }

        return JSONObject().apply {
            put("context_id", cfg.contextId)
            put("receivers", JSONArray(cfg.receiverIds))
            put("identity_provided", false)
            put("answers", answers)
            put("score", 0)
            put("receipt", receipt)
        }
    }
}
