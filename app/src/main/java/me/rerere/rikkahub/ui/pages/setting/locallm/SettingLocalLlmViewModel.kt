package me.rerere.rikkahub.ui.pages.setting.locallm

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import me.rerere.ai.provider.LITERT_PROVIDER_ID
import me.rerere.ai.provider.LLAMACPP_PROVIDER_ID
import me.rerere.ai.provider.Modality
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.provider.ProviderSetting
import me.rerere.locallm.AcceleratorProbe
import me.rerere.locallm.LocalRuntime
import me.rerere.locallm.LocalGpuMode
import me.rerere.locallm.LocalRuntimePreferences
import me.rerere.locallm.ModelMirrorSource
import me.rerere.locallm.MemoryGuard
import me.rerere.locallm.ModelInstall
import me.rerere.locallm.litert.LiteRtModelMetadata
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.log.AppLog
import okhttp3.OkHttpClient

/**
 * Drives the LiteRT provider configure pane inside the standard
 * SettingProviderDetailPage pipeline (tab 0).
 *
 * State is split into individual flows so ProviderConfigureLiteRT can observe
 * exactly what it needs:
 *  - [downloadProgress]: non-null while a download is running
 *  - [errorMessage]: non-null when the last action failed
 *  - [accelerator]: the cached accelerator string (null = never probed)
 *
 * The [runtime] parameter is preserved so a future second runtime can land without
 * breaking the koinViewModel call site. Currently only LiteRT is supported.
 */
