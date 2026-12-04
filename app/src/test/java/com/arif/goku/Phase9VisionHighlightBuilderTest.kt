package com.arif.goku

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Rect
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.arif.goku.accessibility.UiBoundsNode
import com.arif.goku.action.ActionExecutionResult
import com.arif.goku.action.ActionExecutor
import com.arif.goku.action.ActionJsonParser
import com.arif.goku.action.ExecutionEngine
import com.arif.goku.action.GokuAction
import com.arif.goku.action.GokuActionType
import com.arif.goku.adb.LocalAdbManager
import com.arif.goku.brain.BrainRouter
import com.arif.goku.brain.ContextBrain
import com.arif.goku.brain.GeminiChatClient
import com.arif.goku.brain.OfflineLlmEngine
import com.arif.goku.builder.MiniAppBuilderEngine
import com.arif.goku.data.SecurePrefs
import com.arif.goku.data.db.GokuDatabase
import com.arif.goku.data.db.MemoryManager
import com.arif.goku.data.db.PersonaManager
import com.arif.goku.data.db.PersonaPresets
import com.arif.goku.dev.GokuDevManager
import com.arif.goku.overlay.OverlayBridge
import com.arif.goku.persona.PersonaPromptBuilder
import com.arif.goku.safety.ScreenCoPilot
import com.arif.goku.safety.ScreenMistakeBlocker
import com.arif.goku.system.SystemPowerTools
import com.arif.goku.vision.CameraVisionEngine
import com.arif.goku.worker.BackgroundTaskQueue
import com.arif.goku.worker.BackgroundTaskStatus
import com.arif.goku.worker.BackgroundTaskType
import com.arif.goku.worker.DefaultBackgroundTaskExecutor
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class Phase9VisionHighlightBuilderTest {

    private lateinit var context: Context
    private lateinit var securePrefs: SecurePrefs
    private lateinit var db: GokuDatabase
    private lateinit var memoryManager: MemoryManager
    private lateinit var personaManager: PersonaManager
    private lateinit var brainRouter: BrainRouter

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        securePrefs = SecurePrefs(context)
        securePrefs.clearGeminiApiKey()
        db = Room.inMemoryDatabaseBuilder(context, GokuDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        memoryManager = MemoryManager(db.memoryDao(), db.chatHistoryDao())
        personaManager = PersonaManager(db.personaDao(), securePrefs)
        brainRouter = BrainRouter(
            geminiClient = GeminiChatClient(context, securePrefs),
            offlineLlmEngine = OfflineLlmEngine(context),
            memoryManager = memoryManager,
            personaManager = personaManager
        )
    }

    @After
    fun tearDown() {
        OverlayBridge.clearScreenHighlights()
        db.close()
    }

    @Test
    fun offlineReflexAndActionJsonParser_routePhase9IntentsCorrectly() {
        // 1. Live Camera Vision (Front & Back)
        val frontCam = BrainRouter.matchFastOfflineReflex("Front camera on karke batao kya dikh raha hai")
        assertNotNull(frontCam)
        assertEquals(GokuActionType.CAMERA_LOOK, frontCam?.type)
        assertEquals("front", frontCam?.setting)

        val backCam = BrainRouter.matchFastOfflineReflex("Back camera se mera chashma dhundo")
        assertNotNull(backCam)
        assertEquals(GokuActionType.CAMERA_LOOK, backCam?.type)
        assertEquals("back", backCam?.setting)

        // 2. Screen Highlighter vs Phase 5 ScreenCoPilot
        val highlight1 = BrainRouter.matchFastOfflineReflex("Is screen ko samjhao")
        assertEquals(GokuActionType.HIGHLIGHT_SCREEN, highlight1?.type)

        val highlight2 = BrainRouter.matchFastOfflineReflex("Important button highlight karo")
        assertEquals(GokuActionType.HIGHLIGHT_SCREEN, highlight2?.type)

        assertTrue(BrainRouter.isHighlightScreenCommand("Is screen ko samjhao"))
        assertFalse(BrainRouter.isHighlightScreenCommand("Goku, yeh kya likha hai?"))
        assertTrue(ScreenCoPilot.isExplainScreenCommand("Goku, yeh kya likha hai?"))

        // 3. Background Mini-App Builder
        val diwaliApp = BrainRouter.matchFastOfflineReflex("Ek Diwali greeting website banao")
        assertNotNull(diwaliApp)
        assertEquals(GokuActionType.BUILD_MINI_APP, diwaliApp?.type)

        val calcApp = BrainRouter.matchFastOfflineReflex("Ek calculator page banao")
        assertNotNull(calcApp)
        assertEquals(GokuActionType.BUILD_MINI_APP, calcApp?.type)

        // 4. Gemini <<<ACTION_JSON>>> parser for Phase 9 actions
        val parsedCam = ActionJsonParser.parse(
            """Dekh raha hoon. <<<ACTION_JSON>>>{"action":"CAMERA_LOOK","setting":"front","text":"Describe person"}<<<END_ACTION_JSON>>>"""
        )
        assertEquals(GokuActionType.CAMERA_LOOK, parsedCam.action?.type)
        assertEquals("front", parsedCam.action?.setting)

        val parsedHighlight = ActionJsonParser.parse(
            """Highlight kar raha hoon. <<<ACTION_JSON>>>{"action":"HIGHLIGHT_SCREEN","text":"Highlight submit button"}<<<END_ACTION_JSON>>>"""
        )
        assertEquals(GokuActionType.HIGHLIGHT_SCREEN, parsedHighlight.action?.type)

        val parsedBuilder = ActionJsonParser.parse(
            """Website bana raha hoon. <<<ACTION_JSON>>>{"action":"BUILD_MINI_APP","text":"Diwali card website"}<<<END_ACTION_JSON>>>"""
        )
        assertEquals(GokuActionType.BUILD_MINI_APP, parsedBuilder.action?.type)
    }

    @Test
    fun actionExecutor_dispatchesPhase9HooksAndPersonaOfflineCameraMessage() = runBlocking {
        var camFront: Boolean? = null
        var highlightQuery: String? = null
        var builderPrompt: String? = null

        val adb = LocalAdbManager(context, securePrefs)
        val executor = ActionExecutor(
            context = context,
            adbManager = adb,
            contextBrain = ContextBrain(context),
            powerTools = SystemPowerTools(context, adb),
            onCameraLook = { isFront, query ->
                camFront = isFront
                ActionExecutionResult(true, ExecutionEngine.ANDROID_INTENT, "Cam opened: $query", "cam")
            },
            onHighlightScreen = { query ->
                highlightQuery = query
                ActionExecutionResult(true, ExecutionEngine.ACCESSIBILITY, "Highlighted: $query", "hl")
            },
            onBuildMiniApp = { prompt ->
                builderPrompt = prompt
                ActionExecutionResult(true, ExecutionEngine.ANDROID_INTENT, "Queued: $prompt", "mini")
            }
        )

        val camRes = executor.execute(GokuAction(GokuActionType.CAMERA_LOOK, setting = "front", text = "Chashma"))
        assertTrue(camRes.success)
        assertEquals(true, camFront)

        val hlRes = executor.execute(GokuAction(GokuActionType.HIGHLIGHT_SCREEN, text = "Settings explain"))
        assertTrue(hlRes.success)
        assertEquals("Settings explain", highlightQuery)

        val miniRes = executor.execute(GokuAction(GokuActionType.BUILD_MINI_APP, text = "Pomodoro timer page"))
        assertTrue(miniRes.success)
        assertEquals("Pomodoro timer page", builderPrompt)

        // Verify offline Camera Vision fails cleanly with active persona voice style
        personaManager.selectPersona(PersonaPresets.PRESET_ULTRON_ID)
        val bitmap = Bitmap.createBitmap(160, 120, Bitmap.Config.ARGB_8888)
        val jpegBytes = CameraVisionEngine.compressBitmapToJpegBytes(bitmap, maxWidth = 160, quality = 70)
        assertTrue(jpegBytes.isNotEmpty())

        val offlineRes = brainRouter.analyzeCameraFrameWithPersona(
            imageBytes = jpegBytes,
            userQuery = "What is this?",
            isFrontCamera = false
        )
        assertTrue(offlineRes.isFailure)
        val errMsg = offlineRes.exceptionOrNull()?.message.orEmpty()
        assertTrue(errMsg.contains("Boss"))
        assertTrue(errMsg.contains("Gemini"))

        // Persona action description sanity
        val actionDesc = PersonaPromptBuilder.buildFastReflexIntro(
            persona = PersonaPresets.ULTRON,
            action = GokuAction(GokuActionType.BUILD_MINI_APP)
        )
        assertTrue(actionDesc.contains("Boss"))
        assertTrue(actionDesc.contains("mini", ignoreCase = true))
    }

    @Test
    fun screenHighlighter_blocksSensitiveAppsAndLimitsToFourOverlayBoxes() = runBlocking {
        // 1. Privacy Guard for Banking / UPI / Password screens
        assertTrue(ScreenMistakeBlocker.isSensitiveAppOrScreen("com.phonepe.app", listOf("Home")))
        assertTrue(ScreenMistakeBlocker.isSensitiveAppOrScreen("com.google.android.apps.nbu.paisa.user", emptyList()))
        assertTrue(ScreenMistakeBlocker.isSensitiveAppOrScreen("com.android.chrome", listOf("Enter UPI PIN to pay")))
        assertFalse(ScreenMistakeBlocker.isSensitiveAppOrScreen("com.android.settings", listOf("Display", "Dark theme")))

        // 2. Heuristic picker caps at 4 controls + OverlayBridge tracks & clears highlights
        val nodes = (1..7).map { idx ->
            UiBoundsNode(
                label = if (idx == 2) "Save Settings" else "Option $idx",
                hint = "",
                isClickable = true,
                isEditable = idx == 4,
                bounds = Rect(40, idx * 120, 420, idx * 120 + 80)
            )
        }
        val plan = brainRouter.buildScreenHighlightPlan(
            packageName = "com.android.settings",
            nodes = nodes,
            userQuery = "Is screen ko samjhao"
        )
        assertTrue(plan.boxes.size in 1..4)
        assertTrue(plan.summaryHindi.isNotBlank())

        OverlayBridge.showScreenHighlights(plan.boxes)
        assertEquals(plan.boxes.size, OverlayBridge.screenHighlights.value.size)

        OverlayBridge.clearScreenHighlights()
        assertTrue(OverlayBridge.screenHighlights.value.isEmpty())

        // 3. Valid JSON highlight parsing
        val parsedPlan = BrainRouter.parseHighlightPlanJson(
            """```json
                {"summary":"Save aur Option 1 zaroori hain.","picks":[{"index":1,"label":"Save Button"},{"index":0,"label":"First"}]}
            ```""",
            nodes
        )
        assertNotNull(parsedPlan)
        assertEquals(2, parsedPlan?.boxes?.size)
        assertEquals("Save Button", parsedPlan?.boxes?.first()?.label)
    }

    @Test
    fun miniAppBuilderAndBackgroundQueue_saveValidHtmlResolveFileProviderAndEmitArtifact() = runBlocking {
        // Markdown strip & extraction
        val extracted = MiniAppBuilderEngine.extractValidHtmlOrNull(
            """```html
                <!DOCTYPE html><html><head><title>Test</title></head><body><h1>Namaste</h1><p>This is a complete mobile mini-app document for testing purposes.</p></body></html>
            ```"""
        )
        assertNotNull(extracted)
        assertTrue(extracted!!.startsWith("<!DOCTYPE html>"))
        assertTrue(extracted.endsWith("</html>"))
        assertNull(MiniAppBuilderEngine.extractValidHtmlOrNull("not html"))

        // Offline template build + FileProvider URI resolution
        val builder = MiniAppBuilderEngine(context, brainRouter)
        val built = builder.buildAndSaveMiniApp("Ek Diwali greeting website banao", PersonaPresets.DEFAULT_JARVIS)
            .getOrThrow()

        assertTrue(built.file.exists())
        assertTrue(built.file.parentFile?.name == MiniAppBuilderEngine.MINI_APPS_DIR)
        assertTrue(built.htmlContent.contains("<!DOCTYPE html>", ignoreCase = true))
        assertTrue(built.htmlContent.contains("Deepavali", ignoreCase = true))
        assertNotNull(built.fileUriString)
        assertTrue(built.fileUriString!!.startsWith("content://${context.packageName}.fileprovider"))

        // BackgroundTaskQueue integration for BUILD_MINI_APP
        val devManager = GokuDevManager(context, securePrefs, LocalAdbManager(context, securePrefs))
        val queue = BackgroundTaskQueue(
            context = context,
            executor = DefaultBackgroundTaskExecutor(context, brainRouter, devManager, builder),
            scheduleWorkManager = false,
            scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        )

        val item = queue.enqueue(BackgroundTaskType.BUILD_MINI_APP, "Ek calculator page banao")
        val completed = withTimeout(10_000L) {
            queue.completions.first { it.id == item.id }
        }
        assertEquals(BackgroundTaskStatus.COMPLETED, completed.status)
        assertNotNull(completed.artifactPath)
        val outFile = File(completed.artifactPath!!)
        assertTrue(outFile.exists())
        assertTrue(outFile.readText().contains("CALCULATOR", ignoreCase = true))
    }
}
