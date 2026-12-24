package com.bydmate.app.voice

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.asFlow
import kotlinx.coroutines.flow.consumeAsFlow
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** Idle unload of the recognizer and the load it costs the next session. */
@RunWith(RobolectricTestRunner::class)
class GigaAmIdleUnloadTest {

    private class Recognizer : RecognizerHandle {
        var closes = 0
        var decodedAfterClose = false
        override fun decode(samples: FloatArray): String {
            if (closes > 0) decodedAfterClose = true
            return "ok"
        }
        override fun close() { closes++ }
    }

    /** One segment at frame [segmentAt]. */
    private class Vad(private val segmentAt: Int = 3) : VadHandle {
        @Volatile var frames = 0
        val beforeSegment = CountDownLatch(segmentAt)
        private var pending = false
        override fun acceptWaveform(samples: FloatArray) {
            frames++
            pending = frames == segmentAt
            beforeSegment.countDown()
        }
        override fun isSpeechDetected() = false
        override fun empty() = !pending
        override fun front() = FloatArray(800)
        override fun pop() { pending = false }
        override fun close() = Unit
    }

    private class ManualExecutor : Executor {
        val pending = mutableListOf<Runnable>()
        override fun execute(command: Runnable) { pending += command }
        fun runAll() = pending.toList().also { pending.clear() }.forEach { it.run() }
    }

    private val inline = Executor { it.run() }
    private var now = 0L
    private val built = mutableListOf<Recognizer>()
    private val manager = mockk<GigaAmModelManager>(relaxed = true).also {
        every { it.isReady() } returns true
        every { it.isVadReady() } returns true
    }

    private fun engine(
        factory: () -> RecognizerHandle = { Recognizer().also { built += it } },
        vad: () -> VadHandle = { Vad() },
        loader: Executor = inline,
        warmVad: Boolean = false,
        guard: AsrLoadGuard? = null,
    ) = GigaAmAsrEngine(
        manager, factory, vad, guard, warmVad,
        prewarmExecutor = inline, integrityExecutor = {}, loadExecutor = loader, clock = { now },
    )

    private fun frames(n: Int = 3) = List(n) { ShortArray(320) }.asFlow()

    private fun CountDownLatch.awaitOrFail() = assertTrue(await(10, TimeUnit.SECONDS))

    @Test fun `frames reach the vad before a slow load returns and the segment is decoded after it`() = runBlocking {
        val release = CountDownLatch(1)
        val vad = Vad(segmentAt = 3)
        val loaded = AtomicBoolean(false)
        val engine = GigaAmAsrEngine(
            manager, { release.await(); loaded.set(true); Recognizer().also { built += it } }, { vad },
            integrityExecutor = {},
        )
        var events = emptyList<ContinuousAsrEvent>()
        val session = launch(Dispatchers.Default) { events = engine.transcribe(frames()).toList() }

        vad.beforeSegment.awaitOrFail()
        assertFalse(loaded.get())
        release.countDown()
        session.join()

        assertEquals(
            listOf("ok"),
            events.filterIsInstance<ContinuousAsrEvent.Utterance>().map { it.text },
        )
        assertEquals(1, built.size)
    }

    @Test fun `a failed load fails the session at the first decode without a second attempt`() {
        var attempts = 0
        val failure = IllegalStateException("broken model")
        val vad = Vad()
        val engine = engine(factory = { attempts++; throw failure }, vad = { vad })

        val thrown = assertThrows(IllegalStateException::class.java) {
            runBlocking { engine.transcribe(frames(5)).toList() }
        }

        assertEquals("broken model", thrown.message)
        assertEquals(3, vad.frames)
        assertEquals(1, attempts)
    }

    @Test fun `a background load starting after the failed decode does not try again`() {
        var attempts = 0
        val loader = ManualExecutor()
        val engine = engine(factory = { attempts++; error("broken model") }, loader = loader)

        assertThrows(IllegalStateException::class.java) { runBlocking { engine.transcribe(frames()).toList() } }
        loader.runAll()

        assertEquals(1, attempts)
    }

