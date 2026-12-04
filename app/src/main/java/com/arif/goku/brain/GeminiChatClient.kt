package com.arif.goku.brain

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.util.Base64
import com.arif.goku.action.ActionJsonParser
import com.arif.goku.action.GokuAction
import com.arif.goku.data.SecurePrefs
import com.arif.goku.data.db.PersonaEntity
import com.arif.goku.persona.PersonaPromptBuilder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

enum class BrainConnectionStatus {
    ONLINE,
    NO_API_KEY,
    OFFLINE
}

sealed class GeminiReplyResult {
    data class Success(
        val text: String,
        val spokenText: String,
        val action: GokuAction? = null
    ) : GeminiReplyResult()

    data class Error(
        val userMessage: String,
        val isCancelled: Boolean = false
    ) : GeminiReplyResult()
}

data class GeminiConnectionCheckResult(
    val internetConnected: Boolean,
    val transportLabel: String,
    val hasApiKey: Boolean,
    val isApiKeyValid: Boolean,
    val isSelectedModelAvailable: Boolean,
    val activeModel: String,
    val availableModels: List<String>,
    val latencyMs: Long = 0L,
    val statusMessage: String
)

private data class ConversationTurn(
    val role: String, // "user" or "model"
    val text: String
)

/**
 * Online Gemini REST API client for GokuAgent (Phase 2 Dual-Engine Action Ready).
 *
 * Replies in natural, friendly Hinglish/Hindi suitable for Hindi Text-to-Speech, and can
 * optionally emit a structured `<<<ACTION_JSON>>>` command block for the Dual-Engine ActionExecutor.
 * API key is sent strictly via the `x-goog-api-key` HTTP header (never in URL or logs).
 */
