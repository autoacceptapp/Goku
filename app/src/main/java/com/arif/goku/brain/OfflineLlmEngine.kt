package com.arif.goku.brain

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.provider.OpenableColumns
import com.arif.goku.data.db.PersonaEntity
import com.arif.goku.persona.PersonaPromptBuilder
import com.google.mediapipe.tasks.genai.llminference.LlmInference
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

enum class OfflineLlmStage {
    NOT_INSTALLED,
    IMPORTING,
    DOWNLOADING,
    READY,
    ERROR
}

data class OfflineModelPreset(
    val id: String,
    val title: String,
    val badge: String,
    val huggingFaceRepo: String,
    val fallbackFileName: String,
    val fallbackUrl: String,
    val approxSizeMb: Int,
    val minExpectedBytes: Long,
    val description: String
)

data class ResolvedModelArtifact(
    val downloadUrl: String,
    val fileName: String,
    val expectedExactBytes: Long?
)

data class OfflineModelVerificationResult(
    val isInstalled: Boolean,
    val isFileValid: Boolean,
    val isHeaderValid: Boolean,
    val isSizeVerified: Boolean,
    val isEngineLoaded: Boolean,
    val modelFileName: String = "",
    val sizeMb: Float = 0f,
    val statusMessage: String
)

data class OfflineLlmState(
    val stage: OfflineLlmStage = OfflineLlmStage.NOT_INSTALLED,
    val modelFileName: String = "",
    val modelSizeMb: Float = 0f,
    val progressPercent: Int = 0,
    val isEngineLoaded: Boolean = false,
    val isVerified: Boolean = false,
    val activePresetId: String = "",
    val statusMessage: String = "No local .task / .litertlm model imported yet."
)

/**
 * Phase 4 Offline Local LLM Engine (`LiteRT-LM` / MediaPipe Tasks GenAI `LlmInference`).
 *
 * Manages quantized on-device models (e.g., Gemma `.task` / `.litertlm` / `.bin`) inside
 * `context.filesDir/llm_model` so the APK stays lightweight.
 * - Supports zero-permission SAF file import (`OpenDocument`) from local storage/Downloads.
 * - Supports optional Wi-Fi HTTPS model download with live progress & size validation.
 * - Lazily initializes `LlmInference` on IO thread and generates offline Hinglish/Hindi responses.
 */
class OfflineLlmEngine(context: Context) {

    private val appContext = context.applicationContext
    private val modelDir = File(appContext.filesDir, MODEL_DIR_NAME)
    private val inferenceMutex = Mutex()
    private val activeDownload = AtomicReference<Call?>(null)

    private var llmInference: LlmInference? = null
    private var loadedModelPath: String? = null

    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(25, TimeUnit.SECONDS)
        .readTimeout(120, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .build()

    private val _state = MutableStateFlow(inspectModelState())
    val state: StateFlow<OfflineLlmState> = _state.asStateFlow()

    fun isModelAvailable(): Boolean = findInstalledModelFile() != null

    fun refreshState(): OfflineLlmState {
        val current = inspectModelState()
        _state.value = current
        return current
    }

    /**
     * Imports a user-selected quantized `.task` / `.litertlm` / `.bin` model via SAF Uri
     * into `context.filesDir/llm_model`.
     */
    suspend fun importModelFromUri(uri: Uri): Result<String> = withContext(Dispatchers.IO) {
        val rawName = resolveDisplayName(uri) ?: "local_gemma_model.task"
        val safeName = sanitizeModelFileName(rawName)
        if (!hasAllowedExtension(safeName)) {
            return@withContext Result.failure(
                IllegalArgumentException("Sirf .task, .litertlm, ya .bin quantized LLM model file select karein.")
            )
        }

        _state.update {
            it.copy(
                stage = OfflineLlmStage.IMPORTING,
                progressPercent = 10,
                statusMessage = "Importing $safeName into local vault…"
            )
        }

        try {
            closeEngine()
            clearExistingModels()
            modelDir.mkdirs()

            val targetFile = File(modelDir, safeName)
            val canonicalRoot = modelDir.canonicalPath + File.separator
            if (!targetFile.canonicalPath.startsWith(canonicalRoot)) {
                throw SecurityException("Blocked invalid model file path.")
            }

            appContext.contentResolver.openInputStream(uri)?.use { input ->
                FileOutputStream(targetFile).use { output ->
                    val buffer = ByteArray(64 * 1024)
                    var copied = 0L
                    while (true) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        output.write(buffer, 0, read)
                        copied += read
                    }
                    if (copied < MIN_VALID_MODEL_BYTES) {
                        targetFile.delete()
                        throw IllegalArgumentException("Selected file bahut chhoti hai — valid quantized model nahi lag rahi.")
                    }
                }
            } ?: throw IllegalStateException("File open nahi ho paayi.")

            val metaFile = metadataFile()
            writeModelMetadata(
                file = targetFile,
                expectedBytes = targetFile.length(),
                sourceUrl = "local_import"
            )
            if (!validateModelFileHeader(targetFile)) {
                targetFile.delete()
                metaFile.delete()
                throw IllegalArgumentException("Selected file corrupt ya valid .task/.litertlm model header nahi hai.")
            }

            val refreshed = inspectModelState()
            _state.value = refreshed
            Result.success("Offline AI model '$safeName' (${String.format(Locale.US, "%.1f", refreshed.modelSizeMb)} MB) verified & ready!")
        } catch (ce: kotlinx.coroutines.CancellationException) {
            throw ce
        } catch (e: Exception) {
            _state.update {
                it.copy(
                    stage = OfflineLlmStage.ERROR,
                    progressPercent = 0,
                    statusMessage = e.message ?: "Model import fail hua."
                )
            }
            Result.failure(e)
        }
    }

