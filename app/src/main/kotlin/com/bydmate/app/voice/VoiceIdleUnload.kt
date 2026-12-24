package com.bydmate.app.voice

import android.util.Log
import kotlinx.coroutines.delay

/** No voice use for this long frees the native recognizer and synthesis engine (several hundred
 *  MB of the app's memory); the next push-to-talk loads them again. */
internal const val VOICE_IDLE_UNLOAD_MS = 10 * 60_000L

private const val VOICE_IDLE_CHECK_MS = 60_000L

/** Asks both engines once a minute until cancelled. Each decides for itself and neither call
 *  loads anything; a failure of one leaves the other and the next round alone. */
internal suspend fun runVoiceIdleUnload(asr: ContinuousAsr, tts: TtsEngine) {
    while (true) {
        delay(VOICE_IDLE_CHECK_MS)
        runCatching { asr.releaseIfIdle(VOICE_IDLE_UNLOAD_MS) }
            .onFailure { Log.w("VoiceIdleUnload", "asr unload failed", it) }
        runCatching { tts.releaseIfIdle(VOICE_IDLE_UNLOAD_MS) }
            .onFailure { Log.w("VoiceIdleUnload", "tts unload failed", it) }
    }
}
