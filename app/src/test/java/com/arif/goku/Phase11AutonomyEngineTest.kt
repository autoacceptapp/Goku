package com.arif.goku

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.arif.goku.brain.ActiveBrainTier
import com.arif.goku.data.SecurePrefs
import com.arif.goku.data.db.HabitActionType
import com.arif.goku.data.db.SkillEntity
import com.arif.goku.data.db.SkillMode
import com.arif.goku.data.db.SkillStep
import com.arif.goku.data.db.SkillStepCodec
import com.arif.goku.data.db.SkillStepType
import com.arif.goku.habits.PredictedHabitSuggestion
import com.arif.goku.system.AutonomyCoordinator
import com.arif.goku.worker.DreamModeWorker
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class Phase11AutonomyEngineTest {

    @Test
    fun autonomyCoordinator_scoresReadinessAndPrioritizesEssentialSubsystems() {
        val minimal = AutonomyCoordinator.evaluateReadiness(
            fullAutonomyEnabled = true,
            activeBrainTier = ActiveBrainTier.OFFLINE_REFLEX,
            isAccessibilityActive = false,
            hasOverlayPermission = false,
            isOverlayRunning = false,
            hasMicPermission = false,
            isAdbConnected = false,
            isBatteryUnrestricted = false,
            hasCameraPermission = false,
            isNotificationListenerActive = false,
            isDreamModeScheduled = true
        )
        assertEquals(20, minimal.readinessPercent)
        assertEquals("SETUP 20%", minimal.modeLabel)
        assertEquals("accessibility", minimal.nextActionKey)

        val high = AutonomyCoordinator.evaluateReadiness(
            fullAutonomyEnabled = true,
            activeBrainTier = ActiveBrainTier.ONLINE_GEMINI,
            isAccessibilityActive = true,
            hasOverlayPermission = true,
            isOverlayRunning = true,
            hasMicPermission = true,
            isAdbConnected = true,
            isBatteryUnrestricted = true,
            hasCameraPermission = true,
            isNotificationListenerActive = true,
            isDreamModeScheduled = true
        )
        assertEquals(100, high.readinessPercent)
        assertEquals("AUTOPILOT 100%", high.modeLabel)
        assertNull(high.nextActionKey)

        val manual = AutonomyCoordinator.evaluateReadiness(
            fullAutonomyEnabled = false,
            activeBrainTier = ActiveBrainTier.OFFLINE_REFLEX,
            isAccessibilityActive = true,
            hasOverlayPermission = true,
            isOverlayRunning = true,
            hasMicPermission = true,
            isAdbConnected = false,
            isBatteryUnrestricted = false,
            hasCameraPermission = false,
            isNotificationListenerActive = false,
            isDreamModeScheduled = false
        )
        assertEquals("MANUAL", manual.modeLabel)
    }

    @Test
    fun habitAutoRun_gatesByMaturityCooldownAndSafetyGuard() {
        val now = 1_700_000_000_000L
        val immature = PredictedHabitSuggestion(
            id = "APP_LAUNCH|com.whatsapp",
            actionType = HabitActionType.APP_LAUNCH,
            target = "com.whatsapp",
            displayLabel = "WhatsApp",
            matchCount = 3,
            typicalTimeLabel = "09:00 AM",
            promptHindi = "Open WhatsApp?"
        )
        assertFalse(
            AutonomyCoordinator.isHabitEligibleForAutoRun(
                suggestion = immature,
                nowMillis = now,
                lastAutoRunById = emptyMap(),
                fullAutonomyEnabled = true,
                autoRunHabitsEnabled = true
            )
        )

        val matureSafe = immature.copy(matchCount = 5)
        assertTrue(
            AutonomyCoordinator.isHabitEligibleForAutoRun(
                suggestion = matureSafe,
                nowMillis = now,
                lastAutoRunById = emptyMap(),
                fullAutonomyEnabled = true,
                autoRunHabitsEnabled = true
            )
        )

        // Within 6h cooldown -> blocked
        assertFalse(
            AutonomyCoordinator.isHabitEligibleForAutoRun(
                suggestion = matureSafe,
                nowMillis = now,
                lastAutoRunById = mapOf(matureSafe.id to (now - 60_000L)),
                fullAutonomyEnabled = true,
                autoRunHabitsEnabled = true
            )
        )

        // Sensitive voice command ("call" / "adb") -> blocked even at 10+ matches
        val sensitiveVoice = PredictedHabitSuggestion(
            id = "VOICE_COMMAND|papa ko call karo",
            actionType = HabitActionType.VOICE_COMMAND,
            target = "Papa ko call karo",
            displayLabel = "Papa ko call karo",
            matchCount = 12,
            typicalTimeLabel = "08:00 PM",
            promptHindi = "Call Papa?"
        )
        assertFalse(
            AutonomyCoordinator.isHabitEligibleForAutoRun(
                suggestion = sensitiveVoice,
                nowMillis = now,
                lastAutoRunById = emptyMap(),
                fullAutonomyEnabled = true,
                autoRunHabitsEnabled = true
            )
        )
    }

    @Test
    fun offlineSelfIntents_respondWithoutCloudOrApiKey() {
        val timeReply = AutonomyCoordinator.matchOfflineSelfIntent(
            rawInput = "What time is it?",
            activeBrainTier = ActiveBrainTier.OFFLINE_REFLEX,
            memoryCount = 2
        )
        assertNotNull(timeReply)
        assertTrue(timeReply!!.contains("Abhi samay"))

        val capReply = AutonomyCoordinator.matchOfflineSelfIntent(
            rawInput = "What can you do? Check system status",
            activeBrainTier = ActiveBrainTier.OFFLINE_REFLEX,
            memoryCount = 4
        )
        assertNotNull(capReply)
        assertTrue(capReply!!.contains("Saved Memories: 4"))

        // Unhandled open-ended query should stay null so BrainRouter falls through normally
        val weather = AutonomyCoordinator.matchOfflineSelfIntent(
            rawInput = "Aaj ka mausam kaisa hai?",
            activeBrainTier = ActiveBrainTier.OFFLINE_REFLEX,
            memoryCount = 0
        )
        assertNull(weather)
    }

    @Test
    fun dreamMode_offlineDeterministicOptimizationAndHabitSynthesisWorkWithoutAi() {
        val bloatedSteps = listOf(
            SkillStep(SkillStepType.OPEN_APP, target = "Spotify", delayMs = 2000L),
            SkillStep(SkillStepType.WAIT, delayMs = 1500L),
            SkillStep(SkillStepType.WAIT, delayMs = 1500L)
        )
        val bloatedSkill = SkillEntity(
            id = 42L,
            name = "Open Spotify",
            triggerPhrases = "spotify",
            targetPackage = "com.spotify.music",
            stepsJson = SkillStepCodec.toJson(bloatedSteps),
            mode = SkillMode.UI_TAP.name,
            successCount = 4,
            failCount = 2,
            avgDurationMs = 2500L,
            evolutionScore = 40
        )

        val optimized = DreamModeWorker.optimizeSkillDeterministically(bloatedSkill)
        assertNotNull(optimized)
        assertEquals(0, optimized!!.failCount)
        assertTrue(optimized.evolutionScore > bloatedSkill.evolutionScore)
        val parsed = optimized.parsedSteps()
        assertEquals(2, parsed.size)
        assertEquals("com.spotify.music", parsed[0].target)
        assertEquals(600L, parsed[0].delayMs)

        val synthesized = DreamModeWorker.synthesizeOfflineHabitSkill("WiFi on karo")
        assertNotNull(synthesized)
        assertEquals(SkillMode.ADB_FAST.name, synthesized!!.mode)
        assertTrue(synthesized.stepsJson.contains("svc wifi enable"))
    }

    @Test
    fun securePrefs_defaultsEnableSelfIndependentAutonomyAndPersistToggles() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val prefs = SecurePrefs(context)

        assertTrue(prefs.isFullAutonomyEnabled())
        assertTrue(prefs.isAutoRunHabitsEnabled())
        assertTrue(prefs.isAutoAdbSelfHealEnabled())
        assertTrue(prefs.isAutoOverlayStartEnabled())
        assertTrue(prefs.isDreamModeEnabled())

        prefs.setFullAutonomyEnabled(false)
        prefs.setAutoRunHabitsEnabled(false)
        prefs.setAutoAdbSelfHealEnabled(false)
        prefs.setAutoOverlayStartEnabled(false)

        val snap = prefs.settingsFlow.value
        assertFalse(snap.fullAutonomyEnabled)
        assertFalse(snap.autoRunHabitsEnabled)
        assertFalse(snap.autoAdbSelfHealEnabled)
        assertFalse(snap.autoOverlayStartEnabled)

        // Restore defaults cleanly
        prefs.setFullAutonomyEnabled(true)
        prefs.setAutoRunHabitsEnabled(true)
        prefs.setAutoAdbSelfHealEnabled(true)
        prefs.setAutoOverlayStartEnabled(true)
    }
}