    /**
     * 1-click download of a curated latest open-weight LiteRT/MediaPipe model preset.
     * Resolves the freshest `.task` file & exact byte size via HuggingFace's public API,
     * falling back cleanly to the verified direct resolve URL if tree listing fails.
     */
    suspend fun downloadPresetModel(
        presetId: String = DEFAULT_PRESET_ID,
        allowMobileData: Boolean = true
    ): Result<String> = withContext(Dispatchers.IO) {
        val preset = CURATED_MODELS.firstOrNull { it.id == presetId } ?: CURATED_MODELS.first()
        if (!isNetworkAvailable()) {
            return@withContext Result.failure(
                IllegalStateException("Internet offline hai — ${preset.title} download ke liye network connect karein.")
            )
        }
        if (!allowMobileData && !isWifiConnected()) {
            return@withContext Result.failure(
                IllegalStateException("Wi-Fi only mode ON hai. Wi-Fi connect karein ya Mobile Data downloads allow karein.")
            )
        }

        _state.update {
            it.copy(
                stage = OfflineLlmStage.DOWNLOADING,
                progressPercent = 0,
                activePresetId = preset.id,
                statusMessage = "Checking latest ${preset.title} release (~${preset.approxSizeMb} MB)…"
            )
        }

        val resolved = resolveLatestRepoArtifact(
            repoId = preset.huggingFaceRepo,
            fallbackUrl = preset.fallbackUrl,
            fallbackFileName = preset.fallbackFileName
        )

        downloadModel(
            rawUrl = resolved.downloadUrl,
            allowMobileData = allowMobileData,
            expectedExactBytes = resolved.expectedExactBytes,
            minValidBytes = preset.minExpectedBytes,
            presetId = preset.id,
            preferredFileName = resolved.fileName
        )
    }

    /**
     * Downloads a quantized model over Wi-Fi from a user-supplied HTTPS URL.
     */
    suspend fun downloadModelOverWifi(rawUrl: String): Result<String> =
        downloadModel(rawUrl = rawUrl, allowMobileData = false)

