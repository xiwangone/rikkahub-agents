package me.rerere.rikkahub.data.network

import android.Manifest
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Looper
import androidx.core.app.NotificationChannelCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import me.rerere.common.http.CleartextGate
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.log.AppLog
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

private const val TAG = "CleartextApproval"

/** 探测被拒的日志行：必须带主机名与端口，否则排查时无法定位是哪台主机。 */
internal fun cleartextProbeRefusalLog(host: String, port: Int): String =
    "cleartext probe refused without approval: host=${cleartextApprovalDisplay(cleartextApprovalKey(host, port))}"
private const val CHANNEL_ID = "cleartext_approval"
private const val DENIED_NOTIFICATION_ID = 2003
private const val APPROVAL_TIMEOUT_MS = 120_000L

/** One cleartext host/port waiting for the user's decision in the app UI. */
class CleartextApprovalRequest(
    val host: String,
    val port: Int,
    internal val nonce: Long,
    internal val deferred: CompletableDeferred<CleartextApprovalScope?>,
)

/**
 * FIFO of individual approval calls. Requests for the same host deliberately
 * remain distinct: an ONCE decision belongs only to the request carrying its
 * nonce, while longer-lived scopes are applied separately by the manager.
 */
internal class CleartextApprovalDispatcher {
    private val lock = Any()
    private val nextNonce = AtomicLong()
    private val requests = mutableListOf<CleartextApprovalRequest>()
    private val _pending = MutableStateFlow<CleartextApprovalRequest?>(null)
    val pending: StateFlow<CleartextApprovalRequest?> = _pending.asStateFlow()

    fun enqueue(host: String, port: Int): CleartextApprovalRequest = synchronized(lock) {
        CleartextApprovalRequest(
            host = host,
            port = port,
            nonce = nextNonce.incrementAndGet(),
            deferred = CompletableDeferred(),
        ).also { request ->
            requests += request
            if (_pending.value == null) _pending.value = request
        }
    }

    fun remove(request: CleartextApprovalRequest) = synchronized(lock) {
        requests.removeAll { it === request }
        if (_pending.value === request) _pending.value = requests.firstOrNull()
    }

    fun resolve(request: CleartextApprovalRequest, scope: CleartextApprovalScope?) {
        request.deferred.complete(scope)
    }
}

/**
 * App-layer decision point behind [CleartextGate.handler].
 *
 * A public plain-http host that is not already approved asks the user in
 * the app UI (the pending request is rendered as an approval card by the
 * root composable of each host activity, reusing the tool-approval
 * button row). The requesting thread blocks until the user decides or
 * the wait times out. When no host activity is started -- the app is in
 * the background, or a non-host activity (scanner, tool host, ...) is in
 * front covering every card -- the request is refused at once instead of
 * blocking for the full timeout waiting for a card nobody can see: an
 * unattended or externally triggered request must never approve itself,
 * and must never hang waiting for someone who is not there. Every
 * refusal is recorded in the app log and surfaced as a notification, and
 * the caller gets an explicit error; nothing fails silently.
 */
object CleartextApprovalManager {
    private val approvalDispatcher = CleartextApprovalDispatcher()
    val pending: StateFlow<CleartextApprovalRequest?> = approvalDispatcher.pending

    @Volatile
    private var appContext: Context? = null

    @Volatile
    private var store: CleartextApprovalStore? = null

    /** Host activities currently STARTED (their card can be seen). */
    private val startedApprovalHosts = AtomicInteger(0)