class SettingLocalLlmViewModel(
    val runtime: LocalRuntime,
    private val context: Context,
    private val prefs: LocalRuntimePreferences,
    private val httpClient: OkHttpClient,
    private val settingsStore: SettingsStore,
) : ViewModel() {
    data class Progress(
        val percent: Int,
        val bytesRead: Long,
        val totalBytes: Long?,
    )

    private val _downloadProgress = MutableStateFlow<Progress?>(null)
    val downloadProgress: StateFlow<Progress?> = _downloadProgress.asStateFlow()

    private val _errorMessage = MutableStateFlow<String?>(null)
    val errorMessage: StateFlow<String?> = _errorMessage.asStateFlow()

    /** Non-error notice: mirror fallback happened, or a manual install's sha256 to
     *  verify. Shown until dismissed; never silently swallowed. */
    private val _noticeMessage = MutableStateFlow<String?>(null)
    val noticeMessage: StateFlow<String?> = _noticeMessage.asStateFlow()

    fun dismissNotice() {
        _noticeMessage.value = null
        viewModelScope.launch { prefs.setLlamaGpuFallbackNotice(false) }
    }

    /** Custom mirror sources (built-ins are prepended by the UI). */
    val mirrorCustom: StateFlow<List<ModelMirrorSource>> =
        prefs.mirrorCustomFlow()
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    val mirrorSelectedId: StateFlow<String?> =
        prefs.mirrorSelectedIdFlow()
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    fun selectMirror(id: String) {
        viewModelScope.launch { prefs.setSelectedMirror(id) }
    }

    /** Returns via [errorMessage] when the source is invalid or a duplicate. */
    fun addMirror(name: String, baseInput: String) {
        viewModelScope.launch {
            if (!prefs.addMirrorSource(name, baseInput)) {
                _errorMessage.value = context.getString(R.string.local_llm_mirror_add_invalid)
            }
        }
    }

    fun removeMirror(id: String) {
        viewModelScope.launch { prefs.removeMirrorSource(id) }
    }

    /** llama.cpp GPU offload mode (AUTO/CPU/GPU). */
    val llamaGpuMode: StateFlow<LocalGpuMode> =
        prefs.llamaGpuModeFlow()
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), LocalGpuMode.AUTO)

    fun setLlamaGpuMode(mode: LocalGpuMode) {
        viewModelScope.launch {
            prefs.setLlamaGpuMode(mode)
            prefs.setLlamaGpuFallbackNotice(false)
            if (runtime == LocalRuntime.LlamaCpp) probeAndCache()
        }
    }

    /** True when a GPU load/generation degraded to CPU; banner in the llama pane. */
    val llamaGpuFallback: StateFlow<Boolean> =
        prefs.llamaGpuFallbackFlow()
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), false)


    private val _accelerator = MutableStateFlow<String?>(null)
    val accelerator: StateFlow<String?> = _accelerator.asStateFlow()

    /** True (default) when the runtime is locked to CPU. Off lets the probe pick GPU/NNAPI/QNN.
     *  Auto-flipped to true by [me.rerere.rikkahub.RikkaHubApp] when the prior process exited
     *  with a native crash inside the runtime's JNI lib (see crashRecoveryAccelerator). */
    val forceCpu: StateFlow<Boolean> =
        prefs
            .forceCpuFlow(runtime)
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), true)

    /** Override for `EngineConfig.maxNumTokens`. null = use the per-model curated default
     *  from `LiteRtModelDefaults`. Persisted in `LocalRuntimePreferences`. */
    val maxNumTokensOverride: StateFlow<Int?> =
        prefs
            .maxNumTokensOverrideFlow(runtime)
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    /** Non-null when the prior process crashed inside the runtime; carries the accelerator
     *  label that crashed so the UI banner can name it. Cleared via [dismissCrashRecovery]. */
    val crashRecoveryAccelerator: StateFlow<String?> =
        prefs
            .crashRecoveryFlow(runtime)
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    /** Set of installed model filenames whose GPU vision encoder failed on this device.
     *  Surfaced in InstalledModelRow as a "Vision unavailable on this device — text-only"
     *  caption + a "Re-try vision" button that clears the flag so the next load attempts
     *  GPU vision again (useful after a GPU driver update). */
    val visionUnavailableSet: StateFlow<Set<String>> =
        prefs
            .visionUnavailableFlow(runtime)
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptySet())

    /** Integrity record per installed file: catalog-verified vs manual/imported. */
    val modelIntegrity: StateFlow<Map<String, LocalRuntimePreferences.ModelIntegrity>> =
        prefs
            .modelIntegrityFlow(runtime)
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyMap())

    /** Last-known tok/s telemetry sample per model. Provider stamps a new sample after each
     *  successful stream. Settings renders "12.4 tok/s prefill · 2.7 tok/s decode" under the
     *  installed-model row; Doctor uses this to WARN when sustained decode tps is below the
     *  device's expected band. */
    val perfTelemetry: StateFlow<Map<String, LocalRuntimePreferences.PerfSample>> =
        prefs
            .perfTelemetryFlow(runtime)
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyMap())

    /** Whether the provider is currently enabled in persisted settings. */
    val providerEnabled: StateFlow<Boolean> =
        settingsStore.settingsFlow
            .map { settings ->
                settings.providers.firstOrNull { it.id == providerIdForRuntime() }?.enabled ?: false
            }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), false)

    /** File names of every model currently registered on the provider. The catalog UI
     *  uses this to render an "Installed" badge instead of an Install button when the
     *  catalog entry's `modelFile` already lives in `provider.models` (modelId == file
     *  name in the LiteRT case). */
    val installedModelFiles: StateFlow<Set<String>> =
        settingsStore.settingsFlow
            .map { settings ->
                settings.providers
                    .firstOrNull { it.id == providerIdForRuntime() }
                    ?.models
                    ?.map { it.modelId }
                    ?.toSet()
                    ?: emptySet()
            }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptySet())

    /**
     * The default model URL for the runtime.
     *
     * LiteRT default: litert-community/Qwen2.5-1.5B-Instruct — q8 multi-prefill variant
     * (~1.5 GB on disk). Present in Google Gallery's 1_0_13 allowlist, which is built
     * against LiteRT-LM 0.11.0 — the same version we ship. Public and ungated (Apache-2.0).
     *
     * paulsp94/Qwen3.5-2B-LiteRT-LM was dropped: that model is packaged for a different
     * runtime version and throws FAILED_PRECONDITION: No KV cache inputs found on 0.11.0.
     */
    private val defaultModelUrl: String
        get() =
            when (runtime) {
                LocalRuntime.LiteRT ->
                    "https://huggingface.co/litert-community/Qwen2.5-1.5B-Instruct/resolve/main/Qwen2.5-1.5B-Instruct_multi-prefill-seq_q8_ekv4096.litertlm"
                LocalRuntime.LlamaCpp ->
                    me.rerere.llamacpp.LlamaCppCatalog.ENTRIES.first().resolveUrl()
            }

    /** Currently only LiteRT is wired; the helper exists so a future runtime can fan out
     *  by adding a `when` arm without touching every flow above. */
    private fun providerIdForRuntime(): kotlin.uuid.Uuid =
        when (runtime) {
            LocalRuntime.LiteRT -> LITERT_PROVIDER_ID
            LocalRuntime.LlamaCpp -> LLAMACPP_PROVIDER_ID
        }

    init {
        viewModelScope.launch {
            refreshFromDisk()
            migrateExistingModelMetadata()
        }
    }

    /**
     * One-shot startup migration for users who installed LiteRT models BEFORE the
     * ability auto-detect landed. Walks the persisted [ProviderSetting.LiteRtLocal]
     * models list and adds (never removes) capabilities the catalog declares. Idempotent
     * — re-running finds nothing to change and exits without a write. Migration runs
     * each time Settings → LiteRT mounts; cheap (in-memory comparison + at most one
     * DataStore write).
     */
    private suspend fun migrateExistingModelMetadata() {
        val targetId = providerIdForRuntime()
        val provider =
            settingsStore.settingsFlow.value.providers
                .firstOrNull { it.id == targetId } ?: return
        if (provider.models.isEmpty()) return
        val originals = provider.models.toList()
        var anyChange = false
        val patched =
            originals.map { model ->
                val current =
                    LiteRtModelMetadata.Capabilities(
                        inputModalities = model.inputModalities,
                        abilities = model.abilities,
                    )
                val target = deriveLocalModelCapabilities(runtime, model.modelId)
                val merged = LiteRtModelMetadata.mergeAdditive(current, target)
                if (merged.inputModalities == model.inputModalities &&
                    merged.abilities == model.abilities
                ) {
                    model
                } else {
                    anyChange = true
                    model.copy(
                        inputModalities = merged.inputModalities,
                        abilities = merged.abilities,
                    )
                }
            }
        if (!anyChange) return
        val changedCount = patched.indices.count { patched[it] != originals[it] }
        settingsStore.update { old ->
            old.copy(
                providers =
                    old.providers.map { p ->
                        if (p.id == targetId) {
                            var next = p
                            patched.forEach { newModel -> next = next.editModel(newModel) }
                            next
                        } else {
                            p
                        }
                    },
            )
        }
        AppLog.i(
            "SettingLocalLlmVM",
            "migrateExistingModelMetadata: patched $changedCount model(s) to add catalog-declared abilities/modalities",
        )
    }

    private suspend fun refreshFromDisk() {
        val installed = prefs.installedModels(runtime)

        // Scan for stale HTML files or files with invalid magic bytes masquerading as model
        // binaries. HTML files land when a previous download received an HTML error page
        // (e.g. HF viewer URL). All-zero prefixes land from the old sparse-fill resume bug.
        val brokenFiles =
            installed.entries.filter { (fileName, path) ->
                runCatching {
                    val f = java.io.File(path)
                    if (!f.exists()) return@runCatching false
                    f.inputStream().use { stream ->
                        val buf = ByteArray(64)
                        val n = stream.read(buf)
                        if (n <= 0) return@runCatching false
                        val sample = String(buf, 0, n, Charsets.UTF_8).trimStart().lowercase()
                        val isHtml =
                            sample.startsWith("<!doctype") ||
                                sample.startsWith("<html") ||
                                sample.startsWith("<head") ||
                                sample.startsWith("<?xml")
                        if (isHtml) return@runCatching true
                        // Magic-byte check: file must look like a valid model for its extension.
                        val ext = fileName.substringAfterLast('.', "").lowercase()
                        !ModelInstall.isValidMagicForExtension(ext, buf.copyOf(n))
                    }
                }.getOrDefault(false)
            }
        if (brokenFiles.isNotEmpty()) {
            var failed = 0
            for ((fileName, path) in brokenFiles) {
                val file = java.io.File(path)
                // Only drop the entry when the broken file is actually gone:
                // a failed delete must keep the entry (so the user can retry)
                // instead of orphaning the file on disk.
                if (!file.exists() || runCatching { file.delete() }.getOrDefault(false)) {
                    prefs.removeInstalledModel(runtime, fileName)
                    updateMyProvider { p ->
                        val modelToRemove = p.models.firstOrNull { it.modelId == fileName }
                        if (modelToRemove != null) p.delModel(modelToRemove) else p
                    }
                } else {
                    AppLog.e("LocalLlmVM", "could not delete broken model file $path")
                    failed++
                }
            }
            _errorMessage.value =
                if (failed == 0) {
                    "Removed ${brokenFiles.size} broken model file(s) (HTML response or invalid magic bytes). Re-download to retry."
                } else {
                    "Removed ${brokenFiles.size - failed} of ${brokenFiles.size} broken model file(s); $failed could not be deleted. Re-download to retry."
                }
            return
        }

        // brokenFiles was empty here (non-empty branch returned above), so use the already-read map.
        val finalInstalled = installed

        // Reconcile: any disk-side model that isn't in provider.models gets added.
        // Backfills downloads that landed before the persistence fix at commit 75ea6443.
        val targetId = providerIdForRuntime()
        val currentProvider =
            settingsStore.settingsFlow.value.providers
                .firstOrNull { it.id == targetId }
        if (currentProvider != null) {
            val knownModelIds = currentProvider.models.map { it.modelId }.toSet()
            val missing = finalInstalled.keys.filter { it !in knownModelIds }
            for (fileName in missing) {
                val caps = deriveLocalModelCapabilities(runtime, fileName)
                val model =
                    Model(
                        modelId = fileName,
                        displayName = fileName,
                        inputModalities = caps.inputModalities,
                        abilities = caps.abilities,
                    )
                updateMyProvider { provider -> provider.addModel(model) }
            }
        }

        // Restore cached accelerator so the UI can display it without re-probing.
        _accelerator.value = prefs.acceleratorFlow(runtime).first()
    }

    private suspend fun probeAndCache(): String {
        val forceCpuNow = prefs.forceCpu(runtime)
        val accel =
            when (runtime) {
                LocalRuntime.LiteRT -> AcceleratorProbe.probeLiteRt(context, forceCpu = forceCpuNow)
                LocalRuntime.LlamaCpp -> {
                    val mode = prefs.llamaGpuMode()
                    val adreno = me.rerere.locallm.LocalGpuDecision.isAdrenoClass(
                        socManufacturer = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.S) {
                            android.os.Build.SOC_MANUFACTURER
                        } else {
                            null
                        },
                        socModel = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.S) {
                            android.os.Build.SOC_MODEL
                        } else {
                            null
                        },
                        hardware = android.os.Build.HARDWARE,
                        board = android.os.Build.BOARD,
                    )
                    if (me.rerere.locallm.LocalGpuDecision.gpuLayers(mode, adreno) <= 0) {
                        "CPU"
                    } else {
                        // Display what the loaded backends actually offer, not what
                        // the SoC strings suggest: no vendor libOpenCL.so means the
                        // OpenCL module never loaded and inference runs on CPU.
                        val backend = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                            runCatching {
                                me.rerere.llamacpp.LlamaCppJni.initBackends(
                                    context.applicationInfo.nativeLibraryDir,
                                )
                                me.rerere.llamacpp.LlamaCppJni.gpuBackendName()
                            }.getOrNull()
                        }
                        if (backend.isNullOrBlank()) "CPU" else "GPU (OpenCL)"
                    }
                }
            }
        prefs.setAccelerator(runtime, accel)
        _accelerator.value = accel
        return accel
    }

    /** Flip the runtime's force-CPU override AND re-probe so the cached accelerator
     *  flips with it. Off → next probe picks GPU/NNAPI/QNN; on → CPU. Called from the
     *  "Try GPU acceleration" toggle on the LiteRT settings page. */
    fun setForceCpu(force: Boolean) {
        viewModelScope.launch {
            prefs.setForceCpu(runtime, force)
            prefs.clearAccelerator(runtime)
            _accelerator.value = null
            probeAndCache()
        }
    }

    /** Acknowledge the crash-recovery banner — clears the persisted notice so it
     *  doesn't show again on the next launch. */
    fun dismissCrashRecovery() {
        viewModelScope.launch { prefs.clearCrashRecovery(runtime) }
    }

    /** Set the max-context override. Pass null to clear and revert to the curated default. */
    fun setMaxNumTokensOverride(value: Int?) {
        viewModelScope.launch { prefs.setMaxNumTokensOverride(runtime, value) }
    }

    /** Clear the "vision unavailable" flag for [fileName] so the next inference attempts the
     *  GPU vision encoder again. Used by the "Re-try vision" button — the user opts back in
     *  after a GPU driver update or a ROM change. If the encoder fails again, the runtime
     *  will re-stamp the flag automatically. */
    fun retryVisionEncoder(fileName: String) {
        viewModelScope.launch { prefs.clearVisionUnavailable(runtime, fileName) }
    }

    /**
     * Mutates the LiteRtLocal ProviderSetting in the persisted settings store.
     * Identity is established by the stable provider ID constant, not by position.
     */
    private suspend fun updateMyProvider(transform: (ProviderSetting) -> ProviderSetting) {
        val targetId = providerIdForRuntime()
        settingsStore.update { old ->
            old.copy(
                providers =
                    old.providers.map { p ->
                        if (p.id == targetId) transform(p) else p
                    },
            )
        }
    }

    fun reDetectAccelerator() {
        viewModelScope.launch {
            prefs.clearAccelerator(runtime)
            _accelerator.value = null
            probeAndCache()
        }
    }

    fun startDefaultDownload() {
        _errorMessage.value = null
        viewModelScope.launch {
            val url = defaultModelUrl
            val mem = MemoryGuard.canLoad(context, modelFileBytes = estimatedSize(runtime))
            if (mem is MemoryGuard.Decision.TooLarge) {
                _errorMessage.value =
                    context.getString(
                        R.string.local_llm_insufficient_memory_format,
                        mem.requiredFreeBytes / 1_000_000,
                        mem.modelFileBytes / 1_000_000,
                        mem.availMemBytes / 1_000_000,
                    )
                return@launch
            }
            executeDownload(url)
        }
    }

    fun startManualDownload(url: String) {
        // Normalise HuggingFace blob URLs → resolve URLs before validation and download.
        // A user pasting the HF viewer URL (/blob/main/<file>) gets a 200 OK that returns
        // HTML, not the model binary. Normalising first makes both URL forms work.
        val normalizedUrl = ModelInstall.normalizeHuggingFaceUrl(url)
        if (!ModelInstall.isValidDownloadUrl(normalizedUrl)) {
            _errorMessage.value = context.getString(R.string.local_llm_invalid_url)
            return
        }
        _errorMessage.value = null
        viewModelScope.launch { executeDownload(normalizedUrl) }
    }

    /**
     * Core download loop shared by [startDefaultDownload] and [startManualDownload].
     * Streams progress into [_downloadProgress], registers the finished file in
     * [LocalRuntimePreferences] and the provider's models list, then calls [refreshFromDisk].
     */
    private suspend fun executeDownload(url: String) {
        val fileName = ModelInstall.extractFileNameFromUrl(url)
        val baseDir = ModelInstall.localModelsDir(context)
        val target = ModelInstall.targetFile(baseDir, runtime, fileName)
        // Belt-and-braces against any future throw from inside the flow layers we
        // don't fully control (OkHttp interceptors, Coroutine cancellation racing the
        // socket close, ...). The flow itself catches IOException and emits Progress.Failed,
        // but a CancellationException or RuntimeException from a deeper layer would
        // propagate through .collect{} to this Main-context coroutine and crash the
        // process. Treat any non-cancellation throw as a download failure.
        try {
            collectDownloadProgress(url, fileName, target)
        } catch (cancel: kotlinx.coroutines.CancellationException) {
            // Cancellation is normal — user navigated away or hit Cancel. Don't surface.
            _downloadProgress.value = null
            throw cancel
        } catch (t: Throwable) {
            AppLog.w("LocalLlmVM", "Uncaught download failure", t)
            _downloadProgress.value = null
            _errorMessage.value = "Download failed: ${t::class.simpleName}: ${t.message ?: ""}"
        }
    }

    private suspend fun collectDownloadProgress(
        url: String,
        fileName: String,
        target: java.io.File,
    ) {
        val mirror = prefs.selectedMirror()
        val expected = catalogExpectation(url)
        ModelInstall.download(
            client = httpClient,
            url = url,
            target = target,
            expectedSizeBytes = expected?.first,
            expectedSha256 = expected?.second,
            mirror = mirror,
        ).collect { p ->
            when (p) {
                is ModelInstall.Progress.Started -> {
                    _downloadProgress.value = Progress(0, 0L, p.totalBytes)
                }

                is ModelInstall.Progress.Tick -> {
                    val total = p.totalBytes
                    val pct =
                        if (total != null && total > 0) {
                            ((p.bytesRead * 100) / total).toInt()
                        } else {
                            0
                        }
                    _downloadProgress.value = Progress(pct, p.bytesRead, total)
                }

                is ModelInstall.Progress.FellBack -> {
                    // Append rather than replace: a later manual-sha256 notice must
                    // not erase the fact that the mirror failed (or vice versa).
                    val fallbackNotice = context.getString(
                        R.string.local_llm_mirror_fallback_format,
                        p.failedHost,
                    )
                    _noticeMessage.value = listOfNotNull(_noticeMessage.value, fallbackNotice)
                        .joinToString("\n")
                }

                is ModelInstall.Progress.Done -> {
                    _downloadProgress.value = null
                    if (expected?.second == null && p.sha256 != null) {
                        // No registered hash for this file: surface the actual hash so
                        // the user can verify a source they chose themselves. Append
                        // so an earlier mirror-fallback notice stays visible.
                        val shaNotice = context.getString(
                            R.string.local_llm_manual_sha256_format,
                            fileName,
                            p.sha256,
                        )
                        _noticeMessage.value = listOfNotNull(_noticeMessage.value, shaNotice)
                            .joinToString("\n")
                    }
                    prefs.addInstalledModel(
                        runtime,
                        fileName,
                        p.file.absolutePath,
                        verified = expected?.second != null,
                        sha256 = p.sha256,
                    )
                    val caps = deriveLocalModelCapabilities(runtime, fileName)
                    val model =
                        Model(
                            modelId = fileName,
                            displayName = fileName,
                            inputModalities = caps.inputModalities,
                            abilities = caps.abilities,
                        )
                    // Re-downloading a file already registered updates that entry in place
                    // instead of appending a same-modelId duplicate (see registerInstalledModel).
                    updateMyProvider { provider -> registerInstalledModel(provider, model) }
                    // Enable the provider automatically after the first successful download.
                    updateMyProvider { provider -> enableAfterFirstDownload(provider) }
                    refreshFromDisk()
                }

                is ModelInstall.Progress.Failed -> {
                    _downloadProgress.value = null
                    _errorMessage.value = when (val cause = p.cause) {
                        is ModelInstall.AlreadyDownloadingException -> context.getString(
                            R.string.local_llm_already_downloading_format,
                            cause.fileName,
                        )
                        else -> cause.message.orEmpty()
                    }
                }
            }
        }
    }

    fun clearError() {
        _errorMessage.value = null
    }

    /**
     * Register a locally-imported model file (already copied into the models dir by the
     * import UI) with the runtime preferences and the LiteRT provider, then refresh the
     * installed-model list. Mirrors the registration done after a successful download
     * (see [collectDownloadProgress]).
     *
     * The on-disk file is re-validated by header magic before anything is registered:
     * the copy step validates before renaming, but registration must not trust that
     * alone. Returns false (and records [errorMessage]) when the file fails validation,
     * so the caller never reports a success for a file that cannot load.
     */
    suspend fun registerImportedModel(
        fileName: String,
        absolutePath: String,
    ): Boolean {
        val ext = fileName.substringAfterLast('.', "").lowercase()
        if (!ModelInstall.isValidModelFile(java.io.File(absolutePath), ext)) {
            AppLog.w("LocalLlmVM", "Imported model failed header validation, not registering: $absolutePath")
            _errorMessage.value = "Imported file is not a valid .$ext model: $fileName"
            return false
        }
        val sha256 = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            runCatching { ModelInstall.sha256Hex(java.io.File(absolutePath)) }.getOrNull()
        }
        prefs.addInstalledModel(
            runtime,
            fileName,
            absolutePath,
            verified = false,
            sha256 = sha256,
        )
        if (sha256 != null) {
            _noticeMessage.value = context.getString(
                R.string.local_llm_manual_sha256_format,
                fileName,
                sha256,
            )
        }
        val caps = deriveLocalModelCapabilities(runtime, fileName)
        val model =
            Model(
                modelId = fileName,
                displayName = fileName,
                inputModalities = caps.inputModalities,
                abilities = caps.abilities,
            )
        updateMyProvider { provider -> registerInstalledModel(provider, model) }
        // Enable the provider automatically after a successful import, same as a download.
        updateMyProvider { provider -> enableAfterFirstDownload(provider) }
        refreshFromDisk()
        return true
    }

    /**
     * Delete an installed model file from disk and remove it from the provider's model list.
     * Handles the full three-step cleanup: disk file, LocalRuntimePreferences, provider.models.
     */
    fun deleteModel(fileName: String) {
        viewModelScope.launch {
            val installed = prefs.installedModels(runtime)
            val path = installed[fileName]
            if (path != null) {
                val file = java.io.File(path)
                // The model entry is only dropped when the file is actually gone:
                // a failed delete must keep the entry (so the user can retry)
                // instead of orphaning the file on disk with no way to remove it.
                if (file.exists() && !runCatching { file.delete() }.getOrDefault(false)) {
                    AppLog.e("LocalLlmVM", "deleteModel: could not delete model file $path")
                    _errorMessage.value = context.getString(R.string.local_llm_delete_failed, fileName)
                    return@launch
                }
                // Also clean up any leftover partial file from a previous interrupted download.
                val partial = java.io.File("$path.partial")
                if (partial.exists() && !runCatching { partial.delete() }.getOrDefault(false)) {
                    AppLog.w("LocalLlmVM", "deleteModel: could not delete partial file ${partial.absolutePath}")
                }
            }
            prefs.removeInstalledModel(runtime, fileName)
            updateMyProvider { p ->
                val modelToRemove = p.models.firstOrNull { it.modelId == fileName }
                if (modelToRemove != null) p.delModel(modelToRemove) else p
            }
            _errorMessage.value = null
        }
    }

    /**
     * Update the display name shown in the chat model picker.
     * Does NOT change modelId or the on-disk filename — the file lookup stays intact.
     */
    fun renameModel(
        modelId: String,
        newDisplayName: String,
    ) {
        if (newDisplayName.isBlank()) return
        viewModelScope.launch {
            updateMyProvider { p ->
                val current =
                    p.models.firstOrNull { it.modelId == modelId }
                        ?: return@updateMyProvider p
                p.editModel(current.copy(displayName = newDisplayName.trim()))
            }
        }
    }

    private fun estimatedSize(rt: LocalRuntime): Long =
        when (rt) {
            // Gallery allowlist sizeInBytes = 1_597_931_520 (~1.49 GB) + 200 MB safety pad.
            LocalRuntime.LiteRT -> 1_800_000_000L
            LocalRuntime.LlamaCpp -> me.rerere.llamacpp.LlamaCppCatalog.ENTRIES.first().sizeBytes + 200_000_000L
        }
}

