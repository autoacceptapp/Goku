package com.arif.goku.system

import com.arif.goku.brain.ActiveBrainTier
import com.arif.goku.data.db.HabitActionType
import com.arif.goku.habits.PredictedHabitSuggestion
import com.arif.goku.safety.SafetyGuard
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class AutonomySubsystemCheck(
    val key: String,
    val title: String,
    val isReady: Boolean,
    val weight: Int,
    val isOptional: Boolean = false,
    val actionLabel: String = ""
)

data class AutonomyReadinessState(
    val readinessPercent: Int = 55,
    val modeLabel: String = "OFFLINE READY",
    val summaryText: String = "Offline reflex engine active.",
    val activeCount: Int = 1,
    val totalChecks: Int = 6,
    val nextActionHint: String? = null,
    val nextActionKey: String? = null,
    val checks: List<AutonomySubsystemCheck> = emptyList(),
    val lastSelfHealTimestampMs: Long = 0L
)

/**
 * Coordinates zero-config autonomous readiness scoring, safe auto-habit gating,
 * and offline self-status diagnostics so GokuAgent runs independently at ₹0 cost.
 */
object AutonomyCoordinator {

    const val MATURE_HABIT_MIN_MATCHES = 5
    const val AUTO_HABIT_COOLDOWN_MS = 6L * 60L * 60L * 1000L // 6 hours per habit pattern

    fun evaluateReadiness(
        fullAutonomyEnabled: Boolean,
        activeBrainTier: ActiveBrainTier,
        isAccessibilityActive: Boolean,
        hasOverlayPermission: Boolean,
        isOverlayRunning: Boolean,
        hasMicPermission: Boolean,
        isAdbConnected: Boolean,
        isBatteryUnrestricted: Boolean,
        hasCameraPermission: Boolean,
        isNotificationListenerActive: Boolean,
        isDreamModeScheduled: Boolean,
        lastSelfHealTimestampMs: Long = 0L
    ): AutonomyReadinessState {
        val checks = listOf(
            AutonomySubsystemCheck(
                key = "offline_core",
                title = when (activeBrainTier) {
                    ActiveBrainTier.ONLINE_GEMINI -> "Hybrid Brain (Gemini + Offline Reflex)"
                    ActiveBrainTier.OFFLINE_LOCAL_AI -> "Hybrid Brain (Local LLM + Reflex)"
                    ActiveBrainTier.OFFLINE_REFLEX -> "Offline Reflex Engine (0ms Ready)"
                },
                isReady = true,
                weight = 20
            ),
            AutonomySubsystemCheck(
                key = "accessibility",
                title = "Accessibility Autopilot",
                isReady = isAccessibilityActive,
                weight = 25,
                actionLabel = "Enable"
            ),
            AutonomySubsystemCheck(
                key = "overlay",
                title = "Floating Command Overlay",
                isReady = hasOverlayPermission && isOverlayRunning,
                weight = 15,
                actionLabel = if (!hasOverlayPermission) "Grant" else "Start"
            ),
            AutonomySubsystemCheck(
                key = "mic",
                title = "Hands-Free Voice Mic",
                isReady = hasMicPermission,
                weight = 15,
                actionLabel = "Allow"
            ),
            AutonomySubsystemCheck(
                key = "adb",
                title = "Local ADB Shell (127.0.0.1:5555)",
                isReady = isAdbConnected,
                weight = 15,
                isOptional = true,
                actionLabel = "Connect"
            ),
            AutonomySubsystemCheck(
                key = "battery",
                title = "Unrestricted Background Power",
                isReady = isBatteryUnrestricted,
                weight = 10,
                isOptional = true,
                actionLabel = "Allow"
            ),
            AutonomySubsystemCheck(
                key = "camera",
                title = "Camera Vision Sensor",
                isReady = hasCameraPermission,
                weight = 0,
                isOptional = true,
                actionLabel = "Allow"
            ),
            AutonomySubsystemCheck(
                key = "notifications",
                title = "Notification Brain",
                isReady = isNotificationListenerActive,
                weight = 0,
                isOptional = true,
                actionLabel = "Enable"
            ),
            AutonomySubsystemCheck(
                key = "dream",
                title = "Overnight Skill Evolution",
                isReady = isDreamModeScheduled,
                weight = 0,
                isOptional = true,
                actionLabel = "Enable"
            )
        )

        val totalWeight = checks.sumOf { it.weight }.coerceAtLeast(1)
        val earnedWeight = checks.filter { it.isReady }.sumOf { it.weight }
        val percent = ((earnedWeight * 100f) / totalWeight).toInt().coerceIn(0, 100)

        val essentialMissing = checks.firstOrNull { !it.isOptional && !it.isReady }
        val recommendedMissing = essentialMissing ?: checks.firstOrNull { it.weight > 0 && !it.isReady }

        val activeCount = checks.count { it.isReady }
        val modeLabel = when {
            !fullAutonomyEnabled -> "MANUAL"
            percent >= 85 -> "AUTOPILOT $percent%"
            percent >= 50 -> "AUTO $percent%"
            else -> "SETUP $percent%"
        }

        val summary = when {
            !fullAutonomyEnabled -> "Manual mode active — enable Full Autonomy for self-healing."
            recommendedMissing == null -> "All core & power subsystems online ($activeCount/${checks.size})."
            essentialMissing != null -> "Core offline control active. Next step: ${essentialMissing.title}."
            else -> "Core autopilot active ($percent%). Optional boost: ${recommendedMissing.title}."
        }

        return AutonomyReadinessState(
            readinessPercent = percent,
            modeLabel = modeLabel,
            summaryText = summary,
            activeCount = activeCount,
            totalChecks = checks.size,
            nextActionHint = recommendedMissing?.title,
            nextActionKey = recommendedMissing?.key,
            checks = checks,
            lastSelfHealTimestampMs = lastSelfHealTimestampMs
        )
    }

