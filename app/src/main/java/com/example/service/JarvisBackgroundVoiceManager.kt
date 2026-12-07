package com.example.service

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.BatteryManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import androidx.compose.runtime.Immutable
import androidx.core.content.ContextCompat
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale
import com.example.data.api.GeminiLiveVoiceSession
import com.example.data.api.GeminiService
import com.example.data.api.LiveConnectionState
import com.example.data.api.LiveGirlfriendMood
import com.example.data.api.LiveVoiceInteractionState
import com.example.data.api.LiveVoiceSessionSnapshot
import com.example.data.local.NovaChatDatabase
import com.example.data.model.ChatMessage
import com.example.data.model.MessageRole
import com.example.data.model.MessageStatus
import com.example.data.repository.ChatHistoryRepository
import com.example.data.repository.UserPreferencesRepository
import com.example.ui.audio.AstrynSoundEffect
import com.example.ui.audio.AstrynSoundEngine
import com.example.ui.screens.chat.AstrynSpeechController
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * Application-wide immutable snapshot of the persistent Background Voice-to-Voice (JARVIS / Aanya)
 * session. Observed by:
 * - [com.example.ui.screens.HomeScreen] (Main Screen live control & explicit Stop button)
 * - [com.example.ui.screens.chat.LiveGirlfriendVoiceCallScreen] (Full-screen Arc-Reactor HUD)
 * - [com.example.ui.screens.chat.ChatScreen] (Active background voice indicator pill)
 * - [ZoyaForegroundService] (Persistent notification & lock-screen controls)
 */
@Immutable
data class JarvisBackgroundVoiceState(
  val isActive: Boolean = false,
  val selectedMood: LiveGirlfriendMood = LiveGirlfriendMood.NATKHAT,
  val isWhisperMode: Boolean = false,
  val isMuted: Boolean = false,
  val autoHandsFree: Boolean = true,
  val isListeningFallback: Boolean = false,
  val isGeneratingFallback: Boolean = false,
  val isSpeakingFallback: Boolean = false,
  val callSeconds: Int = 0,
  val lastUserText: String = "",
  val lastAssistantText: String = "",
  val feedbackMessage: String? = null,
  val activeConversationId: String? = null,
  val wsSnapshot: LiveVoiceSessionSnapshot = LiveVoiceSessionSnapshot(),
) {
  val isEffectiveListening: Boolean
    get() = (wsSnapshot.isMicRecording && !wsSnapshot.isMicMuted) || isListeningFallback

  val isEffectiveSpeaking: Boolean
    get() = wsSnapshot.isPlayingNativeAudio || isSpeakingFallback

  val isEffectiveProcessing: Boolean
    get() = wsSnapshot.interactionState == LiveVoiceInteractionState.PROCESSING || isGeneratingFallback

  val formattedDuration: String
    get() {
      val mins = callSeconds / 60
      val secs = callSeconds % 60
      return String.format(java.util.Locale.US, "%02d:%02d", mins, secs)
    }

  val statusBadgeText: String
    get() =
      when {
        isMuted || wsSnapshot.isMicMuted -> LiveVoiceInteractionState.MUTED.badgeText
        isEffectiveListening -> LiveVoiceInteractionState.LISTENING.badgeText
        isEffectiveSpeaking -> LiveVoiceInteractionState.SPEAKING.badgeText
        isEffectiveProcessing -> LiveVoiceInteractionState.PROCESSING.badgeText
        else -> LiveVoiceInteractionState.IDLE.badgeText
      }
}

/**
 * Application-scoped singleton controller that keeps Voice-to-Voice JARVIS / Aanya alive across:
 * - Navigating between Chat, Main Screen (Home), and Settings
 * - Minimizing the app or switching to another app
 * - Locking / turning off the phone screen
 * - Swiping the Activity from Recents (kept alive by [ZoyaForegroundService])
 *
 * The session ONLY stops when the user explicitly turns it off on the Main Screen, taps End Call
 * in the Live Voice screen, taps Stop in the notification, or signs out of their account.
 */
object JarvisBackgroundVoiceManager {
  private val lock = Any()
  private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
  private val mainHandler = Handler(Looper.getMainLooper())

  private val _stateFlow = MutableStateFlow(JarvisBackgroundVoiceState())
  val stateFlow: StateFlow<JarvisBackgroundVoiceState> = _stateFlow.asStateFlow()

  @Volatile private var appContext: Context? = null
  private var liveWsSession: GeminiLiveVoiceSession? = null
  private var wsCollectorJob: Job? = null
  private var durationTickerJob: Job? = null
  private var fallbackGenerationJob: Job? = null
  private var speechController: AstrynSpeechController? = null
  private var activeSpeechRecognizer: SpeechRecognizer? = null
  private var consecutiveRecognizerErrors: Int = 0
  private var hasSpokenOpeningGreeting: Boolean = false
  @Volatile private var hasTriggeredAuthenticatedWelcomeInLaunch: Boolean = false
  @Volatile private var hasSpokenPreAuthWelcomeInLaunch: Boolean = false
  @Volatile private var userExplicitlyStoppedInThisLaunch: Boolean = false
  @Volatile private var isStoppingWithFarewell: Boolean = false
  @Volatile private var isPausedForInlineMic: Boolean = false
  private val fallbackVoiceHistory = mutableListOf<ChatMessage>()
  private val geminiService: GeminiService by lazy { GeminiService() }

  private val farewellTimeoutRunnable =
    Runnable {
      if (isStoppingWithFarewell) {
        isStoppingWithFarewell = false
        stopSession(appContext)
      }
    }

  private val pendingRestartRunnable =
    Runnable {
      val st = _stateFlow.value
      val ctx = appContext
      if (
        ctx != null &&
          st.isActive &&
          st.autoHandsFree &&
          !st.isMuted &&
          !isPausedForInlineMic &&
          !st.isEffectiveSpeaking &&
          !st.isEffectiveProcessing &&
          !st.wsSnapshot.isMicRecording &&
          !st.isListeningFallback
      ) {
        val ws = liveWsSession
        if (ws != null && ws.isLiveWebSocketReady()) {
          if (hasAudioPermission(ctx)) {
            ws.startMicrophoneStreaming(ctx)
          }
        } else {
          startFallbackSpeechRecognizerInternal(useEnglishFallback = false)
        }
      }
    }

  private fun hasAudioPermission(context: Context): Boolean {
    return ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
      PackageManager.PERMISSION_GRANTED
  }