class GeminiChatClient(
    private val context: Context,
    private val securePrefs: SecurePrefs
) {
    private val httpClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .writeTimeout(15, TimeUnit.SECONDS)
        .build()

    private val activeChatCall = AtomicReference<Call?>(null)
    private val inFlightCalls = java.util.Collections.newSetFromMap(
        java.util.concurrent.ConcurrentHashMap<Call, Boolean>()
    )
    private val historyLock = Any()
    private val history = ArrayDeque<ConversationTurn>()

    fun checkBrainStatus(): BrainConnectionStatus {
        val apiKey = securePrefs.getGeminiApiKey()
        if (apiKey.isBlank()) return BrainConnectionStatus.NO_API_KEY
        return if (isNetworkAvailable()) {
            BrainConnectionStatus.ONLINE
        } else {
            BrainConnectionStatus.OFFLINE
        }
    }

    fun isNetworkAvailable(): Boolean {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return false
        val network = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(network) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }

    fun getNetworkTransportLabel(): String {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return "Offline"
        val network = cm.activeNetwork ?: return "Offline"
        val caps = cm.getNetworkCapabilities(network) ?: return "Offline"
        if (!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) return "Offline"
        return when {
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "Wi-Fi"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "Mobile Data"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "Ethernet"
            else -> "Online"
        }
    }

    /**
     * Verifies internet reachability, authenticates the saved Gemini API key against
     * `v1beta/models`, fetches the latest `generateContent`-capable Gemini models into
     * `SecurePrefs`, and confirms the active model endpoint responds cleanly.
     */
    suspend fun fetchLatestModelsAndVerify(): GeminiConnectionCheckResult = withContext(Dispatchers.IO) {
        val transport = getNetworkTransportLabel()
        val networkUp = isNetworkAvailable()
        val apiKey = securePrefs.getGeminiApiKey()
        val currentModel = securePrefs.getGeminiModel()

        if (apiKey.isBlank()) {
            return@withContext GeminiConnectionCheckResult(
                internetConnected = networkUp,
                transportLabel = transport,
                hasApiKey = false,
                isApiKeyValid = false,
                isSelectedModelAvailable = false,
                activeModel = currentModel,
                availableModels = securePrefs.getAvailableGeminiModels(),
                statusMessage = "Gemini API Key set nahi hai. Key paste karke Save karein."
            )
        }

        if (!networkUp) {
            return@withContext GeminiConnectionCheckResult(
                internetConnected = false,
                transportLabel = "Offline",
                hasApiKey = true,
                isApiKeyValid = false,
                isSelectedModelAvailable = false,
                activeModel = currentModel,
                availableModels = securePrefs.getAvailableGeminiModels(),
                statusMessage = "Internet offline hai — Gemini server se verify nahi ho paya."
            )
        }

        val startMs = System.currentTimeMillis()
        val listReq = Request.Builder()
            .url("https://generativelanguage.googleapis.com/v1beta/models?pageSize=100")
            .addHeader("x-goog-api-key", apiKey)
            .get()
            .build()

        val call = httpClient.newCall(listReq)
        inFlightCalls.add(call)
        try {
            call.execute().use { response ->
                val latency = (System.currentTimeMillis() - startMs).coerceAtLeast(1L)
                val bodyString = response.body?.string().orEmpty()
                if (!response.isSuccessful) {
                    return@withContext GeminiConnectionCheckResult(
                        internetConnected = true,
                        transportLabel = transport,
                        hasApiKey = true,
                        isApiKeyValid = false,
                        isSelectedModelAvailable = false,
                        activeModel = currentModel,
                        availableModels = securePrefs.getAvailableGeminiModels(),
                        latencyMs = latency,
                        statusMessage = mapHttpError(response.code, bodyString)
                    )
                }

                val discovered = parseGenerateContentModels(bodyString)
                val mergedModels = if (discovered.isNotEmpty()) {
                    securePrefs.saveAvailableGeminiModels(discovered)
                    discovered
                } else {
                    securePrefs.getAvailableGeminiModels()
                }

                val selectedAvailable = if (currentModel in mergedModels) {
                    true
                } else {
                    verifySpecificModelEndpoint(apiKey, currentModel)
                }

                val msg = if (selectedAvailable) {
                    "Connected (${latency}ms, $transport) • ${mergedModels.size} latest Gemini models synced • Active: $currentModel"
                } else {
                    "API Key valid (${latency}ms), lekin '$currentModel' unavailable hai — latest model select karein."
                }

                GeminiConnectionCheckResult(
                    internetConnected = true,
                    transportLabel = transport,
                    hasApiKey = true,
                    isApiKeyValid = true,
                    isSelectedModelAvailable = selectedAvailable,
                    activeModel = currentModel,
                    availableModels = mergedModels,
                    latencyMs = latency,
                    statusMessage = msg
                )
            }
        } catch (ce: kotlinx.coroutines.CancellationException) {
            throw ce
        } catch (e: IOException) {
            GeminiConnectionCheckResult(
                internetConnected = true,
                transportLabel = transport,
                hasApiKey = true,
                isApiKeyValid = false,
                isSelectedModelAvailable = false,
                activeModel = currentModel,
                availableModels = securePrefs.getAvailableGeminiModels(),
                statusMessage = "Gemini API timeout/network error: ${e.message ?: "unreachable"}"
            )
        } catch (e: Exception) {
            GeminiConnectionCheckResult(
                internetConnected = true,
                transportLabel = transport,
                hasApiKey = true,
                isApiKeyValid = false,
                isSelectedModelAvailable = false,
                activeModel = currentModel,
                availableModels = securePrefs.getAvailableGeminiModels(),
                statusMessage = "Verification failed: ${e.message ?: "unknown error"}"
            )
        } finally {
            inFlightCalls.remove(call)
        }
    }

    private fun verifySpecificModelEndpoint(apiKey: String, modelId: String): Boolean {
        val req = Request.Builder()
            .url("https://generativelanguage.googleapis.com/v1beta/models/$modelId")
            .addHeader("x-goog-api-key", apiKey)
            .get()
            .build()
        return try {
            httpClient.newCall(req).execute().use { resp ->
                resp.isSuccessful
            }
        } catch (_: Exception) {
            false
        }
    }

    fun cancelActiveRequest() {
        activeChatCall.getAndSet(null)?.cancel()
        val snapshot = inFlightCalls.toList()
        inFlightCalls.clear()
        snapshot.forEach { runCatching { it.cancel() } }
    }

    fun clearHistory() {
        synchronized(historyLock) {
            history.clear()
        }
    }

    suspend fun sendMessage(
        userMessage: String,
        liveContext: LiveContextSnapshot? = null,
        smartContextDirective: String = "",
        memoryBlock: String = "",
        enableGoogleSearchGrounding: Boolean = securePrefs.isGoogleSearchGroundingEnabled(),
        persona: PersonaEntity? = null
    ): GeminiReplyResult = withContext(Dispatchers.IO) {
        val cleanedInput = userMessage.trim()
        if (cleanedInput.isEmpty()) {
            return@withContext GeminiReplyResult.Error("Kuch boliye ya type kijiye, main sun raha hoon.")
        }

        val apiKey = securePrefs.getGeminiApiKey()
        if (apiKey.isBlank()) {
            return@withContext GeminiReplyResult.Error(
                "Gemini API Key set nahi hai. Upar Settings icon dabakar apni API Key save karein."
            )
        }

        if (!isNetworkAvailable()) {
            return@withContext GeminiReplyResult.Error(
                "Internet connection offline hai. Network check karke dobara try karein."
            )
        }

        val model = securePrefs.getGeminiModel()
        val endpoint = "https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent"

        val promptWithContext = buildString {
            if (memoryBlock.isNotBlank()) {
                appendLine(memoryBlock)
                appendLine()
            }
            if (liveContext != null) {
                appendLine(liveContext.toPromptBlock())
                appendLine()
            }
            append("User: ")
            append(cleanedInput)
        }

        val firstAttempt = executeGeminiCall(
            endpoint = endpoint,
            apiKey = apiKey,
            payload = buildRequestJson(
                userPrompt = promptWithContext,
                smartContextDirective = smartContextDirective,
                includeGoogleSearchTool = enableGoogleSearchGrounding,
                persona = persona
            ),
            cleanedInput = cleanedInput
        )

        // If Google Search tool isn't supported on the chosen model/tier (HTTP 400), seamlessly retry without tool
        if (enableGoogleSearchGrounding && firstAttempt is GeminiReplyResult.Error &&
            !firstAttempt.isCancelled && firstAttempt.userMessage.contains("(400)")
        ) {
            return@withContext executeGeminiCall(
                endpoint = endpoint,
                apiKey = apiKey,
                payload = buildRequestJson(
                    userPrompt = promptWithContext,
                    smartContextDirective = smartContextDirective,
                    includeGoogleSearchTool = false,
                    persona = persona
                ),
                cleanedInput = cleanedInput
            )
        }

        firstAttempt
    }

    /**
     * Phase 5 Stateless Multimodal (Text + Optional JPEG/WebP Vision) Gemini API call.
     * Used by Universal App Pilot (Screen Vision fallback), Screen Co-Pilot, Zero-Copy Bridge,
     * and Background Task Queue research without mutating conversational chat history.
     */
    suspend fun sendVisionPrompt(
        prompt: String,
        imageBytes: ByteArray? = null,
        mimeType: String = "image/jpeg",
        systemInstruction: String = SYSTEM_PROMPT_PHASE4,
        includeGoogleSearchTool: Boolean = false,
        maxOutputTokens: Int = 520
    ): GeminiReplyResult = withContext(Dispatchers.IO) {
        val apiKey = securePrefs.getGeminiApiKey()
        if (apiKey.isBlank()) {
            return@withContext GeminiReplyResult.Error(
                "Gemini API Key set nahi hai. Settings -> Brain mein apni API Key save karein."
            )
        }
        if (!isNetworkAvailable()) {
            return@withContext GeminiReplyResult.Error(
                "Internet offline hai. Screen Vision ya Web Research ke liye network chahiye."
            )
        }

        val model = securePrefs.getGeminiModel()
        val endpoint = "https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent"

        val partsArray = JSONArray().apply {
            put(JSONObject().put("text", prompt))
            if (imageBytes != null && imageBytes.isNotEmpty()) {
                val base64Data = Base64.encodeToString(imageBytes, Base64.NO_WRAP)
                put(
                    JSONObject().put(
                        "inline_data",
                        JSONObject().apply {
                            put("mime_type", mimeType)
                            put("data", base64Data)
                        }
                    )
                )
            }
        }

        fun buildStatelessPayload(withSearch: Boolean): JSONObject = JSONObject().apply {
            put(
                "system_instruction",
                JSONObject().put("parts", JSONArray().put(JSONObject().put("text", systemInstruction)))
            )
            put(
                "contents",
                JSONArray().put(
                    JSONObject().apply {
                        put("role", "user")
                        put("parts", partsArray)
                    }
                )
            )
            if (withSearch) {
                put("tools", JSONArray().put(JSONObject().put("google_search", JSONObject())))
            }
            put(
                "generationConfig",
                JSONObject().apply {
                    put("temperature", 0.35)
                    put("maxOutputTokens", maxOutputTokens)
                }
            )
        }

        val first = executeStatelessCall(endpoint, apiKey, buildStatelessPayload(includeGoogleSearchTool))
        if (includeGoogleSearchTool && first is GeminiReplyResult.Error &&
            !first.isCancelled && first.userMessage.contains("(400)")
        ) {
            return@withContext executeStatelessCall(endpoint, apiKey, buildStatelessPayload(false))
        }
        first
    }

    /**
     * Phase 9 Live Camera Vision & Object Finder call styled with the active `PersonaEntity`.
     */
    suspend fun analyzeCameraFrame(
        imageBytes: ByteArray,
        userQuery: String,
        isFrontCamera: Boolean,
        persona: PersonaEntity? = null
    ): GeminiReplyResult {
        val status = checkBrainStatus()
        if (status != BrainConnectionStatus.ONLINE) {
            return GeminiReplyResult.Error(
                PersonaPromptBuilder.buildCameraVisionOfflineMessage(persona)
            )
        }
        val lensLabel = if (isFrontCamera) "Front Selfie Camera" else "Back Main Camera"
        val visionSystemPrompt = if (persona != null) {
            PersonaPromptBuilder.buildGeminiSystemPrompt(
                persona = persona,
                smartContextDirective = "LIVE CAMERA VISION ($lensLabel): Describe clearly what is visible in 1-3 short plain sentences without markdown. If user is searching for an object (like glasses/chashma, bottle, keys, phone), clearly say whether it is visible and roughly where (left/right/center/desk).",
                actionProtocolBlock = ""
            )
        } else {
            "Tum Goku Live Camera Vision ho ($lensLabel). Photo mein kya dikh raha hai aur user jo dhoond raha hai woh kahan hai, 1-3 chhote friendly Hinglish sentences mein batao (no markdown)."
        }

        val prompt = buildString {
            appendLine("Camera Lens: $lensLabel")
            appendLine("User Request: ${userQuery.ifBlank { "Batao camera ke samne kya dikh raha hai?" }}")
            append("Inspect the captured camera frame carefully and answer the user in character.")
        }

        return sendVisionPrompt(
            prompt = prompt,
            imageBytes = imageBytes,
            mimeType = "image/jpeg",
            systemInstruction = visionSystemPrompt,
            includeGoogleSearchTool = false,
            maxOutputTokens = 380
        )
    }

    private fun executeStatelessCall(
        endpoint: String,
        apiKey: String,
        payload: JSONObject
    ): GeminiReplyResult {
        val requestBody = payload.toString().toRequestBody(JSON_MEDIA_TYPE)
        val request = Request.Builder()
            .url(endpoint)
            .addHeader("x-goog-api-key", apiKey)
            .addHeader("Content-Type", "application/json")
            .post(requestBody)
            .build()

        val call = httpClient.newCall(request)
        inFlightCalls.add(call)

        return try {
            call.execute().use { response ->
                val bodyString = response.body?.string().orEmpty()
                if (!response.isSuccessful) {
                    return GeminiReplyResult.Error(mapHttpError(response.code, bodyString))
                }
                val rawReply = extractReplyText(bodyString)
                if (rawReply.isNullOrBlank()) {
                    return GeminiReplyResult.Error("Gemini Vision se clear response nahi mila.")
                }
                GeminiReplyResult.Success(
                    text = rawReply.trim(),
                    spokenText = sanitizeForSpeech(rawReply),
                    action = null
                )
            }
        } catch (_: IOException) {
            if (call.isCanceled()) {
                GeminiReplyResult.Error("Request stopped.", isCancelled = true)
            } else {
                GeminiReplyResult.Error("Network disconnect ho gaya.")
            }
        } catch (_: Exception) {
            GeminiReplyResult.Error("Vision request mein error aaya.")
        } finally {
            inFlightCalls.remove(call)
        }
    }

    private fun executeGeminiCall(
        endpoint: String,
        apiKey: String,
        payload: JSONObject,
        cleanedInput: String
    ): GeminiReplyResult {
        val requestBody = payload.toString().toRequestBody(JSON_MEDIA_TYPE)
        val request = Request.Builder()
            .url(endpoint)
            .addHeader("x-goog-api-key", apiKey)
            .addHeader("Content-Type", "application/json")
            .post(requestBody)
            .build()

        val call = httpClient.newCall(request)
        activeChatCall.getAndSet(call)?.cancel()
        inFlightCalls.add(call)

        return try {
            call.execute().use { response ->
                val bodyString = response.body?.string().orEmpty()

                if (!response.isSuccessful) {
                    return GeminiReplyResult.Error(mapHttpError(response.code, bodyString))
                }

                val rawReply = extractReplyText(bodyString)
                if (rawReply.isNullOrBlank()) {
                    return GeminiReplyResult.Error(
                        "Goku ko abhi clear jawab nahi mila. Kripya dobara try karein."
                    )
                }

                val parsed = ActionJsonParser.parse(rawReply)
                recordTurn(cleanedInput, parsed.visibleReply)

                GeminiReplyResult.Success(
                    text = parsed.visibleReply,
                    spokenText = sanitizeForSpeech(parsed.visibleReply),
                    action = parsed.action
                )
            }
        } catch (_: IOException) {
            if (call.isCanceled()) {
                GeminiReplyResult.Error("Request stopped.", isCancelled = true)
            } else {
                GeminiReplyResult.Error(
                    "Network slow ya disconnect ho gaya hai. Thodi der baad dobara koshish karein."
                )
            }
        } catch (_: Exception) {
            GeminiReplyResult.Error("Kuch technical dikkat aayi. Kripya dobara try karein.")
        } finally {
            activeChatCall.compareAndSet(call, null)
            inFlightCalls.remove(call)
        }
    }

    private fun buildRequestJson(
        userPrompt: String,
        smartContextDirective: String,
        includeGoogleSearchTool: Boolean,
        persona: PersonaEntity? = null
    ): JSONObject {
        val contentsArray = JSONArray()

        synchronized(historyLock) {
            history.forEach { turn ->
                contentsArray.put(
                    JSONObject().apply {
                        put("role", turn.role)
                        put("parts", JSONArray().put(JSONObject().put("text", turn.text)))
                    }
                )
            }
        }

        contentsArray.put(
            JSONObject().apply {
                put("role", "user")
                put("parts", JSONArray().put(JSONObject().put("text", userPrompt)))
            }
        )

        val fullSystemPrompt = if (persona != null) {
            PersonaPromptBuilder.buildGeminiSystemPrompt(
                persona = persona,
                smartContextDirective = smartContextDirective,
                actionProtocolBlock = ACTION_PROTOCOL_BLOCK
            )
        } else if (smartContextDirective.isNotBlank()) {
            "$SYSTEM_PROMPT_PHASE4\n\nACTIVE CONTEXT RULES: $smartContextDirective"
        } else {
            SYSTEM_PROMPT_PHASE4
        }

        return JSONObject().apply {
            put(
                "system_instruction",
                JSONObject().put(
                    "parts",
                    JSONArray().put(JSONObject().put("text", fullSystemPrompt))
                )
            )
            put("contents", contentsArray)
            if (includeGoogleSearchTool) {
                put("tools", JSONArray().put(JSONObject().put("google_search", JSONObject())))
            }
            put(
                "generationConfig",
                JSONObject().apply {
                    put("temperature", 0.65)
                    put("maxOutputTokens", 450)
                }
            )
        }
    }

    private fun extractReplyText(rawJson: String): String? {
        if (rawJson.isBlank()) return null
        return try {
            val root = JSONObject(rawJson)
            val candidates = root.optJSONArray("candidates") ?: return null
            if (candidates.length() == 0) return null
            val content = candidates.getJSONObject(0).optJSONObject("content") ?: return null
            val parts = content.optJSONArray("parts") ?: return null
            val builder = StringBuilder()
            for (i in 0 until parts.length()) {
                val partText = parts.optJSONObject(i)?.optString("text").orEmpty()
                if (partText.isNotBlank()) {
                    if (builder.isNotEmpty()) builder.append("\n")
                    builder.append(partText.trim())
                }
            }
            builder.toString().trim().ifBlank { null }
        } catch (_: Exception) {
            null
        }
    }

    private fun mapHttpError(code: Int, rawBody: String): String {
        val serverMsg = try {
            JSONObject(rawBody).optJSONObject("error")?.optString("message").orEmpty()
        } catch (_: Exception) {
            ""
        }
        return when (code) {
            400 -> if (serverMsg.contains("API key", ignoreCase = true)) {
                "API Key invalid lag rahi hai. Settings mein apni Gemini API Key check karein."
            } else {
                "Request samajh nahi aayi (400). Kripya dobara try karein."
            }
            401, 403 -> "Gemini API Key authorize nahi hui ($code). Settings mein sahi key daalein."
            404 -> "Selected Gemini model abhi available nahi hai. Settings mein model change karein."
            429 -> "Free-tier rate limit poori ho gayi hai (429). 30 second baad dobara try karein."
            in 500..599 -> "Gemini server abhi busy hai ($code). Thodi der baad try karein."
            else -> "Gemini se connect nahi ho paya (HTTP $code)."
        }
    }

    private fun recordTurn(userText: String, modelText: String) {
        synchronized(historyLock) {
            history.addLast(ConversationTurn("user", userText))
            history.addLast(ConversationTurn("model", modelText))
            while (history.size > MAX_HISTORY_TURNS) {
                history.removeFirst()
            }
        }
    }

    companion object {
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
        private const val MAX_HISTORY_TURNS = 16

        const val ACTION_PROTOCOL_BLOCK =
            "Agar user koi phone action karne ko kahe, to apni reply ke BILKUL AAKHIR mein ek structured JSON block is exact format mein add karo:\n" +
                "<<<ACTION_JSON>>>\n" +
                "{\"action\":\"ACTION_NAME\",\"target\":\"...\",\"text\":\"...\",\"phone\":\"...\",\"setting\":\"...\",\"enabled\":true,\"value\":180,\"forward\":true}\n" +
                "<<<END_ACTION_JSON>>>\n" +
                "Allowed ACTION_NAME values: OPEN_APP (target=app name), CLICK_TEXT (target=button text), " +
                "TYPE_TEXT (target=field hint optional, text=text), SCROLL (forward=true/false), " +
                "CALL (phone=number or contact name or 'clipboard'), SEND_SMS (phone=..., text=...), " +
                "SEND_WHATSAPP (phone=number/contact/'clipboard', text=...), ADB_SHELL (text=shell command), " +
                "TOGGLE_SETTING (setting='wifi'|'bluetooth'|'brightness'|'dnd'|'dark_mode', enabled=true/false, value=10..255), " +
                "TOGGLE_TORCH (enabled=true/false), ADJUST_VOLUME (target='UP'|'DOWN'|'MUTE'|'MAX', value=0..100 optional), " +
                "SET_ALARM (target='HH:mm', text='label'), DEV_GITHUB_BUILD (target=optional repo), DEV_TERMUX_CMD (text=shell command), " +
                "READ_NOTIFICATIONS, READ_SCREEN, PHONE_DOCTOR, FREEZE_APP (target=app/pkg), UNFREEZE_APP (target=app/pkg), " +
                "GLOBAL_NAV (target='HOME'|'BACK'|'NOTIFICATIONS'), FOCUS_MODE (enabled=true/false for Kaam/Focus Mode), " +
                "CAMERA_LOOK (setting='front'|'back', target=object or scene query), " +
                "HIGHLIGHT_SCREEN (target=optional focus question), " +
                "BUILD_MINI_APP (target=short title, text=html webpage prompt).\n" +
                "Agar user normal sawal pooche (koi phone action nahi), to JSON block bilkul mat bhejo."

        private const val SYSTEM_PROMPT_PHASE4 =
            "Tum Goku ho — ek smart, friendly, loyal Jarvis-style personal AI phone agent. " +
                "Hamesha natural, warm Hinglish ya aasaan Hindi mein chhote aur clear jawab do " +
                "(1 se 3 sentences) taaki Hindi TTS voice mein mast lage. Markdown symbols (*, #, `) mat use karo. " +
                "Agar [PERSONAL MEMORY VAULT] diya ho, to use yaad rakhkar personalized jawab do. " +
                ACTION_PROTOCOL_BLOCK

        fun sanitizeForSpeech(text: String): String {
            return text
                .replace(Regex("[*_`#~]+"), "")
                .replace(Regex("\\s+"), " ")
                .trim()
        }

        fun parseGenerateContentModels(rawJson: String): List<String> {
            if (rawJson.isBlank()) return emptyList()
            return try {
                val root = JSONObject(rawJson)
                val modelsArr = root.optJSONArray("models") ?: return emptyList()
                val collected = mutableListOf<String>()
                for (i in 0 until modelsArr.length()) {
                    val obj = modelsArr.optJSONObject(i) ?: continue
                    val fullName = obj.optString("name").trim()
                    val shortId = fullName.removePrefix("models/").trim()
                    if (!shortId.startsWith("gemini-", ignoreCase = true)) continue
                    val lower = shortId.lowercase()
                    if (lower.contains("embedding") ||
                        lower.contains("imagen") ||
                        lower.contains("veo") ||
                        lower.contains("tts") ||
                        lower.contains("aqa") ||
                        lower.contains("robotics")
                    ) {
                        continue
                    }
                    val methods = obj.optJSONArray("supportedGenerationMethods")
                    var supportsGenerate = false
                    if (methods != null) {
                        for (m in 0 until methods.length()) {
                            if (methods.optString(m) == "generateContent") {
                                supportsGenerate = true
                                break
                            }
                        }
                    }
                    if (supportsGenerate) {
                        collected.add(shortId)
                    }
                }
                sortLatestGeminiModels(collected)
            } catch (_: Exception) {
                emptyList()
            }
        }

        fun sortLatestGeminiModels(models: List<String>): List<String> {
            val distinct = models.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
            val versionRegex = Regex("^gemini-(\\d+)(?:\\.(\\d+))?")
            return distinct.sortedWith { a, b ->
                val al = a.lowercase()
                val bl = b.lowercase()

                fun score(id: String): Int {
                    if (id == "gemini-flash-latest") return 2_900
                    if (id == "gemini-pro-latest") return 2_850
                    val m = versionRegex.find(id)
                    val major = m?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 1
                    val minor = m?.groupValues?.getOrNull(2)?.toIntOrNull() ?: 0
                    var base = major * 1000 + minor * 100
                    base += when {
                        id.contains("flash-lite") -> 40
                        id.contains("flash") -> 60
                        id.contains("pro") -> 50
                        else -> 20
                    }
                    if (!id.contains("exp") && !id.contains("001")) base += 10
                    if (id.contains("preview")) base -= 2
                    return base
                }

                val diff = score(bl) - score(al)
                if (diff != 0) diff else al.compareTo(bl)
            }.take(12)
        }
    }
}