/**
 * Auto-enable transform applied after a model download/import completes: local-runtime
 * provider settings (LiteRT, llama.cpp) flip to `enabled = true` so the just-installed model
 * becomes usable without a second trip to Settings. Everything else passes through unchanged;
 * a total function over [ProviderSetting] so it is directly unit-testable.
 */
internal fun enableAfterFirstDownload(provider: ProviderSetting): ProviderSetting =
    when (provider) {
        is ProviderSetting.LiteRtLocal -> provider.copy(enabled = true)
        is ProviderSetting.LlamaCppLocal -> provider.copy(enabled = true)
        else -> provider
    }

/**
 * Registers a just-installed local model on [provider]. [ProviderSetting.addModel] is a plain
 * append, so calling it for a file name that already has a registered [Model] would leave two
 * entries with the same `modelId` but different [Model.id]s — the older an unreachable ghost
 * that id-keyed deletion can never clean up. When an existing model already has [model]'s
 * `modelId`, update that entry in place (keeping its [Model.id]) instead of appending.
 */
internal fun registerInstalledModel(provider: ProviderSetting, model: Model): ProviderSetting {
    val existing = provider.models.firstOrNull { it.modelId == model.modelId }
    return if (existing != null) {
        provider.editModel(model.copy(id = existing.id))
    } else {
        provider.addModel(model)
    }
}

