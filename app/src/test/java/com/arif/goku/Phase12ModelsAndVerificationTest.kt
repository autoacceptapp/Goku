package com.arif.goku

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.arif.goku.brain.GeminiChatClient
import com.arif.goku.brain.OfflineLlmEngine
import com.arif.goku.brain.OfflineLlmStage
import com.arif.goku.data.SecurePrefs
import com.arif.goku.system.SystemVerificationEngine
import com.arif.goku.system.VerificationCheckItem
import com.arif.goku.system.VerificationStatus
import com.arif.goku.voice.KwsModelManager
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class Phase12ModelsAndVerificationTest {

    @Test
    fun securePrefs_persistsDynamicSyncedGeminiModelsAndMobileDataToggle() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val prefs = SecurePrefs(context)

        val customSynced = listOf(
            "gemini-3-flash-preview",
            "gemini-2.5-flash",
            "gemini-2.5-pro",
            "gemini-3.5-flash-exp"
        )
        prefs.saveAvailableGeminiModels(customSynced)
        assertEquals(customSynced, prefs.getAvailableGeminiModels())

        // Selecting a dynamically discovered newer Gemini model must NOT revert to DEFAULT
        prefs.saveGeminiModel("gemini-3.5-flash-exp")
        assertEquals("gemini-3.5-flash-exp", prefs.getGeminiModel())

        // Default mobile data downloads allowed, and toggle persists cleanly
        assertTrue(prefs.isAllowMobileDataModelDownload())
        prefs.setAllowMobileDataModelDownload(false)
        assertFalse(prefs.settingsFlow.value.allowMobileDataModelDownload)
        prefs.setAllowMobileDataModelDownload(true)
        assertTrue(prefs.settingsFlow.value.allowMobileDataModelDownload)

        // Restore defaults cleanly
        prefs.saveAvailableGeminiModels(SecurePrefs.SUPPORTED_MODELS)
        prefs.saveGeminiModel(SecurePrefs.DEFAULT_GEMINI_MODEL)
    }

    @Test
    fun geminiChatClient_parsesAndSortsLatestGenerateContentModels() {
        val sampleApiResponse = """
            {
              "models": [
                {
                  "name": "models/gemini-2.0-flash-001",
                  "supportedGenerationMethods": ["generateContent", "countTokens"]
                },
                {
                  "name": "models/text-embedding-004",
                  "supportedGenerationMethods": ["embedContent"]
                },
                {
                  "name": "models/gemini-2.5-pro",
                  "supportedGenerationMethods": ["generateContent"]
                },
                {
                  "name": "models/gemini-3-flash-preview",
                  "supportedGenerationMethods": ["generateContent"]
                },
                {
                  "name": "models/gemini-2.5-flash",
                  "supportedGenerationMethods": ["generateContent"]
                },
                {
                  "name": "models/imagen-3.0-generate-002",
                  "supportedGenerationMethods": ["predict"]
                }
              ]
            }
        """.trimIndent()

        val parsed = GeminiChatClient.parseGenerateContentModels(sampleApiResponse)
        assertEquals(4, parsed.size)
        assertEquals("gemini-3-flash-preview", parsed.first())
        assertTrue(parsed.contains("gemini-2.5-flash"))
        assertTrue(parsed.contains("gemini-2.5-pro"))
        assertFalse(parsed.any { it.contains("embedding") || it.contains("imagen") })
    }

    @Test
    fun offlineLlmEngine_catalogAndFileVerificationCatchCorruptOrHtmlFiles() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val engine = OfflineLlmEngine(context)
        engine.deleteModel()

        // Curated presets must use non-gated HTTPS HuggingFace URLs
        assertTrue(OfflineLlmEngine.CURATED_MODELS.size >= 3)
        OfflineLlmEngine.CURATED_MODELS.forEach { preset ->
            assertTrue(preset.fallbackUrl.startsWith("https://huggingface.co/litert-community/"))
            assertTrue(preset.minExpectedBytes > 10L * 1024L * 1024L)
        }

        // HuggingFace tree parser resolves .task file + LFS byte size
        val hfTreeJson = """
            [
              {"type":"file","path":"README.md","size":1200},
              {"type":"file","path":"SmolLM-135M-Instruct_seq128_q8_ekv1280.task","size":145000000,"lfs":{"size":145123456}}
            ]
        """.trimIndent()
        val artifact = OfflineLlmEngine.parseBestHuggingFaceTaskArtifact(
            "litert-community/SmolLM-135M-Instruct",
            hfTreeJson
        )
        assertNotNull(artifact)
        assertEquals(145123456L, artifact!!.expectedExactBytes)
        assertTrue(artifact.downloadUrl.endsWith(".task"))

        // Header validator rejects HTML error page disguised as .task, accepts ZIP PK\x03\x04
        val modelDir = File(context.filesDir, OfflineLlmEngine.MODEL_DIR_NAME).apply { mkdirs() }
        val corruptFile = File(modelDir, "fake_model.task")
        corruptFile.writeBytes("<!DOCTYPE html><html>Login required</html>".toByteArray() + ByteArray(1_200_000))
        val badCheck = engine.verifyInstalledModel(testRuntimeLoad = false)
        assertTrue(badCheck.isInstalled)
        assertFalse(badCheck.isHeaderValid)
        assertFalse(badCheck.isFileValid)
        assertEquals(OfflineLlmStage.ERROR, engine.state.value.stage)
        corruptFile.delete()

        val validZipHeader = File(modelDir, "good_model.task")
        validZipHeader.writeBytes(byteArrayOf(0x50, 0x4B, 0x03, 0x04) + ByteArray(1_200_000))
        val goodCheck = engine.verifyInstalledModel(testRuntimeLoad = false)
        assertTrue(goodCheck.isInstalled)
        assertTrue(goodCheck.isHeaderValid)
        assertTrue(goodCheck.isFileValid)
        assertEquals(OfflineLlmStage.READY, engine.state.value.stage)

        engine.deleteModel()
    }

    @Test
    fun kwsModelManager_parsesLatestReleaseAndVerifiesExtractedWeightsIntegrity() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val manager = KwsModelManager(context)
        manager.deleteModel()

        val releaseJson = """
            {
              "tag_name": "kws-models",
              "assets": [
                {
                  "name": "sherpa-onnx-kws-zipformer-gigaspeech-3.3M-2025-02-01.tar.bz2",
                  "size": 5640123,
                  "browser_download_url": "https://github.com/k2-fsa/sherpa-onnx/releases/download/kws-models/sherpa-onnx-kws-zipformer-gigaspeech-3.3M-2025-02-01.tar.bz2"
                },
                {
                  "name": "sherpa-onnx-kws-zipformer-wenetspeech-3.3M-2024-01-01.tar.bz2",
                  "size": 5200000,
                  "browser_download_url": "https://github.com/k2-fsa/sherpa-onnx/releases/download/kws-models/sherpa-onnx-kws-zipformer-wenetspeech-3.3M-2024-01-01.tar.bz2"
                }
              ]
            }
        """.trimIndent()
        val resolved = KwsModelManager.parseLatestKwsAssetJson(releaseJson)
        assertNotNull(resolved)
        assertEquals(5640123L, resolved!!.expectedSizeBytes)
        assertTrue(resolved.downloadUrl.contains("gigaspeech-3.3M-2025-02-01"))

        // Corrupt/tiny encoder fails integrity verification
        val kwsDir = manager.getModelDirectory().apply { mkdirs() }
        File(kwsDir, "encoder-epoch-12-avg-2.onnx").writeBytes(ByteArray(1024)) // too small!
        File(kwsDir, "decoder-epoch-12-avg-2.onnx").writeBytes(ByteArray(30_000))
        File(kwsDir, "joiner-epoch-12-avg-2.onnx").writeBytes(ByteArray(10_000))
        File(kwsDir, "tokens.txt").writeText("a 0\nb 1\n".repeat(20))

        val corruptVerif = manager.verifyInstalledModel()
        assertFalse(corruptVerif.isIntegrityValid)
        assertTrue(corruptVerif.missingOrCorruptFiles.contains("encoder.onnx"))

        // Valid weights pass integrity verification (and auto-repair keywords.txt)
        File(kwsDir, "encoder-epoch-12-avg-2.onnx").writeBytes(ByteArray(80_000))
        val validVerif = manager.verifyInstalledModel()
        assertTrue(validVerif.isIntegrityValid)
        assertTrue(validVerif.missingOrCorruptFiles.isEmpty())
        assertTrue(manager.getKeywordsFile()?.readText()?.contains("HEY_GOKU") == true)

        manager.deleteModel()
    }

    @Test
    fun systemVerificationEngine_evaluatesDownloadAndConnectionScoresAccurately() {
        val allGoodItems = listOf(
            VerificationCheckItem("internet", "Internet", "CONNECTION", VerificationStatus.VERIFIED_CONNECTED, "Wi-Fi"),
            VerificationCheckItem("gemini_cloud", "Gemini", "CONNECTION", VerificationStatus.VERIFIED_CONNECTED, "OK"),
            VerificationCheckItem("offline_llm", "Offline LLM", "DOWNLOAD", VerificationStatus.VERIFIED_CONNECTED, "OK"),
            VerificationCheckItem("kws_wake", "KWS", "DOWNLOAD", VerificationStatus.VERIFIED_CONNECTED, "OK")
        )
        val goodReport = SystemVerificationEngine.evaluateReport(allGoodItems, checkedAtMs = 1000L)
        assertTrue(goodReport.overallReady)
        assertEquals("DOWNLOADS 2/2", goodReport.downloadScoreLabel)
        assertEquals("CONNECTED 2/2", goodReport.connectionScoreLabel)

        val missingDownloadItems = listOf(
            VerificationCheckItem("internet", "Internet", "CONNECTION", VerificationStatus.VERIFIED_CONNECTED, "Wi-Fi"),
            VerificationCheckItem("gemini_cloud", "Gemini", "CONNECTION", VerificationStatus.VERIFIED_CONNECTED, "OK"),
            VerificationCheckItem("offline_llm", "Offline LLM", "DOWNLOAD", VerificationStatus.MISSING_OR_FAILED, "Missing"),
            VerificationCheckItem("kws_wake", "KWS", "DOWNLOAD", VerificationStatus.VERIFIED_CONNECTED, "OK")
        )
        val partialReport = SystemVerificationEngine.evaluateReport(missingDownloadItems, checkedAtMs = 1000L)
        assertFalse(partialReport.overallReady)
        assertEquals("DOWNLOADS 1/2", partialReport.downloadScoreLabel)
        assertTrue(partialReport.summaryMessage.contains("Offline LLM"))
    }
}
