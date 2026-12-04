package com.arif.goku.system

import com.arif.goku.adb.LocalAdbManager
import com.arif.goku.brain.GeminiChatClient
import com.arif.goku.brain.GeminiConnectionCheckResult
import com.arif.goku.brain.OfflineLlmEngine
import com.arif.goku.brain.OfflineModelVerificationResult
import com.arif.goku.data.SecurePrefs
import com.arif.goku.skills.OtaSkillSyncEngine
import com.arif.goku.voice.KwsModelManager
import com.arif.goku.voice.KwsVerificationResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import java.util.Locale

enum class VerificationStatus {
    VERIFIED_CONNECTED,
    PARTIAL_WARNING,
    MISSING_OR_FAILED,
    CHECKING
}

data class VerificationCheckItem(
    val id: String,
    val title: String,
    val category: String, // "DOWNLOAD" or "CONNECTION"
    val status: VerificationStatus,
    val detail: String,
    val actionHint: String = ""
)

data class SystemDiagnosticsReport(
    val isChecking: Boolean = false,
    val isDownloadingAll: Boolean = false,
    val activeStepMessage: String = "",
    val checkedAtMs: Long = 0L,
    val downloadScoreLabel: String = "Not checked",
    val connectionScoreLabel: String = "Not checked",
    val overallReady: Boolean = false,
    val items: List<VerificationCheckItem> = emptyList(),
    val lastGeminiCheck: GeminiConnectionCheckResult? = null,
    val summaryMessage: String = "Tap 'Verify Downloads & Connections' to run live health checks."
)

/**
 * Coordinates 1-click latest model setup, download completeness/header verification,
 * and end-to-end live connection verification across Cloud Brain, Offline AI, Voice KWS,
 * Local ADB, and Android system services.
 */
