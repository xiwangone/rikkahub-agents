package me.rerere.rikkahub.data.keyboard

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.BadParcelableException
import android.os.IBinder
import android.os.RemoteException
import dev.patrickgold.florisboard.api.EditorInfoBundle
import dev.patrickgold.florisboard.api.IKeyboardApi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.withContext
import me.rerere.rikkahub.data.log.AppLog

/** 等待一次绑定结果；仅在超时且等待仍未完成时清理。 */
internal suspend fun awaitKeyboardBindResult(
    deferred: CompletableDeferred<IKeyboardApi?>,
    timeoutMs: Long,
    onTimeout: suspend () -> Unit,
): IKeyboardApi? {
    val result = withTimeoutOrNull(timeoutMs) { deferred.await() }
    if (result == null && !deferred.isCompleted) onTimeout()
    return result
}

/**
 * Runs service-connection callbacks under [lock] without ever blocking
 * the callback thread: when the lock is free and nothing is queued the
 * update applies inline, otherwise it is handed to [scope] and the
 * callback returns immediately. Queued updates keep callback order, so
 * a disconnect can never overtake the connect queued before it.
 * [onComplete] runs after [block] either way.
 */
internal class KeyboardCallbackDispatcher(
    private val lock: Mutex,
    private val scope: CoroutineScope,
    private val onFailure: (Throwable) -> Unit,
) {
    private val gate = Any()
    private var queued = 0
    private var tail: Job? = null

    fun dispatch(block: () -> Unit, onComplete: () -> Unit = {}) {
        val runInline = synchronized(gate) {
            if (queued == 0 && lock.tryLock()) {
                // Reserve the queue slot so a callback arriving while
                // this one runs inline cannot overtake it.
                queued++
                true
            } else {
                false
            }
        }
        if (runInline) {
            try {
                runCatching(block).onFailure(onFailure)
                onComplete()
            } finally {
                lock.unlock()
                synchronized(gate) { queued-- }
            }
            return
        }
        synchronized(gate) {
            queued++
            val previous = tail
            tail = scope.launch {
                // Chain behind the previous queued callback: launching
                // both at once would race them for the lock and could
                // apply a later callback first.
                previous?.join()
                try {
                    lock.withLock {
                        runCatching(block).onFailure(onFailure)
                        onComplete()
                    }
                } finally {
                    synchronized(gate) { queued-- }
                }
            }
        }
    }
}

/** 布尔型 Binder 操作只执行一次：超时可能掩盖已完成的副作用。 */
internal suspend fun executeBooleanCallOnce(
    attempt: suspend () -> KeyboardApiClient.Result<Boolean>,
): KeyboardApiClient.Result<Unit> = when (val result = attempt()) {
    is KeyboardApiClient.Result.Ok ->
        if (result.value) KeyboardApiClient.Result.Ok(Unit)
        else KeyboardApiClient.Result.Err(KeyboardApiClient.Failure.OPERATION_FAILED)
    is KeyboardApiClient.Result.Err -> result
}

/**
 * 绑定配套键盘的 AIDL 服务，驱动当前活动文本字段。
 *
 * 目标包名由 [KeyboardCompanion] 多包名探测决定：配套版优先，只有同签名且
 * 权限已授予的包才可绑定；检出但签名不兼容的包不尝试绑定，直接明示失败原因。
 *
 * 生命周期：
 *  - **绑定**：首次调用时按目标包名的 bind action 懒绑定，超时 [BIND_TIMEOUT_MS]。
 *  - **版本协商**：握手前先读 getApiVersion 与本客户端实现版本比对，不匹配时
 *    明示升级哪一边并断开绑定，下次调用重新协商（升级后无需重启进程）。
 *    键盘为 v2 时再读 getApiInfo 核对自述版本/包名/action 与绑定目标一致，
 *    证明两侧方法表（transaction code）对齐；核对不过拒绝握手，不带病
 *    调用 v2 方法。v1 旧键盘不读 getApiInfo，基础工具保持可用。
 *  - **握手**：每次绑定调一次 connect 缓存会话令牌，后续调用复用。
 *  - **恢复**：绑定掉线清缓存，下次调用重绑重握手；只读调用可以在失败后
 *    重新握手并安全重试。输入、删除、清空和设置等布尔型操作不自动重放，
 *    响应不确定时明确返回结果未知，让助手先核验状态再决定。
 *
 * 每次调用都有时间上限（[CALL_TIMEOUT_MS]），挂死的 binder 事务拖不住工具调用。
 * 调用审计写应用内日志：操作名、目标包名、结果，不记文本内容。
 */
