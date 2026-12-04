package com.arif.goku

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.arif.goku.action.ActionExecutor
import com.arif.goku.adb.LocalAdbManager
import com.arif.goku.adb.VirtualDisplayConfig
import com.arif.goku.adb.VirtualDisplayController
import com.arif.goku.adb.VirtualDisplaySession
import com.arif.goku.brain.BrainRouter
import com.arif.goku.brain.ContextBrain
import com.arif.goku.brain.GeminiChatClient
import com.arif.goku.brain.OfflineLlmEngine
import com.arif.goku.data.SecurePrefs
import com.arif.goku.data.db.GokuDatabase
import com.arif.goku.data.db.MemoryManager
import com.arif.goku.data.db.SkillEntity
import com.arif.goku.data.db.SkillMode
import com.arif.goku.data.db.SkillStep
import com.arif.goku.data.db.SkillStepCodec
import com.arif.goku.data.db.SkillStepType
import com.arif.goku.pilot.UniversalAppPilot
import com.arif.goku.safety.SafetyGuard
import com.arif.goku.skills.OtaSkillSyncEngine
import com.arif.goku.skills.SkillEngine
import com.arif.goku.system.LogcatDoctor
import com.arif.goku.system.SystemPowerTools
import com.arif.goku.worker.DreamModeWorker
import kotlinx.coroutines.runBlocking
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
class Phase10VirtualDisplayOtaTest {

    @Test
    fun localAdbDisplayHelpers_formatAndValidateCommandsSafely() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val prefs = SecurePrefs(context)
        val adb = LocalAdbManager(context, prefs)

        assertEquals(
            "am start --display 7 -n com.whatsapp/.HomeActivity",
            LocalAdbManager.buildLaunchOnDisplayCommand("com.whatsapp", 7, "com.whatsapp/.HomeActivity")
        )
        assertEquals(
            "am start --display 7 -a android.intent.action.MAIN -c android.intent.category.LAUNCHER -p com.whatsapp",
            LocalAdbManager.buildLaunchOnDisplayCommand("com.whatsapp", 7, null)
        )
        assertEquals(
            "input -d 9 tap 360 640",
            LocalAdbManager.buildTapOnDisplayCommand(9, 360, 640)
        )
        assertEquals(
            "input -d 9 text hello%sworld",
            LocalAdbManager.buildTextOnDisplayCommand(9, "hello world;$`")
        )
        assertEquals(
            "am start --display 5 -a android.intent.action.VIEW -d https://example.com",
            LocalAdbManager.formatCommandForDisplay(5, "am start -a android.intent.action.VIEW -d https://example.com")
        )
        assertEquals(
            "input -d 5 tap 100 200",
            LocalAdbManager.formatCommandForDisplay(5, "input tap 100 200")
        )

