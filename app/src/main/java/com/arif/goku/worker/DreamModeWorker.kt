package com.arif.goku.worker

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import androidx.core.app.NotificationCompat
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.arif.goku.brain.BrainRouter
import com.arif.goku.brain.GeminiChatClient
import com.arif.goku.brain.OfflineLlmEngine
import com.arif.goku.data.SecurePrefs
import com.arif.goku.data.db.GokuDatabase
import com.arif.goku.data.db.HabitActionType
import com.arif.goku.data.db.MemoryManager
import com.arif.goku.data.db.SkillEntity
import com.arif.goku.data.db.SkillMode
import com.arif.goku.data.db.SkillStep
import com.arif.goku.data.db.SkillStepCodec
import com.arif.goku.data.db.SkillStepType
import com.arif.goku.skills.OtaSkillSyncEngine
import com.arif.goku.skills.SkillEngine
import com.example.R
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.concurrent.TimeUnit

data class DreamModeSummary(
    val optimizedSkillsCount: Int,
    val prebuiltHabitSkillsCount: Int,
    val morningSummaryHindi: String,
    val otaImportedCount: Int = 0,
    val otaUpdatedCount: Int = 0,
    val otaRejectedCount: Int = 0,
    val otaSyncSummary: String = ""
)

/**
 * Phase 7 Dream Mode Overnight Self-Optimization Worker (`WorkManager`).
 *
 * Scheduled under strict battery/data-friendly constraints:
 * - `setRequiresCharging(true)`
 * - `NetworkType.UNMETERED` (Wi-Fi)
 *
 * Overnight responsibilities:
 * 1) Finds failed or low-`evolutionScore` `UI_TAP` skills and asks `BrainRouter` to upgrade them
 *    into faster `INTENT` or `ADB_FAST` versions.
 * 2) Scans `HabitDao` for frequent un-skilled commands/apps (3+ occurrences) and pre-builds offline
 *    Skills for them.
 * 3) Saves a Morning Dream Summary for Arif in `SecurePrefs` + posts a gentle morning notification.
 */
class DreamModeWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        var offlineLlm: OfflineLlmEngine? = null
        var securePrefs: SecurePrefs? = null
        try {
            val prefs = SecurePrefs(applicationContext)
            securePrefs = prefs
            val db = GokuDatabase.getInstance(applicationContext)
            val memoryManager = MemoryManager(db.memoryDao(), db.chatHistoryDao())
            val geminiClient = GeminiChatClient(applicationContext, prefs)
            val llm = OfflineLlmEngine(applicationContext)
            offlineLlm = llm
            val brainRouter = BrainRouter(geminiClient, llm, memoryManager)
            val otaSyncEngine = OtaSkillSyncEngine(
                context = applicationContext,
                skillDao = db.skillDao(),
                securePrefs = prefs
            )

            val summary = executeDreamCycle(
                db = db,
                brainRouter = brainRouter,
                otaSyncEngine = otaSyncEngine,
                autoOtaEnabled = prefs.isAutoOtaSkillSyncEnabled(),
                otaFeedUrl = prefs.getOtaSkillsFeedUrl()
            )
            prefs.saveLastDreamReport(summary.morningSummaryHindi)
            postMorningDreamNotification(applicationContext, summary.morningSummaryHindi)
            Result.success()
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Exception) {
            runCatching {
                securePrefs?.saveLastDreamReport("Dream Mode partial run: ${e.message ?: "unknown error"}")
            }
            Result.retry()
        } finally {
            runCatching { offlineLlm?.closeEngine() }
        }
    }

    companion object {
        const val UNIQUE_PERIODIC_WORK_NAME = "goku_dream_mode_overnight"
        const val UNIQUE_IMMEDIATE_WORK_NAME = "goku_dream_mode_immediate"
        private const val DREAM_CHANNEL_ID = "goku_dream_mode_channel"

        /**
         * Core dream-cycle algorithm extracted so both `DreamModeWorker` and unit tests can run it cleanly.
         */
        @JvmOverloads
        suspend fun executeDreamCycle(
            db: GokuDatabase,
            brainRouter: BrainRouter,
            otaSyncEngine: OtaSkillSyncEngine? = null,
            autoOtaEnabled: Boolean = false,
            otaFeedUrl: String = ""
        ): DreamModeSummary {
            val skillDao = db.skillDao()
            val habitDao = db.habitDao()

            var optimizedCount = 0
            var prebuiltCount = 0
            var otaImportedCount = 0
            var otaUpdatedCount = 0
            var otaRejectedCount = 0
            var otaSummary = ""

            // 0. Phase 10: Overnight Auto-OTA Skill Pack Sync (if enabled & HTTPS URL configured)
            if (autoOtaEnabled && otaSyncEngine != null && otaFeedUrl.isNotBlank()) {
                val otaRes = otaSyncEngine.syncFromUrl(otaFeedUrl)
                otaRes.onSuccess { report ->
                    otaImportedCount = report.importedCount
                    otaUpdatedCount = report.updatedCount
                    otaRejectedCount = report.rejectedUnsafeCount
                    otaSummary = report.summaryHindi
                }.onFailure { err ->
                    otaSummary = "Overnight OTA sync skipped: ${err.message ?: "network error"}"
                }
            }

            // 1. Optimize failed or low-evolutionScore UI_TAP skills into INTENT / ADB_FAST
            val candidates = skillDao.getCandidatesForOptimization(maxScore = 75, limit = 5)
            for (skill in candidates) {
                val upgraded = optimizeSingleSkill(skill, brainRouter)
                if (upgraded != null) {
                    skillDao.updateSkill(upgraded)
                    optimizedCount++
                }
            }

            // 2. Pre-build Skills for frequent un-skilled HabitPredictor commands/apps (3+ occurrences)
            val allSkills = skillDao.getAllSkillsSnapshot()
            val recentHabits = habitDao.getRecentEventsSnapshot(limit = 400)
            val frequentHabits = recentHabits
                .groupBy { "${it.actionType}|${it.targetPackageOrCommand}" }
                .values
                .filter { it.size >= 3 }
                .sortedByDescending { it.size }
                .take(4)

            for (group in frequentHabits) {
                val sample = group.first()
                val alreadySkilled = SkillEngine.matchBestSkill(sample.displayLabel, allSkills) != null ||
                    allSkills.any {
                        it.targetPackage.equals(sample.targetPackageOrCommand, ignoreCase = true) ||
                            it.name.equals(sample.displayLabel, ignoreCase = true)
                    }
                if (alreadySkilled) continue

                val newSkill = buildSkillForHabit(sample.actionType, sample.targetPackageOrCommand, sample.displayLabel, brainRouter)
                if (newSkill != null) {
                    skillDao.insertSkill(newSkill)
                    prebuiltCount++
                }
            }

            val morningHindi = buildString {
                append("Good Morning! Dream Mode complete: ")
                append("$optimizedCount skills optimize kiye gaye")
                append(" aur $prebuiltCount frequent habits ke liye naye offline skills tayyar kiye gaye.")
                if (otaSummary.isNotBlank()) {
                    append(" $otaSummary")
                }
            }

            return DreamModeSummary(
                optimizedSkillsCount = optimizedCount,
                prebuiltHabitSkillsCount = prebuiltCount,
                morningSummaryHindi = morningHindi,
                otaImportedCount = otaImportedCount,
                otaUpdatedCount = otaUpdatedCount,
                otaRejectedCount = otaRejectedCount,
                otaSyncSummary = otaSummary
            )
        }

        private suspend fun optimizeSingleSkill(
            skill: SkillEntity,
            brainRouter: BrainRouter
        ): SkillEntity? {
            val prompt = """
                Optimize this Android GokuAgent Skill for maximum speed and reliability.
                Current Skill:
                Name: ${skill.name}
                Triggers: ${skill.triggerPhrases}
                Package: ${skill.targetPackage}
                Mode: ${skill.mode} (Success=${skill.successCount}, Fail=${skill.failCount}, Score=${skill.evolutionScore})
                Current stepsJson: ${skill.stepsJson}

                Upgrade slow UI_TAP steps into direct `INTENT_URI` deep links or `ADB_SHELL` commands wherever possible.
                Return STRICT JSON ONLY:
                {"name":"${skill.name}","triggerPhrases":"${skill.triggerPhrases}","targetPackage":"${skill.targetPackage}","mode":"ADB_FAST|INTENT|UI_TAP","steps":[...]}
            """.trimIndent()

            val raw = brainRouter.askMultimodalOrLocal(
                prompt = prompt,
                imageBytes = null,
                systemInstruction = "You are GokuAgent's Dream Mode Skill Optimizer. Output strict JSON only.",
                includeGoogleSearchTool = false
            ).getOrNull()

            if (raw != null) {
                val candidate = SkillEngine.parseSynthesizedSkillJson(raw, skill.name)
                if (candidate != null) {
                    val upgradedMode = candidate.modeEnum()
                    val shouldApply = upgradedMode.speedBonus > skill.modeEnum().speedBonus ||
                        candidate.stepsJson != skill.stepsJson
                    if (shouldApply) {
                        val refreshedScore = SkillEngine.computeEvolutionScore(
                            successCount = skill.successCount,
                            failCount = 0,
                            avgDurationMs = skill.avgDurationMs,
                            mode = upgradedMode
                        )
                        return skill.copy(
                            stepsJson = candidate.stepsJson,
                            mode = upgradedMode.name,
                            failCount = 0,
                            evolutionScore = refreshedScore,
                            updatedAt = System.currentTimeMillis()
                        )
                    }
                }
            }

            // Deterministic offline self-optimization fallback (works at ₹0 with zero internet)
            return optimizeSkillDeterministically(skill)
        }

        fun optimizeSkillDeterministically(skill: SkillEntity): SkillEntity? {
            val steps = skill.parsedSteps()
            if (steps.isEmpty()) return null

            val cleaned = mutableListOf<SkillStep>()
            for (step in steps) {
                val prev = cleaned.lastOrNull()
                if (step.type == SkillStepType.WAIT && prev?.type == SkillStepType.WAIT) {
                    continue
                }
                val tightenedDelay = step.delayMs.coerceIn(0L, 600L)
                cleaned.add(step.copy(delayMs = tightenedDelay))
            }

            // Upgrade OPEN_APP to targetPackage if known and valid
            val upgraded = cleaned.map { step ->
                if (step.type == SkillStepType.OPEN_APP &&
                    !step.target.contains(".") &&
                    skill.targetPackage.contains(".")
                ) {
                    step.copy(target = skill.targetPackage)
                } else {
                    step
                }
            }

            val newJson = SkillStepCodec.toJson(upgraded)
            val newMode = SkillStepCodec.inferMode(upgraded)
            val changed = newJson != skill.stepsJson ||
                newMode.name != skill.mode ||
                skill.failCount > 0

            if (!changed) return null

            val refreshedScore = SkillEngine.computeEvolutionScore(
                successCount = skill.successCount,
                failCount = 0,
                avgDurationMs = skill.avgDurationMs.coerceAtMost(900L),
                mode = newMode
            )
            return skill.copy(
                stepsJson = newJson,
                mode = newMode.name,
                failCount = 0,
                evolutionScore = refreshedScore,
                updatedAt = System.currentTimeMillis()
            )
        }

        private suspend fun buildSkillForHabit(
            actionTypeRaw: String,
            target: String,
            displayLabel: String,
            brainRouter: BrainRouter
        ): SkillEntity? {
            val actionType = HabitActionType.fromStored(actionTypeRaw)
            if (actionType == HabitActionType.APP_LAUNCH) {
                val steps = listOf(SkillStep(SkillStepType.OPEN_APP, target = target, delayMs = 300L))
                return SkillEntity(
                    name = "Open $displayLabel",
                    triggerPhrases = "open $displayLabel, $displayLabel kholo, $displayLabel chalu karo",
                    targetPackage = target,
                    stepsJson = SkillStepCodec.toJson(steps),
                    mode = SkillMode.INTENT.name,
                    evolutionScore = SkillEngine.computeEvolutionScore(1, 0, 500L, SkillMode.INTENT),
                    updatedAt = System.currentTimeMillis()
                )
            }

            // Voice command habit -> ask BrainRouter to synthesize a reusable skill
            val prompt = """
                Pre-build a reusable Android Skill for this frequent user habit command:
                "$displayLabel"
                Output STRICT JSON ONLY:
                {"name":"Short Name","triggerPhrases":"$displayLabel","targetPackage":"","mode":"ADB_FAST|INTENT|UI_TAP","steps":[...]}
            """.trimIndent()
            val raw = brainRouter.askMultimodalOrLocal(
                prompt = prompt,
                imageBytes = null,
                systemInstruction = "Output strict JSON only for GokuAgent Skill.",
                includeGoogleSearchTool = false
            ).getOrNull()

            if (raw != null) {
                SkillEngine.parseSynthesizedSkillJson(raw, displayLabel)?.let { return it }
            }

            // Deterministic offline synthesis for frequent voice commands matched by Tier-1 Reflex
            return synthesizeOfflineHabitSkill(displayLabel)
        }

        fun synthesizeOfflineHabitSkill(displayLabel: String): SkillEntity? {
            val reflex = BrainRouter.matchFastOfflineReflex(displayLabel) ?: return null
            val steps: List<SkillStep> = when (reflex.type) {
                com.arif.goku.action.GokuActionType.TOGGLE_SETTING -> {
                    val on = reflex.enabled ?: true
                    when (reflex.setting.lowercase()) {
                        "wifi" -> listOf(
                            SkillStep(
                                SkillStepType.ADB_SHELL,
                                value = if (on) "svc wifi enable" else "svc wifi disable",
                                delayMs = 200L
                            )
                        )
                        "bluetooth" -> listOf(
                            SkillStep(
                                SkillStepType.ADB_SHELL,
                                value = if (on) "cmd bluetooth_manager enable" else "cmd bluetooth_manager disable",
                                delayMs = 200L
                            )
                        )
                        else -> listOf(
                            SkillStep(SkillStepType.INTENT_URI, target = "android.settings.SETTINGS", delayMs = 250L)
                        )
                    }
                }
                com.arif.goku.action.GokuActionType.OPEN_APP -> {
                    if (reflex.target.isBlank()) return null
                    listOf(SkillStep(SkillStepType.OPEN_APP, target = reflex.target, delayMs = 250L))
                }
                else -> return null
            }

            val mode = SkillStepCodec.inferMode(steps)
            return SkillEntity(
                name = displayLabel.take(36),
                triggerPhrases = displayLabel.lowercase(),
                targetPackage = "",
                stepsJson = SkillStepCodec.toJson(steps),
                mode = mode.name,
                evolutionScore = SkillEngine.computeEvolutionScore(1, 0, 500L, mode),
                updatedAt = System.currentTimeMillis()
            )
        }

        private fun postMorningDreamNotification(context: Context, summaryHindi: String) {
            try {
                val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
                val channel = NotificationChannel(
                    DREAM_CHANNEL_ID,
                    "GokuAgent Dream Mode",
                    NotificationManager.IMPORTANCE_DEFAULT
                ).apply {
                    description = "Morning self-optimization reports from GokuAgent Dream Mode."
                }
                nm.createNotificationChannel(channel)

                val notif = NotificationCompat.Builder(context, DREAM_CHANNEL_ID)
                    .setSmallIcon(R.mipmap.ic_launcher)
                    .setContentTitle("Goku Dream Mode — Morning Report")
                    .setContentText(summaryHindi)
                    .setStyle(NotificationCompat.BigTextStyle().bigText(summaryHindi))
                    .setAutoCancel(true)
                    .build()
                nm.notify(7007, notif)
            } catch (_: Exception) {
            }
        }
    }
}