  /**
   * Pre-warms the Android TextToSpeech engine as early as `MainActivity.onCreate()` so the
   * automatic app-open JARVIS welcome greeting speaks smoothly within 2 seconds.
   */
  fun warmUpTts(context: Context) {
    val appCtx = context.applicationContext
    appContext = appCtx
    ensureSpeechController(appCtx)
  }

  /**
   * Resets per-launch auto-welcome guards on a fresh Activity launch (`savedInstanceState == null`)
   * so opening the app triggers the <2s JARVIS welcome cleanly while stopping on Main Screen stays
   * respected for the rest of that launch.
   */
  fun resetForFreshAppLaunch() {
    if (!_stateFlow.value.isActive) {
      hasTriggeredAuthenticatedWelcomeInLaunch = false
      hasSpokenPreAuthWelcomeInLaunch = false
      userExplicitlyStoppedInThisLaunch = false
    }
  }

  /**
   * Builds a dynamic, time-of-day aware futuristic JARVIS welcome greeting.
   */
  fun buildDynamicWelcomeGreeting(
    userDisplayName: String? = null,
    isAuthenticated: Boolean = true,
  ): String {
    val hour = Calendar.getInstance().get(Calendar.HOUR_OF_DAY)
    val timeSalutation =
      when (hour) {
        in 5..11 -> "Good morning"
        in 12..16 -> "Good afternoon"
        in 17..21 -> "Good evening"
        else -> "Hello"
      }
    val firstName =
      userDisplayName
        ?.trim()
        ?.substringBefore(" ")
        ?.takeIf { it.isNotBlank() && !it.equals("Guest", ignoreCase = true) }

    return if (isAuthenticated) {
      val caller = firstName ?: "boss"
      "$timeSalutation $caller! Welcome to Astryn AI. Main JARVIS hoon, ab main har jagah aapke saath ready hoon — boliye kya madad karoon?"
    } else {
      "$timeSalutation! Welcome to Astryn AI. Main aapki personal JARVIS voice assistant hoon — sign in kariye aur hum shuru karte hain!"
    }
  }

  /**
   * Automatically welcomes the user within 2 seconds of opening the app and activates persistent
   * hands-free Voice-to-Voice JARVIS everywhere (inside the app, outside the app, and lock screen)
   * until explicitly stopped from the Main Screen.
   */
  fun triggerAppLaunchAutoWelcome(
    context: Context,
    userDisplayName: String? = null,
    conversationId: String? = null,
    isAuthenticated: Boolean = true,
  ) {
    val appCtx = context.applicationContext
    appContext = appCtx

    if (userExplicitlyStoppedInThisLaunch || isStoppingWithFarewell) return

    if (!isAuthenticated) {
      if (hasSpokenPreAuthWelcomeInLaunch || _stateFlow.value.isActive) return
      hasSpokenPreAuthWelcomeInLaunch = true
      val greeting = buildDynamicWelcomeGreeting(userDisplayName = null, isAuthenticated = false)
      ensureSpeechController(appCtx).speakAsGirlfriend(
        utteranceId = "jarvis_preauth_welcome_${System.currentTimeMillis()}",
        rawText = greeting,
        mood = LiveGirlfriendMood.NATKHAT,
      )
      return
    }

    if (hasTriggeredAuthenticatedWelcomeInLaunch) return
    hasTriggeredAuthenticatedWelcomeInLaunch = true

    if (_stateFlow.value.isActive) {
      // Already running in background from earlier session — just re-sync notification & conversation
      if (!conversationId.isNullOrBlank()) {
        _stateFlow.update { it.copy(activeConversationId = conversationId) }
      }
      syncForegroundServiceNotification()
      return
    }

    val welcomeLine = buildDynamicWelcomeGreeting(userDisplayName = userDisplayName, isAuthenticated = true)
    startOrAttachSession(
      context = appCtx,
      conversationId = conversationId,
      mood = _stateFlow.value.selectedMood,
      customOpeningGreeting = welcomeLine,
      forceSpeakWelcomeImmediately = true,
    )
  }

  /**
   * Starts a persistent Voice-to-Voice JARVIS session if not already active, or seamlessly
   * attaches to the running background session without interrupting or re-greeting.
   */
  fun startOrAttachSession(
    context: Context,
    conversationId: String? = null,
    mood: LiveGirlfriendMood = _stateFlow.value.selectedMood,
    customOpeningGreeting: String? = null,
    forceSpeakWelcomeImmediately: Boolean = false,
  ) {
    val appCtx = context.applicationContext
    appContext = appCtx
    userExplicitlyStoppedInThisLaunch = false
    isStoppingWithFarewell = false
    isPausedForInlineMic = false
    mainHandler.removeCallbacks(farewellTimeoutRunnable)

    val alreadyActive = _stateFlow.value.isActive
    if (alreadyActive) {
      if (!conversationId.isNullOrBlank()) {
        _stateFlow.update { it.copy(activeConversationId = conversationId) }
      }
      syncForegroundServiceNotification()
      return
    }

    synchronized(lock) {
      if (_stateFlow.value.isActive) return
      hasSpokenOpeningGreeting = false
      consecutiveRecognizerErrors = 0
      fallbackVoiceHistory.clear()

      _stateFlow.value =
        JarvisBackgroundVoiceState(
          isActive = true,
          selectedMood = mood,
          isWhisperMode = false,
          isMuted = false,
          autoHandsFree = true,
          callSeconds = 0,
          lastUserText = "",
          lastAssistantText = customOpeningGreeting.orEmpty(),
          feedbackMessage = null,
          activeConversationId = conversationId,
        )

      ensureSpeechController(appCtx)
      val ws = createOrReuseLiveWsSession()
      ws.connectIfPossible(mood)

      startDurationTicker()
      syncForegroundServiceNotification()

      // Speak opening welcome immediately on auto-launch (<2s guarantee) or whenever in fallback engine
      if (
        forceSpeakWelcomeImmediately ||
          ws.stateFlow.value.isUsingFallbackVoiceEngine ||
          !ws.isLiveWebSocketReady()
      ) {
        speakOpeningGreetingIfNeeded(mood, customOpeningGreeting)
      }
    }
  }

  /**
   * Called after runtime `RECORD_AUDIO` permission is granted while a session is active.
   */
  fun onMicrophonePermissionGranted(context: Context) {
    val appCtx = context.applicationContext
    appContext = appCtx
    val st = _stateFlow.value
    if (!st.isActive) return
    _stateFlow.update { it.copy(feedbackMessage = null) }
    syncForegroundServiceNotification()
    if (!st.isMuted && !st.isEffectiveSpeaking && !st.isEffectiveProcessing) {
      val ws = liveWsSession
      if (ws != null && ws.isLiveWebSocketReady()) {
        ws.startMicrophoneStreaming(appCtx)
      } else {
        startFallbackSpeechRecognizerInternal(useEnglishFallback = false)
      }
    }
  }