    @Test fun `the session after a failed load tries again`() = runBlocking {
        var attempts = 0
        val engine = engine(factory = { if (++attempts == 1) error("once") else Recognizer() })
        runCatching { engine.transcribe(frames()).toList() }

        val events = engine.transcribe(frames()).toList()

        assertEquals(2, attempts)
        assertTrue(events.any { it is ContinuousAsrEvent.Utterance })
    }

    @Test fun `an executor that rejects the load fails the session and leaves the engine unloadable`() = runBlocking {
        val rejected = java.util.concurrent.RejectedExecutionException("no threads")
        val engine = engine(loader = { throw rejected })

        val thrown = assertThrows(java.util.concurrent.RejectedExecutionException::class.java) {
            runBlocking { engine.transcribe(frames()).toList() }
        }
        assertEquals("no threads", thrown.message)

        engine.warmUp()
        now = VOICE_IDLE_UNLOAD_MS
        engine.releaseIfIdle(VOICE_IDLE_UNLOAD_MS)
        assertEquals(1, built.single().closes)
        engine.warmUp()
        engine.release()
        assertEquals(1, built[1].closes)
    }

    @Test fun `cancelling mid-load leaves one cached handle, closed at most once`() = runBlocking {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        var loading: Thread? = null
        val engine = engine(
            factory = { entered.countDown(); release.await(); Recognizer().also { built += it } },
            loader = { task -> loading = Thread(task).also { it.start() } },
        )
        val session = launch(Dispatchers.Default) {
            engine.transcribe(flow<ShortArray> { awaitCancellation() }).collect {}
        }
        entered.awaitOrFail()
        session.cancelAndJoin()
        release.countDown()
        loading!!.join()

        engine.warmUp()
        assertEquals(1, built.size)
        assertEquals(0, built.single().closes)
        engine.release()
        engine.release()
        assertEquals(1, built.single().closes)
    }

    @Test fun `a release during a load closes the handle once it has arrived`() {
        val loader = ManualExecutor()
        val engine = engine(loader = loader)
        runBlocking { engine.transcribe(frames(1)).toList() }

        engine.release()
        assertTrue(built.isEmpty())
        loader.runAll()

        assertEquals(1, built.single().closes)
    }

    @Test fun `unload and release during a session are deferred to its end`() = runBlocking {
        val engine = engine()
        val mic = Channel<ShortArray>(Channel.UNLIMITED)
        val session = launch(Dispatchers.Unconfined) { engine.transcribe(mic.consumeAsFlow()).collect {} }
        now = 2 * VOICE_IDLE_UNLOAD_MS

        engine.releaseIfIdle(VOICE_IDLE_UNLOAD_MS)
        assertEquals(0, built.single().closes)
        engine.release()
        assertEquals(0, built.single().closes)

        mic.close()
        session.join()
        assertEquals(1, built.single().closes)
    }

    @Test fun `a release racing a session start never closes a handle in use`() = runBlocking {
        lateinit var engine: GigaAmAsrEngine
        engine = engine(vad = { engine.release(); Vad() })
        engine.warmUp()

        val events = engine.transcribe(frames()).toList()

        assertTrue(events.any { it is ContinuousAsrEvent.Utterance })
        assertFalse(built.single().decodedAfterClose)
        assertEquals(1, built.single().closes)
    }

    @Test fun `idle time counts from the last session and warmUp re-arms it`() = runBlocking {
        val engine = engine()
        engine.transcribe(frames()).toList()

        now = VOICE_IDLE_UNLOAD_MS - 1
        engine.releaseIfIdle(VOICE_IDLE_UNLOAD_MS)
        assertEquals(0, built[0].closes)
        now = VOICE_IDLE_UNLOAD_MS
        engine.releaseIfIdle(VOICE_IDLE_UNLOAD_MS)
        assertEquals(1, built[0].closes)

        engine.warmUp()
        now += VOICE_IDLE_UNLOAD_MS - 1
        engine.releaseIfIdle(VOICE_IDLE_UNLOAD_MS)
        assertEquals(2, built.size)
        assertEquals(0, built[1].closes)
    }