    /**
     * Returns true when a predicted habit is mature (`matchCount >= 5`), outside its 6h cooldown,
     * and guaranteed safe (never auto-executes calls, SMS, WhatsApp, ADB shell, or app freezes).
     */
    fun isHabitEligibleForAutoRun(
        suggestion: PredictedHabitSuggestion,
        nowMillis: Long,
        lastAutoRunById: Map<String, Long>,
        fullAutonomyEnabled: Boolean,
        autoRunHabitsEnabled: Boolean,
        safetyGuard: SafetyGuard = SafetyGuard()
    ): Boolean {
        if (!fullAutonomyEnabled || !autoRunHabitsEnabled) return false
        if (suggestion.matchCount < MATURE_HABIT_MIN_MATCHES) return false

        val lastRun = lastAutoRunById[suggestion.id] ?: 0L
        if (lastRun > 0L && nowMillis - lastRun < AUTO_HABIT_COOLDOWN_MS) return false

        if (suggestion.actionType == HabitActionType.VOICE_COMMAND) {
            val sensitive = safetyGuard.inspectForSensitiveAction(suggestion.displayLabel)
            if (sensitive != null) return false
            val lower = suggestion.displayLabel.lowercase(Locale.US)
            if (lower.contains("stop") || lower.contains("delete") || lower.contains("freeze")) {
                return false
            }
        }
        return true
    }

    /**
     * Pure offline assistant answers for self-diagnostics, capabilities, and time/date queries
     * so basic queries succeed instantaneously with zero cloud dependency.
     */
    fun matchOfflineSelfIntent(
        rawInput: String,
        activeBrainTier: ActiveBrainTier,
        memoryCount: Int = 0
    ): String? {
        val lower = rawInput.trim().lowercase(Locale.US)
        if (lower.isEmpty()) return null

        val asksTime = lower == "time" || lower == "date" ||
            lower.contains("what time") || lower.contains("current time") ||
            lower.contains("kitne baje") || lower.contains("time kya") ||
            lower.contains("aaj ki tarikh") || lower.contains("aaj date")
        if (asksTime) {
            val now = Date()
            val timeStr = SimpleDateFormat("hh:mm a", Locale.getDefault()).format(now)
            val dateStr = SimpleDateFormat("EEE, dd MMM yyyy", Locale.getDefault()).format(now)
            return "Abhi samay $timeStr hai ($dateStr)."
        }

        val asksCapabilities = lower.contains("what can you do") ||
            lower.contains("kya kar sakte") ||
            lower.contains("help") ||
            lower.contains("capabilities") ||
            lower.contains("commands") ||
            lower.contains("autonomy status") ||
            lower.contains("system status") ||
            lower.contains("self check")
        if (asksCapabilities) {
            val tierLabel = activeBrainTier.badgeText
            return buildString {
                append("Active Engine: $tierLabel | Saved Memories: $memoryCount. ")
                append("Main bina internet ke Torch, Wi-Fi, Bluetooth, Volume, Alarm, Apps open karna, ")
                append("Notifications padhna, Phone Doctor scan, Deep Focus Mode, Camera Vision, ")
                append("Screen Highlight, aur Offline HTML Mini-Apps bana sakta hoon.")
            }
        }

        return null
    }
}
