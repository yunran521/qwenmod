package me.rerere.rikkahub.ui.pages.chat

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.util.Log
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import me.rerere.ai.ui.UIMessagePart
import me.rerere.asr.ASRController
import me.rerere.asr.ASRProviderSetting
import me.rerere.asr.providers.AndroidOnDeviceASRController
import me.rerere.asr.providers.DashScopeASRController
import me.rerere.asr.providers.DeepSeekASRController
import me.rerere.asr.providers.MiMoASRController
import me.rerere.asr.providers.OpenAIRealtimeASRController
import me.rerere.asr.providers.SenseVoiceASRController
import me.rerere.asr.providers.SenseVoiceModelManager
import me.rerere.asr.providers.StepASRController
import me.rerere.asr.providers.TinyAsrASRController
import me.rerere.asr.providers.TinyAsrModelManager
import me.rerere.asr.providers.VolcengineASRController
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.getSelectedASRProvider
import me.rerere.rikkahub.data.datastore.getSelectedTTSProvider
import me.rerere.rikkahub.ui.components.ui.permission.PermissionManager
import me.rerere.rikkahub.ui.components.ui.permission.PermissionRecordAudio
import me.rerere.rikkahub.ui.components.ui.permission.rememberPermissionState
import me.rerere.rikkahub.ui.context.LocalASRState
import me.rerere.rikkahub.ui.context.LocalTTSState
import me.rerere.rikkahub.ui.context.LocalToaster
import me.rerere.rikkahub.utils.extractQuotedContentAsText
import me.rerere.rikkahub.utils.removeBracketedContent
import me.rerere.rikkahub.utils.stripMarkdown
import okhttp3.OkHttpClient
import org.koin.compose.koinInject

/** Lives above adaptive drawer branches, so resizing does not recreate the voice session. */
@Composable
fun rememberVoiceModeStarter(vm: ChatVM, settings: Settings): () -> Unit {
    val context = LocalContext.current.applicationContext
    val client = koinInject<OkHttpClient>()
    val asr = LocalASRState.current
    val tts = LocalTTSState.current
    val toaster = LocalToaster.current
    val permission = rememberPermissionState(PermissionRecordAudio)
    PermissionManager(permission)
    val voice = vm.voiceSession
    val state by voice.state.collectAsStateWithLifecycle()
    val provider = settings.getSelectedASRProvider()
    val lifecycleOwner = LocalLifecycleOwner.current

    DisposableEffect(voice, lifecycleOwner, provider, settings.getSelectedTTSProvider()) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP) voice.stop()
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            voice.stop()
        }
    }

    val start: () -> Unit = {
        val blocked = when {
            provider == null -> context.getString(R.string.chat_page_voice_configure_asr)
            !provider.supportsServerVadVoiceMode -> context.getString(R.string.chat_page_voice_unsupported_asr)
            vm.currentChatModel.value == null -> context.getString(R.string.chat_page_voice_select_model)
            asr.state.value.isRecording -> context.getString(R.string.chat_page_voice_finish_dictation)
            vm.messageQueue.value.paused && vm.messageQueue.value.messages.isNotEmpty() ->
                context.getString(R.string.chat_page_voice_resume_queue)
            vm.conversation.value.currentMessages.any { message ->
                message.parts.any { it is UIMessagePart.Tool && it.isPending }
            } -> context.getString(R.string.chat_page_voice_pending_tools)
            else -> null
        }
        when {
            blocked != null -> toaster.show(message = blocked)
            !permission.allRequiredPermissionsGranted -> permission.requestPermissions()
            else -> voice.start(
                createAsr = { createVoiceAsr(context, client, checkNotNull(provider)) },
                speak = if (tts.isAvailable.value) {
                    { reply ->
                        var text = reply
                        if (settings.displaySetting.ttsOnlyReadQuoted) {
                            text = text.extractQuotedContentAsText() ?: text
                        }
                        if (settings.displaySetting.ttsOnlyReadOutsideBrackets) {
                            text = text.removeBracketedContent() ?: text
                        }
                        // tts.speak() strips markdown itself; stripping twice would turn decoded
                        // entities like &lt;tag&gt; into real tags and drop them.
                        if (text.stripMarkdown().isNotBlank()) {
                            tts.speak(text)
                            // playbackState.Ended is also emitted between chunks. isSpeaking
                            // remains true until the entire synthesis/playback queue finishes.
                            combine(tts.isSpeaking, tts.error) { speaking, error ->
                                check(error == null) { error.orEmpty() }
                                !speaking
                            }.first { it }
                        }
                    }
                } else {
                    null
                },
                stopSpeaking = tts::stop,
                listenWhileReplying = settings.displaySetting.voiceModeListenWhileReplying,
            )
        }
    }

    if (state.isActive) {
        val view = LocalView.current
        DisposableEffect(view) {
            val previous = view.keepScreenOn
            view.keepScreenOn = true
            onDispose { view.keepScreenOn = previous }
        }
    }
    return start
}