    @Test fun `idle unload keeps the recognizer on android 10 and never closes the spare vad`() = runBlocking {
        val warm = engine(warmVad = true)
        warm.warmUp()
        now = 2 * VOICE_IDLE_UNLOAD_MS
        warm.releaseIfIdle(VOICE_IDLE_UNLOAD_MS)
        assertEquals(0, built.single().closes)
        assertTrue(warm.isWarm())

        var closedVads = 0
        val cloud = GigaAmAsrEngine(
            manager,
            vadFactory = { object : VadHandle by Vad() { override fun close() { closedVads++ } } },
            warmVad = true,
            integrityExecutor = {},
            cloudDecode = { Result.success("") },
            clock = { now },
        )
        cloud.warmUp()
        now += 2 * VOICE_IDLE_UNLOAD_MS
        cloud.releaseIfIdle(VOICE_IDLE_UNLOAD_MS)
        assertEquals(0, closedVads)
        assertTrue(cloud.isWarm())
    }

    @Test fun `load and unload rounds leave the load guard at zero`() = runBlocking {
        val guard = AsrLoadGuard(ApplicationProvider.getApplicationContext<Context>())
        val engine = engine(guard = guard)

        repeat(5) {
            engine.transcribe(frames()).toList()
            now += VOICE_IDLE_UNLOAD_MS
            engine.releaseIfIdle(VOICE_IDLE_UNLOAD_MS)
        }

        assertEquals(5, built.size)
        assertTrue(built.all { it.closes == 1 })
        assertTrue(guard.storedCounts().values.all { it == 0 })
    }

    @Test fun `the router asks only the engines it has built and keeps the active one`() {
        val engines = mutableMapOf<AsrModelSpec?, ContinuousAsr>()
        var language = VoiceLanguage.RU
        val router = LanguageRoutedAsr({ language }) { spec ->
            engines.getOrPut(spec) { mockk(relaxed = true) }
        }
        router.releaseIfIdle(1L)
        assertTrue(engines.isEmpty())

        router.warmUp()
        val active = engines.values.single()
        language = VoiceLanguage.PL
        router.releaseIfIdle(1L)

        assertSame(active, engines.values.single())
        io.mockk.verify(exactly = 1) { active.releaseIfIdle(1L) }
        io.mockk.verify(exactly = 0) { active.release() }
    }

    @Test fun `a wake loads again only a recognizer the idle unload freed`() {
        val engine = engine()
        engine.restoreAfterIdle()
        assertTrue(built.isEmpty())

        engine.warmUp()
        now = VOICE_IDLE_UNLOAD_MS
        engine.releaseIfIdle(VOICE_IDLE_UNLOAD_MS)
        engine.restoreAfterIdle()
        engine.restoreAfterIdle()
        assertEquals(2, built.size)

        engine.release()
        engine.restoreAfterIdle()
        assertEquals(2, built.size)
    }

    @Test fun `a wake counts as use of a recognizer that is still loaded`() {
        val engine = engine()
        engine.warmUp()
        now = 5 * VOICE_IDLE_UNLOAD_MS // asleep, the idle check did not run
        engine.restoreAfterIdle()
        engine.releaseIfIdle(VOICE_IDLE_UNLOAD_MS)
        assertEquals(0, built.single().closes)
    }

    @Test fun `a failed load after a wake is not repeated on the next one`() {
        var attempts = 0
        val engine = engine(factory = { if (++attempts > 1) error("low memory") else Recognizer() })
        engine.warmUp()
        now = VOICE_IDLE_UNLOAD_MS
        engine.releaseIfIdle(VOICE_IDLE_UNLOAD_MS)

        repeat(3) { engine.restoreAfterIdle() }

        assertEquals(2, attempts)
    }
}