/**
 * Runtime-aware capability derivation for an installed model file. LiteRT routes through the
 * catalog-driven [LiteRtModelMetadata.deriveCapabilities]. llama.cpp has no vision support in
 * this build, so it always reports TEXT-only input (routing a GGUF through the LiteRT table
 * could wrongly grant IMAGE); TOOL is assumed, REASONING comes from a matching
 * [me.rerere.llamacpp.LlamaCppCatalog] entry's `thinking` tag.
 */
internal fun deriveLocalModelCapabilities(
    runtime: LocalRuntime,
    fileName: String,
): LiteRtModelMetadata.Capabilities =
    when (runtime) {
        LocalRuntime.LiteRT -> LiteRtModelMetadata.deriveCapabilities(fileName)
        LocalRuntime.LlamaCpp -> {
            val tags =
                me.rerere.llamacpp.LlamaCppCatalog.ENTRIES
                    .firstOrNull { it.file == fileName }
                    ?.tags
                    .orEmpty()
            LiteRtModelMetadata.Capabilities(
                inputModalities = listOf(Modality.TEXT),
                abilities =
                    buildList {
                        add(ModelAbility.TOOL)
                        if ("thinking" in tags) add(ModelAbility.REASONING)
                    },
            )
        }
    }

/** Registered (size, sha256) for a catalog file, whichever runtime's catalog lists
 *  it. Only a URL identical to the entry's [resolveUrl] (same repo + file) gets the
 *  expectation: a same-named file pasted from another repo/revision is a different
 *  binary and must not be verified against the catalog; it returns null and
 *  surfaces its hash instead. */
internal fun catalogExpectation(url: String): Pair<Long, String?>? {
    me.rerere.llamacpp.LlamaCppCatalog.ENTRIES.firstOrNull { it.resolveUrl() == url }
        ?.let { return it.sizeBytes to it.sha256 }
    me.rerere.locallm.litert.LiteRtCatalog.ENTRIES.firstOrNull { it.resolveUrl() == url }
        ?.let { return it.sizeBytes to it.sha256 }
    return null
}