class SystemVerificationEngine(
    private val securePrefs: SecurePrefs,
    private val geminiClient: GeminiChatClient,
    private val offlineLlmEngine: OfflineLlmEngine,
    private val kwsModelManager: KwsModelManager,
    private val localAdbManager: LocalAdbManager,
    private val otaSkillSyncEngine: OtaSkillSyncEngine? = null
) {
    private val _report = MutableStateFlow(SystemDiagnosticsReport())
    val report: StateFlow<SystemDiagnosticsReport> = _report.asStateFlow()

    suspend fun runFullDiagnostics(
        testOfflineLlmLoad: Boolean = false,
        accessibilityActive: Boolean,
        hasOverlayPermission: Boolean,
        hasMicPermission: Boolean,
        isHindiTtsReady: Boolean
    ): SystemDiagnosticsReport = withContext(Dispatchers.IO) {
        _report.update {
            it.copy(
                isChecking = true,
                activeStepMessage = "Verifying downloads, model files & live connections…"
            )
        }

        val items = mutableListOf<VerificationCheckItem>()

        // 1. Internet Network Check
        val networkUp = geminiClient.isNetworkAvailable()
        val transport = geminiClient.getNetworkTransportLabel()
        items += VerificationCheckItem(
            id = "internet",
            title = "Internet Network",
            category = "CONNECTION",
            status = if (networkUp) VerificationStatus.VERIFIED_CONNECTED else VerificationStatus.MISSING_OR_FAILED,
            detail = if (networkUp) "Connected via $transport" else "Offline — Wi-Fi ya Mobile Data ON karein",
            actionHint = if (networkUp) "" else "Enable Wi-Fi or Mobile Data"
        )

        // 2. Gemini API Connection & Latest Models Sync
        val geminiCheck = geminiClient.fetchLatestModelsAndVerify()
        val geminiStatus = when {
            !geminiCheck.hasApiKey -> VerificationStatus.PARTIAL_WARNING
            geminiCheck.isApiKeyValid && geminiCheck.isSelectedModelAvailable -> VerificationStatus.VERIFIED_CONNECTED
            geminiCheck.isApiKeyValid -> VerificationStatus.PARTIAL_WARNING
            else -> VerificationStatus.MISSING_OR_FAILED
        }
        items += VerificationCheckItem(
            id = "gemini_cloud",
            title = "Gemini Cloud Brain (${geminiCheck.activeModel})",
            category = "CONNECTION",
            status = geminiStatus,
            detail = geminiCheck.statusMessage,
            actionHint = when (geminiStatus) {
                VerificationStatus.VERIFIED_CONNECTED -> ""
                VerificationStatus.PARTIAL_WARNING -> if (!geminiCheck.hasApiKey) "Optional: Paste free API key" else "Pick a synced model"
                else -> "Check API key or internet"
            }
        )

        // 3. Offline Local AI Model Download & Load Verification
        val llmVerif: OfflineModelVerificationResult = offlineLlmEngine.verifyInstalledModel(
            testRuntimeLoad = testOfflineLlmLoad
        )
        val llmStatus = when {
            !llmVerif.isInstalled -> VerificationStatus.MISSING_OR_FAILED
            llmVerif.isFileValid && (!testOfflineLlmLoad || llmVerif.isEngineLoaded) ->
                VerificationStatus.VERIFIED_CONNECTED
            llmVerif.isFileValid -> VerificationStatus.PARTIAL_WARNING
            else -> VerificationStatus.MISSING_OR_FAILED
        }
        items += VerificationCheckItem(
            id = "offline_llm",
            title = "Offline Local AI Model",
            category = "DOWNLOAD",
            status = llmStatus,
            detail = llmVerif.statusMessage,
            actionHint = if (llmStatus == VerificationStatus.MISSING_OR_FAILED) "Tap 1-Click Download" else ""
        )

        // 4. Offline Wake Word KWS Model Download Verification
        val kwsVerif: KwsVerificationResult = kwsModelManager.verifyInstalledModel()
        val kwsStatus = when {
            kwsVerif.isIntegrityValid -> VerificationStatus.VERIFIED_CONNECTED
            kwsVerif.isDownloaded -> VerificationStatus.MISSING_OR_FAILED
            else -> VerificationStatus.MISSING_OR_FAILED
        }
        items += VerificationCheckItem(
            id = "kws_wake",
            title = "24x7 Wake Word Model (KWS)",
            category = "DOWNLOAD",
            status = kwsStatus,
            detail = kwsVerif.statusMessage,
            actionHint = if (kwsStatus != VerificationStatus.VERIFIED_CONNECTED) "Tap 1-Click Download (~5.4 MB)" else ""
        )

        // 5. Local Wireless ADB Live Probe
        val adbConnected = try {
            localAdbManager.probeLocalTcpip5555()
        } catch (_: Exception) {
            localAdbManager.isConnected
        }
        items += VerificationCheckItem(
            id = "local_adb",
            title = "Local ADB Shell (127.0.0.1:5555)",
            category = "CONNECTION",
            status = if (adbConnected) VerificationStatus.VERIFIED_CONNECTED else VerificationStatus.PARTIAL_WARNING,
            detail = if (adbConnected) {
                "Connected & live on 127.0.0.1:5555 (Deep control ready)"
            } else {
                "Disconnected (Optional — basic control still works via Accessibility)"
            },
            actionHint = if (adbConnected) "" else "Pair in ADB tab"
        )

        // 6. Core Android Autopilot & Hindi TTS
        val coreReadyCount = listOf(
            accessibilityActive,
            hasOverlayPermission,
            hasMicPermission,
            isHindiTtsReady
        ).count { it }
        val coreStatus = when {
            coreReadyCount == 4 -> VerificationStatus.VERIFIED_CONNECTED
            coreReadyCount >= 2 -> VerificationStatus.PARTIAL_WARNING
            else -> VerificationStatus.MISSING_OR_FAILED
        }
        val missingCore = buildList {
            if (!accessibilityActive) add("Accessibility")
            if (!hasOverlayPermission) add("Overlay")
            if (!hasMicPermission) add("Mic")
            if (!isHindiTtsReady) add("Hindi TTS")
        }
        items += VerificationCheckItem(
            id = "android_core",
            title = "Android Services & Voice ($coreReadyCount/4)",
            category = "CONNECTION",
            status = coreStatus,
            detail = if (missingCore.isEmpty()) {
                "Accessibility, Overlay, Mic & Hindi TTS sab connected hain."
            } else {
                "Pending: ${missingCore.joinToString(", ")}"
            },
            actionHint = if (missingCore.isEmpty()) "" else "Grant in Control tab"
        )

        val evaluated = evaluateReport(
            items = items,
            lastGeminiCheck = geminiCheck,
            checkedAtMs = System.currentTimeMillis()
        )
        _report.value = evaluated
        evaluated
    }

    /**
     * 1-Click setup: syncs latest Gemini model list (if key present), downloads/updates KWS model,
     * downloads/updates default Offline Local AI model (works over Wi-Fi or Mobile Data if allowed),
     * syncs OTA skill pack if configured, and finishes with a full integrity & connection check.
     */
    suspend fun runOneClickLatestSetup(
        offlinePresetId: String = OfflineLlmEngine.DEFAULT_PRESET_ID,
        forceRedownloadModels: Boolean = false,
        accessibilityActive: Boolean,
        hasOverlayPermission: Boolean,
        hasMicPermission: Boolean,
        isHindiTtsReady: Boolean
    ): Result<SystemDiagnosticsReport> = withContext(Dispatchers.IO) {
        if (!geminiClient.isNetworkAvailable()) {
            val offlineMsg = "Internet offline hai — 1-Click Latest Setup ke liye Wi-Fi ya Mobile Data ON karein."
            _report.update {
                it.copy(
                    isDownloadingAll = false,
                    isChecking = false,
                    activeStepMessage = "",
                    summaryMessage = offlineMsg
                )
            }
            return@withContext Result.failure(IllegalStateException(offlineMsg))
        }

        val allowMobileData = securePrefs.isAllowMobileDataModelDownload()
        val errors = mutableListOf<String>()

        try {
            _report.update {
                it.copy(
                    isDownloadingAll = true,
                    activeStepMessage = "Step 1/4: Checking latest Gemini models & connection…"
                )
            }

            // 1. Sync latest Gemini models if API key is present
            if (securePrefs.getGeminiApiKey().isNotBlank()) {
                val gemCheck = geminiClient.fetchLatestModelsAndVerify()
                if (gemCheck.isApiKeyValid && !gemCheck.isSelectedModelAvailable) {
                    val best = gemCheck.availableModels.firstOrNull {
                        it.contains("flash", ignoreCase = true)
                    } ?: gemCheck.availableModels.firstOrNull()
                    if (!best.isNullOrBlank()) {
                        securePrefs.saveGeminiModel(best)
                    }
                } else if (!gemCheck.isApiKeyValid) {
                    errors += "Gemini: ${gemCheck.statusMessage}"
                }
            }

            // 2. Download & verify KWS Wake Word Model (~5.4 MB) if missing/corrupt or forced
            _report.update {
                it.copy(activeStepMessage = "Step 2/4: Checking & downloading latest KWS Wake Word model…")
            }
            val currentKws = kwsModelManager.verifyInstalledModel()
            if (forceRedownloadModels || !currentKws.isIntegrityValid) {
                kwsModelManager.downloadAndInstallModel().onFailure { err ->
                    errors += "KWS: ${err.message ?: "download failed"}"
                }
            }

            // 3. Download & verify Offline Local AI Model if missing/corrupt or forced
            val preset = OfflineLlmEngine.CURATED_MODELS.firstOrNull { it.id == offlinePresetId }
                ?: OfflineLlmEngine.CURATED_MODELS.first()
            _report.update {
                it.copy(
                    activeStepMessage = "Step 3/4: Downloading latest ${preset.title} (~${preset.approxSizeMb} MB)…"
                )
            }
            val currentLlm = offlineLlmEngine.verifyInstalledModel(testRuntimeLoad = false)
            if (forceRedownloadModels || !currentLlm.isFileValid) {
                offlineLlmEngine.downloadPresetModel(
                    presetId = preset.id,
                    allowMobileData = allowMobileData
                ).onFailure { err ->
                    errors += "Offline AI: ${err.message ?: "download failed"}"
                }
            }

            // 4. Optional OTA Skill Pack sync if URL is saved
            val otaUrl = securePrefs.getOtaSkillsFeedUrl()
            if (otaSkillSyncEngine != null && otaUrl.isNotBlank()) {
                _report.update {
                    it.copy(activeStepMessage = "Step 4/4: Syncing OTA Skills pack…")
                }
                otaSkillSyncEngine.syncFromUrl(otaUrl).onFailure { err ->
                    errors += "OTA Skills: ${err.message ?: "sync failed"}"
                }
            }

            _report.update {
                it.copy(activeStepMessage = "Verifying downloaded files & live connections…")
            }
            val finalReport = runFullDiagnostics(
                testOfflineLlmLoad = true,
                accessibilityActive = accessibilityActive,
                hasOverlayPermission = hasOverlayPermission,
                hasMicPermission = hasMicPermission,
                isHindiTtsReady = isHindiTtsReady
            ).let { base ->
                if (errors.isNotEmpty()) {
                    base.copy(
                        summaryMessage = "${base.summaryMessage} Notes: ${errors.joinToString(" | ")}"
                    )
                } else {
                    base
                }
            }
            val doneReport = finalReport.copy(
                isDownloadingAll = false,
                isChecking = false,
                activeStepMessage = ""
            )
            _report.value = doneReport
            Result.success(doneReport)
        } catch (ce: CancellationException) {
            _report.update {
                it.copy(isDownloadingAll = false, isChecking = false, activeStepMessage = "")
            }
            throw ce
        } catch (e: Exception) {
            _report.update {
                it.copy(
                    isDownloadingAll = false,
                    isChecking = false,
                    activeStepMessage = "",
                    summaryMessage = e.message ?: "1-Click setup fail hua."
                )
            }
            Result.failure(e)
        }
    }

    companion object {
        fun evaluateReport(
            items: List<VerificationCheckItem>,
            lastGeminiCheck: GeminiConnectionCheckResult? = null,
            checkedAtMs: Long = System.currentTimeMillis()
        ): SystemDiagnosticsReport {
            val downloads = items.filter { it.category == "DOWNLOAD" }
            val connections = items.filter { it.category == "CONNECTION" }

            val dlOk = downloads.count { it.status == VerificationStatus.VERIFIED_CONNECTED }
            val connOk = connections.count { it.status == VerificationStatus.VERIFIED_CONNECTED }

            val hasCriticalFailure = items.any {
                it.id in setOf("offline_llm", "kws_wake") && it.status == VerificationStatus.MISSING_OR_FAILED
            }

            val overallReady = !hasCriticalFailure && dlOk == downloads.size && connOk >= 2

            val summary = buildString {
                append("Downloads $dlOk/${downloads.size} verified • ")
                append("Connections $connOk/${connections.size} active. ")
                if (overallReady) {
                    append("Sab zaroori files & connections properly working hain!")
                } else {
                    val missingLabels = items
                        .filter { it.status == VerificationStatus.MISSING_OR_FAILED }
                        .joinToString(", ") { it.title }
                    if (missingLabels.isNotBlank()) {
                        append("Action needed: $missingLabels.")
                    } else {
                        append("Optional upgrades available.")
                    }
                }
            }

            return SystemDiagnosticsReport(
                isChecking = false,
                isDownloadingAll = false,
                activeStepMessage = "",
                checkedAtMs = checkedAtMs,
                downloadScoreLabel = "DOWNLOADS $dlOk/${downloads.size}",
                connectionScoreLabel = "CONNECTED $connOk/${connections.size}",
                overallReady = overallReady,
                items = items,
                lastGeminiCheck = lastGeminiCheck,
                summaryMessage = summary
            )
        }
    }
}
