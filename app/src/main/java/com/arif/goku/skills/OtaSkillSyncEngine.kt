package com.arif.goku.skills

import android.content.Context
import android.net.Uri
import com.arif.goku.data.SecurePrefs
import com.arif.goku.data.db.SkillDao
import com.arif.goku.data.db.SkillEntity
import com.arif.goku.data.db.SkillMode
import com.arif.goku.data.db.SkillStepCodec
import com.arif.goku.safety.SafetyGuard
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.util.concurrent.TimeUnit

data class OtaSkillSyncReport(
    val sourceLabel: String,
    val totalParsed: Int,
    val importedCount: Int,
    val updatedCount: Int,
    val rejectedUnsafeCount: Int,
    val rejectedReasons: List<String> = emptyList(),
    val summaryHindi: String,
    val syncedAtMs: Long = System.currentTimeMillis()
)

data class ParsedOtaSkillPack(
    val validSkills: List<SkillEntity>,
    val rejectedReasons: List<String>
) {
    val totalCount: Int
        get() = validSkills.size + rejectedReasons.size
}

/**
 * Phase 10 Auto-OTA JSON Skill Sync & Safety Validator.
 *
 * Fetches JSON skill packs from an HTTPS OTA endpoint or a user-selected JSON document URI,
 * enforces `SafetyGuard.validateRemoteSkill` on every step before persistence (blocking destructive
 * ADB shell commands, shell chaining, and unsafe URI schemes), and safely upserts verified skills
 * into Room `SkillDao`.
 */