  private fun ensureSpeechController(appCtx: Context): AstrynSpeechController {
    val existing = speechController
    if (existing != null) return existing
    val created =
      AstrynSpeechController(appCtx) { speakingId ->
        val speakingNow = speakingId != null
        _stateFlow.update { it.copy(isSpeakingFallback = speakingNow) }
        liveWsSession?.setExternalTtsSpeaking(speakingNow)
        updateVoiceBusyAndNotification()
      }
    speechController = created
    return created
  }

  private fun createOrReuseLiveWsSession(): GeminiLiveVoiceSession {
    liveWsSession?.let { return it }
    val session =
      GeminiLiveVoiceSession(
        onNativeAudioPlayingChanged = { isPlayingNative ->
          if (isPlayingNative) {
            speechController?.stop()
          }
          updateVoiceBusyAndNotification()
        },
        onUserTranscriptDelta = { userTranscript ->
          if (userTranscript.isNotBlank()) {
            _stateFlow.update { it.copy(lastUserText = userTranscript) }
          }
        },
        onLiveTurnCompleteWithAudioFlag = { completedText, playedNativeAudio ->
          if (completedText.isNotBlank()) {
            _stateFlow.update { it.copy(lastAssistantText = completedText) }
            persistVoiceTurnToHistoryIfConfigured(
              userText = _stateFlow.value.lastUserText,
              assistantText = completedText,
            )
          }
          if (!playedNativeAudio && completedText.isNotBlank() && _stateFlow.value.isActive) {
            speakFallbackResponseAndResumeListening(
              text = completedText,
              mood = _stateFlow.value.selectedMood,
            )
          }
        },
        onInterrupted = {
          speechController?.stop()
        },
        onMoodChangedByTool = { toolMood ->
          _stateFlow.update { it.copy(selectedMood = toolMood) }
          syncForegroundServiceNotification()
        },
        onSetupReady = {
          val ctx = appContext
          val st = _stateFlow.value
          if (ctx != null && st.isActive && !st.isMuted && hasAudioPermission(ctx)) {
            mainHandler.removeCallbacks(pendingRestartRunnable)
            stopFallbackRecognizerOnMain()
            liveWsSession?.startMicrophoneStreaming(ctx)
          }
          syncForegroundServiceNotification()
        },
        onFallbackToDeviceVoiceRequested = {
          val st = _stateFlow.value
          if (st.isActive) {
            if (!hasSpokenOpeningGreeting) {
              speakOpeningGreetingIfNeeded(st.selectedMood)
            } else if (!st.isMuted && !st.isEffectiveSpeaking && !st.isEffectiveProcessing) {
              scheduleFallbackListeningRestart(delayMs = 300L)
            }
          }
        },
      )
    liveWsSession = session

    wsCollectorJob?.cancel()
    wsCollectorJob =
      scope.launch {
        session.stateFlow.collect { wsSnap ->
          _stateFlow.update { current ->
            val updatedAssistant =
              wsSnap.liveAssistantTranscript.takeIf { it.isNotBlank() } ?: current.lastAssistantText
            val updatedUser =
              wsSnap.lastUserTranscript.takeIf { it.isNotBlank() } ?: current.lastUserText
            current.copy(
              wsSnapshot = wsSnap,
              lastUserText = updatedUser,
              lastAssistantText = updatedAssistant,
            )
          }
          updateVoiceBusyAndNotification()
        }
      }

    return session
  }

  private fun speakOpeningGreetingIfNeeded(
    mood: LiveGirlfriendMood,
    customGreeting: String? = null,
  ) {
    if (hasSpokenOpeningGreeting) return
    hasSpokenOpeningGreeting = true
    val ctx = appContext ?: return
    val tts = ensureSpeechController(ctx)
    stopFallbackRecognizerOnMain()
    val greeting =
      customGreeting?.takeIf { it.isNotBlank() } ?: LiveGirlfriendMood.DEFAULT_OPENING_GREETING
    _stateFlow.update { it.copy(lastAssistantText = greeting) }
    tts.speakAsGirlfriend(
      utteranceId = "jarvis_bg_greeting_${System.currentTimeMillis()}",
      rawText = greeting,
      mood = mood,
      onFinished = {
        val st = _stateFlow.value
        if (st.isActive && st.autoHandsFree && !st.isMuted && !isStoppingWithFarewell) {
          val ws = liveWsSession
          if (ws != null && ws.isLiveWebSocketReady() && hasAudioPermission(ctx)) {
            if (!ws.stateFlow.value.isMicRecording) {
              ws.startMicrophoneStreaming(ctx)
            }
          } else {
            scheduleFallbackListeningRestart(delayMs = 260L)
          }
        }
      },
    )
  }

  private fun startDurationTicker() {
    durationTickerJob?.cancel()
    durationTickerJob =
      scope.launch {
        while (_stateFlow.value.isActive) {
          delay(1000L)
          if (_stateFlow.value.isActive) {
            _stateFlow.update { it.copy(callSeconds = it.callSeconds + 1) }
          }
        }
      }
  }

  /**
   * Toggles the active microphone / barge-in capture inside the Live Voice UI.
   * Unlike stopping the session, pausing the mic here keeps the background session ready.
   */
  fun toggleLiveMicrophone(context: Context): Boolean {
    val appCtx = context.applicationContext
    appContext = appCtx
    val st = _stateFlow.value
    if (!st.isActive) {
      startOrAttachSession(appCtx, st.activeConversationId, st.selectedMood)
    }

    _stateFlow.update { it.copy(feedbackMessage = null) }

    // Instant barge-in if JARVIS is currently speaking
    if (st.isEffectiveSpeaking) {
      liveWsSession?.interruptPlayback()
      speechController?.stop()
    }

    if (st.wsSnapshot.isMicRecording || st.isListeningFallback) {
      AstrynSoundEngine.play(appCtx, AstrynSoundEffect.VOICE_STOP, bypassVoiceBusyGuard = true)
      mainHandler.removeCallbacks(pendingRestartRunnable)
      liveWsSession?.stopMicrophoneStreaming()
      stopFallbackRecognizerOnMain()
      updateVoiceBusyAndNotification()
      return false
    }

    if (!hasAudioPermission(appCtx)) {
      _stateFlow.update {
        it.copy(feedbackMessage = "माइक परमिशन ज़रूरी है ताकि आन्या जार्विस आपकी आवाज़ सुन सके।")
      }
      return false
    }

    AstrynSoundEngine.play(appCtx, AstrynSoundEffect.VOICE_START, bypassVoiceBusyGuard = true)
    if (_stateFlow.value.isMuted) {
      setMuted(appCtx, false)
    }
    syncForegroundServiceNotification()

    val ws = liveWsSession
    if (ws != null && ws.isLiveWebSocketReady()) {
      ws.startMicrophoneStreaming(appCtx)
    } else {
      startFallbackSpeechRecognizerInternal(useEnglishFallback = false)
    }
    return true
  }