    /**
     * Downloads a quantized `.task` / `.litertlm` / `.bin` model over any active network
     * (or Wi-Fi only if `allowMobileData == false`) with strict byte-length & magic-header validation.
     */
    suspend fun downloadModel(
        rawUrl: String,
        allowMobileData: Boolean = true,
        expectedExactBytes: Long? = null,
        minValidBytes: Long = MIN_VALID_MODEL_BYTES,
        presetId: String = "",
        preferredFileName: String? = null
    ): Result<String> = withContext(Dispatchers.IO) {
        val trimmedUrl = rawUrl.trim()
        if (!trimmedUrl.startsWith("https://", ignoreCase = true)) {
            return@withContext Result.failure(
                IllegalArgumentException("Sirf secure https:// direct model link (.task / .litertlm) allow hai.")
            )
        }
        if (!isNetworkAvailable()) {
            return@withContext Result.failure(
                IllegalStateException("Internet offline hai. Network connect karke dobara try karein.")
            )
        }
        if (!allowMobileData && !isWifiConnected()) {
            return@withContext Result.failure(
                IllegalStateException("Wi-Fi connect karein ya Mobile Data downloads ON karein.")
            )
        }

        val urlFileName = preferredFileName?.ifBlank { null }
            ?: trimmedUrl.substringAfterLast('/').substringBefore('?').ifBlank { "local_llm.task" }
        val safeName = sanitizeModelFileName(
            if (hasAllowedExtension(urlFileName)) urlFileName else "$urlFileName.task"
        )
        val tempFile = File(appContext.cacheDir, "llm_download.tmp")
        val transportLabel = if (isWifiConnected()) "Wi-Fi" else "Mobile Data"

        try {
            _state.update {
                it.copy(
                    stage = OfflineLlmStage.DOWNLOADING,
                    progressPercent = 0,
                    activePresetId = presetId,
                    statusMessage = "Downloading $safeName ($transportLabel)…"
                )
            }

            val req = Request.Builder()
                .url(trimmedUrl)
                .header("User-Agent", "GokuAgent-Android/4.0")
                .get()
                .build()
            val call = httpClient.newCall(req)
            activeDownload.set(call)

            var verifiedExpectedBytes = expectedExactBytes ?: -1L
            call.execute().use { resp ->
                if (!resp.isSuccessful) {
                    throw IllegalStateException("Model download failed (HTTP ${resp.code}).")
                }
                val contentType = resp.header("Content-Type").orEmpty().lowercase()
                if (contentType.startsWith("text/html") || contentType.startsWith("application/json")) {
                    throw IllegalStateException("Download link HTML/JSON error page de raha hai (gated ya invalid link).")
                }
                val body = resp.body ?: throw IllegalStateException("Empty download stream.")
                val totalBytes = body.contentLength().coerceAtLeast(-1L)
                if (verifiedExpectedBytes <= 0L && totalBytes > 0L) {
                    verifiedExpectedBytes = totalBytes
                }

                body.byteStream().use { input ->
                    FileOutputStream(tempFile).use { output ->
                        val buf = ByteArray(64 * 1024)
                        var copied = 0L
                        var lastPct = -1
                        while (true) {
                            val r = input.read(buf)
                            if (r < 0) break
                            output.write(buf, 0, r)
                            copied += r
                            val denominator = when {
                                totalBytes > 0L -> totalBytes
                                verifiedExpectedBytes > 0L -> verifiedExpectedBytes
                                else -> -1L
                            }
                            if (denominator > 0L) {
                                val pct = ((copied * 100L) / denominator).toInt().coerceIn(0, 99)
                                if (pct != lastPct) {
                                    lastPct = pct
                                    val copiedMb = copied / (1024f * 1024f)
                                    val totalMb = denominator / (1024f * 1024f)
                                    _state.update {
                                        it.copy(
                                            progressPercent = pct,
                                            modelSizeMb = copiedMb,
                                            statusMessage = String.format(
                                                Locale.US,
                                                "Downloading %s… %d%% (%.1f / %.1f MB)",
                                                safeName,
                                                pct,
                                                copiedMb,
                                                totalMb
                                            )
                                        )
                                    }
                                }
                            }
                        }
                        if (totalBytes > 0L && copied != totalBytes) {
                            throw IllegalStateException(
                                "Download adhoora raha ($copied / $totalBytes bytes). Dobara try karein."
                            )
                        }
                        if (expectedExactBytes != null && expectedExactBytes > 0L && copied != expectedExactBytes) {
                            throw IllegalStateException(
                                "File size mismatch ($copied vs expected $expectedExactBytes bytes)."
                            )
                        }
                        if (copied < minValidBytes.coerceAtLeast(MIN_VALID_MODEL_BYTES)) {
                            throw IllegalStateException("Downloaded file valid model nahi hai (size too small).")
                        }
                    }
                }
            }

            if (!validateModelFileHeader(tempFile, safeName)) {
                throw IllegalStateException("Downloaded file corrupt ya invalid .task/.litertlm archive hai.")
            }

            closeEngine()
            clearExistingModels()
            modelDir.mkdirs()
            val dest = File(modelDir, safeName)
            if (!tempFile.renameTo(dest)) {
                tempFile.copyTo(dest, overwrite = true)
            }
            writeModelMetadata(
                file = dest,
                expectedBytes = if (verifiedExpectedBytes > 0L) verifiedExpectedBytes else dest.length(),
                sourceUrl = trimmedUrl
            )

            val refreshed = inspectModelState()
            _state.value = refreshed
            Result.success("Offline AI model '$safeName' (${String.format(Locale.US, "%.1f", refreshed.modelSizeMb)} MB) downloaded & verified!")
        } catch (ce: kotlinx.coroutines.CancellationException) {
            throw ce
        } catch (e: Exception) {
            _state.update {
                it.copy(
                    stage = OfflineLlmStage.ERROR,
                    progressPercent = 0,
                    statusMessage = e.message ?: "Model download error."
                )
            }
            Result.failure(e)
        } finally {
            activeDownload.set(null)
            tempFile.delete()
        }
    }