class OtaSkillSyncEngine(
    private val context: Context,
    private val skillDao: SkillDao,
    private val securePrefs: SecurePrefs? = null,
    private val customRemoteFetcher: (suspend (String) -> Result<String>)? = null
) {
    private val appContext = context.applicationContext

    private val httpClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.SECONDS)
            .writeTimeout(10, TimeUnit.SECONDS)
            .callTimeout(10, TimeUnit.SECONDS)
            .followRedirects(false)
            .followSslRedirects(false)
            .build()
    }

    private val _isSyncing = MutableStateFlow(false)
    val isSyncing: StateFlow<Boolean> = _isSyncing.asStateFlow()

    private val _lastReport = MutableStateFlow<OtaSkillSyncReport?>(null)
    val lastReport: StateFlow<OtaSkillSyncReport?> = _lastReport.asStateFlow()

    suspend fun syncFromUrl(rawFeedUrl: String): Result<OtaSkillSyncReport> = withContext(Dispatchers.IO) {
        val url = rawFeedUrl.trim()
        val urlError = validateFeedUrl(url)
        if (urlError != null) {
            return@withContext Result.failure(IllegalArgumentException(urlError))
        }

        _isSyncing.value = true
        try {
            val rawJson = if (customRemoteFetcher != null) {
                customRemoteFetcher.invoke(url).getOrElse { err ->
                    return@withContext Result.failure(err)
                }
            } else {
                fetchRemoteJson(url).getOrElse { err ->
                    return@withContext Result.failure(err)
                }
            }
            val report = importFromJsonString(rawJson, sourceLabel = "OTA URL")
            Result.success(report)
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Exception) {
            Result.failure(IllegalStateException("OTA sync failed: ${e.message ?: "unknown error"}", e))
        } finally {
            _isSyncing.value = false
        }
    }

    suspend fun importFromUri(uri: Uri): Result<OtaSkillSyncReport> = withContext(Dispatchers.IO) {
        _isSyncing.value = true
        try {
            val rawJson = appContext.contentResolver.openInputStream(uri)?.use { input ->
                readStreamUtf8WithCap(input)
            } ?: return@withContext Result.failure(IllegalStateException("Selected JSON file open nahi ho payi."))

            val report = importFromJsonString(rawJson, sourceLabel = "Local JSON File")
            Result.success(report)
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Exception) {
            Result.failure(IllegalStateException("JSON skill import failed: ${e.message ?: "invalid file"}", e))
        } finally {
            _isSyncing.value = false
        }
    }

    suspend fun importFromJsonString(
        rawJson: String,
        sourceLabel: String = "Skill Pack"
    ): OtaSkillSyncReport = withContext(Dispatchers.IO) {
        val parsed = parseAndValidateSkillPack(rawJson)
        var importedCount = 0
        var updatedCount = 0

        for (candidate in parsed.validSkills) {
            val existing = skillDao.findByNameExact(candidate.name)
            if (existing != null) {
                val mergedTriggers = SkillEngine.mergeTriggerPhrases(
                    existing.triggerPhrases,
                    candidate.triggerPhrases
                )
                val updatedMode = SkillMode.fromStored(candidate.mode)
                val recomputedScore = SkillEngine.computeEvolutionScore(
                    successCount = existing.successCount,
                    failCount = existing.failCount,
                    avgDurationMs = existing.avgDurationMs,
                    mode = updatedMode
                )
                skillDao.updateSkill(
                    existing.copy(
                        triggerPhrases = mergedTriggers,
                        targetPackage = candidate.targetPackage.ifBlank { existing.targetPackage },
                        stepsJson = candidate.stepsJson,
                        mode = updatedMode.name,
                        evolutionScore = recomputedScore,
                        updatedAt = System.currentTimeMillis()
                    )
                )
                updatedCount++
            } else {
                skillDao.insertSkill(candidate)
                importedCount++
            }
        }

        val rejectedCount = parsed.rejectedReasons.size
        val nowMs = System.currentTimeMillis()
        val summaryHindi = buildString {
            append("$sourceLabel sync complete: ")
            append("$importedCount naye skills add, ")
            append("$updatedCount update")
            if (rejectedCount > 0) {
                append(", aur $rejectedCount unsafe skill(s) SafetyGuard ne block kiye.")
            } else {
                append(".")
            }
        }

        val report = OtaSkillSyncReport(
            sourceLabel = sourceLabel,
            totalParsed = parsed.totalCount,
            importedCount = importedCount,
            updatedCount = updatedCount,
            rejectedUnsafeCount = rejectedCount,
            rejectedReasons = parsed.rejectedReasons,
            summaryHindi = summaryHindi,
            syncedAtMs = nowMs
        )
        _lastReport.value = report
        securePrefs?.saveLastOtaSyncReport(summaryHindi, nowMs)
        report
    }

    private fun fetchRemoteJson(url: String): Result<String> {
        val parsedUrl = url.toHttpUrlOrNull()
            ?: return Result.failure(IllegalArgumentException("Invalid OTA feed URL."))

        val host = parsedUrl.host
        if (isPrivateOrLoopbackHost(host)) {
            return Result.failure(
                SecurityException("Blocked non-public OTA host '$host' for network safety.")
            )
        }

        val req = Request.Builder()
            .url(parsedUrl)
            .header("Accept", "application/json")
            .get()
            .build()

        return try {
            httpClient.newCall(req).execute().use { response ->
                if (!response.isSuccessful) {
                    return Result.failure(
                        IllegalStateException("OTA server HTTP ${response.code}: ${response.message}")
                    )
                }
                val bytes = response.body?.byteStream()?.use { stream ->
                    val buffer = ByteArray(8192)
                    val out = ByteArrayOutputStream()
                    var total = 0
                    while (true) {
                        val read = stream.read(buffer)
                        if (read == -1) break
                        total += read
                        if (total > MAX_PAYLOAD_BYTES) {
                            return Result.failure(
                                IllegalStateException("OTA skill pack 1 MB limit se bada hai.")
                            )
                        }
                        out.write(buffer, 0, read)
                    }
                    out.toByteArray()
                } ?: return Result.failure(IllegalStateException("Empty response body from OTA feed."))

                Result.success(bytes.toString(Charsets.UTF_8))
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    private fun readStreamUtf8WithCap(stream: java.io.InputStream): String {
        val buffer = ByteArray(8192)
        val out = ByteArrayOutputStream()
        var total = 0
        while (true) {
            val read = stream.read(buffer)
            if (read == -1) break
            total += read
            if (total > MAX_PAYLOAD_BYTES) {
                throw IllegalStateException("JSON skill file 1 MB size limit se badi hai.")
            }
            out.write(buffer, 0, read)
        }
        return out.toByteArray().toString(Charsets.UTF_8)
    }

    companion object {
        private const val MAX_PAYLOAD_BYTES = 1024 * 1024 // 1 MB

        fun validateFeedUrl(rawUrl: String): String? {
            val cleaned = rawUrl.trim()
            if (cleaned.isEmpty()) return "OTA Skill Feed URL khaali hai."
            if (!cleaned.startsWith("https://", ignoreCase = true)) {
                return "Security ke liye sirf HTTPS OTA Skill Feed URL allowed hai."
            }
            val parsed = cleaned.toHttpUrlOrNull()
                ?: return "Valid HTTPS URL enter karein (e.g., https://raw.githubusercontent.com/.../skills.json)."
            if (parsed.host.isBlank()) {
                return "OTA Feed URL mein valid hostname hona zaroori hai."
            }
            return null
        }

        private fun isPrivateOrLoopbackHost(host: String): Boolean {
            val lower = host.lowercase()
            if (lower == "localhost" || lower == "127.0.0.1" || lower == "::1" || lower.endsWith(".local")) {
                return true
            }
            return runCatching {
                InetAddress.getAllByName(host).any { addr ->
                    addr.isAnyLocalAddress ||
                        addr.isLoopbackAddress ||
                        addr.isLinkLocalAddress ||
                        addr.isSiteLocalAddress
                }
            }.getOrDefault(false)
        }

        /**
         * Pure parser + SafetyGuard validator for OTA JSON skill packs.
         * Supports both `{"skills":[...]}` wrapper objects and direct `[...]` JSON arrays,
         * and tolerates field aliases (`triggerPhrases`/`triggerPhrase`, `targetPackage`/`appPackage`).
         */
        fun parseAndValidateSkillPack(rawJson: String): ParsedOtaSkillPack {
            val cleaned = rawJson.trim()
                .removePrefix("```json")
                .removePrefix("```")
                .removeSuffix("```")
                .trim()
            if (cleaned.isEmpty()) {
                return ParsedOtaSkillPack(emptyList(), listOf("Empty skill pack JSON"))
            }

            val skillsArray = try {
                when {
                    cleaned.startsWith("{") -> {
                        val root = JSONObject(cleaned)
                        root.optJSONArray("skills")
                            ?: return ParsedOtaSkillPack(
                                emptyList(),
                                listOf("JSON object missing 'skills' array")
                            )
                    }
                    cleaned.startsWith("[") -> JSONArray(cleaned)
                    else -> return ParsedOtaSkillPack(
                        emptyList(),
                        listOf("Invalid JSON format — expected array or {skills:[...]}")
                    )
                }
            } catch (e: Exception) {
                return ParsedOtaSkillPack(
                    emptyList(),
                    listOf("JSON parse error: ${e.message ?: "malformed JSON"}")
                )
            }

            val valid = mutableListOf<SkillEntity>()
            val rejected = mutableListOf<String>()
            val nowMs = System.currentTimeMillis()

            for (i in 0 until skillsArray.length()) {
                val obj = skillsArray.optJSONObject(i)
                if (obj == null) {
                    rejected.add("Skill #${i + 1}: expected JSON object")
                    continue
                }

                val triggersRaw = extractTriggerPhrases(obj)
                val name = obj.optString("name", "")
                    .ifBlank { obj.optString("title", "") }
                    .ifBlank { obj.optString("id", "") }
                    .ifBlank { triggersRaw.substringBefore(",").trim() }
                    .trim()
                if (name.isBlank()) {
                    rejected.add("Skill #${i + 1}: missing skill name")
                    continue
                }

                val stepsArray = obj.optJSONArray("steps")
                val steps = if (stepsArray != null) {
                    SkillStepCodec.parseSteps(stepsArray.toString())
                } else {
                    emptyList()
                }
                if (steps.isEmpty()) {
                    rejected.add("Skill '$name': no valid executable steps found")
                    continue
                }

                val violation = SafetyGuard.validateRemoteSkill(steps)
                if (violation != null) {
                    rejected.add("Skill '$name' blocked by SafetyGuard ($violation)")
                    continue
                }

                val targetPkg = obj.optString("targetPackage", "")
                    .ifBlank { obj.optString("appPackage", "") }
                    .trim()

                val rawMode = obj.optString("mode", "").trim()
                val mode = if (rawMode.isNotBlank()) {
                    SkillMode.fromStored(rawMode)
                } else {
                    SkillStepCodec.inferMode(steps)
                }
                val triggers = triggersRaw.ifBlank { name }
                val score = SkillEngine.computeEvolutionScore(
                    successCount = 0,
                    failCount = 0,
                    avgDurationMs = 0L,
                    mode = mode
                )

                valid.add(
                    SkillEntity(
                        name = name,
                        triggerPhrases = triggers,
                        targetPackage = targetPkg,
                        stepsJson = SkillStepCodec.toJson(steps),
                        mode = mode.name,
                        successCount = 0,
                        failCount = 0,
                        avgDurationMs = 0L,
                        evolutionScore = score,
                        updatedAt = nowMs
                    )
                )
            }

            return ParsedOtaSkillPack(validSkills = valid, rejectedReasons = rejected)
        }

        private fun extractTriggerPhrases(obj: JSONObject): String {
            val arrayField = obj.optJSONArray("triggerPhrases") ?: obj.optJSONArray("triggers")
            if (arrayField != null) {
                val items = buildList {
                    for (j in 0 until arrayField.length()) {
                        val s = arrayField.optString(j, "").trim()
                        if (s.isNotBlank()) add(s)
                    }
                }
                if (items.isNotEmpty()) return items.joinToString(", ")
            }
            return obj.optString("triggerPhrases", "")
                .ifBlank { obj.optString("triggerPhrase", "") }
                .ifBlank { obj.optString("triggers", "") }
                .trim()
        }
    }
}
