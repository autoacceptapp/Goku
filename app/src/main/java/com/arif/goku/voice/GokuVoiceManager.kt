package com.arif.goku.voice

import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.util.Locale
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

enum class VoiceEngineState {
    IDLE,
    LISTENING,
    CONTINUOUS_LISTENING,
    SPEAKING
}

data class VoiceUiStatus(
    val engineState: VoiceEngineState = VoiceEngineState.IDLE,
    val partialTranscript: String = "",
    val audioLevel: Float = 0f,
    val continuousSecondsLeft: Int = 0,
    val isSpeechRecognizerAvailable: Boolean = true,
    val isHindiTtsReady: Boolean = false,
    val isTtsReady: Boolean = false,
    val activeTtsLocaleTag: String = "hi-IN",
    val isOfflineRecognitionMode: Boolean = false,
    val ttsNotice: String? = null
)

data class TtsLocaleSelection(
    val locale: Locale,
    val isHindi: Boolean,
    val notice: String?
)

/**
 * Manages Android SpeechRecognizer (hi-IN with offline fallback) + TextToSpeech
 * (`hi-IN` -> `en-IN` -> `Locale.getDefault()` guaranteed fallback), safe 180ms
 * WakeWordService mic handoff, automatic 250ms single retry on BUSY/AUDIO errors,
 * and Continuous Listening Mode after Goku finishes speaking.
 */