  fun toggleMute(context: Context? = appContext): Boolean {
    val nextMuted = !_stateFlow.value.isMuted
    setMuted(context ?: appContext, nextMuted)
    return nextMuted
  }

  fun setMuted(context: Context?, muted: Boolean) {
    val ctx = context?.applicationContext ?: appContext
    if (ctx != null) appContext = ctx
    liveWsSession?.setMicMuted(muted)
    if (muted) {
      mainHandler.removeCallbacks(pendingRestartRunnable)
      stopFallbackRecognizerOnMain()
    }
    _stateFlow.update { it.copy(isMuted = muted) }
    if (!muted && _stateFlow.value.isActive && !_stateFlow.value.isEffectiveSpeaking && !_stateFlow.value.isEffectiveProcessing) {
      val ws = liveWsSession
      if (ws != null && ws.isLiveWebSocketReady()) {
        if (ctx != null && hasAudioPermission(ctx) && !ws.stateFlow.value.isMicRecording) {
          ws.startMicrophoneStreaming(ctx)
        }
      } else if (_stateFlow.value.autoHandsFree) {
        scheduleFallbackListeningRestart(delayMs = 250L)
      }
    }
    updateVoiceBusyAndNotification()
  }

  fun selectMood(context: Context, mood: LiveGirlfriendMood) {
    val appCtx = context.applicationContext
    appContext = appCtx
    _stateFlow.update { it.copy(selectedMood = mood) }
    liveWsSession?.interruptPlayback()
    liveWsSession?.connectIfPossible(mood)
    if (!_stateFlow.value.wsSnapshot.isPlayingNativeAudio) {
      ensureSpeechController(appCtx).speakAsGirlfriend(
        utteranceId = "jarvis_mood_${mood.name}_${System.currentTimeMillis()}",
        rawText = mood.greetingLine,
        mood = mood,
        onFinished = {
          val st = _stateFlow.value
          if (st.isActive && st.autoHandsFree && !st.isMuted) {
            scheduleFallbackListeningRestart(delayMs = 300L)
          }
        },
      )
    }
    syncForegroundServiceNotification()
  }

  fun setWhisperMode(context: Context, enabled: Boolean) {
    val appCtx = context.applicationContext
    appContext = appCtx
    _stateFlow.update { it.copy(isWhisperMode = enabled) }
    ensureSpeechController(appCtx).isWhisperMode = enabled
    liveWsSession?.interruptPlayback()
    liveWsSession?.setWhisperMode(enabled)
    if (!_stateFlow.value.wsSnapshot.isPlayingNativeAudio) {
      val line =
        if (enabled) LiveGirlfriendMood.WHISPER_GREETING_LINE
        else _stateFlow.value.selectedMood.greetingLine
      ensureSpeechController(appCtx).speakAsGirlfriend(
        utteranceId = "jarvis_whisper_${System.currentTimeMillis()}",
        rawText = line,
        mood = _stateFlow.value.selectedMood,
        onFinished = {
          val st = _stateFlow.value
          if (st.isActive && st.autoHandsFree && !st.isMuted) {
            scheduleFallbackListeningRestart(delayMs = 300L)
          }
        },
      )
    }
  }

  fun toggleAutoHandsFree() {
    val next = !_stateFlow.value.autoHandsFree
    _stateFlow.update { it.copy(autoHandsFree = next) }
    if (next && _stateFlow.value.isActive && !_stateFlow.value.isMuted) {
      scheduleFallbackListeningRestart(delayMs = 300L)
    }
  }

  fun clearFeedback() {
    _stateFlow.update { it.copy(feedbackMessage = null) }
  }

  fun replayLastAssistantVoice(context: Context) {
    val appCtx = context.applicationContext
    appContext = appCtx
    val st = _stateFlow.value
    val textToReplay = st.lastAssistantText.ifBlank { st.selectedMood.greetingLine }
    liveWsSession?.interruptPlayback()
    ensureSpeechController(appCtx).speakAsGirlfriend(
      utteranceId = "jarvis_replay_${System.currentTimeMillis()}",
      rawText = textToReplay,
      mood = st.selectedMood,
      onFinished = {
        val current = _stateFlow.value
        if (current.isActive && current.autoHandsFree && !current.isMuted) {
          scheduleFallbackListeningRestart(delayMs = 300L)
        }
      },
    )
  }

  /**
   * Sends a spoken or 1-tap quick command turn over the active WebSocket if ready, or through
   * the persistent background Gemini REST + Android TTS pipeline otherwise.
   */
  fun sendVoicePrompt(context: Context, promptText: String) {
    val trimmed = promptText.trim()
    if (trimmed.isEmpty()) return
    val appCtx = context.applicationContext
    appContext = appCtx
    if (!_stateFlow.value.isActive) {
      startOrAttachSession(appCtx)
    }

    mainHandler.removeCallbacks(pendingRestartRunnable)
    stopFallbackRecognizerOnMain()
    liveWsSession?.interruptPlayback()
    speechController?.stop()
    _stateFlow.update { it.copy(lastUserText = trimmed, feedbackMessage = null) }

    if (handleAdvanceVoiceCommandIfMatched(trimmed)) {
      return
    }

    val ws = liveWsSession
    if (ws != null && ws.isLiveWebSocketReady() && ws.sendClientTextTurn(trimmed)) {
      return
    }

    processFallbackVoicePrompt(trimmed)
  }