    /**
     * Verifies whether the installed local AI model exists, passes byte-size & magic-header checks,
     * and optionally tests loading MediaPipe `LlmInference` in RAM.
     */
    suspend fun verifyInstalledModel(testRuntimeLoad: Boolean = false): OfflineModelVerificationResult =
        withContext(Dispatchers.IO) {
            val file = findInstalledModelFile()
                ?: return@withContext OfflineModelVerificationResult(
                    isInstalled = false,
                    isFileValid = false,
                    isHeaderValid = false,
                    isSizeVerified = false,
                    isEngineLoaded = false,
                    statusMessage = "Offline Local AI model download nahi hua hai."
                ).also { _state.value = inspectModelState() }

            val sizeMb = file.length() / (1024f * 1024f)
            val headerOk = validateModelFileHeader(file, file.name)
            val metaExpected = readExpectedBytesMetadata(file.name)
            val sizeOk = file.length() >= MIN_VALID_MODEL_BYTES &&
                (metaExpected == null || metaExpected <= 0L || file.length() == metaExpected)

            if (!headerOk || !sizeOk) {
                val reason = if (!headerOk) "Header/archive invalid hai" else "File size incomplete hai"
                val bad = OfflineModelVerificationResult(
                    isInstalled = true,
                    isFileValid = false,
                    isHeaderValid = headerOk,
                    isSizeVerified = sizeOk,
                    isEngineLoaded = false,
                    modelFileName = file.name,
                    sizeMb = sizeMb,
                    statusMessage = "${file.name} corrupt lag rahi hai ($reason) — re-download karein."
                )
                _state.update {
                    it.copy(
                        stage = OfflineLlmStage.ERROR,
                        isVerified = false,
                        statusMessage = bad.statusMessage
                    )
                }
                return@withContext bad
            }

            var runtimeLoaded = llmInference != null && loadedModelPath == file.absolutePath
            var runtimeError: String? = null
            if (testRuntimeLoad && !runtimeLoaded) {
                inferenceMutex.withLock {
                    try {
                        ensureEngineLoaded(file)
                        runtimeLoaded = true
                    } catch (t: Throwable) {
                        runtimeError = t.message ?: t.javaClass.simpleName
                    }
                }
            }

            val message = when {
                testRuntimeLoad && runtimeLoaded ->
                    "Verified & Loaded: ${file.name} (${String.format(Locale.US, "%.1f", sizeMb)} MB) • LiteRT engine active"
                testRuntimeLoad && runtimeError != null ->
                    "File OK (${String.format(Locale.US, "%.1f", sizeMb)} MB), runtime load note: $runtimeError"
                else ->
                    "File Verified: ${file.name} (${String.format(Locale.US, "%.1f", sizeMb)} MB)"
            }

            _state.update {
                it.copy(
                    stage = OfflineLlmStage.READY,
                    modelFileName = file.name,
                    modelSizeMb = sizeMb,
                    progressPercent = 100,
                    isEngineLoaded = runtimeLoaded,
                    isVerified = headerOk && sizeOk && (!testRuntimeLoad || runtimeLoaded),
                    statusMessage = message
                )
            }

            OfflineModelVerificationResult(
                isInstalled = true,
                isFileValid = headerOk && sizeOk,
                isHeaderValid = headerOk,
                isSizeVerified = sizeOk,
                isEngineLoaded = runtimeLoaded,
                modelFileName = file.name,
                sizeMb = sizeMb,
                statusMessage = message
            )
        }