class GokuVoiceManager(
    context: Context,
    private val scope: CoroutineScope,
    private val isContinuousModeEnabled: () -> Boolean,
    private val isEmergencyStopPhrase: (String) -> Boolean,
    private val onEmergencyStopHeard: (String) -> Unit,
    private val onFinalSpeechResult: (String) -> Unit,
    private val onVoiceError: (String) -> Unit,
    private val onContinuousTimeout: () -> Unit = {}
) {
    private val appContext = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())
    private val sessionGeneration = AtomicInteger(0)
    private val startListenLock = Any()
    private val voicePauseOwner = "goku_voice_manager_${System.identityHashCode(this)}"

    private var speechRecognizer: SpeechRecognizer? = null
    private var textToSpeech: TextToSpeech? = null
    private var continuousTimerJob: Job? = null
    private var speechDetectedInCurrentTurn = false
    private var isDestroyed = false
    private var currentTtsVolume: Float = 1.0f
    private var currentSpeechRate: Float = 1.0f
    private var currentVoicePitch: Float = 1.0f

    @Volatile
    private var activeTtsLocale: Locale = HINDI_LOCALE

    @Volatile
    private var busyOrAudioRetriedInTurn = false

    @Volatile
    private var isStartingListening = false

    @Volatile
    private var lastStartListeningElapsedMs = 0L

    @Volatile
    private var pendingUtteranceCallback: Pair<Int, () -> Unit>? = null

    private val _status = MutableStateFlow(
        VoiceUiStatus(
            isSpeechRecognizerAvailable = SpeechRecognizer.isRecognitionAvailable(appContext)
        )
    )
    val status: StateFlow<VoiceUiStatus> = _status.asStateFlow()

    init {
        initTextToSpeech()
    }

    private fun initTextToSpeech() {
        try {
            textToSpeech = TextToSpeech(appContext) { initStatus ->
                if (isDestroyed) return@TextToSpeech
                if (initStatus == TextToSpeech.SUCCESS) {
                    val tts = textToSpeech ?: return@TextToSpeech
                    val selection = selectBestSupportedLocale { locale ->
                        try {
                            tts.setLanguage(locale)
                        } catch (_: Throwable) {
                            TextToSpeech.LANG_NOT_SUPPORTED
                        }
                    }
                    activeTtsLocale = selection.locale
                    try {
                        tts.language = selection.locale
                    } catch (_: Throwable) {
                    }
                    tts.setSpeechRate(currentSpeechRate)
                    tts.setPitch(currentVoicePitch)
                    tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                        override fun onStart(utteranceId: String?) {
                            _status.value = _status.value.copy(
                                engineState = VoiceEngineState.SPEAKING,
                                continuousSecondsLeft = 0
                            )
                        }

                        override fun onDone(utteranceId: String?) {
                            val expectedGen = utteranceId?.substringBefore(":")?.toIntOrNull()
                            val allowContinuous = utteranceId?.endsWith(":cont=1") == true
                            handleTtsFinished(expectedGen, allowContinuous)
                        }

                        @Deprecated("Deprecated in Java")
                        override fun onError(utteranceId: String?) {
                            handleTtsError(utteranceId)
                        }

                        override fun onError(utteranceId: String?, errorCode: Int) {
                            handleTtsError(utteranceId)
                        }
                    })
                    _status.value = _status.value.copy(
                        isHindiTtsReady = selection.isHindi,
                        isTtsReady = true,
                        activeTtsLocaleTag = selection.locale.toLanguageTag(),
                        ttsNotice = selection.notice
                    )
                } else {
                    _status.value = _status.value.copy(
                        isHindiTtsReady = false,
                        isTtsReady = false,
                        ttsNotice = "Text-to-Speech engine unavailable on this device."
                    )
                }
            }
        } catch (_: Throwable) {
            _status.value = _status.value.copy(
                isHindiTtsReady = false,
                isTtsReady = false,
                ttsNotice = "Could not initialize Text-to-Speech engine."
            )
        }
    }

    fun setSpeechRate(rate: Float) {
        currentSpeechRate = rate.coerceIn(0.6f, 1.5f)
        mainHandler.post {
            try {
                textToSpeech?.setSpeechRate(currentSpeechRate)
            } catch (_: Throwable) {
            }
        }
    }

    /**
     * Phase 3 + Phase 8 Smart Context & Persona audio profile: adjusts TTS volume (soft at Night/DND),
     * speech rate, and voice pitch without mutating the phone's global media volume.
     */
    fun setAudioProfile(
        volume: Float,
        speechRate: Float,
        voicePitch: Float = currentVoicePitch
    ) {
        currentTtsVolume = volume.coerceIn(0.2f, 1.0f)
        currentSpeechRate = speechRate.coerceIn(0.6f, 1.5f)
        currentVoicePitch = voicePitch.coerceIn(0.6f, 1.5f)
        mainHandler.post {
            try {
                textToSpeech?.setSpeechRate(currentSpeechRate)
                textToSpeech?.setPitch(currentVoicePitch)
            } catch (_: Throwable) {
            }
        }
    }

    /**
     * Speaks Hindi/Hinglish text using the best available TTS locale
     * (`hi-IN` -> `en-IN` -> `Locale.getDefault()`).
     * When [reopenMicAfterSpeaking] is true and Continuous Listening / Live Voice Mode is enabled,
     * automatically opens the mic after speaking finishes.
     */
    fun speakHindi(text: String, reopenMicAfterSpeaking: Boolean = true) {
        speakHindiInternal(text, reopenMicAfterSpeaking, onDoneCallback = null)
    }

    /**
     * Phase 8 Persona Studio Test Voice: speaks a sample line using explicit pitch & speed
     * so the user hears the character preview immediately.
     */
    fun speakWithVoiceProfile(
        text: String,
        pitch: Float,
        speed: Float,
        reopenMicAfterSpeaking: Boolean = false
    ) {
        speakHindiInternal(
            text = text,
            reopenMicAfterSpeaking = reopenMicAfterSpeaking,
            onDoneCallback = null,
            overridePitch = pitch.coerceIn(0.6f, 1.5f),
            overrideSpeed = speed.coerceIn(0.6f, 1.5f)
        )
    }

    /**
     * Phase 6 Smart Call hook: speaks Hindi greeting on speakerphone and invokes [onFinished]
     * as soon as TTS finishes (so SmartCallManager can start listening for the caller's message).
     */
    fun speakHindiWithCallback(text: String, onFinished: () -> Unit) {
        speakHindiInternal(text, reopenMicAfterSpeaking = false, onDoneCallback = onFinished)
    }

    private fun speakHindiInternal(
        text: String,
        reopenMicAfterSpeaking: Boolean,
        onDoneCallback: (() -> Unit)?,
        overridePitch: Float? = null,
        overrideSpeed: Float? = null
    ) {
        val cleaned = text.trim()
        if (cleaned.isEmpty() || isDestroyed) {
            onDoneCallback?.invoke()
            return
        }

        val gen = sessionGeneration.incrementAndGet()
        pendingUtteranceCallback = if (onDoneCallback != null) gen to onDoneCallback else null
        cancelContinuousTimer()

        mainHandler.post {
            if (isDestroyed || sessionGeneration.get() != gen) {
                return@post
            }
            stopRecognizerInternal()
            WakeWordBridge.setCapturePaused(true, owner = voicePauseOwner)
            val tts = textToSpeech
            if (tts == null) {
                WakeWordBridge.setCapturePaused(false, owner = voicePauseOwner)
                _status.value = _status.value.copy(engineState = VoiceEngineState.IDLE, audioLevel = 0f)
                val cb = pendingUtteranceCallback?.takeIf { it.first == gen }?.second
                pendingUtteranceCallback = null
                cb?.invoke()
                return@post
            }

            val maxLen = TextToSpeech.getMaxSpeechInputLength().coerceIn(500, 3500)
            val speakable = if (cleaned.length > maxLen) cleaned.take(maxLen) else cleaned
            val contFlag = if (reopenMicAfterSpeaking && isContinuousModeEnabled()) "1" else "0"
            val utteranceId = "$gen:${UUID.randomUUID()}:cont=$contFlag"
            val speakResult = try {
                // Use resolved working locale (hi-IN -> en-IN -> default), re-resolving if needed
                val langStatus = tts.setLanguage(activeTtsLocale)
                if (langStatus == TextToSpeech.LANG_MISSING_DATA ||
                    langStatus == TextToSpeech.LANG_NOT_SUPPORTED
                ) {
                    val fallback = selectBestSupportedLocale { locale ->
                        try {
                            tts.setLanguage(locale)
                        } catch (_: Throwable) {
                            TextToSpeech.LANG_NOT_SUPPORTED
                        }
                    }
                    activeTtsLocale = fallback.locale
                    tts.language = fallback.locale
                    _status.value = _status.value.copy(
                        isHindiTtsReady = fallback.isHindi,
                        isTtsReady = true,
                        activeTtsLocaleTag = fallback.locale.toLanguageTag(),
                        ttsNotice = fallback.notice
                    )
                }

                tts.setPitch((overridePitch ?: currentVoicePitch).coerceIn(0.6f, 1.5f))
                tts.setSpeechRate((overrideSpeed ?: currentSpeechRate).coerceIn(0.6f, 1.5f))
                val params = Bundle().apply {
                    putFloat(TextToSpeech.Engine.KEY_PARAM_VOLUME, currentTtsVolume)
                }
                _status.value = _status.value.copy(
                    engineState = VoiceEngineState.SPEAKING,
                    partialTranscript = "",
                    audioLevel = 0.55f,
                    continuousSecondsLeft = 0
                )
                tts.speak(speakable, TextToSpeech.QUEUE_FLUSH, params, utteranceId)
            } catch (_: Throwable) {
                TextToSpeech.ERROR
            }
            if (speakResult == TextToSpeech.ERROR) {
                handleTtsError(utteranceId)
            }
        }
    }

    fun startListening(isContinuousWindow: Boolean = false) {
        startListeningInternal(isContinuousWindow = isContinuousWindow, resetRetry = true)
    }

    private fun startListeningInternal(
        isContinuousWindow: Boolean,
        resetRetry: Boolean
    ) {
        synchronized(startListenLock) {
            if (isDestroyed) return
            if (isStartingListening || _status.value.engineState != VoiceEngineState.IDLE) return
            val nowElapsed = SystemClock.elapsedRealtime()
            if (resetRetry &&
                lastStartListeningElapsedMs > 0L &&
                (nowElapsed - lastStartListeningElapsedMs) < START_LISTEN_DEBOUNCE_MS
            ) {
                return
            }
            lastStartListeningElapsedMs = nowElapsed
            isStartingListening = true
            if (resetRetry) {
                busyOrAudioRetriedInTurn = false
            }
        }

        val available = try {
            SpeechRecognizer.isRecognitionAvailable(appContext)
        } catch (_: Throwable) {
            false
        }
        val offlineMode = isDeviceOffline(appContext)
        _status.value = _status.value.copy(
            isSpeechRecognizerAvailable = available,
            isOfflineRecognitionMode = offlineMode
        )
        if (!available) {
            isStartingListening = false
            WakeWordBridge.setCapturePaused(false, owner = voicePauseOwner)
            onVoiceError("Speech recognition service device par available nahi hai. Neeche text input use karein.")
            return
        }

        val gen = sessionGeneration.incrementAndGet()
        cancelContinuousTimer()
        speechDetectedInCurrentTurn = false

        // Pause 24x7 wake word capture IMMEDIATELY so WakeWordService releases AudioRecord
        WakeWordBridge.setCapturePaused(true, owner = voicePauseOwner)
        _status.value = _status.value.copy(
            engineState = if (isContinuousWindow) {
                VoiceEngineState.CONTINUOUS_LISTENING
            } else {
                VoiceEngineState.LISTENING
            },
            partialTranscript = "",
            audioLevel = 0.12f,
            continuousSecondsLeft = if (isContinuousWindow) CONTINUOUS_WINDOW_SECONDS else 0
        )

        mainHandler.post {
            if (isDestroyed || sessionGeneration.get() != gen) {
                isStartingListening = false
                return@post
            }
            try {
                textToSpeech?.stop()
            } catch (_: Throwable) {
            }
            stopRecognizerInternal()

            // Wait 180ms so WakeWordService finishes current PCM frame and releases hardware AudioRecord
            mainHandler.postDelayed({
                if (isDestroyed || sessionGeneration.get() != gen) {
                    isStartingListening = false
                    return@postDelayed
                }

                try {
                    val recognizer = SpeechRecognizer.createSpeechRecognizer(appContext)
                    speechRecognizer = recognizer
                    recognizer.setRecognitionListener(createListener(gen))

                    val preferOfflineNow = isDeviceOffline(appContext)
                    val intent = buildRecognitionIntent(preferOffline = preferOfflineNow)

                    _status.value = _status.value.copy(
                        engineState = if (isContinuousWindow) {
                            VoiceEngineState.CONTINUOUS_LISTENING
                        } else {
                            VoiceEngineState.LISTENING
                        },
                        audioLevel = 0.18f,
                        isOfflineRecognitionMode = preferOfflineNow,
                        continuousSecondsLeft = if (isContinuousWindow) CONTINUOUS_WINDOW_SECONDS else 0
                    )
                    isStartingListening = false

                    recognizer.startListening(intent)

                    if (isContinuousWindow) {
                        startContinuousWindowCountdown(gen)
                    }
                } catch (_: Throwable) {
                    isStartingListening = false
                    WakeWordBridge.setCapturePaused(false, owner = voicePauseOwner)
                    _status.value = _status.value.copy(
                        engineState = VoiceEngineState.IDLE,
                        audioLevel = 0f,
                        continuousSecondsLeft = 0
                    )
                    onVoiceError("Mic start nahi ho paya. Permission aur Google Speech service check karein.")
                }
            }, MIC_HANDOFF_DELAY_MS)
        }
    }

    fun stopListening() {
        isStartingListening = false
        busyOrAudioRetriedInTurn = false
        sessionGeneration.incrementAndGet()
        cancelContinuousTimer()
        mainHandler.post {
            stopRecognizerInternal()
            if (_status.value.engineState != VoiceEngineState.SPEAKING) {
                WakeWordBridge.setCapturePaused(false, owner = voicePauseOwner)
                _status.value = _status.value.copy(
                    engineState = VoiceEngineState.IDLE,
                    partialTranscript = "",
                    audioLevel = 0f,
                    continuousSecondsLeft = 0
                )
            }
        }
    }

    /**
     * Immediately halts TextToSpeech, SpeechRecognizer, and any active Continuous Listening timer.
     */
    fun emergencyStop() {
        isStartingListening = false
        busyOrAudioRetriedInTurn = false
        sessionGeneration.incrementAndGet()
        pendingUtteranceCallback = null
        cancelContinuousTimer()
        mainHandler.post {
            try {
                textToSpeech?.stop()
            } catch (_: Throwable) {
            }
            stopRecognizerInternal()
            WakeWordBridge.setCapturePaused(false, owner = voicePauseOwner)
            _status.value = _status.value.copy(
                engineState = VoiceEngineState.IDLE,
                partialTranscript = "",
                audioLevel = 0f,
                continuousSecondsLeft = 0
            )
        }
    }

    fun destroy() {
        isDestroyed = true
        emergencyStop()
        mainHandler.post {
            try {
                textToSpeech?.shutdown()
            } catch (_: Throwable) {
            }
            textToSpeech = null
        }
    }

    private fun handleTtsError(utteranceId: String?) {
        val expectedGen = utteranceId?.substringBefore(":")?.toIntOrNull()
        val isCurrentGen = expectedGen == null || expectedGen == sessionGeneration.get()
        if (!isCurrentGen) return

        val callback = if (expectedGen != null) {
            pendingUtteranceCallback?.takeIf { it.first == expectedGen }?.second
        } else {
            pendingUtteranceCallback?.second
        }
        if (callback != null) {
            pendingUtteranceCallback = null
        }

        WakeWordBridge.setCapturePaused(false, owner = voicePauseOwner)
        _status.value = _status.value.copy(
            engineState = VoiceEngineState.IDLE,
            audioLevel = 0f,
            continuousSecondsLeft = 0
        )

        if (callback != null && !isDestroyed) {
            scope.launch {
                if (!isDestroyed && (expectedGen == null || sessionGeneration.get() == expectedGen)) {
                    callback()
                }
            }
        }
    }

    private fun handleTtsFinished(expectedGen: Int?, allowContinuous: Boolean) {
        if (isDestroyed) return
        if (expectedGen == null || expectedGen != sessionGeneration.get()) return

        val callback = pendingUtteranceCallback?.takeIf { it.first == expectedGen }?.second
        if (callback != null) {
            pendingUtteranceCallback = null
            WakeWordBridge.setCapturePaused(false, owner = voicePauseOwner)
            _status.value = _status.value.copy(
                engineState = VoiceEngineState.IDLE,
                audioLevel = 0f,
                continuousSecondsLeft = 0
            )
            scope.launch {
                delay(280L)
                if (!isDestroyed && sessionGeneration.get() == expectedGen) {
                    callback()
                }
            }
            return
        }

        if (allowContinuous && isContinuousModeEnabled()) {
            // Transition out of SPEAKING before opening the 6s continuous window so IDLE guard passes
            _status.value = _status.value.copy(
                engineState = VoiceEngineState.IDLE,
                audioLevel = 0f,
                continuousSecondsLeft = 0
            )
            // Brief 280ms acoustic guard so mic doesn't pick up trailing speaker echo
            scope.launch {
                delay(280L)
                if (!isDestroyed && sessionGeneration.get() == expectedGen) {
                    startListeningInternal(isContinuousWindow = true, resetRetry = true)
                }
            }
        } else {
            WakeWordBridge.setCapturePaused(false, owner = voicePauseOwner)
            _status.value = _status.value.copy(
                engineState = VoiceEngineState.IDLE,
                audioLevel = 0f,
                continuousSecondsLeft = 0
            )
        }
    }

    private fun startContinuousWindowCountdown(gen: Int) {
        cancelContinuousTimer()
        continuousTimerJob = scope.launch {
            for (sec in CONTINUOUS_WINDOW_SECONDS downTo 1) {
                if (sessionGeneration.get() != gen || speechDetectedInCurrentTurn) return@launch
                _status.value = _status.value.copy(continuousSecondsLeft = sec)
                delay(1000L)
            }
            if (sessionGeneration.get() == gen && !speechDetectedInCurrentTurn) {
                stopListening()
                onContinuousTimeout()
            }
        }
    }

    private fun cancelContinuousTimer() {
        continuousTimerJob?.cancel()
        continuousTimerJob = null
    }

    private fun stopRecognizerInternal() {
        try {
            speechRecognizer?.cancel()
            speechRecognizer?.destroy()
        } catch (_: Throwable) {
        }
        speechRecognizer = null
    }

    private fun createListener(gen: Int): RecognitionListener = object : RecognitionListener {
        override fun onReadyForSpeech(params: Bundle?) {
            if (sessionGeneration.get() != gen) return
            _status.value = _status.value.copy(audioLevel = 0.2f)
        }

        override fun onBeginningOfSpeech() {
            if (sessionGeneration.get() != gen) return
            speechDetectedInCurrentTurn = true
            cancelContinuousTimer()
            _status.value = _status.value.copy(
                engineState = VoiceEngineState.LISTENING,
                continuousSecondsLeft = 0
            )
        }

        override fun onRmsChanged(rmsdB: Float) {
            if (sessionGeneration.get() != gen) return
            val normalized = ((rmsdB + 2f) / 12f).coerceIn(0.08f, 1f)
            _status.value = _status.value.copy(audioLevel = normalized)
        }

        override fun onBufferReceived(buffer: ByteArray?) = Unit

        override fun onEndOfSpeech() {
            if (sessionGeneration.get() != gen) return
            _status.value = _status.value.copy(audioLevel = 0.1f)
        }

        override fun onError(error: Int) {
            if (sessionGeneration.get() != gen) return
            isStartingListening = false
            cancelContinuousTimer()
            stopRecognizerInternal()

            val wasContinuous = _status.value.engineState == VoiceEngineState.CONTINUOUS_LISTENING

            // Auto-retry once on ERROR_RECOGNIZER_BUSY or ERROR_AUDIO after 250ms hardware settle
            if (!isDestroyed && shouldRetryOnError(error, busyOrAudioRetriedInTurn)) {
                busyOrAudioRetriedInTurn = true
                // Keep WakeWordService paused during brief 250ms retry
                WakeWordBridge.setCapturePaused(true, owner = voicePauseOwner)
                _status.value = _status.value.copy(
                    engineState = VoiceEngineState.IDLE,
                    partialTranscript = "",
                    audioLevel = 0f,
                    continuousSecondsLeft = 0
                )
                mainHandler.postDelayed({
                    if (!isDestroyed && sessionGeneration.get() == gen) {
                        startListeningInternal(
                            isContinuousWindow = wasContinuous,
                            resetRetry = false
                        )
                    }
                }, RETRY_DELAY_MS)
                return
            }

            busyOrAudioRetriedInTurn = false
            WakeWordBridge.setCapturePaused(false, owner = voicePauseOwner)
            _status.value = _status.value.copy(
                engineState = VoiceEngineState.IDLE,
                partialTranscript = "",
                audioLevel = 0f,
                continuousSecondsLeft = 0
            )

            // Silent timeout during 6s continuous window is expected normal exit
            if (wasContinuous && (error == SpeechRecognizer.ERROR_NO_MATCH ||
                    error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT)
            ) {
                onContinuousTimeout()
                return
            }

            val message = when (error) {
                SpeechRecognizer.ERROR_AUDIO -> "Mic audio record karne mein error aaya."
                SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "Microphone permission zaroori hai."
                SpeechRecognizer.ERROR_NETWORK,
                SpeechRecognizer.ERROR_NETWORK_TIMEOUT ->
                    "Voice recognition ke liye network issue aaya (Offline speech pack check karein)."
                SpeechRecognizer.ERROR_NO_MATCH,
                SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "Kuch sunai nahi diya. Orb dabakar dobara boliye."
                SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> "Mic abhi busy hai, ek second baad try karein."
                else -> "Voice listen error ($error)."
            }
            onVoiceError(message)
        }

        override fun onResults(results: Bundle?) {
            if (sessionGeneration.get() != gen) return
            isStartingListening = false
            busyOrAudioRetriedInTurn = false
            cancelContinuousTimer()
            stopRecognizerInternal()
            WakeWordBridge.setCapturePaused(false, owner = voicePauseOwner)

            val matches = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
            val spoken = matches?.firstOrNull().orEmpty().trim()
            _status.value = _status.value.copy(
                engineState = VoiceEngineState.IDLE,
                partialTranscript = "",
                audioLevel = 0f,
                continuousSecondsLeft = 0
            )

            if (spoken.isEmpty()) return

            if (isEmergencyStopPhrase(spoken)) {
                emergencyStop()
                onEmergencyStopHeard(spoken)
            } else {
                onFinalSpeechResult(spoken)
            }
        }

        override fun onPartialResults(partialResults: Bundle?) {
            if (sessionGeneration.get() != gen) return
            val partial = partialResults
                ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                ?.firstOrNull()
                .orEmpty()
                .trim()

            if (partial.isNotEmpty()) {
                speechDetectedInCurrentTurn = true
                cancelContinuousTimer()
                _status.value = _status.value.copy(
                    partialTranscript = partial,
                    continuousSecondsLeft = 0
                )
                // Instant mid-utterance emergency kill switch
                if (isEmergencyStopPhrase(partial)) {
                    emergencyStop()
                    onEmergencyStopHeard(partial)
                }
            }
        }

        override fun onEvent(eventType: Int, params: Bundle?) = Unit
    }

    companion object {
        private const val HINDI_LOCALE_TAG = "hi-IN"
        private const val INDIA_ENGLISH_TAG = "en-IN"
        val HINDI_LOCALE: Locale = Locale.forLanguageTag(HINDI_LOCALE_TAG)
        val INDIA_ENGLISH_LOCALE: Locale = Locale.forLanguageTag(INDIA_ENGLISH_TAG)

        const val MIC_HANDOFF_DELAY_MS = 180L
        const val RETRY_DELAY_MS = 250L
        private const val START_LISTEN_DEBOUNCE_MS = 300L
        const val CONTINUOUS_WINDOW_SECONDS = 6

        fun isDeviceOffline(context: Context): Boolean {
            return try {
                val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                    ?: return true
                val activeNetwork = cm.activeNetwork ?: return true
                val capabilities = cm.getNetworkCapabilities(activeNetwork) ?: return true
                !capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            } catch (_: Throwable) {
                false
            }
        }

        fun buildRecognitionIntent(preferOffline: Boolean): Intent {
            return Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(
                    RecognizerIntent.EXTRA_LANGUAGE_MODEL,
                    RecognizerIntent.LANGUAGE_MODEL_FREE_FORM
                )
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, HINDI_LOCALE_TAG)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, HINDI_LOCALE_TAG)
                putExtra(RecognizerIntent.EXTRA_ONLY_RETURN_LANGUAGE_PREFERENCE, false)
                putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 3)
                putExtra(
                    RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS,
                    2200L
                )
                if (preferOffline) {
                    putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
                }
            }
        }

        fun shouldRetryOnError(errorCode: Int, alreadyRetried: Boolean): Boolean {
            if (alreadyRetried) return false
            return errorCode == SpeechRecognizer.ERROR_RECOGNIZER_BUSY ||
                errorCode == SpeechRecognizer.ERROR_AUDIO
        }

        fun selectBestSupportedLocale(checkLanguage: (Locale) -> Int): TtsLocaleSelection {
            val hiResult = checkLanguage(HINDI_LOCALE)
            if (hiResult != TextToSpeech.LANG_MISSING_DATA &&
                hiResult != TextToSpeech.LANG_NOT_SUPPORTED
            ) {
                return TtsLocaleSelection(
                    locale = HINDI_LOCALE,
                    isHindi = true,
                    notice = null
                )
            }

            val enInResult = checkLanguage(INDIA_ENGLISH_LOCALE)
            if (enInResult != TextToSpeech.LANG_MISSING_DATA &&
                enInResult != TextToSpeech.LANG_NOT_SUPPORTED
            ) {
                return TtsLocaleSelection(
                    locale = INDIA_ENGLISH_LOCALE,
                    isHindi = false,
                    notice = "Hindi (hi-IN) voice pack missing; using English (en-IN) TTS fallback."
                )
            }

            val fallbackDefault = Locale.getDefault()
            val defaultResult = checkLanguage(fallbackDefault)
            if (defaultResult != TextToSpeech.LANG_MISSING_DATA &&
                defaultResult != TextToSpeech.LANG_NOT_SUPPORTED
            ) {
                return TtsLocaleSelection(
                    locale = fallbackDefault,
                    isHindi = false,
                    notice = "Hindi & en-IN TTS missing; using ${fallbackDefault.displayName} fallback."
                )
            }

            return TtsLocaleSelection(
                locale = fallbackDefault,
                isHindi = false,
                notice = "Using system default TTS engine fallback."
            )
        }
    }
}