internal fun createVoiceAsr(
    context: Context,
    client: OkHttpClient,
    provider: ASRProviderSetting,
    assistantSession: Boolean = false,
    requestAudioFocus: Boolean = true,
    audioSource: Int = android.media.MediaRecorder.AudioSource.VOICE_COMMUNICATION,
): ASRController {
    check(assistantSession || provider.supportsServerVadVoiceMode) {
        context.getString(R.string.chat_page_voice_no_endpointing)
    }
    val delegate = when (provider) {
        is ASRProviderSetting.SenseVoice -> {
            // Fail before acquiring focus: the assistant maps recorder errors to generic strings.
            val missing = context.getString(R.string.setting_asr_sense_missing)
            check(SenseVoiceModelManager.isDownloaded(context)) { missing }
            SenseVoiceASRController(context, provider, singleTurn = true, missingMessage = missing)
        }
        is ASRProviderSetting.TinyAsr -> {
            val missing = context.getString(R.string.setting_asr_tiny_missing)
            check(TinyAsrModelManager.isDownloaded(context, provider.language)) { missing }
            TinyAsrASRController(context, provider, singleTurn = true, missingMessage = missing)
        }
        is ASRProviderSetting.AndroidOnDevice -> AndroidOnDeviceASRController(context, provider, singleTurn = true)
        is ASRProviderSetting.OpenAIRealtime -> {
            check(provider.apiKey.isNotBlank()) { context.getString(R.string.chat_page_voice_configure_key) }
            OpenAIRealtimeASRController(context, client, provider, audioSource)
        }
        is ASRProviderSetting.DashScope -> {
            check(provider.apiKey.isNotBlank()) { context.getString(R.string.chat_page_voice_configure_key) }
            DashScopeASRController(context, client, provider, audioSource)
        }
        is ASRProviderSetting.Volcengine -> {
            check(provider.apiKey.isNotBlank()) { context.getString(R.string.chat_page_voice_configure_key) }
            VolcengineASRController(context, client, provider, audioSource)
        }
        is ASRProviderSetting.MiMo -> {
            check(provider.apiKey.isNotBlank()) { context.getString(R.string.chat_page_voice_configure_key) }
            MiMoASRController(context, client, provider, audioSource)
        }
        is ASRProviderSetting.Step -> {
            check(provider.apiKey.isNotBlank()) { context.getString(R.string.chat_page_voice_configure_key) }
            StepASRController(context, client, provider, audioSource)
        }
        is ASRProviderSetting.DeepSeek -> {
            check(provider.apiKey.isNotBlank()) { context.getString(R.string.chat_page_voice_configure_key) }
            DeepSeekASRController(context, client, provider, audioSource)
        }
    }
    val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    val focus = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE)
        .setAudioAttributes(
            AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build()
        )
        .build()
    return object : ASRController by delegate {
        override fun start(onTranscriptChange: (String) -> Unit) {
            if (requestAudioFocus && audioManager.requestAudioFocus(focus) != AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
                check(assistantSession) { "Unable to acquire audio focus for the microphone. Try again later." }
                // Android 15 may reject focus before the assistant window becomes foreground.
                Log.w("AssistantVoice", "Audio focus denied at wake; continuing with permission-checked capture")
            }
            delegate.start(onTranscriptChange)
        }

        override fun dispose() {
            try {
                delegate.dispose()
            } finally {
                if (requestAudioFocus) audioManager.abandonAudioFocusRequest(focus)
            }
        }
    }
}