    /**
     * Register an activity that renders the approval card. Counting
     * started hosts (instead of process foreground) is what tells "card
     * visible" apart from "another activity is in front": the process
     * stays foreground while the scanner or tool host covers the card.
     * A count, not a boolean, so overlapping hosts and recreation do
     * not clear each other.
     */
    fun attachApprovalHost(owner: LifecycleOwner) {
        owner.lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onStart(owner: LifecycleOwner) {
                startedApprovalHosts.incrementAndGet()
            }

            override fun onStop(owner: LifecycleOwner) {
                startedApprovalHosts.decrementAndGet()
            }
        })
    }

    /** True while at least one card host is started. */
    internal fun isApprovalHostStarted(): Boolean = startedApprovalHosts.get() > 0

    fun init(context: Context, approvalStore: CleartextApprovalStore, appScope: CoroutineScope) {
        appContext = context.applicationContext
        store = approvalStore
        approvalStore.start(appScope)
        createChannel(context.applicationContext)
        CleartextGate.handler = { host, port, prompt -> decide(host, port, prompt) }
    }

    /** The store, for Settings and the risk-status entry. Null before [init]. */
    fun approvalStore(): CleartextApprovalStore? = store

    /**
     * Blocking decision for one public cleartext [host] and effective
     * [port], called from network threads through [CleartextGate.handler].
     * Session and permanent grants cover this host/port pair only.
     */
    fun decide(host: String, port: Int, prompt: Boolean = true): Boolean {
        val normalized = CleartextGate.normalizeHost(host)
        val display = cleartextApprovalDisplay(cleartextApprovalKey(normalized, port))
        val approvalStore = store
        if (approvalStore == null) {
            recordDenial(display, "approval store not initialized")
            return false
        }
        if (approvalStore.isApproved(normalized, port)) return true
        if (!prompt) {
            // Short-lived probes cannot wait for a decision; an unapproved
            // host simply fails this probe and the log says why.
            AppLog.w(TAG, cleartextProbeRefusalLog(normalized, port))
            return false
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            // Blocking the UI thread would freeze the very card the user
            // is supposed to answer.
            recordDenial(display, "request originated on the main thread")
            return false
        }
        if (!isApprovalHostStarted()) {
            recordDenial(
                display,
                "approval card not visible (no host activity started); unattended cleartext is refused",
            )
            return false
        }
        // Every call gets its own nonce/deferred, even when another request
        // for the same host is already waiting for the user's decision.
        val request = approvalDispatcher.enqueue(normalized, port)
        val decision = try {
            runBlocking { withTimeoutOrNull(APPROVAL_TIMEOUT_MS) { request.deferred.await() } }
        } finally {
            approvalDispatcher.remove(request)
        }
        return applyDecision(normalized, port, decision, approvalStore)
    }

    /** Answer the pending card. [scope] null means the user denied. */
    fun resolve(request: CleartextApprovalRequest, scope: CleartextApprovalScope?) {
        approvalDispatcher.resolve(request, scope)
    }

    private fun applyDecision(
        host: String,
        port: Int,
        decision: CleartextApprovalScope?,
        approvalStore: CleartextApprovalStore,
    ): Boolean = when (decision) {
        null -> {
            recordDenial(
                cleartextApprovalDisplay(cleartextApprovalKey(host, port)),
                "denied by user or approval timed out",
            )
            false
        }
        CleartextApprovalScope.ONCE -> {
            AppLog.i(
                TAG,
                "cleartext host approved once: " +
                    cleartextApprovalDisplay(cleartextApprovalKey(host, port)),
            )
            true
        }
        CleartextApprovalScope.SESSION -> {
            approvalStore.grantSession(host, port)
            true
        }
        CleartextApprovalScope.ALWAYS -> {
            // Persist before letting the request through, so an approval
            // the user granted is never lost to a process death mid-call.
            runBlocking { approvalStore.grantAlways(host, port) }
            true
        }
    }

    /**
     * Visible record of a refusal: app log plus a notification naming the
     * host, so an unattended refusal is discoverable after the fact
     * instead of looking like a generic network failure.
     */
    private fun recordDenial(host: String, reason: String) {
        AppLog.w(TAG, "cleartext request refused: host=$host reason=$reason")
        val context = appContext ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            return
        }
        val openIntent = context.packageManager.getLaunchIntentForPackage(context.packageName)
            ?.apply { flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP }
        val contentPending = openIntent?.let {
            PendingIntent.getActivity(
                context,
                DENIED_NOTIFICATION_ID,
                it,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
        }
        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(me.rerere.rikkahub.utils.AppIconManager.currentStatIconRes)
            .setContentTitle(context.getString(R.string.cleartext_denied_notification_title))
            .setContentText(context.getString(R.string.cleartext_denied_notification_body, host))
            .setStyle(
                NotificationCompat.BigTextStyle()
                    .bigText(context.getString(R.string.cleartext_denied_notification_body, host)),
            )
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setAutoCancel(true)
            .setContentIntent(contentPending)
            .build()
        runCatching {
            NotificationManagerCompat.from(context).notify(DENIED_NOTIFICATION_ID, notification)
        }.onFailure { AppLog.w(TAG, "denial notification failed: ${it.message}") }
    }

    private fun createChannel(context: Context) {
        val channel = NotificationChannelCompat
            .Builder(CHANNEL_ID, NotificationManagerCompat.IMPORTANCE_DEFAULT)
            .setName(context.getString(R.string.notification_channel_cleartext))
            .setShowBadge(false)
            .build()
        NotificationManagerCompat.from(context).createNotificationChannel(channel)
    }
}
