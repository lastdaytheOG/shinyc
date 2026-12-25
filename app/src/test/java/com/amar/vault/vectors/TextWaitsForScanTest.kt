package com.amar.vault.vectors

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.work.Data
import androidx.work.ExistingWorkPolicy
import androidx.work.ListenableWorker
import androidx.work.OneTimeWorkRequest
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.amar.vault.VaultDatabase
import com.amar.vault.indexing.ScanNow
import com.amar.vault.photos.PhotoSearch
import com.amar.vault.photos.photoSearchOf
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkConstructor
import io.mockk.mockkObject
import io.mockk.mockkStatic
import io.mockk.unmockkAll
import io.mockk.verify
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [32], application = Application::class)
class TextWaitsForScanTest {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val manager = mockk<WorkManager>(relaxed = true)
    private val search = mockk<PhotoSearch>(relaxed = true)
    private val queued = CopyOnWriteArrayList<OneTimeWorkRequest>()
    private val passes = mutableListOf<Pair<Int, Boolean>>()
    private var duringPass: suspend (() -> Boolean) -> Unit = {}

    @Before
    fun setUp() {
        mockkStatic(WorkManager::class)
        every { WorkManager.getInstance(any()) } returns manager
        every { manager.enqueueUniqueWork(any<String>(), any<ExistingWorkPolicy>(), any<OneTimeWorkRequest>()) } answers {
            queued += thirdArg<OneTimeWorkRequest>()
            mockk(relaxed = true)
        }
        mockkStatic("com.amar.vault.photos.PhotoBackfillWorkerKt")
        every { photoSearchOf(any()) } returns search
        every { search.isReady } returns true
        coEvery { search.install() } returns true
        every { search.textModelId } returns null
        mockkObject(VaultDatabase.Companion)
        every { VaultDatabase.get(any()) } returns mockk(relaxed = true)
        mockkObject(DeviceTier)
        every { DeviceTier.tier(any(), any()) } returns SearchTier.FULL
        every { DeviceTier.embedsEveryPiece(any()) } returns true
        coEvery { DeviceTier.measureOnce(any(), any()) } returns 1L
        mockkObject(Pacing)
        every { Pacing.charging(any()) } returns true
        every { Pacing.tooHot(any()) } returns false
        every { Pacing.saver(any()) } returns false
        mockkConstructor(TextVectorIndexer::class)
        coEvery { anyConstructed<TextVectorIndexer>().refreshCoverage() } returns Unit
        coEvery { anyConstructed<TextVectorIndexer>().run(any(), any(), any(), any(), any(), any()) } coAnswers {
            passes += firstArg<Int>() to arg<Boolean>(3)
            duringPass(thirdArg())
            TextVectorIndexer.Pass(embedded = 1, stale = 0, orphans = 0, remaining = 0, ms = 1)
        }
    }

    @After
    fun tearDown() = unmockkAll()

    private fun worker(id: UUID = UUID.randomUUID(), input: Data = Data.EMPTY): TextVectorWorker {
        val params = mockk<WorkerParameters>(relaxed = true)
        every { params.id } returns id
        every { params.inputData } returns input
        return TextVectorWorker(context, params)
    }

    private suspend fun runQueued() {
        val next = queued.removeAt(0)
        worker(next.id, next.workSpec.input).doWork()
    }

    private suspend fun scanning(block: suspend () -> Unit) =
        ScanNow.during(after = { TextVectorWorker.changed(context) }) { block() }

    @Test
    fun picturesReadDuringAScanQueueOneTextPassAndOnlyWhenItEnds() = runBlocking {
        scanning {
            repeat(3000) { TextVectorWorker.changed(context, holdable = true) }
            TextVectorWorker.changed(context)
            assertTrue(queued.isEmpty())
        }
        assertEquals(1, queued.size)
        runQueued()
        assertEquals(listOf(1 to false, 2 to false), passes)
    }

    @Test
    fun aPassThatComesUpDuringAScanLoadsNothingAndIsDoneInFullAfterIt() = runBlocking {
        scanning {
            assertEquals(ListenableWorker.Result.success(), worker().doWork())
            verify(exactly = 0) { photoSearchOf(any()) }
            assertTrue(passes.isEmpty())
        }
        runQueued()
        assertEquals(listOf(1 to true, 2 to false), passes)
        passes.clear()
        TextVectorWorker.changed(context)
        runQueued()
        assertEquals(listOf(1 to false, 2 to false), passes)
    }

    @Test
    fun aRunningPassStopsWhenAScanStartsAndIsTakenUpAgainAfterIt() = runBlocking {
        val finish = CompletableDeferred<Unit>()
        val asked = mutableListOf<Boolean>()
        duringPass = { shouldStop ->
            asked += shouldStop()
            launch(Dispatchers.Default) { scanning { finish.await() } }
            while (!ScanNow.active) delay(1)
            asked += shouldStop()
        }
        worker().doWork()
        assertEquals(listOf(false, true), asked)
        assertEquals(listOf(1 to true), passes)
        assertTrue(queued.isEmpty())
        duringPass = {}
        finish.complete(Unit)
        while (queued.isEmpty()) delay(1)
        assertFalse(ScanNow.active)
        runQueued()
        assertEquals(listOf(1 to true, 1 to true, 2 to false), passes)
    }
}