/**
 * Helper scheduling overnight Charging + Unmetered Wi-Fi Dream Mode via AndroidX WorkManager.
 */
object DreamModeScheduler {
    fun buildOvernightConstraints(): Constraints {
        return Constraints.Builder()
            .setRequiresCharging(true)
            .setRequiredNetworkType(NetworkType.UNMETERED)
            .build()
    }

    fun scheduleOvernight(context: Context) {
        runCatching {
            val request = PeriodicWorkRequestBuilder<DreamModeWorker>(24, TimeUnit.HOURS)
                .setConstraints(buildOvernightConstraints())
                .build()
            WorkManager.getInstance(context.applicationContext).enqueueUniquePeriodicWork(
                DreamModeWorker.UNIQUE_PERIODIC_WORK_NAME,
                ExistingPeriodicWorkPolicy.UPDATE,
                request
            )
        }
    }

    fun cancelOvernight(context: Context) {
        runCatching {
            WorkManager.getInstance(context.applicationContext)
                .cancelUniqueWork(DreamModeWorker.UNIQUE_PERIODIC_WORK_NAME)
        }
    }

    fun triggerImmediateDream(context: Context) {
        runCatching {
            val request = OneTimeWorkRequestBuilder<DreamModeWorker>()
                .setConstraints(
                    Constraints.Builder()
                        .setRequiredNetworkType(NetworkType.NOT_REQUIRED)
                        .build()
                )
                .build()
            WorkManager.getInstance(context.applicationContext).enqueueUniqueWork(
                DreamModeWorker.UNIQUE_IMMEDIATE_WORK_NAME,
                ExistingWorkPolicy.REPLACE,
                request
            )
        }
    }
}
