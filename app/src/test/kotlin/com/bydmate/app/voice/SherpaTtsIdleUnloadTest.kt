package com.bydmate.app.voice

import android.media.AudioTrack
import io.mockk.every
import io.mockk.mockk
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Idle unload of the offline voice and of the stress dictionary that lives with it. */
class SherpaTtsIdleUnloadTest {

    @get:Rule val tmp = TemporaryFolder()

    private inner class Handle : TtsHandle {
        var released = false
        val spoken = mutableListOf<String>()
        override fun sampleRate() = 22_050
        override fun generate(
            text: String,
            speakerId: Int,
            speed: Float,
            extra: Map<String, String>?,
            callback: TtsSamplesCallback,
        ) {
            check(!released) { "synthesis on a released engine" }
            spoken += text
            now += synthesisMs
            callback.invoke(FloatArray(SAMPLES))
        }
        override fun release() { released = true }
    }

    private var now = 0L
    private var synthesisMs = 0L
    private var voiceId = "alena"
    private val built = mutableListOf<Handle>()
    private val manager = mockk<TtsModelManager>(relaxed = true) { every { isReady(any()) } returns true }
    private val marker by lazy {
        val dict = tmp.newFile("stress.tsv").apply { writeText("малина\t2") }
        RuStressMarker { dict }
    }

    private fun engine(keepLoaded: Boolean = false, beforeLoad: () -> Unit = {}) = SherpaTtsEngine(
        manager,
        selectedVoice = { TtsVoiceCatalog.byId(voiceId) },
        marker = marker,
        keepLoaded = keepLoaded,
        clock = { now },
        ttsFactory = { beforeLoad(); Handle().also { built += it } },
    )

    private val track = mockk<AudioTrack>(relaxed = true) {
        every { sampleRate } returns 22_050
        every { playbackHeadPosition } returns Int.MAX_VALUE
        every { write(any<FloatArray>(), any(), any(), any()) } returns SAMPLES
    }

    /** A track of the engine's rate, so speech reaches the fake engine without a real AudioTrack. */
    private fun SherpaTtsEngine.useFakeTrack() {
        primeAudibleStateForTest(track, speaking = false, pendingTargetFrames = -1)
    }

    /** Used at [usedAt]: still resident one tick before the idle time is up, gone at it. */
    private fun SherpaTtsEngine.assertIdleCountsFrom(usedAt: Long) {
        now = usedAt + VOICE_IDLE_UNLOAD_MS - 1
        unloadAndWait()
        assertFalse(built.last().released)
        now = usedAt + VOICE_IDLE_UNLOAD_MS
        unloadAndWait()
        assertTrue(built.last().released)
    }

    private fun SherpaTtsEngine.warmAndWait() {
        warmUp()
        awaitWorkerForTest()
    }

    private fun SherpaTtsEngine.unloadAndWait() {
        releaseIfIdle(VOICE_IDLE_UNLOAD_MS)
        awaitWorkerForTest()
    }

    @Test fun `an idle engine is unloaded without touching speech state and warmUp brings it back`() {
        val engine = engine()
        engine.warmAndWait()
        engine.primePcmCacheForTest("k", floatArrayOf(1f))
        val generation = engine.generationForTest()

        now = VOICE_IDLE_UNLOAD_MS - 1
        engine.unloadAndWait()
        assertFalse(built.single().released)
        now = VOICE_IDLE_UNLOAD_MS
        engine.unloadAndWait()

        assertTrue(built.single().released)
        assertEquals(generation, engine.generationForTest())
        assertEquals(1, engine.pcmCacheSizeForTest())
        engine.warmAndWait()
        assertEquals(2, built.size)
        assertFalse(built[1].released)
    }

    @Test fun `a job queued before the unload counts as use`() {
        val gate = CountDownLatch(1)
        val engine = engine(beforeLoad = { gate.await(10, TimeUnit.SECONDS) })
        engine.warmUp()
        now = 2 * VOICE_IDLE_UNLOAD_MS
        engine.releaseIfIdle(VOICE_IDLE_UNLOAD_MS) // queued behind the load still in progress
        gate.countDown()
        engine.awaitWorkerForTest()

        assertFalse(built.single().released)
    }

    @Test fun `the stress dictionary lives with an alena engine only`() {
        val engine = engine()
        assertFalse(marker.isLoaded())
        engine.warmAndWait()
        assertTrue(marker.isLoaded())

        now = VOICE_IDLE_UNLOAD_MS
        engine.unloadAndWait()
        assertFalse(marker.isLoaded())

        engine.warmAndWait()
        assertTrue(marker.isLoaded())
        voiceId = "dmitri"
        engine.reload()
        engine.warmAndWait()
        assertFalse(marker.isLoaded())
    }

    @Test fun `android 10 head units keep the engine and its dictionary`() {
        val engine = engine(keepLoaded = true)
        engine.warmAndWait()
        now = 2 * VOICE_IDLE_UNLOAD_MS
        engine.unloadAndWait()
        engine.warmAndWait()

        assertFalse(built.single().released)
        assertTrue(marker.isLoaded())
    }