    fun cancelDownload() {
        activeDownload.getAndSet(null)?.cancel()
    }

    suspend fun deleteModel() = withContext(Dispatchers.IO) {
        cancelDownload()
        closeEngine()
        clearExistingModels()
        _state.value = inspectModelState()
    }

    /**
     * Generates an offline Hinglish/Hindi response using the local MediaPipe/LiteRT-LM model.
     */
    suspend fun generateOfflineReply(
        userQuery: String,
        memoryBlock: String = "",
        styleDirective: String = "",
        persona: PersonaEntity? = null
    ): Result<String> = withContext(Dispatchers.IO) {
        val modelFile = findInstalledModelFile()
            ?: return@withContext Result.failure(
                IllegalStateException("Offline AI model installed nahi hai. Settings -> Brain mein .task/.litertlm model import karein.")
            )

        inferenceMutex.withLock {
            try {
                val engine = ensureEngineLoaded(modelFile)
                val prompt = buildLocalPrompt(userQuery, memoryBlock, styleDirective, persona)
                val rawResponse = engine.generateResponse(prompt).orEmpty().trim()
                if (rawResponse.isBlank()) {
                    Result.failure(IllegalStateException("Local model ne khaali jawab diya."))
                } else {
                    Result.success(GeminiChatClient.sanitizeForSpeech(rawResponse))
                }
            } catch (t: Throwable) {
                Result.failure(
                    IllegalStateException(
                        "Offline Local AI runtime error: ${t.message ?: t.javaClass.simpleName}"
                    )
                )
            }
        }
    }

    private fun ensureEngineLoaded(modelFile: File): LlmInference {
        val existing = llmInference
        if (existing != null && loadedModelPath == modelFile.absolutePath) {
            return existing
        }
        closeEngineInternal()

        val options = LlmInference.LlmInferenceOptions.builder()
            .setModelPath(modelFile.absolutePath)
            .setMaxTokens(512)
            .build()

        val created = LlmInference.createFromOptions(appContext, options)
        llmInference = created
        loadedModelPath = modelFile.absolutePath
        _state.update { it.copy(isEngineLoaded = true) }
        return created
    }

    suspend fun closeEngine() = withContext(Dispatchers.IO) {
        inferenceMutex.withLock {
            closeEngineInternal()
        }
    }

    private fun closeEngineInternal() {
        try {
            llmInference?.close()
        } catch (_: Throwable) {
        }
        llmInference = null
        loadedModelPath = null
        _state.update { it.copy(isEngineLoaded = false) }
    }

    private fun findInstalledModelFile(): File? {
        if (!modelDir.exists()) return null
        return modelDir.listFiles()?.firstOrNull {
            it.isFile && hasAllowedExtension(it.name) && it.length() >= MIN_VALID_MODEL_BYTES
        }
    }

    private fun clearExistingModels() {
        try {
            modelDir.listFiles()?.forEach { it.delete() }
        } catch (_: Exception) {
        }
    }

    private fun inspectModelState(): OfflineLlmState {
        val file = findInstalledModelFile()
        return if (file != null) {
            val sizeMb = file.length() / (1024f * 1024f)
            val headerOk = validateModelFileHeader(file, file.name)
            val expectedBytes = readExpectedBytesMetadata(file.name)
            val sizeOk = expectedBytes == null || expectedBytes <= 0L || file.length() == expectedBytes
            val verified = headerOk && sizeOk
            OfflineLlmState(
                stage = if (verified) OfflineLlmStage.READY else OfflineLlmStage.ERROR,
                modelFileName = file.name,
                modelSizeMb = sizeMb,
                progressPercent = if (verified) 100 else 0,
                isEngineLoaded = llmInference != null && loadedModelPath == file.absolutePath,
                isVerified = verified,
                statusMessage = if (verified) {
                    "Local AI Ready & Verified: ${file.name} (${String.format(Locale.US, "%.1f", sizeMb)} MB)"
                } else {
                    "Installed model ${file.name} incomplete/corrupt lag raha hai — Verify ya Re-download karein."
                }
            )
        } else {
            OfflineLlmState(
                stage = OfflineLlmStage.NOT_INSTALLED,
                statusMessage = "Offline Reflex active. 1-Click se latest lightweight model download karein."
            )
        }
    }

