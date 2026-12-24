package com.bydmate.app.voice

import kotlinx.coroutines.flow.Flow

/** Segment-level ASR for the continuous session. Emits one Utterance per
 *  VAD-detected phrase; SilenceTick lets the session loop track auto-stop. */
sealed interface ContinuousAsrEvent {
    data class Utterance(val text: String) : ContinuousAsrEvent
    object SpeechStart : ContinuousAsrEvent
    data class SilenceTick(val silentMs: Long) : ContinuousAsrEvent
    data class DecodeFailed(val reason: String) : ContinuousAsrEvent
}

interface ContinuousAsr {
    fun isReady(): Boolean
    /** True once everything transcribe() builds before it reads the first frame is built. */
    fun isWarm(): Boolean = isReady()
    /** True when listening must not open before [isWarm] (Android 10 head units): there the
     *  build runs after the start cue and swallows the driver's first words. */
    fun requiresWarmBeforeListening(): Boolean = false
    /** Cold flow: collecting consumes pcm frames (16kHz ShortArray), cancelling stops. */
    fun transcribe(pcm: Flow<ShortArray>): Flow<ContinuousAsrEvent>
    /** Pre-build the recognizer ahead of the first PTT so its cold model load doesn't
     *  delay transcribe(). Default no-op so fakes/tests don't need to implement it. */
    fun warmUp() {}
    /** Release cached native handles (e.g. when switching recognition languages). A handle a
     *  session is using is closed when that session ends. Default no-op. */
    fun release() {}
    /** Frees the recognizer when nothing used it for [idleMs]; the next session loads it again
     *  while it is already listening. Default no-op. */
    fun releaseIfIdle(idleMs: Long) {}
    /** The driver is back (screen on): loads again what [releaseIfIdle] freed, and a recognizer
     *  still loaded counts as just used. Never loads one that was not loaded before. May block
     *  for the load. Default no-op. */
    fun restoreAfterIdle() {}
}
