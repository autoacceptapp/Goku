package com.arif.goku

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.arif.goku.action.GokuAction
import com.arif.goku.action.GokuActionType
import com.arif.goku.brain.BrainRouteResult
import com.arif.goku.brain.BrainRouter
import com.arif.goku.brain.GeminiChatClient
import com.arif.goku.brain.OfflineLlmEngine
import com.arif.goku.data.SecurePrefs
import com.arif.goku.data.db.GokuDatabase
import com.arif.goku.data.db.MemoryManager
import com.arif.goku.data.db.PersonaManager
import com.arif.goku.data.db.PersonaPresets
import com.arif.goku.persona.PersonaPromptBuilder
import com.arif.goku.system.SmartContextManager
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class Phase8PersonaEngineTest {

    private lateinit var context: Context
    private lateinit var db: GokuDatabase
    private lateinit var securePrefs: SecurePrefs
    private lateinit var personaManager: PersonaManager

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        securePrefs = SecurePrefs(context)
        db = Room.inMemoryDatabaseBuilder(context, GokuDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        personaManager = PersonaManager(db.personaDao(), securePrefs)
    }

    @After
    fun tearDown() {
        db.close()
    }

    @Test
    fun roomMigration3To4_preservesV3DataAndCreatesPersonasTable() = runBlocking {
        val dbFileName = "phase8_migration_test.db"
        val dbFile: File = context.getDatabasePath(dbFileName)
        dbFile.parentFile?.mkdirs()
        if (dbFile.exists()) dbFile.delete()

        // 1. Create a real v3 SQLite database (memories, chat_history, habit_events, call_summaries, skills)
        val sqlite = SQLiteDatabase.openOrCreateDatabase(dbFile, null)
        try {
            sqlite.execSQL(
                "CREATE TABLE `memories` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `category` TEXT NOT NULL, `aliasKey` TEXT NOT NULL, `content` TEXT NOT NULL, `updatedAt` INTEGER NOT NULL)"
            )
            sqlite.execSQL("CREATE INDEX `index_memories_aliasKey` ON `memories` (`aliasKey`)")
            sqlite.execSQL(
                "CREATE TABLE `chat_history` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `role` TEXT NOT NULL, `message` TEXT NOT NULL, `timestamp` INTEGER NOT NULL, `isAlert` INTEGER NOT NULL)"
            )
            sqlite.execSQL(
                "CREATE TABLE `habit_events` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `actionType` TEXT NOT NULL, `targetPackageOrCommand` TEXT NOT NULL, `displayLabel` TEXT NOT NULL, `hourOfDay` INTEGER NOT NULL, `minuteBucket` INTEGER NOT NULL, `dayOfWeek` INTEGER NOT NULL, `timestamp` INTEGER NOT NULL)"
            )
            sqlite.execSQL(
                "CREATE INDEX `index_habit_events_hourOfDay_targetPackageOrCommand` ON `habit_events` (`hourOfDay`, `targetPackageOrCommand`)"
            )
            sqlite.execSQL(
                "CREATE TABLE `call_summaries` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `callerName` TEXT NOT NULL, `callerNumber` TEXT NOT NULL, `transcript` TEXT NOT NULL, `summaryHindi` TEXT NOT NULL, `isSpamOrUnknown` INTEGER NOT NULL, `autoAnswered` INTEGER NOT NULL, `answerMode` TEXT NOT NULL, `durationSeconds` INTEGER NOT NULL, `timestamp` INTEGER NOT NULL)"
            )
            sqlite.execSQL("CREATE INDEX `index_call_summaries_timestamp` ON `call_summaries` (`timestamp`)")
            sqlite.execSQL(
                "CREATE TABLE `skills` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `name` TEXT NOT NULL, `triggerPhrases` TEXT NOT NULL, `targetPackage` TEXT NOT NULL, `stepsJson` TEXT NOT NULL, `mode` TEXT NOT NULL, `successCount` INTEGER NOT NULL, `failCount` INTEGER NOT NULL, `avgDurationMs` INTEGER NOT NULL, `evolutionScore` INTEGER NOT NULL, `updatedAt` INTEGER NOT NULL)"
            )
            sqlite.execSQL("CREATE INDEX `index_skills_name` ON `skills` (`name`)")
            sqlite.execSQL("CREATE INDEX `index_skills_evolutionScore` ON `skills` (`evolutionScore`)")
            sqlite.execSQL(
                "INSERT INTO `memories` (`category`,`aliasKey`,`content`,`updatedAt`) VALUES ('PERSON','Arif','Developer in India',1700000000000)"
            )
            sqlite.execSQL(
                "INSERT INTO `skills` (`name`,`triggerPhrases`,`targetPackage`,`stepsJson`,`mode`,`successCount`,`failCount`,`avgDurationMs`,`evolutionScore`,`updatedAt`) VALUES ('Quick WiFi','wifi off','','[]','ADB_FAST',3,0,120,95,1700000000000)"
            )
            sqlite.version = 3
        } finally {
            sqlite.close()
        }

        // 2. Migrate v3 -> v4 cleanly
        val migratedDb = Room.databaseBuilder(context, GokuDatabase::class.java, dbFileName)
            .addMigrations(
                GokuDatabase.MIGRATION_1_2,
                GokuDatabase.MIGRATION_2_3,
                GokuDatabase.MIGRATION_3_4
            )
            .allowMainThreadQueries()
            .build()

        try {
            assertEquals(1, migratedDb.memoryDao().getAllMemoriesSnapshot().size)
            assertEquals(1, migratedDb.skillDao().getAllSkillsSnapshot().size)

            val mgr = PersonaManager(migratedDb.personaDao(), securePrefs)
            val active = mgr.getActivePersonaSafe()
            assertEquals(PersonaPresets.PRESET_JARVIS_ID, active.id)
            assertEquals(4, migratedDb.personaDao().getAllPersonasSnapshot().size)
        } finally {
            migratedDb.close()
            dbFile.delete()
        }
    }

    @Test
    fun personaManager_seedsPresetsSwitchesCustomizesAndSafelyDeletes() = runBlocking {
        // 1. Auto-seeds 4 presets and defaults to Jarvis
        val active = personaManager.getActivePersonaSafe()
        assertEquals(PersonaPresets.PRESET_JARVIS_ID, active.id)
        assertEquals("Sir", active.userCallName)
        assertEquals(4, db.personaDao().countPersonas())

        // 2. Switch to Ultron & sync SecurePrefs
        val ultron = personaManager.selectPersona(PersonaPresets.PRESET_ULTRON_ID)
        assertEquals("Ultron", ultron.name)
        assertEquals(PersonaPresets.PRESET_ULTRON_ID, securePrefs.getActivePersonaId())

        // 3. Quick-tune call name, pitch, speed
        val tuned = personaManager.updateQuickVoiceAndCallName(
            id = PersonaPresets.PRESET_ULTRON_ID,
            userCallName = "Commander",
            voicePitch = 0.78f,
            voiceSpeed = 1.05f
        )
        assertNotNull(tuned)
        assertEquals("Commander", tuned!!.userCallName)
        assertEquals(0.78f, tuned.voicePitch, 0.01f)
        assertEquals(1.05f, tuned.voiceSpeed, 0.01f)

        // 4. Built-in presets cannot be deleted
        val deletePresetRes = personaManager.deleteCustomPersona(PersonaPresets.PRESET_ULTRON_ID)
        assertTrue(deletePresetRes.isFailure)

        // 5. Create custom character & activate it
        val createdRes = personaManager.saveOrUpdatePersona(
            name = "Coach Rocky",
            roleTitle = "Fitness & Focus Mentor",
            userCallName = "Champ",
            languageStyle = "Hinglish",
            toneTraits = "Motivational, bold, energetic",
            systemRules = "Push user to stay focused and active.",
            voicePitch = 1.12f,
            voiceSpeed = 1.15f,
            activateNow = true
        )
        assertTrue(createdRes.isSuccess)
        val created = createdRes.getOrThrow()
        assertFalse(created.isPreset)
        assertEquals("Coach Rocky", personaManager.getActivePersonaSafe().name)

        // 6. Delete active custom character -> gracefully falls back to Jarvis
        val deletedRes = personaManager.deleteCustomPersona(created.id)
        assertTrue(deletedRes.isSuccess)
        assertEquals(PersonaPresets.PRESET_JARVIS_ID, deletedRes.getOrThrow().id)
        assertEquals(PersonaPresets.PRESET_JARVIS_ID, personaManager.getActivePersonaSafe().id)
    }

    @Test
    fun personaPromptBuilder_andBrainRouter_applyActiveCharacterAcrossModes() = runBlocking {
        // Offline LLM compact prompt check
        val offlinePrompt = PersonaPromptBuilder.buildOfflineLlmPrompt(
            persona = PersonaPresets.DESI_DOST,
            userQuery = "Aaj workout kaise karoon?",
            memoryBlock = "[MEMORY] Favorite: Morning Run"
        )
        assertTrue(offlinePrompt.contains("Desi Dost"))
        assertTrue(offlinePrompt.contains("Bhai"))
        assertTrue(offlinePrompt.contains("Hinglish"))
        assertTrue(offlinePrompt.contains("Desi Dost: "))

        // Gemini system prompt keeps <<<ACTION_JSON>>> protocol
        val geminiPrompt = PersonaPromptBuilder.buildGeminiSystemPrompt(
            persona = PersonaPresets.MAYA,
            smartContextDirective = "NIGHT/DND QUIET MODE ON",
            actionProtocolBlock = GeminiChatClient.ACTION_PROTOCOL_BLOCK
        )
        assertTrue(geminiPrompt.contains("Maya"))
        assertTrue(geminiPrompt.contains("<<<ACTION_JSON>>>"))
        assertTrue(geminiPrompt.contains("NIGHT/DND QUIET MODE ON"))

        // Low-battery proactive alert respects active persona
        val ultronAlert = PersonaPromptBuilder.buildLowBatteryAlert(PersonaPresets.ULTRON, 11)
        assertTrue(ultronAlert.contains("Boss"))
        assertTrue(ultronAlert.contains("11"))

        val mayaAlert = PersonaPromptBuilder.buildLowBatteryAlert(PersonaPresets.MAYA, 12)
        assertTrue(mayaAlert.contains("Arif"))
        assertTrue(mayaAlert.contains("12"))

        // BrainRouter Tier 1 FastReflexAction returns character-styled introReplyHindi
        securePrefs.clearGeminiApiKey()
        val memoryManager = MemoryManager(db.memoryDao(), db.chatHistoryDao())
        val geminiClient = GeminiChatClient(context, securePrefs)
        val offlineLlm = OfflineLlmEngine(context)
        val router = BrainRouter(geminiClient, offlineLlm, memoryManager, personaManager)

        personaManager.selectPersona(PersonaPresets.PRESET_ULTRON_ID)
        val ultronReflex = router.route("Torch on karo", liveContext = null)
        assertTrue(ultronReflex is BrainRouteResult.FastReflexAction)
        val ultronIntro = (ultronReflex as BrainRouteResult.FastReflexAction).introReplyHindi
        assertTrue(ultronIntro.contains("Executing"))
        assertTrue(ultronIntro.contains("Boss"))

        personaManager.selectPersona(PersonaPresets.PRESET_DESI_DOST_ID)
        val dostReflex = router.route("YouTube kholo", liveContext = null)
        assertTrue(dostReflex is BrainRouteResult.FastReflexAction)
        val dostIntro = (dostReflex as BrainRouteResult.FastReflexAction).introReplyHindi
        assertTrue(dostIntro.contains("Bhai"))

        // SmartContext directive appends persona context when provided while preserving base directives
        val smartProfile = SmartContextManager.evaluateProfile(
            hourOfDay = 23,
            batteryPercent = 10,
            isCharging = false,
            isDndActive = false,
            shortFastReply = true
        )
        val directive = smartProfile.toGeminiStyleDirective(PersonaPresets.MAYA)
        assertTrue(directive.contains("ULTRA-SHORT"))
        assertTrue(directive.contains("Maya"))
    }
}