    private fun resolveLatestRepoArtifact(
        repoId: String,
        fallbackUrl: String,
        fallbackFileName: String
    ): ResolvedModelArtifact {
        return try {
            val treeUrl = "https://huggingface.co/api/models/$repoId/tree/main"
            val req = Request.Builder()
                .url(treeUrl)
                .header("User-Agent", "GokuAgent-Android/4.0")
                .get()
                .build()
            httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    return ResolvedModelArtifact(fallbackUrl, fallbackFileName, null)
                }
                val raw = resp.body?.string().orEmpty()
                parseBestHuggingFaceTaskArtifact(repoId, raw)
                    ?: ResolvedModelArtifact(fallbackUrl, fallbackFileName, null)
            }
        } catch (_: Exception) {
            ResolvedModelArtifact(fallbackUrl, fallbackFileName, null)
        }
    }

    private fun metadataFile(): File = File(modelDir, MODEL_METADATA_FILE)

    private fun writeModelMetadata(file: File, expectedBytes: Long, sourceUrl: String) {
        runCatching {
            modelDir.mkdirs()
            val json = JSONObject().apply {
                put("fileName", file.name)
                put("actualBytes", file.length())
                put("expectedBytes", expectedBytes)
                put("sourceUrl", sourceUrl)
                put("installedAtMs", System.currentTimeMillis())
            }
            metadataFile().writeText(json.toString())
        }
    }

    private fun readExpectedBytesMetadata(fileName: String): Long? {
        return try {
            val meta = metadataFile()
            if (!meta.isFile) return null
            val obj = JSONObject(meta.readText())
            if (obj.optString("fileName") != fileName) return null
            obj.optLong("expectedBytes", -1L).takeIf { it > 0L }
        } catch (_: Exception) {
            null
        }
    }

    private fun resolveDisplayName(uri: Uri): String? {
        return try {
            appContext.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                ?.use { cursor ->
                    if (cursor.moveToFirst()) cursor.getString(0) else null
                }
        } catch (_: Exception) {
            null
        }
    }

    private fun isNetworkAvailable(): Boolean {
        val cm = appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return false
        val net = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(net) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }

    private fun isWifiConnected(): Boolean {
        val cm = appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return false
        val net = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(net) ?: return false
        return caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
    }

    private fun buildLocalPrompt(
        userQuery: String,
        memoryBlock: String,
        styleDirective: String,
        persona: PersonaEntity? = null
    ): String {
        return PersonaPromptBuilder.buildOfflineLlmPrompt(
            persona = persona,
            userQuery = userQuery,
            memoryBlock = memoryBlock,
            styleDirective = styleDirective
        )
    }

    companion object {
        const val MODEL_DIR_NAME = "llm_model"
        private const val MODEL_METADATA_FILE = "model_metadata.json"
        private const val MIN_VALID_MODEL_BYTES = 1024L * 1024L // 1 MB floor
        private val ALLOWED_EXTENSIONS = listOf(".task", ".litertlm", ".bin")
        const val DEFAULT_PRESET_ID = "smollm_135m_fast"

        val CURATED_MODELS = listOf(
            OfflineModelPreset(
                id = "smollm_135m_fast",
                title = "SmolLM 135M Fast",
                badge = "FAST ~140 MB",
                huggingFaceRepo = "litert-community/SmolLM-135M-Instruct",
                fallbackFileName = "SmolLM-135M-Instruct_seq128_q8_ekv1280.task",
                fallbackUrl = "https://huggingface.co/litert-community/SmolLM-135M-Instruct/resolve/main/SmolLM-135M-Instruct_seq128_q8_ekv1280.task",
                approxSizeMb = 140,
                minExpectedBytes = 50L * 1024L * 1024L,
                description = "Fastest lightweight offline model for quick Hinglish replies on any phone."
            ),
            OfflineModelPreset(
                id = "qwen25_05b_balanced",
                title = "Qwen 2.5 0.5B Smart",
                badge = "BALANCED ~520 MB",
                huggingFaceRepo = "litert-community/Qwen2.5-0.5B-Instruct",
                fallbackFileName = "Qwen2.5-0.5B-Instruct_multi-prefill-seq_q8_ekv1280.task",
                fallbackUrl = "https://huggingface.co/litert-community/Qwen2.5-0.5B-Instruct/resolve/main/Qwen2.5-0.5B-Instruct_multi-prefill-seq_q8_ekv1280.task",
                approxSizeMb = 520,
                minExpectedBytes = 200L * 1024L * 1024L,
                description = "Balanced reasoning, coding & Hinglish accuracy (4GB+ RAM recommended)."
            ),
            OfflineModelPreset(
                id = "qwen25_15b_pro",
                title = "Qwen 2.5 1.5B Pro",
                badge = "PRO ~1.6 GB",
                huggingFaceRepo = "litert-community/Qwen2.5-1.5B-Instruct",
                fallbackFileName = "Qwen2.5-1.5B-Instruct_multi-prefill-seq_q8_ekv4096.task",
                fallbackUrl = "https://huggingface.co/litert-community/Qwen2.5-1.5B-Instruct/resolve/main/Qwen2.5-1.5B-Instruct_multi-prefill-seq_q8_ekv4096.task",
                approxSizeMb = 1600,
                minExpectedBytes = 700L * 1024L * 1024L,
                description = "Highest quality offline chat & 4K context (8GB+ RAM, Wi-Fi recommended)."
            )
        )

        fun hasAllowedExtension(fileName: String): Boolean {
            val lower = fileName.lowercase()
            return ALLOWED_EXTENSIONS.any { lower.endsWith(it) }
        }

        fun sanitizeModelFileName(raw: String): String {
            return File(raw).name.replace(Regex("[^a-zA-Z0-9._-]"), "_").take(80)
        }

        fun parseBestHuggingFaceTaskArtifact(repoId: String, rawTreeJson: String): ResolvedModelArtifact? {
            if (rawTreeJson.isBlank()) return null
            return try {
                val arr = JSONArray(rawTreeJson)
                data class Candidate(val path: String, val size: Long, val score: Int)
                val candidates = mutableListOf<Candidate>()
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    if (obj.optString("type") != "file") continue
                    val path = obj.optString("path").trim()
                    val lower = path.lowercase()
                    if (!lower.endsWith(".task") && !lower.endsWith(".litertlm")) continue
                    val lfsSize = obj.optJSONObject("lfs")?.optLong("size", -1L) ?: -1L
                    val directSize = obj.optLong("size", -1L)
                    val size = if (lfsSize > 0L) lfsSize else directSize
                    var score = if (lower.endsWith(".task")) 100 else 60
                    if (lower.contains("q8")) score += 20
                    if (lower.contains("q4") || lower.contains("int4")) score += 15
                    if (lower.contains("multi-prefill")) score += 10
                    if (lower.contains("ekv1280")) score += 5
                    candidates.add(Candidate(path = path, size = size, score = score))
                }
                val best = candidates.maxByOrNull { it.score } ?: return null
                ResolvedModelArtifact(
                    downloadUrl = "https://huggingface.co/$repoId/resolve/main/${best.path}",
                    fileName = sanitizeModelFileName(best.path),
                    expectedExactBytes = best.size.takeIf { it > 0L }
                )
            } catch (_: Exception) {
                null
            }
        }

        fun validateModelFileHeader(file: File, fileNameOverride: String = file.name): Boolean {
            if (!file.isFile || file.length() < 64L) return false
            return try {
                val head = ByteArray(64)
                val read = FileInputStream(file).use { it.read(head) }
                if (read < 8) return false

                // Reject accidental HTML / JSON error responses saved as model files
                val prefixText = String(head, 0, read.coerceAtMost(32), Charsets.UTF_8)
                    .trimStart()
                    .lowercase()
                if (prefixText.startsWith("<!doc") ||
                    prefixText.startsWith("<html") ||
                    prefixText.startsWith("{")
                ) {
                    return false
                }

                // MediaPipe .task bundles are ZIP archives starting with PK\x03\x04
                if (fileNameOverride.lowercase().endsWith(".task")) {
                    return head[0] == 0x50.toByte() &&
                        head[1] == 0x4B.toByte() &&
                        head[2] == 0x03.toByte() &&
                        head[3] == 0x04.toByte()
                }
                true
            } catch (_: Exception) {
                false
            }
        }
    }
}