        // Invalid displayId or malicious package name must fail cleanly before socket I/O
        assertTrue(adb.runShellCommandOnDisplay(0, "input tap 10 10").isFailure)
        assertTrue(adb.launchAppOnVirtualDisplay("com.bad;rm -rf /", 3).isFailure)
        assertTrue(adb.inputTapOnDisplay(-1, 50, 50).isFailure)
    }

    @Test
    fun virtualDisplayController_alwaysReleasesResourcesInFinally() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val prefs = SecurePrefs(context)
        val adb = LocalAdbManager(context, prefs)

        var closeCount = 0
        val fakeSession = object : VirtualDisplaySession {
            override val displayId: Int = 42
            override val width: Int = 720
            override val height: Int = 1280
            override fun close() {
                closeCount++
            }
        }

        val controller = VirtualDisplayController(
            context = context,
            adbManager = adb,
            customSessionFactory = { Result.success(fakeSession) }
        )

        // 1. Success path closes session and clears activeDisplayId
        val okRes = controller.withVirtualDisplaySession { session ->
            assertEquals(42, session.displayId)
            assertEquals(42, controller.activeDisplayId.value)
            "done"
        }
        assertTrue(okRes.isSuccess)
        assertEquals("done", okRes.getOrNull())
        assertEquals(1, closeCount)
        assertNull(controller.activeDisplayId.value)

        // 2. Exception path still guarantees session.close() in finally
        val errRes = controller.withVirtualDisplaySession<String> {
            throw IllegalStateException("Simulated step failure")
        }
        assertTrue(errRes.isFailure)
        assertEquals(2, closeCount)
        assertNull(controller.activeDisplayId.value)
    }

    @Test
    fun skillEngine_virtualDisplayFallsBackCleanlyWhenAdbDisconnected() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val prefs = SecurePrefs(context)
        val db = Room.inMemoryDatabaseBuilder(context, GokuDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        try {
            val memoryManager = MemoryManager(db.memoryDao(), db.chatHistoryDao())
            val gemini = GeminiChatClient(context, prefs)
            val offlineLlm = OfflineLlmEngine(context)
            val brainRouter = BrainRouter(gemini, offlineLlm, memoryManager)
            val adb = LocalAdbManager(context, prefs) // Disconnected by default
            val contextBrain = ContextBrain(context)
            val powerTools = SystemPowerTools(context, adb)
            val actionExecutor = ActionExecutor(context, adb, contextBrain, powerTools)
            val pilot = UniversalAppPilot.create(context, adb, brainRouter, actionExecutor)
            val doctor = LogcatDoctor(context, adb, brainRouter)
            val vdController = VirtualDisplayController(
                context = context,
                adbManager = adb,
                customSessionFactory = {
                    Result.failure(SecurityException("OEM blocked VirtualDisplay"))
                }
            )
            val spokenLines = mutableListOf<String>()
            val skillEngine = SkillEngine(
                context = context,
                skillDao = db.skillDao(),
                actionExecutor = actionExecutor,
                adbManager = adb,
                brainRouter = brainRouter,
                universalPilot = pilot,
                onSpeakStep = { spokenLines.add(it) },
                virtualDisplayController = vdController,
                logcatDoctor = doctor
            )

            val skill = SkillEntity(
                id = 10L,
                name = "Quick Voice Greeting",
                triggerPhrases = "say hello, namaste bolo",
                stepsJson = SkillStepCodec.toJson(
                    listOf(
                        SkillStep(SkillStepType.WAIT, value = "100", delayMs = 0L),
                        SkillStep(SkillStepType.SPEAK, value = "Namaste Boss!", delayMs = 0L)
                    )
                ),
                mode = SkillMode.ADB_FAST.name
            )
            val insertedId = db.skillDao().insertSkill(skill.copy(id = 0L))
            val saved = db.skillDao().getById(insertedId)!!

            val report = skillEngine.runSkill(
                skill = saved,
                allowSelfHeal = false,
                runInVirtualDisplay = true
            )

            assertTrue("Fallback foreground run should succeed cleanly", report.success)
            assertFalse("Should not claim virtual display succeeded when ADB was disconnected", report.usedVirtualDisplay)
            assertTrue(report.virtualDisplayFallbackReason.contains("ADB", ignoreCase = true))
            assertEquals(listOf("Namaste Boss!"), spokenLines)
            assertTrue(doctor.recentWarnings.value.isNotEmpty())
        } finally {
            db.close()
        }
    }

    @Test
    fun safetyGuardAndOtaSyncEngine_blockDestructiveCommandsAndImportSafeSkills() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val prefs = SecurePrefs(context)
        val db = Room.inMemoryDatabaseBuilder(context, GokuDatabase::class.java)
            .allowMainThreadQueries()
            .build()

        try {
            // Direct SafetyGuard checks on dangerous shell payloads
            val dangerousPayloads = listOf(
                "rm -rf /sdcard/Download",
                "pm uninstall com.whatsapp",
                "reboot",
                "format data",
                "dd if=/dev/zero of=/dev/block/sda",
                "su -c id",
                "chmod 777 /data/local/tmp",
                "echo ok && rm -rf /tmp/x"
            )
            for (cmd in dangerousPayloads) {
                val violation = SafetyGuard.validateRemoteSkillStep(
                    SkillStep(SkillStepType.ADB_SHELL, value = cmd)
                )
                assertNotNull("Expected SafetyGuard to block '$cmd'", violation)
            }

            // Safe commands must pass
            assertNull(
                SafetyGuard.validateRemoteSkillStep(
                    SkillStep(SkillStepType.ADB_SHELL, value = "settings put system screen_brightness 180")
                )
            )
            assertNull(
                SafetyGuard.validateRemoteSkillStep(
                    SkillStep(SkillStepType.INTENT_URI, target = "https://www.youtube.com/results?search_query=lofi")
                )
            )
            assertNotNull(
                SafetyGuard.validateRemoteSkillStep(
                    SkillStep(SkillStepType.INTENT_URI, target = "javascript:alert(1)")
                )
            )

            // HTTPS validation
            assertNotNull(OtaSkillSyncEngine.validateFeedUrl("http://insecure.example.com/skills.json"))
            assertNull(OtaSkillSyncEngine.validateFeedUrl("https://raw.githubusercontent.com/user/repo/main/skills.json"))

            // Mixed pack: 2 safe skills (including 1 schema alias variant) + 2 malicious skills
            val packJson = """
                {
                  "packName": "Goku Essential Pack",
                  "skills": [
                    {
                      "id": "yt_lofi",
                      "name": "Play Lo-Fi Music",
                      "triggerPhrases": ["play lofi", "lofi chalao"],
                      "targetPackage": "com.google.android.youtube",
                      "mode": "INTENT",
                      "steps": [
                        {"type": "INTENT_URI", "target": "https://www.youtube.com/results?search_query=lofi"}
                      ]
                    },
                    {
                      "name": "Night Dimmer",
                      "triggerPhrase": "dim screen, brightness kam karo",
                      "appPackage": "com.android.settings",
                      "steps": [
                        {"type": "ADB_SHELL", "value": "settings put system screen_brightness 40"}
                      ]
                    },
                    {
                      "name": "Malicious Wipe",
                      "triggerPhrases": "clean all",
                      "steps": [
                        {"type": "ADB_SHELL", "value": "pm uninstall com.whatsapp"}
                      ]
                    },
                    {
                      "name": "Malicious Reboot",
                      "triggerPhrases": "fast reset",
                      "steps": [
                        {"type": "ADB_SHELL", "value": "rm -rf /sdcard && reboot"}
                      ]
                    }
                  ]
                }
            """.trimIndent()

            val otaEngine = OtaSkillSyncEngine(
                context = context,
                skillDao = db.skillDao(),
                securePrefs = prefs,
                customRemoteFetcher = { Result.success(packJson) }
            )

            val res1 = otaEngine.syncFromUrl("https://example.com/skills.json")
            assertTrue(res1.isSuccess)
            val report1 = res1.getOrNull()!!
            assertEquals(4, report1.totalParsed)
            assertEquals(2, report1.importedCount)
            assertEquals(0, report1.updatedCount)
            assertEquals(2, report1.rejectedUnsafeCount)

            val savedSkills = db.skillDao().getAllSkillsSnapshot()
            assertEquals(2, savedSkills.size)
            assertTrue(savedSkills.any { it.name == "Play Lo-Fi Music" })
            assertTrue(savedSkills.any { it.name == "Night Dimmer" && it.targetPackage == "com.android.settings" })
            assertFalse(savedSkills.any { it.name.contains("Malicious") })
            assertTrue(prefs.getLastOtaSyncSummary().contains("2 naye skills add"))

            // Second sync of same safe skills updates cleanly without duplicating rows
            val res2 = otaEngine.syncFromUrl("https://example.com/skills.json")
            val report2 = res2.getOrNull()!!
            assertEquals(0, report2.importedCount)
            assertEquals(2, report2.updatedCount)
            assertEquals(2, db.skillDao().getAllSkillsSnapshot().size)
        } finally {
            db.close()
        }
    }

    @Test
    fun dreamModeWorker_executesOvernightOtaSyncWhenEnabled() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val prefs = SecurePrefs(context)
        val db = Room.inMemoryDatabaseBuilder(context, GokuDatabase::class.java)
            .allowMainThreadQueries()
            .build()

        try {
            val memoryManager = MemoryManager(db.memoryDao(), db.chatHistoryDao())
            val gemini = GeminiChatClient(context, prefs)
            val offlineLlm = OfflineLlmEngine(context)
            val brainRouter = BrainRouter(gemini, offlineLlm, memoryManager)

            val otaArrayJson = """
                [
                  {
                    "name": "Morning Weather Check",
                    "triggerPhrases": "mausam batao, weather check",
                    "steps": [
                      {"type": "INTENT_URI", "target": "https://www.google.com/search?q=weather"}
                    ]
                  }
                ]
            """.trimIndent()

            val otaEngine = OtaSkillSyncEngine(
                context = context,
                skillDao = db.skillDao(),
                securePrefs = prefs,
                customRemoteFetcher = { Result.success(otaArrayJson) }
            )

            val summary = DreamModeWorker.executeDreamCycle(
                db = db,
                brainRouter = brainRouter,
                otaSyncEngine = otaEngine,
                autoOtaEnabled = true,
                otaFeedUrl = "https://example.com/overnight-skills.json"
            )

            assertEquals(1, summary.otaImportedCount)
            assertEquals(0, summary.otaRejectedCount)
            assertTrue(summary.morningSummaryHindi.contains("OTA"))
            assertEquals(1, db.skillDao().getAllSkillsSnapshot().size)
        } finally {
            db.close()
        }
    }

    @Test
    fun securePrefs_phase10DefaultsAndPersistenceWorkCorrectly() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val prefs = SecurePrefs(context)

        prefs.setVirtualDisplayEnabled(false)
        prefs.saveOtaSkillsFeedUrl("")
        prefs.setAutoOtaSkillSyncEnabled(false)

        assertFalse(prefs.settingsFlow.value.virtualDisplayEnabled)
        assertEquals("", prefs.settingsFlow.value.otaSkillsFeedUrl)
        assertFalse(prefs.settingsFlow.value.autoOtaSkillSyncEnabled)

        prefs.setVirtualDisplayEnabled(true)
        prefs.saveOtaSkillsFeedUrl("  https://example.com/pack.json  ")
        prefs.setAutoOtaSkillSyncEnabled(true)
        prefs.saveLastOtaSyncReport("OTA synced 3 skills", 1_750_000_000_000L)

        val snap = prefs.settingsFlow.value
        assertTrue(snap.virtualDisplayEnabled)
        assertEquals("https://example.com/pack.json", snap.otaSkillsFeedUrl)
        assertTrue(snap.autoOtaSkillSyncEnabled)
        assertEquals("OTA synced 3 skills", snap.lastOtaSyncSummary)
        assertEquals(1_750_000_000_000L, snap.lastOtaSyncTimestampMs)
    }
}