  /**
   * Speaks a smooth, brief farewell when the user closes/stops JARVIS from the Main Screen
   * (or via voice stop command), then completely releases all background resources & service.
   */
  fun stopSessionWithFarewell(context: Context? = appContext) {
    val ctx = context?.applicationContext ?: appContext
    userExplicitlyStoppedInThisLaunch = true
    if (!_stateFlow.value.isActive) {
      stopSession(ctx)
      return
    }
    if (isStoppingWithFarewell) {
      stopSession(ctx)
      return
    }

    isStoppingWithFarewell = true
    mainHandler.removeCallbacks(pendingRestartRunnable)
    fallbackGenerationJob?.cancel()
    fallbackGenerationJob = null
    stopFallbackRecognizerOnMain()
    try {
      liveWsSession?.stopMicrophoneStreaming()
      liveWsSession?.interruptPlayback()
    } catch (_: Exception) {}

    val farewellLine =
      "Theek hai boss, main standby mode par ja rahi hoon. Jab bhi zaroorat ho, Main Screen se mujhe phir bula lena!"
    _stateFlow.update {
      it.copy(
        isMuted = true,
        isListeningFallback = false,
        isGeneratingFallback = false,
        lastAssistantText = farewellLine,
      )
    }

    if (ctx == null) {
      isStoppingWithFarewell = false
      stopSession(null)
      return
    }

    // Hard 3.5s safety timer guarantees shutdown even if device TTS is muted/unavailable
    mainHandler.removeCallbacks(farewellTimeoutRunnable)
    mainHandler.postDelayed(farewellTimeoutRunnable, 3500L)

    ensureSpeechController(ctx).speakAsGirlfriend(
      utteranceId = "jarvis_farewell_${System.currentTimeMillis()}",
      rawText = farewellLine,
      mood = _stateFlow.value.selectedMood,
      onFinished = {
        mainHandler.removeCallbacks(farewellTimeoutRunnable)
        isStoppingWithFarewell = false
        stopSession(ctx)
      },
    )
  }

  /**
   * Completely stops the persistent Voice-to-Voice JARVIS session, releases microphone, WebSocket,
   * AudioTrack, SpeechRecognizer, TextToSpeech, and stops [ZoyaForegroundService].
   *
   * Called ONLY on explicit user stop (Main Screen Stop button, End Call button, Notification Stop,
   * or Account Sign Out).
   */
  fun stopSession(context: Context? = appContext) {
    val ctx = context?.applicationContext ?: appContext
    userExplicitlyStoppedInThisLaunch = true
    isStoppingWithFarewell = false
    isPausedForInlineMic = false
    mainHandler.removeCallbacks(farewellTimeoutRunnable)
    mainHandler.removeCallbacks(pendingRestartRunnable)
    durationTickerJob?.cancel()
    durationTickerJob = null
    fallbackGenerationJob?.cancel()
    fallbackGenerationJob = null
    wsCollectorJob?.cancel()
    wsCollectorJob = null

    if (ctx != null) {
      AstrynSoundEngine.play(ctx, AstrynSoundEffect.VOICE_STOP, bypassVoiceBusyGuard = true)
    }
    AstrynSoundEngine.setVoiceBusy(false)

    stopFallbackRecognizerOnMain()

    try {
      liveWsSession?.interruptPlayback()
      liveWsSession?.shutdown()
    } catch (_: Exception) {}
    liveWsSession = null

    try {
      speechController?.shutdown()
    } catch (_: Exception) {}
    speechController = null

    hasSpokenOpeningGreeting = false
    consecutiveRecognizerErrors = 0
    fallbackVoiceHistory.clear()

    _stateFlow.value =
      JarvisBackgroundVoiceState(
        isActive = false,
        selectedMood = _stateFlow.value.selectedMood,
      )

    if (ctx != null) {
      ZoyaForegroundService.stop(ctx)
    }
  }

  /**
   * Temporarily yields hardware microphone ownership when ChatScreen inline dictation starts,
   * avoiding Android SpeechRecognizer ERROR_RECOGNIZER_BUSY conflicts without terminating JARVIS.
   */
  fun pauseMicForInlineCapture() {
    if (!_stateFlow.value.isActive) return
    isPausedForInlineMic = true
    mainHandler.removeCallbacks(pendingRestartRunnable)
    stopFallbackRecognizerOnMain()
    try {
      liveWsSession?.stopMicrophoneStreaming()
    } catch (_: Exception) {}
  }

  /**
   * Resumes background JARVIS hands-free listening after ChatScreen inline dictation completes.
   */
  fun resumeMicAfterInlineCapture() {
    if (!isPausedForInlineMic) return
    isPausedForInlineMic = false
    val st = _stateFlow.value
    if (
      st.isActive &&
        st.autoHandsFree &&
        !st.isMuted &&
        !st.isEffectiveSpeaking &&
        !st.isEffectiveProcessing
    ) {
      scheduleFallbackListeningRestart(delayMs = 350L)
    }
  }

  private fun scheduleFallbackListeningRestart(delayMs: Long) {
    mainHandler.removeCallbacks(pendingRestartRunnable)
    if (
      _stateFlow.value.isActive &&
        _stateFlow.value.autoHandsFree &&
        !_stateFlow.value.isMuted &&
        !isPausedForInlineMic
    ) {
      mainHandler.postDelayed(pendingRestartRunnable, delayMs)
    }
  }

  private fun stopFallbackRecognizerOnMain() {
    val stopBlock = {
      try {
        activeSpeechRecognizer?.stopListening()
        activeSpeechRecognizer?.cancel()
        activeSpeechRecognizer?.destroy()
      } catch (_: Exception) {}
      activeSpeechRecognizer = null
      _stateFlow.update { it.copy(isListeningFallback = false) }
    }
    if (Looper.myLooper() == Looper.getMainLooper()) {
      stopBlock()
    } else {
      mainHandler.post(stopBlock)
    }
  }

