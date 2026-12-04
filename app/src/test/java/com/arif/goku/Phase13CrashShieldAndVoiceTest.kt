package com.arif.goku

import android.content.Context
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import androidx.test.core.app.ApplicationProvider
import com.arif.goku.data.SecurePrefs
import com.arif.goku.overlay.GokuOverlayService
import com.arif.goku.voice.GokuVoiceManager
import com.arif.goku.voice.WakeWordService
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.util.Locale

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class Phase13CrashShieldAndVoiceTest {

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        CrashShield.clearAll(context)
    }

    @After
    fun tearDown() {
        CrashShield.clearAll(context)
    }

    @Test
    fun crashShield_persistsCrashAndEntersSafeModeOnRapidLoop() {
        val baseTime = 1_750_000_000_000L
        CrashShield.recordCrash(
            context = context,
            throwable = IllegalStateException("First test crash"),
            threadName = "main",
            nowMs = baseTime
        )

        val firstSnapshot = CrashShield.getCrashReport(context)
        assertTrue(firstSnapshot.hasRecoveredCrash)
        assertFalse(firstSnapshot.isSafeModeActive)
        assertTrue(firstSnapshot.summary.contains("First test crash"))
        assertTrue(firstSnapshot.stackTrace.contains("IllegalStateException"))

        // Second crash 8 seconds later (< 15s window) triggers Safe Mode
        CrashShield.recordCrash(
            context = context,
            throwable = RuntimeException("Second rapid crash"),
            threadName = "main",
            nowMs = baseTime + 8_000L
        )

        val secondSnapshot = CrashShield.getCrashReport(context)
        assertTrue(secondSnapshot.hasRecoveredCrash)
        assertTrue(secondSnapshot.isSafeModeActive)
        assertTrue(CrashShield.isSafeModeActive(context))
        assertTrue(secondSnapshot.summary.contains("Second rapid crash"))

        // Services must refuse background start while Safe Mode is active
        assertFalse(WakeWordService.start(context))
        assertFalse(GokuOverlayService.start(context))

        CrashShield.exitSafeMode(context)
        assertFalse(CrashShield.isSafeModeActive(context))
        assertFalse(CrashShield.getCrashReport(context).hasRecoveredCrash)
    }

    @Test
    fun crashShield_doesNotTriggerSafeModeWhenCrashesAreSpacedApart() {
        val baseTime = 1_750_000_000_000L
        CrashShield.recordCrash(
            context = context,
            throwable = IllegalArgumentException("Older crash"),
            nowMs = baseTime
        )
        CrashShield.recordCrash(
            context = context,
            throwable = IllegalArgumentException("Later crash"),
            nowMs = baseTime + CrashShield.CRASH_LOOP_WINDOW_MS + 5_000L
        )

        assertFalse(CrashShield.isSafeModeActive(context))
        CrashShield.dismissCrashBanner(context)
        assertFalse(CrashShield.getCrashReport(context).hasRecoveredCrash)
    }

    @Test
    fun securePrefs_recoversCleanlyFromCorruptedSharedPrefsXml() {
        val sharedPrefsDir = File(context.applicationInfo.dataDir, "shared_prefs")
        sharedPrefsDir.mkdirs()
        val corruptedXml = File(sharedPrefsDir, "goku_agent_secure_prefs.xml")
        corruptedXml.writeText("<<<CORRUPTED_NON_XML_ENCRYPTED_GARBAGE>>>")

        // Must NOT throw on init
        val prefs = SecurePrefs(context)
        prefs.saveGeminiModel("gemini-2.5-flash")
        assertEquals("gemini-2.5-flash", prefs.getGeminiModel())
    }

    @Test
    fun voiceManager_ttsLocaleFallbackChain_resolvesHindiThenEnInThenDefault() {
        val hiReady = GokuVoiceManager.selectBestSupportedLocale { locale ->
            if (locale == GokuVoiceManager.HINDI_LOCALE) TextToSpeech.LANG_AVAILABLE
            else TextToSpeech.LANG_NOT_SUPPORTED
        }
        assertEquals(GokuVoiceManager.HINDI_LOCALE, hiReady.locale)
        assertTrue(hiReady.isHindi)
        assertNull(hiReady.notice)

        val enInFallback = GokuVoiceManager.selectBestSupportedLocale { locale ->
            when (locale) {
                GokuVoiceManager.HINDI_LOCALE -> TextToSpeech.LANG_MISSING_DATA
                GokuVoiceManager.INDIA_ENGLISH_LOCALE -> TextToSpeech.LANG_AVAILABLE
                else -> TextToSpeech.LANG_NOT_SUPPORTED
            }
        }
        assertEquals(GokuVoiceManager.INDIA_ENGLISH_LOCALE, enInFallback.locale)
        assertFalse(enInFallback.isHindi)
        assertTrue(enInFallback.notice?.contains("en-IN") == true)

        val defaultFallback = GokuVoiceManager.selectBestSupportedLocale { locale ->
            if (locale == Locale.getDefault()) TextToSpeech.LANG_AVAILABLE
            else TextToSpeech.LANG_NOT_SUPPORTED
        }
        assertEquals(Locale.getDefault(), defaultFallback.locale)
        assertFalse(defaultFallback.isHindi)
    }

    @Test
    fun voiceManager_offlineRecognitionIntentAndSingleBusyRetryRules() {
        val offlineIntent = GokuVoiceManager.buildRecognitionIntent(preferOffline = true)
        assertTrue(offlineIntent.getBooleanExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, false))

        val onlineIntent = GokuVoiceManager.buildRecognitionIntent(preferOffline = false)
        assertFalse(onlineIntent.hasExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE))

        assertTrue(GokuVoiceManager.shouldRetryOnError(SpeechRecognizer.ERROR_RECOGNIZER_BUSY, alreadyRetried = false))
        assertTrue(GokuVoiceManager.shouldRetryOnError(SpeechRecognizer.ERROR_AUDIO, alreadyRetried = false))
        assertFalse(GokuVoiceManager.shouldRetryOnError(SpeechRecognizer.ERROR_RECOGNIZER_BUSY, alreadyRetried = true))
        assertFalse(GokuVoiceManager.shouldRetryOnError(SpeechRecognizer.ERROR_NO_MATCH, alreadyRetried = false))

        assertEquals(180L, GokuVoiceManager.MIC_HANDOFF_DELAY_MS)
        assertEquals(250L, GokuVoiceManager.RETRY_DELAY_MS)
    }
}