class KeyboardApiClient(
    private val context: Context,
    /**
     * 当前应用主题模式的提供方（连接握手成功后同步一次给键盘）。
     * 返回 null 表示不下发（如未接线），不阻塞握手本身。
     */
    private val themeModeProvider: () -> KeyboardThemeMode? = { null },
) {

    /** 调用未能完成的原因，供工具层转成恢复提示。 */
    enum class Failure {
        /** 未检出任何已知键盘包名。 */
        NOT_INSTALLED,

        /** 检出了键盘包，但与本应用不同签名或权限未授予，不可绑定。 */
        SIGNATURE_INCOMPATIBLE,

        /**
         * 配套键盘包名已检出，但其签名证书与本应用不一致：疑似同包名
         * 冒充包或异渠道包，拒绝绑定并明示，不当普通签名不兼容处理。
         */
        CERT_MISMATCH,

        /** bindService 返回 false 或始终未连上。 */
        BIND_REFUSED,

        /** 可用但未在系统输入法列表启用，需去系统设置启用。 */
        KEYBOARD_NOT_ENABLED,

        /** 已启用但不是当前输入法，需切换。 */
        KEYBOARD_NOT_ACTIVE,

        /** 键盘侧接口版本低于本客户端实现，需升级键盘。 */
        KEYBOARD_API_TOO_OLD,

        /** 键盘侧接口版本高于本客户端实现，需升级本应用。 */
        APP_API_TOO_OLD,

        /** 已绑定握手，但操作本身失败（无焦点字段、密码字段、限速、非当前输入法）。 */
        OPERATION_FAILED,

        /** Binder 调用超时或连接中断，远端操作可能已完成；先核验状态再决定是否重试。 */
        OPERATION_OUTCOME_UNKNOWN,
    }

    /** 成功值 [T]，或带原因与可选详情的失败。 */
    sealed interface Result<out T> {
        data class Ok<T>(val value: T) : Result<T>
        data class Err(val failure: Failure, val detail: String? = null) : Result<Nothing>
    }

    private sealed interface BinderCall<out T> {
        data class Completed<T>(val value: T) : BinderCall<T>
        data class Failed(val cause: Throwable) : BinderCall<Nothing>
        object TimedOut : BinderCall<Nothing>
    }

    private val lock = Mutex()

    /** 连接回调专用：锁忙时异步投递，回调线程（主线程）不阻塞等待。 */
    private val callbackDispatcher = KeyboardCallbackDispatcher(
        lock,
        CoroutineScope(SupervisorJob() + Dispatchers.Default),
        onFailure = { error -> AppLog.e(TAG, "keyboard service callback failed", error) },
    )
    @Volatile
    internal var binder: IKeyboardApi? = null
    private var boundTarget: KeyboardTarget? = null
    private var sessionToken: String? = null
    private var connection: ServiceConnection? = null

    /** 本次绑定协商到的键盘接口版本；未握手/已断开为 null。 */
    @Volatile
    private var negotiatedApiVersion: Int? = null

    /** 最近一次成功下发的主题模式（去重：同一绑定内同模式不重复下发）。 */
    @Volatile
    internal var lastSyncedThemeMode: KeyboardThemeMode? = null

    @Volatile
    private var bindWaiter: CompletableDeferred<IKeyboardApi?>? = null

    /** 是否检出任一已知键盘包名（不证明可用，更不证明是当前输入法）。 */
    fun isKeyboardInstalled(): Boolean =
        KeyboardCompanion.probeAll(context).any { it.installed }

    /** 全部已知键盘包名的探测结果，供状态查询工具先查后用。 */
    fun probe(): List<KeyboardProbe> = KeyboardCompanion.probeAll(context)

    // -- public AIDL wrappers -----------------------------------------------------------

    suspend fun typeText(text: String): Result<Unit> =
        boolCall("type_text") { api, t -> api.typeText(t, text) }

    suspend fun pressKey(keyCode: Int): Result<Unit> =
        boolCall("press_key") { api, t -> api.pressKey(t, keyCode) }

    suspend fun deleteChars(count: Int): Result<Unit> =
        boolCall("delete_chars") { api, t -> api.deleteChars(t, count) }

    suspend fun clearField(): Result<Unit> =
        boolCall("clear_field") { api, t -> api.clearField(t) }

    suspend fun setCursorPosition(pos: Int): Result<Unit> =
        boolCall("set_cursor") { api, t -> api.setCursorPosition(t, pos) }

    suspend fun selectRange(start: Int, end: Int): Result<Unit> =
        boolCall("select_range") { api, t -> api.selectRange(t, start, end) }

    suspend fun getCurrentText(): Result<String?> =
        stringCall("get_current_text") { api, t -> api.getCurrentText(t) }

    suspend fun getSelectedText(): Result<String?> =
        stringCall("get_selected_text") { api, t -> api.getSelectedText(t) }

    suspend fun getEditorInfo(): Result<EditorInfoBundle?> =
        nullableCall("get_editor_info") { api, t -> api.getEditorInfo(t) }

    // -- call machinery -----------------------------------------------------------------

    /**
     * 布尔返回值调用只执行一次：超时或 Binder 异常不能证明远端没有完成副作用，
     * 因而不能盲目重放输入、删除、清空或设置操作；返回 false 同样不重放
     * （按键序列可能已部分应用）。
     *
     * 令牌恢复不靠重放：false 可能是会话令牌已失效，此时失效缓存令牌与
     * 协商版本，下一次调用重新握手，不让过期令牌被反复复用而永久失败。
     * 只读调用无副作用，仍可在失败后新握手重试一次（见 stringCall）。
     */
    internal suspend fun boolCall(
        op: String,
        minApiVersion: Int = KeyboardCompanion.MIN_SUPPORTED_API_VERSION,
        requireActiveIme: Boolean = true,
        block: (IKeyboardApi, String) -> Boolean,
    ): Result<Unit> {
        val result = executeBooleanCallOnce {
            invoke(op, minApiVersion = minApiVersion, requireActiveIme = requireActiveIme) { api, t ->
                if (block(api, t)) true else null
            }
        }
        if (result is Result.Err && result.failure == Failure.OPERATION_FAILED) {
            lock.withLock {
                sessionToken = null
                negotiatedApiVersion = null
            }
        }
        return result
    }

    /**
     * 字符串返回值调用：null 是失败哨兵。空字段与被拒在边界上分不开，
     * 先用新握手重试一次，仍为 null 才报操作失败，不把真空字段谎报成错误，
     * 也不把被拒谎报成空读。
     */
    private suspend fun stringCall(
        op: String,
        block: (IKeyboardApi, String) -> String?,
    ): Result<String?> {
        val first = invoke(op) { api, t -> block(api, t) ?: SENTINEL_NULL }
        if (first is Result.Ok) return Result.Ok(first.value.takeIf { it != SENTINEL_NULL })
        if (first is Result.Err && !first.failure.isSafeReadRetryFailure()) return first
        val retry = invoke(op, forceHandshake = true) { api, t ->
            block(api, t) ?: SENTINEL_NULL
        }
        return if (retry is Result.Ok) {
            Result.Ok(retry.value.takeIf { it != SENTINEL_NULL })
        } else {
            retry as Result.Err
        }
    }

    private suspend fun nullableCall(
        op: String,
        block: (IKeyboardApi, String) -> EditorInfoBundle?,
    ): Result<EditorInfoBundle?> {
        val first = invoke(op) { api, t -> block(api, t) }
        if (first is Result.Ok) return Result.Ok(first.value)
        if (first is Result.Err && !first.failure.isSafeReadRetryFailure()) return first
        val retry = invoke(op, forceHandshake = true) { api, t -> block(api, t) }
        return retry
    }

    /**
     * 探测选目标、确保绑定与令牌有效后执行 [block]，并写一条调用审计。
     * [block] 返回 null 即接口失败哨兵，映射为操作失败。
     */
    internal suspend fun <T : Any> invoke(
        op: String,
        forceHandshake: Boolean = false,
        minApiVersion: Int = KeyboardCompanion.MIN_SUPPORTED_API_VERSION,
        requireActiveIme: Boolean = true,
        block: (IKeyboardApi, String) -> T?,
    ): Result<T> {
        val selected = KeyboardCompanion.select(KeyboardCompanion.probeAll(context))
            ?: return audit(op, null, Result.Err(Failure.NOT_INSTALLED))
        if (selected.certMismatch) {
            return audit(
                op,
                selected.target,
                Result.Err(
                    Failure.CERT_MISMATCH,
                    detail = "detected=${selected.target.packageName} " +
                        "certVerdict=${selected.certVerdict.name} " +
                        "keyboardCertSha256=" +
                        (selected.keyboardCertFingerprint ?: "unknown"),
                ),
            )
        }
        if (!selected.usable) {
            return audit(
                op,
                selected.target,
                Result.Err(
                    Failure.SIGNATURE_INCOMPATIBLE,
                    detail = "detected=${selected.target.packageName} " +
                        "permissionGranted=${selected.permissionGranted} " +
                        "sameSigner=${selected.sameSigner}",
                ),
            )
        }
        val target = selected.target
        if (requireActiveIme && !selected.enabledAsIme) {
            return audit(op, target, Result.Err(Failure.KEYBOARD_NOT_ENABLED))
        }
        if (requireActiveIme && !selected.activeIme) {
            return audit(op, target, Result.Err(Failure.KEYBOARD_NOT_ACTIVE))
        }
        val api = ensureBound(target)
            ?: return audit(op, target, Result.Err(Failure.BIND_REFUSED))
        val handshake = ensureSession(api, target, forceHandshake)
        if (handshake is Result.Err) return audit(op, target, handshake)
        // 新功能版本门：旧键盘不调用它不认识的事务，明示需升级键盘。
        val negotiated = negotiatedApiVersion
        if (negotiated == null || negotiated < minApiVersion) {
            return audit(
                op,
                target,
                Result.Err(
                    Failure.KEYBOARD_API_TOO_OLD,
                    detail = "keyboard api v${negotiated ?: "unknown"}, " +
                        "this feature needs v$minApiVersion; upgrade the companion keyboard",
                ),
            )
        }
        val outcome = callBinder { block(api, (handshake as Result.Ok).value) }
        val result: Result<T> = when (outcome) {
            is BinderCall.Completed -> outcome.value?.let { Result.Ok(it) }
                ?: Result.Err(Failure.OPERATION_FAILED)
            is BinderCall.Failed -> {
                AppLog.w(TAG, "AIDL call op=$op lost its response — dropping binding", outcome.cause)
                resetBinding()
                Result.Err(
                    Failure.OPERATION_OUTCOME_UNKNOWN,
                    detail = "The keyboard response was interrupted; the operation may have completed.",
                )
            }
            BinderCall.TimedOut -> {
                AppLog.w(TAG, "AIDL call op=$op timed out — dropping binding")
                resetBinding()
                Result.Err(
                    Failure.OPERATION_OUTCOME_UNKNOWN,
                    detail = "The keyboard call timed out; the operation may have completed.",
                )
            }
        }
        return audit(op, target, result)
    }

    /** 同步 Binder 事务放到 IO 线程执行，等待有上限。 */
    private suspend fun <T> callBinder(block: () -> T): BinderCall<T> {
        val outcome = withTimeoutOrNull(CALL_TIMEOUT_MS) {
            withContext(Dispatchers.IO) {
                try {
                    BinderCall.Completed(block())
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: RemoteException) {
                    BinderCall.Failed(error)
                } catch (error: SecurityException) {
                    BinderCall.Failed(error)
                } catch (error: BadParcelableException) {
                    BinderCall.Failed(error)
                }
            }
        }
        return outcome ?: BinderCall.TimedOut
    }

    /** 调用审计：只记操作、目标包名与结果，不记文本内容。 */
    private fun <T> audit(op: String, target: KeyboardTarget?, result: Result<T>): Result<T> {
        val outcome = when (result) {
            is Result.Ok -> "ok"
            is Result.Err -> "err:${result.failure.name}"
        }
        AppLog.i(
            TAG,
            "keyboard call op=$op target=${target?.packageName ?: "none"} " +
                "variant=${target?.variant?.name ?: "none"} " +
                "host=${context.packageName} " +
                "knownHost=${KeyboardCompanion.isKnownHostPackage(context.packageName)} " +
                "result=$outcome",
        )
        return result
    }

    /**
     * 版本协商 + 握手。版本不匹配时断开绑定并明示升级方向；
     * connect 返回空令牌视为握手被拒。
     */
    private suspend fun ensureSession(
        api: IKeyboardApi,
        target: KeyboardTarget,
        force: Boolean,
    ): Result<String> = lock.withLock {
        if (!force && negotiatedApiVersion != null) sessionToken?.let { return Result.Ok(it) }
        val remoteVersion = when (val compatibility = readCompatibleApiVersion(api, target)) {
            is Result.Ok -> compatibility.value
            is Result.Err -> return Result.Err(compatibility.failure, compatibility.detail)
        }
        val fresh = when (val call = callBinder { api.connect() }) {
            is BinderCall.Completed -> call.value
            is BinderCall.Failed -> {
                AppLog.w(TAG, "keyboard connect failed target=${target.packageName}", call.cause)
                resetBindingLocked()
                return Result.Err(Failure.BIND_REFUSED, detail = "connect failed")
            }
            BinderCall.TimedOut -> {
                AppLog.w(TAG, "keyboard connect timed out target=${target.packageName}")
                resetBindingLocked()
                return Result.Err(Failure.BIND_REFUSED, detail = "connect timed out")
            }
        }
        val token = fresh?.takeIf { it.isNotBlank() }
        sessionToken = token
        negotiatedApiVersion = if (token != null) remoteVersion else null
        if (token != null) {
            AppLog.i(
                TAG,
                "keyboard handshake ok target=${target.packageName} api=v$remoteVersion",
            )
            syncThemeAfterConnect(api, token, remoteVersion)
            Result.Ok(token)
        } else {
            resetBindingLocked()
            Result.Err(Failure.BIND_REFUSED, detail = "connect returned no session")
        }
    }

    /** 版本与 v2 方法表核对在 connect 及任何改状态调用之前完成。 */
    private suspend fun readCompatibleApiVersion(
        api: IKeyboardApi,
        target: KeyboardTarget,
    ): Result<Int> {
        val remoteVersion = when (val call = callBinder { api.getApiVersion() }) {
            is BinderCall.Completed -> call.value
            is BinderCall.Failed -> {
                AppLog.w(TAG, "keyboard getApiVersion failed target=${target.packageName}", call.cause)
                resetBindingLocked()
                return Result.Err(Failure.BIND_REFUSED, detail = "getApiVersion failed")
            }
            BinderCall.TimedOut -> {
                AppLog.w(TAG, "keyboard getApiVersion timed out target=${target.packageName}")
                resetBindingLocked()
                return Result.Err(Failure.BIND_REFUSED, detail = "getApiVersion timed out")
            }
        }
        when (resolveKeyboardApiVersionVerdict(remoteVersion)) {
            KeyboardApiVersionVerdict.KEYBOARD_TOO_OLD -> {
                AppLog.w(
                    TAG,
                    "keyboard api too old: remote=$remoteVersion " +
                        "expected=${KeyboardCompanion.EXPECTED_API_VERSION} " +
                        "target=${target.packageName}",
                )
                resetBindingLocked()
                return Result.Err(
                    Failure.KEYBOARD_API_TOO_OLD,
                    detail = "keyboard api v$remoteVersion, app supports " +
                        "v${KeyboardCompanion.MIN_SUPPORTED_API_VERSION}" +
                        "..v${KeyboardCompanion.EXPECTED_API_VERSION}; " +
                        "upgrade the companion keyboard",
                )
            }

            KeyboardApiVersionVerdict.APP_TOO_OLD -> {
                AppLog.w(
                    TAG,
                    "app api too old: remote=$remoteVersion " +
                        "expected=${KeyboardCompanion.EXPECTED_API_VERSION} " +
                        "target=${target.packageName}",
                )
                resetBindingLocked()
                return Result.Err(
                    Failure.APP_API_TOO_OLD,
                    detail = "keyboard api v$remoteVersion, app supports " +
                        "v${KeyboardCompanion.MIN_SUPPORTED_API_VERSION}" +
                        "..v${KeyboardCompanion.EXPECTED_API_VERSION}; upgrade this app",
                )
            }

            KeyboardApiVersionVerdict.COMPATIBLE -> Unit
        }
        // 方法表核对（v2 起）：getApiInfo 自述的版本/包名/action 必须与
        // getApiVersion 及绑定目标三方一致，才证明对端 transaction code
        // 与本客户端对齐。错位时 v2 调用会落到别的方法上甚至假成功，
        // 所以核对不过直接拒绝握手（主题同步在 connect 之后，自然也
        // 不会下发）。v1 旧键盘可能没有这个事务，基础工具照常可用，
        // 不调用它；v2 功能另有 minApiVersion 门挡住旧键盘。
        if (remoteVersion >= KeyboardCompanion.SETTINGS_API_VERSION) {
            val rawApiInfo = when (val call = callBinder { api.getApiInfo() }) {
                is BinderCall.Completed -> call.value
                is BinderCall.Failed -> {
                    AppLog.w(TAG, "keyboard getApiInfo failed target=${target.packageName}", call.cause)
                    resetBindingLocked()
                    return Result.Err(Failure.BIND_REFUSED, detail = "getApiInfo failed")
                }
                BinderCall.TimedOut -> {
                    AppLog.w(TAG, "keyboard getApiInfo timed out target=${target.packageName}")
                    resetBindingLocked()
                    return Result.Err(Failure.BIND_REFUSED, detail = "getApiInfo timed out")
                }
            }
            val verdict = resolveKeyboardApiInfoVerdict(rawApiInfo, remoteVersion, target)
            if (verdict != KeyboardApiInfoVerdict.OK) {
                AppLog.w(
                    TAG,
                    "keyboard api info verification failed: verdict=${verdict.name} " +
                        "remote=v$remoteVersion target=${target.packageName} " +
                        "expectedAction=${target.bindAction}",
                )
                resetBindingLocked()
                return Result.Err(
                    Failure.BIND_REFUSED,
                    detail = "getApiInfo verification failed (${verdict.name}): " +
                        "keyboard api v$remoteVersion target=${target.packageName} " +
                        "expected package=${target.packageName} " +
                        "action=${target.bindAction}; method table may be " +
                        "misaligned, refusing to call v2 methods; " +
                        "upgrade the companion keyboard or this app",
                )
            }
        }
        return Result.Ok(remoteVersion)
    }

    /**
     * 连接成功后同步一次当前主题模式：键盘重启/重绑后不靠用户再切一次主题。
     * 旧键盘（低于设置接口版本）跳过并记日志；下发失败只记日志，不让握手失败。
     * 调用方须已持有 [lock]。
     */
    private suspend fun syncThemeAfterConnect(
        api: IKeyboardApi,
        token: String,
        remoteVersion: Int,
    ) {
        val mode = runCatching { themeModeProvider() }.getOrNull() ?: return
        if (remoteVersion < KeyboardCompanion.SETTINGS_API_VERSION) {
            AppLog.w(
                TAG,
                "keyboard theme sync skipped: keyboard api v$remoteVersion " +
                    "needs v${KeyboardCompanion.SETTINGS_API_VERSION}; upgrade the companion keyboard",
            )
            return
        }
        when (val outcome = callBinder { api.setThemeMode(token, mode.value) }) {
            is BinderCall.Completed -> if (outcome.value) {
                lastSyncedThemeMode = mode
                AppLog.i(TAG, "keyboard theme synced after connect mode=${mode.name}")
            } else {
                AppLog.w(TAG, "keyboard theme sync after connect was rejected mode=${mode.name}")
            }
            is BinderCall.Failed ->
                AppLog.w(TAG, "keyboard theme sync after connect lost its response mode=${mode.name}", outcome.cause)
            BinderCall.TimedOut ->
                AppLog.w(TAG, "keyboard theme sync after connect timed out mode=${mode.name}")
        }
    }

    private suspend fun ensureBound(target: KeyboardTarget): IKeyboardApi? {
        lock.withLock {
            if (boundTarget?.packageName != target.packageName) resetBindingLocked()
            binder?.let { return it }
        }
        val deferred: CompletableDeferred<IKeyboardApi?>
        val needBind: Boolean
        lock.withLock {
            binder?.let { return it }
            if (bindWaiter == null) {
                bindWaiter = CompletableDeferred()
                needBind = true
            } else {
                needBind = false
            }
            deferred = bindWaiter!!
        }
        if (needBind) startBind(target, deferred)
        return awaitKeyboardBindResult(deferred, BIND_TIMEOUT_MS) {
            lock.withLock {
                if (bindWaiter === deferred) {
                    AppLog.w(TAG, "keyboard bind timed out target=${target.packageName}")
                    resetBindingLocked()
                }
            }
        }
    }

    private suspend fun startBind(
        target: KeyboardTarget,
        deferred: CompletableDeferred<IKeyboardApi?>,
    ) {
        val conn = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
                // 包名双校验：连上的组件必须属于目标包名，否则不接受该绑定。
                val api = if (name?.packageName == target.packageName) {
                    service?.let { IKeyboardApi.Stub.asInterface(it) }
                } else {
                    AppLog.w(
                        TAG,
                        "bound component package mismatch: ${name?.packageName} " +
                            "!= ${target.packageName}",
                    )
                    null
                }
                val serviceConnection = this
                var acceptedApi: IKeyboardApi? = null
                callbackDispatcher.dispatch(
                    block = {
                        if (connection === serviceConnection) {
                            if (api == null) {
                                resetBindingLocked()
                            } else {
                                binder = api
                                boundTarget = target
                                sessionToken = null
                                negotiatedApiVersion = null
                                lastSyncedThemeMode = null
                                bindWaiter = null
                                acceptedApi = api
                            }
                        }
                    },
                    onComplete = { deferred.complete(acceptedApi) },
                )
            }

            override fun onServiceDisconnected(name: ComponentName?) {
                AppLog.w(TAG, "keyboard service disconnected: ${name?.packageName}")
                val serviceConnection = this
                callbackDispatcher.dispatch(
                    block = {
                        if (connection === serviceConnection) resetBindingLocked()
                    },
                )
            }

            override fun onBindingDied(name: ComponentName?) {
                AppLog.w(TAG, "keyboard binding died: ${name?.packageName}")
                val serviceConnection = this
                callbackDispatcher.dispatch(
                    block = {
                        if (connection === serviceConnection) resetBindingLocked()
                    },
                    onComplete = {
                        if (!deferred.isCompleted) deferred.complete(null)
                    },
                )
            }

            override fun onNullBinding(name: ComponentName?) {
                AppLog.w(TAG, "keyboard service returned a null binder: ${name?.packageName}")
                val serviceConnection = this
                callbackDispatcher.dispatch(
                    block = {
                        if (connection === serviceConnection) resetBindingLocked()
                    },
                    onComplete = {
                        if (!deferred.isCompleted) deferred.complete(null)
                    },
                )
            }
        }
        val canStart = lock.withLock {
            if (bindWaiter === deferred) {
                // bindService 之前先存连接对象：服务即时回调或超时清理时
                // 都能按身份比对，不误清新绑定。
                connection = conn
                true
            } else {
                false
            }
        }
        if (!canStart) {
            deferred.complete(null)
            return
        }
        val intent = Intent(target.bindAction).setPackage(target.packageName)
        val ok = runCatching {
            context.bindService(intent, conn, Context.BIND_AUTO_CREATE)
        }.getOrDefault(false)
        if (!ok) {
            AppLog.w(TAG, "bindService refused for ${target.packageName}")
            lock.withLock {
                if (connection === conn) resetBindingLocked()
            }
            deferred.complete(null)
        }
    }

    private suspend fun resetBinding() = lock.withLock { resetBindingLocked() }

    /** 调用方须已持有 [lock]。 */
    private fun resetBindingLocked() {
        binder = null
        boundTarget = null
        sessionToken = null
        negotiatedApiVersion = null
        lastSyncedThemeMode = null
        bindWaiter = null
        connection?.let { runCatching { context.unbindService(it) } }
        connection = null
    }

    companion object {
        private const val TAG = "KeyboardApiClient"
        private const val BIND_TIMEOUT_MS = 5_000L
        private const val CALL_TIMEOUT_MS = 10_000L

        /** 任一已知键盘是否已在系统输入法列表启用（不证明已选中）。 */
        fun isEnabledAsIme(context: Context): Boolean =
            KeyboardCompanion.probeAll(context).any { it.enabledAsIme }

        private const val SENTINEL_NULL = "\u0000__keyboard_api_null__"
    }
}

private fun KeyboardApiClient.Failure.isSafeReadRetryFailure(): Boolean =
    this == KeyboardApiClient.Failure.OPERATION_FAILED ||
        this == KeyboardApiClient.Failure.OPERATION_OUTCOME_UNKNOWN