  private fun startFallbackSpeechRecognizerInternal(useEnglishFallback: Boolean) {
    val ctx = appContext ?: return
    val st = _stateFlow.value
    if (!st.isActive || st.isMuted || isPausedForInlineMic || st.isEffectiveSpeaking || st.isEffectiveProcessing) return
    if (!hasAudioPermission(ctx)) return

    mainHandler.post {
      val latest = _stateFlow.value
      if (!latest.isActive || latest.isMuted || isPausedForInlineMic || latest.isEffectiveSpeaking || latest.isEffectiveProcessing) {
        return@post
      }
      if (!SpeechRecognizer.isRecognitionAvailable(ctx)) {
        _stateFlow.update {
          it.copy(
            isListeningFallback = false,
            feedbackMessage = "Voice recognition is unavailable on this device.",
          )
        }
        return@post
      }

      try {
        activeSpeechRecognizer?.destroy()
      } catch (_: Exception) {}
      activeSpeechRecognizer = null

      val langTag = if (useEnglishFallback) "en-IN" else "hi-IN"
      val recognizeIntent =
        Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
          putExtra(
            RecognizerIntent.EXTRA_LANGUAGE_MODEL,
            RecognizerIntent.LANGUAGE_MODEL_FREE_FORM,
          )
          putExtra(RecognizerIntent.EXTRA_LANGUAGE, langTag)
          putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, langTag)
          putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, false)
          putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
          putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 3)
          putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 750L)
          putExtra(
            RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS,
            500L,
          )
        }

      try {
        val recognizer = SpeechRecognizer.createSpeechRecognizer(ctx)
        activeSpeechRecognizer = recognizer
        var latestPartial = ""
        var dispatched = false

        recognizer.setRecognitionListener(
          object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) {
              consecutiveRecognizerErrors = 0
              _stateFlow.update { it.copy(isListeningFallback = true, feedbackMessage = null) }
              updateVoiceBusyAndNotification()
            }

            override fun onBeginningOfSpeech() {
              _stateFlow.update { it.copy(isListeningFallback = true) }
              speechController?.stop()
            }

            override fun onRmsChanged(rmsdB: Float) {
              val normalized = ((rmsdB + 2f) / 12f).coerceIn(0f, 1f)
              _stateFlow.update {
                it.copy(wsSnapshot = it.wsSnapshot.copy(micRmsLevel = normalized))
              }
            }

            override fun onBufferReceived(buffer: ByteArray?) {}

            override fun onEndOfSpeech() {
              _stateFlow.update { it.copy(isListeningFallback = false) }
              updateVoiceBusyAndNotification()
            }

            override fun onError(error: Int) {
              _stateFlow.update {
                it.copy(
                  isListeningFallback = false,
                  wsSnapshot = it.wsSnapshot.copy(micRmsLevel = 0f),
                )
              }
              try {
                recognizer.destroy()
              } catch (_: Exception) {}
              if (activeSpeechRecognizer === recognizer) {
                activeSpeechRecognizer = null
              }

              val partialSpoken = latestPartial.trim()
              if (!dispatched && partialSpoken.isNotBlank() && _stateFlow.value.isActive) {
                dispatched = true
                processFallbackVoicePrompt(partialSpoken)
                return
              }

              if (!_stateFlow.value.isActive || _stateFlow.value.isMuted) {
                updateVoiceBusyAndNotification()
                return
              }

              // Retry once in en-IN if hi-IN language pack is unavailable
              if (!useEnglishFallback && (error == 12 || error == 13)) {
                startFallbackSpeechRecognizerInternal(useEnglishFallback = true)
                return
              }

              if (error == SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS) {
                _stateFlow.update { it.copy(feedbackMessage = "Microphone permission allow karo") }
                updateVoiceBusyAndNotification()
                return
              }

              // Continuous background hands-free listening: quietly re-arm after silence or transient error
              if (_stateFlow.value.autoHandsFree && !_stateFlow.value.isEffectiveSpeaking && !_stateFlow.value.isEffectiveProcessing) {
                val isSilenceTimeout =
                  error == SpeechRecognizer.ERROR_NO_MATCH ||
                    error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT
                val restartDelay =
                  if (isSilenceTimeout) {
                    consecutiveRecognizerErrors = 0
                    300L
                  } else {
                    consecutiveRecognizerErrors++
                    (450L * consecutiveRecognizerErrors).coerceAtMost(2400L)
                  }
                scheduleFallbackListeningRestart(delayMs = restartDelay)
              }
              updateVoiceBusyAndNotification()
            }

            override fun onResults(results: Bundle?) {
              _stateFlow.update {
                it.copy(
                  isListeningFallback = false,
                  wsSnapshot = it.wsSnapshot.copy(micRmsLevel = 0f),
                )
              }
              val matches = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
              val best =
                matches?.firstOrNull { it.isNotBlank() }?.trim()
                  ?: latestPartial.trim().takeIf { it.isNotBlank() }

              try {
                recognizer.destroy()
              } catch (_: Exception) {}
              if (activeSpeechRecognizer === recognizer) {
                activeSpeechRecognizer = null
              }

              if (!dispatched && !best.isNullOrBlank() && _stateFlow.value.isActive) {
                dispatched = true
                consecutiveRecognizerErrors = 0
                processFallbackVoicePrompt(best)
              } else if (_stateFlow.value.isActive && _stateFlow.value.autoHandsFree && !_stateFlow.value.isMuted) {
                scheduleFallbackListeningRestart(delayMs = 300L)
              }
              updateVoiceBusyAndNotification()
            }

            override fun onPartialResults(partialResults: Bundle?) {
              val partial =
                partialResults
                  ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                  ?.firstOrNull { it.isNotBlank() }
                  ?.trim()
              if (!partial.isNullOrBlank()) {
                latestPartial = partial
                _stateFlow.update { it.copy(lastUserText = partial) }
              }
            }

            override fun onEvent(eventType: Int, params: Bundle?) {}
          }
        )

        _stateFlow.update { it.copy(isListeningFallback = true) }
        recognizer.startListening(recognizeIntent)
        updateVoiceBusyAndNotification()
      } catch (_: Exception) {
        _stateFlow.update { it.copy(isListeningFallback = false) }
        if (_stateFlow.value.isActive && _stateFlow.value.autoHandsFree && !_stateFlow.value.isMuted) {
          scheduleFallbackListeningRestart(delayMs = 1500L)
        }
        updateVoiceBusyAndNotification()
      }
    }
  }

  /**
   * Handles advance-level real-time voice commands (Stop Jarvis, Mute, Current Time, Current Date,
   * Live Battery Level) instantaneously everywhere—online or offline, in background or lock screen.
   * Returns `true` if handled locally.
   */
  private fun handleAdvanceVoiceCommandIfMatched(cleanPrompt: String): Boolean {
    val ctx = appContext ?: return false
    val q = cleanPrompt.lowercase(Locale.ROOT).trim()
    val mood = _stateFlow.value.selectedMood

    // 1. Voice Stop / Standby Command
    val isStopCommand =
      q.contains("stop jarvis") ||
        q.contains("jarvis band") ||
        q.contains("jarvis off") ||
        q.contains("voice band kar") ||
        q == "band ho jao" ||
        q == "chup ho jao" ||
        q == "goodbye jarvis" ||
        q == "bye jarvis"
    if (isStopCommand) {
      _stateFlow.update { it.copy(lastUserText = cleanPrompt) }
      stopSessionWithFarewell(ctx)
      return true
    }

    // 2. Voice Mute Command
    if (q.contains("mute jarvis") || q.contains("mic mute") || q == "mute ho jao") {
      _stateFlow.update { it.copy(lastUserText = cleanPrompt) }
      setMuted(ctx, true)
      ensureSpeechController(ctx).speakAsGirlfriend(
        utteranceId = "jarvis_mute_ack_${System.currentTimeMillis()}",
        rawText = "Mic mute kar diya hai boss. Unmute karne ke liye Main Screen ya notification dabaiye.",
        mood = mood,
      )
      return true
    }

    // 3. Instant Live Device Time
    val asksTime =
      q.contains("time kya") ||
        q.contains("kitne baje") ||
        q.contains("kitna time") ||
        q.contains("what time") ||
        q.contains("current time") ||
        q.contains("samay kya")
    if (asksTime) {
      val nowTime = SimpleDateFormat("h:mm a", Locale.US).format(Calendar.getInstance().time)
      val reply = "Boss, abhi $nowTime baj rahe hain."
      _stateFlow.update { it.copy(lastUserText = cleanPrompt, lastAssistantText = reply) }
      persistVoiceTurnToHistoryIfConfigured(cleanPrompt, reply)
      speakFallbackResponseAndResumeListening(reply, mood)
      return true
    }

    // 4. Instant Live Date & Day
    val asksDate =
      q.contains("aaj ki date") ||
        q.contains("aaj kya tarikh") ||
        q.contains("aaj kaun sa din") ||
        q.contains("today's date") ||
        q.contains("what date") ||
        q.contains("what day is today")
    if (asksDate) {
      val nowDate =
        SimpleDateFormat("EEEE, d MMMM yyyy", Locale.US).format(Calendar.getInstance().time)
      val reply = "Boss, aaj $nowDate hai."
      _stateFlow.update { it.copy(lastUserText = cleanPrompt, lastAssistantText = reply) }
      persistVoiceTurnToHistoryIfConfigured(cleanPrompt, reply)
      speakFallbackResponseAndResumeListening(reply, mood)
      return true
    }

    // 5. Instant Live Battery Telemetry (zero extra permissions)
    val asksBattery =
      q.contains("battery kitni") ||
        q.contains("battery percentage") ||
        q.contains("battery status") ||
        q.contains("phone charge") ||
        q.contains("kitna charge")
    if (asksBattery) {
      val batteryReply =
        runCatching {
          val bm = ctx.getSystemService(Context.BATTERY_SERVICE) as? BatteryManager
          val pct = bm?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY) ?: -1
          val intent = ctx.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
          val status = intent?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
          val charging =
            status == BatteryManager.BATTERY_STATUS_CHARGING ||
              status == BatteryManager.BATTERY_STATUS_FULL
          if (pct in 0..100) {
            if (charging) {
              "Boss, aapke phone ki battery abhi $pct percent hai aur phone charge ho raha hai."
            } else {
              "Boss, aapke phone ki battery abhi $pct percent bachi hui hai."
            }
          } else {
            "Boss, battery level abhi read nahi ho pa raha hai."
          }
        }.getOrElse { "Boss, battery status check nahi ho paaya." }
      _stateFlow.update { it.copy(lastUserText = cleanPrompt, lastAssistantText = batteryReply) }
      persistVoiceTurnToHistoryIfConfigured(cleanPrompt, batteryReply)
      speakFallbackResponseAndResumeListening(batteryReply, mood)
      return true
    }

    return false
  }

  /**
   * Enables Google Web Grounding in Voice Mode ONLY when the user explicitly asks for
   * live/real-time information (weather, news, sports scores, stock/gold prices, today's updates).
   * Skipping web search on casual queries saves 2-4 seconds per voice turn.
   */
  private fun needsLiveWebSearchForVoice(prompt: String): Boolean {
    val q = prompt.lowercase(Locale.ROOT)
    val liveSignals =
      listOf(
        "weather", "mausam", "temperature", "barish", "rain",
        "news", "khabar", "headline", "latest", "today", "aaj ka", "aaj ki",
        "score", "match", "ipl", "cricket", "world cup",
        "price", "rate", "stock", "share", "nifty", "sensex", "bitcoin", "gold", "dollar", "petrol",
        "current", "live", "abhi ka", "abhi ki", "trending", "election", "result",
      )
    return liveSignals.any { q.contains(it) }
  }

  /**
   * Extracts the next speakable sentence from [buffer] if a natural clause/sentence boundary is ready,
   * removing it from [buffer] and returning it for immediate streaming TTS playback.
   */
  private fun extractReadySpeechSentence(buffer: StringBuilder): String? {
    if (buffer.length < 16) return null
    val str = buffer.toString()
    var splitIdx = -1
    for (i in str.indices) {
      val ch = str[i]
      val isHardEnd = ch == '.' || ch == '?' || ch == '!' || ch == '।' || ch == '\n'
      val isSoftEnd = (ch == ',' || ch == ';' || ch == ':') && i >= 52
      if ((isHardEnd && i >= 12) || isSoftEnd) {
        // Avoid splitting on decimal points like "2.5"
        if (ch == '.' && i > 0 && i + 1 < str.length && str[i - 1].isDigit() && str[i + 1].isDigit()) {
          continue
        }
        splitIdx = i + 1
        break
      }
    }
    if (splitIdx <= 0) return null
    val chunk = str.substring(0, splitIdx).trim()
    buffer.delete(0, splitIdx)
    return chunk.takeIf { it.isNotBlank() }
  }

  private fun processFallbackVoicePrompt(spokenPrompt: String) {
    val cleanPrompt = spokenPrompt.trim()
    if (cleanPrompt.isEmpty() || !_stateFlow.value.isActive || isStoppingWithFarewell) return

    if (handleAdvanceVoiceCommandIfMatched(cleanPrompt)) return

    fallbackGenerationJob?.cancel()
    _stateFlow.update {
      it.copy(
        lastUserText = cleanPrompt,
        isGeneratingFallback = true,
        feedbackMessage = null,
      )
    }
    updateVoiceBusyAndNotification()

    val mood = _stateFlow.value.selectedMood
    val historySnapshot = synchronized(fallbackVoiceHistory) { fallbackVoiceHistory.takeLast(6) }

    fallbackGenerationJob =
      scope.launch {
        val ctx = appContext
        val prefs = UserPreferencesRepository.getInstance(ctx).preferencesFlow.value
        val accumulated = StringBuilder()
        val pendingSpeech = StringBuilder()
        val streamUtteranceId = "jarvis_stream_${System.currentTimeMillis()}"
        var streamTtsOpened = false
        var spokenChunkCount = 0
        val useWebGrounding = needsLiveWebSearchForVoice(cleanPrompt)

        val onStreamCompleteResumeMic: () -> Unit = {
          val st = _stateFlow.value
          if (st.isActive && st.autoHandsFree && !st.isMuted) {
            scheduleFallbackListeningRestart(delayMs = 150L)
          }
        }

        try {
          if (GeminiService.isApiKeyConfigured()) {
            // Always route Voice-to-Voice through ultra-fast Gemini 2.5 Flash (never slow Pro models)
            val fastVoiceModel = GeminiService.DEFAULT_MODEL
            geminiService
              .streamGenerateContent(
                history = historySnapshot,
                prompt = cleanPrompt,
                preferences = prefs,
                model = fastVoiceModel,
                maxContextTokens = 4_000,
                liveVoiceMood = mood,
                enableWebGrounding = useWebGrounding,
                conversationId = _stateFlow.value.activeConversationId.orEmpty(),
              )
              .collect { delta ->
                if (delta.isNotEmpty() && _stateFlow.value.isActive) {
                  accumulated.append(delta)
                  pendingSpeech.append(delta)

                  val readySentence = extractReadySpeechSentence(pendingSpeech)
                  if (
                    readySentence != null &&
                      ctx != null &&
                      !GeminiLiveVoiceSession.isErrorOrSystemDiagnosticText(readySentence)
                  ) {
                    val tts = ensureSpeechController(ctx)
                    if (!streamTtsOpened) {
                      stopFallbackRecognizerOnMain()
                      streamTtsOpened =
                        tts.beginGirlfriendStream(
                          utteranceId = streamUtteranceId,
                          mood = mood,
                          onFinished = onStreamCompleteResumeMic,
                        )
                    }
                    if (streamTtsOpened) {
                      val queued =
                        tts.enqueueGirlfriendStreamSentence(
                          utteranceId = streamUtteranceId,
                          rawSentence = readySentence,
                          mood = mood,
                          isFirstChunk = spokenChunkCount == 0,
                        )
                      if (queued) {
                        spokenChunkCount++
                        _stateFlow.update {
                          it.copy(
                            isGeneratingFallback = false,
                            lastAssistantText = accumulated.toString().trim(),
                          )
                        }
                        updateVoiceBusyAndNotification()
                      }
                    }
                  }
                }
              }
          }
        } catch (ce: CancellationException) {
          throw ce
        } catch (_: Exception) {
          // Fall back gracefully to Astryn's local JARVIS voice response below
        }

        if (!_stateFlow.value.isActive) return@launch

        val finalReply =
          accumulated.toString().trim().takeIf {
            it.isNotBlank() && !GeminiLiveVoiceSession.isErrorOrSystemDiagnosticText(it)
          }
            ?: GeminiLiveVoiceSession.buildOfflineJarvisHindiReply(
              userPrompt = cleanPrompt,
              mood = mood,
            )

        synchronized(fallbackVoiceHistory) {
          fallbackVoiceHistory.add(
            ChatMessage(role = MessageRole.USER, content = cleanPrompt, status = MessageStatus.SUCCESS)
          )
          fallbackVoiceHistory.add(
            ChatMessage(role = MessageRole.MODEL, content = finalReply, status = MessageStatus.SUCCESS)
          )
          while (fallbackVoiceHistory.size > 16) {
            fallbackVoiceHistory.removeAt(0)
          }
        }

        persistVoiceTurnToHistoryIfConfigured(userText = cleanPrompt, assistantText = finalReply)

        _stateFlow.update {
          it.copy(
            isGeneratingFallback = false,
            lastAssistantText = finalReply,
          )
        }
        updateVoiceBusyAndNotification()

        if (streamTtsOpened && ctx != null) {
          val tts = ensureSpeechController(ctx)
          val remainingTail = pendingSpeech.toString().trim()
          if (
            remainingTail.isNotBlank() &&
              !GeminiLiveVoiceSession.isErrorOrSystemDiagnosticText(remainingTail)
          ) {
            val queued =
              tts.enqueueGirlfriendStreamSentence(
                utteranceId = streamUtteranceId,
                rawSentence = remainingTail,
                mood = mood,
                isFirstChunk = spokenChunkCount == 0,
              )
            if (queued) {
              spokenChunkCount++
            }
          }
          if (spokenChunkCount > 0) {
            tts.finishGirlfriendStream(streamUtteranceId, hasSpokenAnyChunk = true)
          } else {
            tts.finishGirlfriendStream(streamUtteranceId, hasSpokenAnyChunk = false)
            speakFallbackResponseAndResumeListening(text = finalReply, mood = mood)
          }
        } else {
          speakFallbackResponseAndResumeListening(text = finalReply, mood = mood)
        }
      }
  }

  private fun speakFallbackResponseAndResumeListening(text: String, mood: LiveGirlfriendMood) {
    val ctx = appContext ?: return
    if (!_stateFlow.value.isActive) return
    stopFallbackRecognizerOnMain()
    val tts = ensureSpeechController(ctx)
    tts.speakAsGirlfriend(
      utteranceId = "jarvis_bg_reply_${System.currentTimeMillis()}",
      rawText = text,
      mood = mood,
      onFinished = {
        val st = _stateFlow.value
        if (st.isActive && st.autoHandsFree && !st.isMuted) {
          scheduleFallbackListeningRestart(delayMs = 150L)
        }
      },
    )
  }

  private fun persistVoiceTurnToHistoryIfConfigured(userText: String, assistantText: String) {
    val ctx = appContext ?: return
    val convId = _stateFlow.value.activeConversationId?.takeIf { it.isNotBlank() } ?: return
    val cleanUser = userText.trim()
    val cleanAssistant = assistantText.trim()
    if (cleanUser.isBlank() || cleanAssistant.isBlank()) return
    scope.launch {
      try {
        val repo = ChatHistoryRepository.getInstance(NovaChatDatabase.getInstance(ctx).chatDao())
        val now = System.currentTimeMillis()
        repo.saveMessage(
          convId,
          ChatMessage(
            role = MessageRole.USER,
            content = cleanUser,
            timestamp = now,
            status = MessageStatus.SUCCESS,
          ),
        )
        repo.saveMessage(
          convId,
          ChatMessage(
            role = MessageRole.MODEL,
            content = cleanAssistant,
            timestamp = now + 1L,
            status = MessageStatus.SUCCESS,
          ),
        )
      } catch (_: Exception) {}
    }
  }

  private fun updateVoiceBusyAndNotification() {
    val st = _stateFlow.value
    AstrynSoundEngine.setVoiceBusy(st.isActive && (st.isEffectiveListening || st.isEffectiveSpeaking))
    syncForegroundServiceNotification()
  }

  private fun syncForegroundServiceNotification() {
    val ctx = appContext ?: return
    val st = _stateFlow.value
    if (!st.isActive) return
    ZoyaForegroundService.startOrUpdate(
      context = ctx,
      mood = st.selectedMood,
      statusText = st.statusBadgeText,
      isMuted = st.isMuted || st.wsSnapshot.isMicMuted,
    )
  }
}
