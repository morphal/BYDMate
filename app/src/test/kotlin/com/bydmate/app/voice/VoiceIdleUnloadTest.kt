package com.bydmate.app.voice

import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class VoiceIdleUnloadTest {

    @Test fun `the timer asks both engines every minute and survives a failure`() = runTest {
        val asr = mockk<ContinuousAsr>(relaxed = true)
        val tts = mockk<TtsEngine>(relaxed = true)
        every { asr.releaseIfIdle(any()) } throws IllegalStateException("boom")
        val timer = launch { runVoiceIdleUnload(asr, tts) }

        advanceTimeBy(2 * 60_000L + 1)
        timer.cancel()

        verify(exactly = 2) { asr.releaseIfIdle(VOICE_IDLE_UNLOAD_MS) }
        verify(exactly = 2) { tts.releaseIfIdle(VOICE_IDLE_UNLOAD_MS) }
        verify(exactly = 0) { asr.warmUp() }
        verify(exactly = 0) { tts.warmUp() }
    }

    @Test fun `a wake restores only what the voice settings use`() {
        val asr = mockk<ContinuousAsr>(relaxed = true)
        val tts = mockk<TtsEngine>(relaxed = true)

        restoreVoiceAfterIdle(asr, tts, voiceEnabled = false, ttsEnabled = true)
        verify(exactly = 0) { asr.restoreAfterIdle() }
        verify(exactly = 0) { tts.restoreAfterIdle() }

        restoreVoiceAfterIdle(asr, tts, voiceEnabled = true, ttsEnabled = false)
        verify(exactly = 1) { asr.restoreAfterIdle() }
        verify(exactly = 0) { tts.restoreAfterIdle() }

        every { tts.restoreAfterIdle() } throws IllegalStateException("boom")
        restoreVoiceAfterIdle(asr, tts, voiceEnabled = true, ttsEnabled = true)
        verify(exactly = 2) { asr.restoreAfterIdle() }
    }
}