    @Test fun `idle time counts from the end of a spoken phrase`() {
        voiceId = "dmitri"
        val engine = engine()
        engine.useFakeTrack()
        engine.warmAndWait()
        now = VOICE_IDLE_UNLOAD_MS / 2
        synthesisMs = 5_000L

        assertTrue(engine.speak("one"))
        engine.awaitWorkerForTest()

        assertEquals(listOf("one"), built.single().spoken)
        engine.assertIdleCountsFrom(VOICE_IDLE_UNLOAD_MS / 2 + 5_000L)
    }

    @Test fun `idle time counts from the end of a queued sentence`() {
        voiceId = "dmitri"
        val engine = engine()
        engine.useFakeTrack()
        engine.warmAndWait()
        now = VOICE_IDLE_UNLOAD_MS / 2
        synthesisMs = 5_000L

        assertTrue(engine.startQueue()!!.enqueue("one"))
        engine.awaitWorkerForTest()

        assertEquals(listOf("one"), built.single().spoken)
        engine.assertIdleCountsFrom(VOICE_IDLE_UNLOAD_MS / 2 + 5_000L)
    }

    @Test fun `an unload between two queued sentences does not break the second`() {
        voiceId = "dmitri"
        val engine = engine()
        engine.useFakeTrack()
        val queue = engine.startQueue()!!

        // Back to back: the first sentence counts as use.
        queue.enqueue("one")
        engine.releaseIfIdle(VOICE_IDLE_UNLOAD_MS)
        queue.enqueue("two")
        engine.awaitWorkerForTest()
        assertEquals(listOf("one", "two"), built.single().spoken)

        // After a gap longer than the idle time the engine goes and the next sentence reloads it.
        now = VOICE_IDLE_UNLOAD_MS
        engine.releaseIfIdle(VOICE_IDLE_UNLOAD_MS)
        queue.enqueue("three")
        engine.awaitWorkerForTest()
        assertTrue(built[0].released)
        assertEquals(listOf("three"), built[1].spoken)
    }

    @Test fun `a cached phrase plays while the engine is unloaded and does not load it`() {
        val engine = engine() // alena: the key must not depend on the unloaded stress dictionary
        engine.useFakeTrack()
        engine.speak("малина")
        engine.awaitWorkerForTest()
        now = VOICE_IDLE_UNLOAD_MS
        engine.unloadAndWait()
        assertTrue(built.single().released)

        assertTrue(engine.speak("малина"))
        engine.awaitWorkerForTest()
        assertEquals(1, built.size)
        io.mockk.verify(exactly = 2) { track.write(any<FloatArray>(), any(), any(), any()) }

        engine.speak("груша")
        engine.awaitWorkerForTest()
        assertEquals(listOf("груша"), built[1].spoken)
    }

    @Test fun `an updated voice does not replay phrases of the old model`() {
        voiceId = "dmitri"
        val model = tmp.newFile("model.onnx").apply { setLastModified(1_000_000L) }
        every { manager.onnxFile(any()) } returns model
        val engine = engine()
        engine.useFakeTrack()
        engine.speak("one")
        engine.awaitWorkerForTest()
        now = VOICE_IDLE_UNLOAD_MS
        engine.unloadAndWait()

        model.setLastModified(2_000_000L)
        engine.warmAndWait()
        engine.speak("one")
        engine.awaitWorkerForTest()

        assertEquals(listOf("one"), built[1].spoken)
    }

    @Test fun `a phrase spoken without its stress dictionary is not cached`() {
        val engine = SherpaTtsEngine(
            manager, selectedVoice = { TtsVoiceCatalog.byId("alena") }, marker = RuStressMarker { null },
            clock = { now }, ttsFactory = { Handle().also { built += it } },
        )
        engine.useFakeTrack()
        engine.speak("малина")
        engine.awaitWorkerForTest()

        assertEquals(listOf("малина"), built.single().spoken)
        assertEquals(0, engine.pcmCacheSizeForTest())
    }

    @Test fun `a wake brings back only an engine the idle unload freed`() {
        val engine = engine()
        engine.restoreAndWait()
        assertTrue(built.isEmpty())

        engine.warmAndWait()
        now = VOICE_IDLE_UNLOAD_MS
        engine.unloadAndWait()
        engine.restoreAndWait()
        assertEquals(2, built.size)
        engine.restoreAndWait()
        assertEquals(2, built.size)

        now += VOICE_IDLE_UNLOAD_MS
        engine.unloadAndWait()
        engine.reload()
        engine.restoreAndWait()
        assertEquals(2, built.size)
    }

    @Test fun `a wake counts as use of an engine that is still loaded`() {
        val engine = engine()
        engine.warmAndWait()
        now = 5 * VOICE_IDLE_UNLOAD_MS // asleep, the idle check did not run
        engine.restoreAndWait()

        engine.assertIdleCountsFrom(5 * VOICE_IDLE_UNLOAD_MS)
    }

    private fun SherpaTtsEngine.restoreAndWait() {
        restoreAfterIdle()
        awaitWorkerForTest() // the restore job
        awaitWorkerForTest() // the load it queued
    }

    private companion object {
        const val SAMPLES = 100
    }
}
