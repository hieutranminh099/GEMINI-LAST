package com.gemini.ocr.video

import android.app.ActivityManager
import android.content.Context
import android.util.AtomicFile
import androidx.test.core.app.ApplicationProvider
import com.gemini.ocr.SessionState
import com.gemini.ocr.batch.BatchDelivery
import com.gemini.ocr.batch.BatchItem
import com.gemini.ocr.batch.BatchJobs
import com.gemini.ocr.batch.BatchKind
import com.gemini.ocr.batch.BatchProject
import com.gemini.ocr.batch.BatchStore
import com.gemini.ocr.network.StandaloneTranslator
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File
import java.util.Collections
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/** Synthetic OCR observations, real worker/store checkpoints, and no Gemini or ML Kit calls. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class VideoOfflineOcrOverlapTest {
    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private val store get() = VideoStore(context)
    private val batches get() = BatchStore(context)

    @Test fun checkpointsClosedStableCuesBeforeEosWhileOcrContinues() = runBlocking {
        val p = project()
        val batch = batch(p)
        val nmtEntered = CompletableDeferred<Unit>()
        val releaseFirstNmt = CompletableDeferred<Unit>()
        val ocrContinued = AtomicBoolean(false)
        val eos = AtomicBoolean(false)
        val activeNmt = AtomicInteger()
        val maximumNmt = AtomicInteger()
        val calls = Collections.synchronizedList(mutableListOf<Pair<String, Boolean>>())
        withFakeNmt({ source ->
            val active = activeNmt.incrementAndGet()
            maximumNmt.accumulateAndGet(active, ::maxOf)
            try {
                calls += source to eos.get()
                if (source == FIRST) {
                    val saved = store.load(p.id)
                    check(saved.scanMs in 1 until p.durationMs && saved.cues.any { it.source == FIRST })
                    check(saved.cues.none { it.source == OPEN })
                    check(saved.carry.optJSONObject("draftRun") != null)
                    nmtEntered.complete(Unit)
                    releaseFirstNmt.await()
                }
                translated(source)
            } finally { activeNmt.decrementAndGet() }
        }) {
            VideoDecoder.overrideDraftScanForTest = { saved, gate, checkpoint ->
                check(saved.id == p.id)
                val timeline = populatedTimeline()
                checkpoint(1_801L, timeline.cues.toList(), timeline.snapshot())
                withTimeout(5_000) { nmtEntered.await() }
                // OCR can advance its own durable checkpoint while the first NMT is deliberately blocked.
                gate()
                checkpoint(2_001L, timeline.cues.toList(), timeline.snapshot())
                ocrContinued.set(activeNmt.get() == 1)
                releaseFirstNmt.complete(Unit)
                durablePrefix(p, timeline, checkpoint, setOf(FIRST, SECOND))
                val intermediate = store.load(p.id)
                check(!VideoStageProgress.translationComplete(intermediate))
                check(!store.exportFile(p.id, "srt").exists())
                check(calls.map { it.first } == listOf(FIRST, SECOND))
                eos.set(true)
                timeline.finishAtValidatedEnd(p.durationMs, 1_600L).also { rows ->
                    checkpoint(p.durationMs, rows, timeline.snapshot())
                }
            }
            runBatch(batch)
        }
        val finished = store.load(p.id)
        assertTrue(ocrContinued.get())
        assertEquals(1, maximumNmt.get())
        assertEquals(listOf(FIRST to false, SECOND to false, UNSTABLE to true, OPEN to true), calls)
        assertEquals("REVIEW", batches.load(batch.id).state)
        assertEquals(listOf(FIRST, SECOND, UNSTABLE, OPEN), finished.cues.map { it.source })
        assertEquals(listOf(FIRST, SECOND, UNSTABLE, OPEN).map(::translated), finished.cues.map { it.translation })
        assertTrue(finished.cues.single { it.source == UNSTABLE }.qualityFlags.contains("OCR_UNSTABLE_SINGLE_FRAME"))
        assertEquals(listOf(100L to 500L, 550L to 900L, 1_000L to 1_100L, 1_200L to p.durationMs),
            finished.cues.map { it.startMs to it.endMs })
        assertEquals(VideoTimeline.srt(finished.cues), store.exportFile(p.id, "srt").readText())
        assertEquals(0, finished.cloudCalls)
        println("Offline overlap fixture: 2 of 4 translations committed before OCR EOS; maximum 1 NMT request in flight; no cloud requests")
    }

    @Test fun sameTimelineFinishesSequentiallyWhenResourcesRestrictOverlap() = runBlocking {
        val p = project()
        val batch = batch(p)
        val eos = AtomicBoolean(false)
        val calls = Collections.synchronizedList(mutableListOf<Pair<String, Boolean>>())
        withFakeNmt({ source -> calls += source to eos.get(); translated(source) }, resourcesPermitOverlap = false) {
            VideoDecoder.overrideDraftScanForTest = { _, gate, checkpoint ->
                val timeline = populatedTimeline()
                checkpoint(1_801L, timeline.cues.toList(), timeline.snapshot())
                gate()
                checkpoint(2_001L, timeline.cues.toList(), timeline.snapshot())
                check(store.load(p.id).cues.none { it.translation.isNotBlank() })
                eos.set(true)
                timeline.finishAtValidatedEnd(p.durationMs, 1_600L).also { rows ->
                    checkpoint(p.durationMs, rows, timeline.snapshot())
                }
            }
            runBatch(batch)
        }
        val finished = store.load(p.id)
        assertEquals("REVIEW", batches.load(batch.id).state)
        assertEquals(listOf(FIRST, SECOND, UNSTABLE, OPEN).map { it to true }, calls)
        assertEquals(listOf(FIRST, SECOND, UNSTABLE, OPEN).map(::translated), finished.cues.map { it.translation })
        assertEquals(0, finished.cloudCalls)
        println("Offline sequential fixture: 0 of 4 translations committed before OCR EOS; 4 NMT requests; no cloud requests")
    }

    @Test fun emptyEarlyReplyIsSavedAndTheFollowingCueTranslatesBeforeEos() = runBlocking {
        val p = project()
        val batch = batch(p)
        val calls = Collections.synchronizedList(mutableListOf<String>())
        withFakeNmt({ text -> calls += text; if (text == FIRST) "" else translated(text) }) {
            VideoDecoder.overrideDraftScanForTest = { _, _, checkpoint ->
                val timeline = populatedTimeline()
                checkpoint(1_801L, timeline.cues.toList(), timeline.snapshot())
                durablePrefix(p, timeline, checkpoint, setOf(SECOND))
                val inFlight = store.load(p.id)
                assertTrue(inFlight.scanMs < p.durationMs)
                assertEquals("", inFlight.cues.first().translation)
                assertTrue(OFFLINE_EMPTY_TRANSLATION in inFlight.cues.first().qualityFlags)
                assertEquals(listOf(FIRST, SECOND), calls.toList())
                timeline.finishAtValidatedEnd(p.durationMs, 1_600L).also {
                    checkpoint(p.durationMs, it, timeline.snapshot())
                }
            }
            runBatch(batch)
        }
        val saved = store.load(p.id)
        assertEquals(listOf(FIRST, SECOND, FIRST, UNSTABLE, OPEN), calls)
        assertEquals(3, VideoStageProgress.translatedCueCount(saved))
        assertEquals(OFFLINE_EMPTY_TRANSLATION, saved.pipeline.task(BatchPipelineStage.TRANSLATE).errorCode)
        assertFalse(store.exportFile(p.id, "srt").exists())
        println("Offline overlap: empty reply saved for the first cue and the second translation committed before OCR EOS")
    }

    @Test fun redeliveryUsesDurableDraftsAndOmitsApprovedCues() = runBlocking {
        val approved = VideoCue("approved", 0, 90, "已经审核", "Tôi đã duyệt", approved = true,
            origin = "OCR", model = "user-edited", rawZh = "已经审核", correctedZh = "已经审核",
            qualityFlags = listOf("SHORT_SUBTITLE", "ASR_UNAVAILABLE"))
        val p = project(listOf(approved))
        val batch = batch(p)
        val calls = Collections.synchronizedList(mutableListOf<String>())
        withFakeNmt({ source -> calls += source; translated(source) }) {
            VideoDecoder.overrideDraftScanForTest = { saved, _, checkpoint ->
                check(saved.cues.single() == approved)
                val timeline = populatedTimeline(saved.cues)
                checkpoint(1_801L, timeline.cues.toList(), timeline.snapshot())
                durablePrefix(p, timeline, checkpoint, setOf(FIRST, SECOND))
                throw CancellationException("Simulated interruption after the checkpoint reached disk")
            }
            runBatch(batch)
            val interrupted = store.load(p.id)
            assertEquals("PAUSED", batches.load(batch.id).state)
            assertTrue(interrupted.scanMs in 1 until p.durationMs)
            assertEquals(approved, interrupted.cues.first())
            assertEquals(listOf(FIRST, SECOND), calls)
            val accepted = interrupted.cues.filter { it.source in setOf(FIRST, SECOND) }
            assertTrue(accepted.all { it.translation == translated(it.source) })

            // Model process death between writing replacement bytes and committing the AtomicFile.
            val pendingWrite = AtomicFile(File(store.folder(p.id), "project.json"))
            pendingWrite.startWrite().use { stream ->
                stream.write("{\"cues\":[".toByteArray(Charsets.UTF_8))
                stream.fd.sync()
            }
            val reopened = VideoStore(context).load(p.id)
            assertEquals(interrupted.scanMs, reopened.scanMs)
            assertEquals(interrupted.carry.toString(), reopened.carry.toString())
            assertEquals(interrupted.cues, reopened.cues)

            // New worker instances load the durable redelivery marker, with no in-memory OCR or NMT state.
            batches.save(batches.load(batch.id).copy(state = "RUNNING"))
            VideoDecoder.overrideDraftScanForTest = { saved, _, checkpoint ->
                check(saved.scanMs == interrupted.scanMs)
                check(saved.cues == interrupted.cues)
                val timeline = VideoDraftTimeline(saved.cues, saved.carry)
                timeline.finishAtValidatedEnd(p.durationMs, 1_600L).also { rows ->
                    checkpoint(p.durationMs, rows, timeline.snapshot())
                }
            }
            runBatch(batch, manualStart = false)
        }
        val finished = store.load(p.id)
        assertEquals("REVIEW", batches.load(batch.id).state)
        assertEquals(listOf(FIRST, SECOND, UNSTABLE, OPEN), calls)
        assertEquals(approved, finished.cues.first())
        assertEquals(5, VideoStageProgress.translatedCueCount(finished))
        assertEquals(0, finished.cloudCalls)
        assertTrue(store.exportFile(p.id, "srt").readText().contains(approved.translation))
        println("Offline redelivery fixture: interrupted AtomicFile write preserved 2 NMT drafts plus 1 approved cue; only 2 remaining cues translated")
    }

    @Test fun explicitPauseThenManualStartResumesOnlyUntranslatedCues() = runBlocking {
        val p = project()
        val batch = batch(p)
        val readyToPause = CompletableDeferred<Unit>()
        val calls = Collections.synchronizedList(mutableListOf<String>())
        withFakeNmt({ source -> calls += source; translated(source) }) {
            VideoDecoder.overrideDraftScanForTest = { _, _, checkpoint ->
                val timeline = populatedTimeline()
                checkpoint(1_801L, timeline.cues.toList(), timeline.snapshot())
                durablePrefix(p, timeline, checkpoint, setOf(FIRST, SECOND))
                readyToPause.complete(Unit)
                awaitCancellation()
            }
            runBatch(batch) { jobs ->
                withTimeout(8_000) { readyToPause.await() }
                jobs.pause()
            }
            val paused = store.load(p.id)
            assertEquals("PAUSED", batches.load(batch.id).state)
            assertEquals("PAUSED", paused.pipeline.task(BatchPipelineStage.EXTRACT).status)
            assertEquals(listOf(FIRST, SECOND), calls)
            assertEquals(2, VideoStageProgress.translatedCueCount(paused))
            VideoDecoder.overrideDraftScanForTest = { saved, _, checkpoint ->
                check(paused.scanMs == saved.scanMs && paused.cues == saved.cues)
                val timeline = VideoDraftTimeline(saved.cues, saved.carry)
                timeline.finishAtValidatedEnd(p.durationMs, 1_600L).also { rows ->
                    checkpoint(p.durationMs, rows, timeline.snapshot())
                }
            }
            runBatch(batch)
        }
        val finished = store.load(p.id)
        assertEquals("REVIEW", batches.load(batch.id).state)
        assertEquals(listOf(FIRST, SECOND, UNSTABLE, OPEN), calls)
        assertEquals(4, VideoStageProgress.translatedCueCount(finished))
        assertEquals(0, finished.cloudCalls)
        println("Offline pause fixture: 2 drafts kept on explicit Pause; manual Start translated only 2 remaining cues")
    }

    @Test fun ocrCheckpointsAccumulateBeyondOneNmtGroupWithoutDroppingIds() = runBlocking {
        val p = store.save(project().copy(durationMs = 20_000L))
        val batch = batch(p)
        val rows = List(37) { index ->
            val start = index * 500L + 20L
            val text = "这是第${index + 1}行字幕"
            VideoCue("stable-${index + 1}", start, start + 400L, text, origin = "OCR",
                rawZh = text, correctedZh = text, ocrConfidence = .96f)
        }
        val sourceIds = rows.associate { it.source to it.id }
        val firstNmt = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val requestedIds = Collections.synchronizedList(mutableListOf<String>())
        val advanced = AtomicInteger()
        val active = AtomicInteger()
        val peak = AtomicInteger()
        fun draft(source: String) = "Bản dịch ${sourceIds.getValue(source).substringAfterLast('-')}."
        withFakeNmt({ source ->
            peak.accumulateAndGet(active.incrementAndGet(), ::maxOf)
            try {
                val id = sourceIds.getValue(source)
                requestedIds += id
                if (id == rows.first().id) {
                    firstNmt.complete(Unit)
                    release.await()
                }
                draft(source)
            } finally { active.decrementAndGet() }
        }) {
            VideoDecoder.overrideDraftScanForTest = { _, gate, checkpoint ->
                var snapshot = VideoDraftTimeline()
                suspend fun save(count: Int) {
                    gate()
                    val next = rows.take(count)
                    val ms = next.last().endMs + 1L
                    snapshot = VideoDraftTimeline(next).apply { add(ms - 1L, "") }
                    checkpoint(ms, snapshot.cues.toList(), snapshot.snapshot())
                }
                save(12)
                withTimeout(5_000) { firstNmt.await() }
                for (count in listOf(20, 29, rows.size)) {
                    save(count)
                    val saved = store.load(p.id)
                    check(saved.cues.map { it.id } == rows.take(count).map { it.id })
                    check(saved.cues.none { it.translation.isNotBlank() })
                    check(active.get() == 1 && requestedIds == listOf(rows.first().id))
                    advanced.incrementAndGet()
                }
                release.complete(Unit)
                durablePrefix(p, snapshot, checkpoint, sourceIds.keys,
                    firstCheckpointMs = rows.last().endMs + 2L, translation = ::draft)
                snapshot.finishAtValidatedEnd(p.durationMs, rows.last().endMs).also { finalRows ->
                    checkpoint(p.durationMs, finalRows, snapshot.snapshot())
                }
            }
            runBatch(batch)
        }
        val finished = store.load(p.id)
        assertEquals("REVIEW", batches.load(batch.id).state)
        assertEquals(3, advanced.get())
        assertEquals(1, peak.get())
        assertEquals(rows.map { it.id }, requestedIds)
        assertEquals(rows.map { it.id }, finished.cues.map { it.id })
        assertEquals(rows.map { draft(it.source) }, finished.cues.map { it.translation })
        assertEquals(0, finished.cloudCalls)
        println("Offline backlog fixture: 3 OCR checkpoints while NMT was blocked; 37 IDs translated exactly once; maximum 1 NMT request in flight")
    }

    @Test fun finalSourceChangeInvalidatesAnEarlyDraftBeforeExport() = runBlocking {
        val p = project()
        val batch = batch(p)
        val calls = Collections.synchronizedList(mutableListOf<String>())
        withFakeNmt({ source -> calls += source; translated(source) }) {
            VideoDecoder.overrideDraftScanForTest = { _, _, checkpoint ->
                val timeline = populatedTimeline()
                checkpoint(1_801L, timeline.cues.toList(), timeline.snapshot())
                durablePrefix(p, timeline, checkpoint, setOf(FIRST, SECOND))
                val final = timeline.finishAtValidatedEnd(p.durationMs, 1_600L).map { cue ->
                    if (cue.source == FIRST) cue.copy(source = CORRECTED, rawZh = CORRECTED, correctedZh = CORRECTED)
                    else cue
                }
                checkpoint(p.durationMs, final, timeline.snapshot())
                final
            }
            runBatch(batch)
        }
        val finished = store.load(p.id)
        assertEquals("REVIEW", batches.load(batch.id).state)
        assertEquals(1, calls.count { it == FIRST })
        assertEquals(1, calls.count { it == CORRECTED })
        assertEquals(1, calls.count { it == SECOND })
        assertEquals(CORRECTED, finished.cues.first().source)
        assertEquals(translated(CORRECTED), finished.cues.first().translation)
        assertFalse(store.exportFile(p.id, "srt").readText().contains(translated(FIRST)))
        assertEquals(0, finished.cloudCalls)
    }

    @Test fun cleanEditsSplitsAndMergesOnlyRetranslateChangedCues() = runBlocking {
        val approved = VideoCue("approved", 0, 90, "已经审核", "Tôi đã duyệt", approved = true,
            origin = "OCR", model = "user-edited", rawZh = "已经审核", correctedZh = "已经审核",
            qualityFlags = listOf("SHORT_SUBTITLE", "ASR_UNAVAILABLE"))
        val p = project(listOf(approved))
        val batch = batch(p)
        fun cue(id: String, start: Long, end: Long, text: String) = VideoCue(id, start, end, text,
            origin = "OCR", rawZh = text, correctedZh = text, ocrConfidence = .96f)
        val edit = cue("edit", 100, 500, "现在是三个人")
        val split = cue("split", 520, 1_120, "先进去再坐下")
        val mergeFirst = cue("merge-first", 1_130, 1_530, "我已经到了")
        val mergeSecond = cue("merge-second", 1_540, 1_940, "在门口等你")
        val keep = cue("keep", 1_950, 2_350, "明天见")
        val extracted = listOf(approved, edit, split, mergeFirst, mergeSecond, keep)
        val replacedSources = listOf("现在不是三个人", "先进去", "再坐下", "我已经到了，在门口等你")
        val expectedTranslations = (extracted.drop(1).map { it.source } + replacedSources)
            .mapIndexed { index, source -> source to "Bản dịch số ${index + 1}." }.toMap()
        val calls = Collections.synchronizedList(mutableListOf<Pair<String, Boolean>>())
        val cleaning = AtomicBoolean(false)
        withFakeNmt({ source -> calls += source to cleaning.get(); expectedTranslations.getValue(source) }) {
            VideoDecoder.overrideDraftScanForTest = { _, _, checkpoint ->
                val timeline = VideoDraftTimeline(extracted).apply { add(2_400L, "") }
                checkpoint(2_401L, timeline.cues.toList(), timeline.snapshot())
                durablePrefix(p, timeline, checkpoint, extracted.drop(1).map { it.source }.toSet(),
                    firstCheckpointMs = 2_410L, translation = expectedTranslations::getValue)
                timeline.finishAtValidatedEnd(p.durationMs, 2_400L).also { rows ->
                    checkpoint(p.durationMs, rows, timeline.snapshot())
                }
            }
            VideoJobs.overrideCleanTimelineForTest = { clean ->
                cleaning.set(true)
                check(!VideoStageProgress.translationComplete(store.load(p.id)))
                val byId = clean.associateBy { it.id }
                fun changed(id: String, newId: String, text: String, start: Long, end: Long): VideoCue {
                    val previous = byId.getValue(id)
                    check(previous.translation == expectedTranslations.getValue(previous.source))
                    // Keep old draft fields deliberately so CLEAN must prove the result still belongs to this cue.
                    return previous.copy(id = newId, startMs = start, endMs = end, source = text,
                        correctedZh = text, version = previous.version + 1)
                }
                listOf(byId.getValue(approved.id),
                    changed(edit.id, edit.id, replacedSources[0], edit.startMs, edit.endMs),
                    changed(split.id, "split-left", replacedSources[1], split.startMs, 820),
                    changed(split.id, "split-right", replacedSources[2], 820, split.endMs),
                    changed(mergeFirst.id, "merged", replacedSources[3], mergeFirst.startMs, mergeSecond.endMs),
                    byId.getValue(keep.id))
            }
            runBatch(batch)
        }
        val finished = store.load(p.id)
        assertEquals("REVIEW", batches.load(batch.id).state)
        assertEquals(extracted.drop(1).map { it.source to false } + replacedSources.map { it to true }, calls)
        assertEquals(listOf("approved", "edit", "split-left", "split-right", "merged", "keep"), finished.cues.map { it.id })
        assertEquals(approved, finished.cues.first())
        assertEquals(replacedSources + keep.source, finished.cues.drop(1).map { it.source })
        assertEquals((replacedSources + keep.source).map(expectedTranslations::getValue), finished.cues.drop(1).map { it.translation })
        assertEquals(VideoTimeline.srt(finished.cues), store.exportFile(p.id, "srt").readText())
        assertEquals(0, finished.cloudCalls)
        println("Offline CLEAN fixture: 5 early drafts, 4 changed/new rows translated after CLEAN, 1 unaffected draft and 1 approved cue retained")
    }

    private fun project(cues: List<VideoCue> = emptyList()) = store.save(VideoProject(
        UUID.randomUUID().toString(), "Synthetic OCR", "file:///never-decoded-overlap-fixture.mp4", 5_000,
        640, 360, sourceMode = VideoSourceMode.OCR, translationMode = VideoTranslationMode.OFFLINE,
        cues = cues, scanMs = if (cues.isEmpty()) 0 else 90
    ))

    private fun batch(p: VideoProject) = batches.create("Synthetic OCR pipeline", BatchKind.MOVIE_PARTS).let { seed ->
        batches.save(seed.copy(items = listOf(BatchItem(p.id, p.title, durationMs = p.durationMs)),
            delivery = BatchDelivery.SOURCE_LIBRARY, translationMode = VideoTranslationMode.OFFLINE,
            sourceMode = VideoSourceMode.OCR, autoRetryEnabled = false))
    }

    private fun populatedTimeline(existing: List<VideoCue> = emptyList()) = VideoDraftTimeline(existing).apply {
        add(100, FIRST); add(200, FIRST); add(300, FIRST); add(500, "")
        add(550, SECOND); add(650, SECOND); add(750, SECOND); add(900, "")
        add(1_000, UNSTABLE); add(1_100, "")
        add(1_200, OPEN); add(1_400, OPEN); add(1_600, OPEN)
        check(cues.map { it.source }.takeLast(3) == listOf(FIRST, SECOND, UNSTABLE))
        for (index in cues.indices) {
            if (cues[index].source == FIRST || cues[index].source == SECOND)
                cues[index] = cues[index].copy(ocrConfidence = .96f)
        }
    }

    private suspend fun durablePrefix(
        p: VideoProject,
        timeline: VideoDraftTimeline,
        checkpoint: suspend (Long, List<VideoCue>, JSONObject) -> Unit,
        expected: Set<String>,
        firstCheckpointMs: Long = 2_010L,
        translation: (String) -> String = ::translated
    ) = withTimeout(5_000) {
        var ms = firstCheckpointMs
        // Deliver interim checkpoints in order while the synthetic OCR stream stays open.
        while (!store.load(p.id).cues.filter { it.source in expected }.let { rows ->
            rows.size == expected.size && rows.all { it.translation == translation(it.source) }
        }) {
            check(ms < p.durationMs)
            delay(10)
            checkpoint(ms++, timeline.cues.toList(), timeline.snapshot())
        }
    }

    private suspend fun runBatch(
        batch: BatchProject,
        manualStart: Boolean = true,
        afterStart: suspend (BatchJobs) -> Unit = {}
    ) {
        val jobs = BatchJobs(context, VideoJobs(context))
        val done = CompletableDeferred<Unit>()
        try {
            if (manualStart) jobs.start(batch.id)
            jobs.execute(batch.id) { done.complete(Unit) }
            afterStart(jobs)
            withTimeout(20_000) { done.await() }
        } finally {
            jobs.cancel()
            if (jobs.busy.value != null) withTimeout(15_000) { done.await() }
        }
    }

    private suspend fun withFakeNmt(
        translate: suspend (String) -> String,
        resourcesPermitOverlap: Boolean = true,
        block: suspend () -> Unit
    ) {
        val previousScan = VideoDecoder.overrideDraftScanForTest
        val previousClean = VideoJobs.overrideCleanTimelineForTest
        val previousReady = VideoOfflineTranslator.overrideReadyForTest
        val previousTranslate = VideoOfflineTranslator.overrideTranslateForTest
        val previousLive = SessionState.running.value
        val previousNetwork = StandaloneTranslator.beforeNetworkCallForTest
        try {
            val memory = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
            shadowOf(memory).setMemoryInfo(ActivityManager.MemoryInfo().apply {
                availMem = if (resourcesPermitOverlap) 16L * 1024 * 1024 * 1024 else 128L * 1024 * 1024
                totalMem = 16L * 1024 * 1024 * 1024
                lowMemory = !resourcesPermitOverlap
            })
            SessionState.running.value = false
            StandaloneTranslator.beforeNetworkCallForTest = { error("Unexpected network in an offline OCR fixture") }
            VideoOfflineTranslator.overrideReadyForTest = { true }
            VideoOfflineTranslator.overrideTranslateForTest = translate
            block()
        } finally {
            VideoDecoder.overrideDraftScanForTest = previousScan
            VideoJobs.overrideCleanTimelineForTest = previousClean
            VideoOfflineTranslator.overrideReadyForTest = previousReady
            VideoOfflineTranslator.overrideTranslateForTest = previousTranslate
            StandaloneTranslator.beforeNetworkCallForTest = previousNetwork
            SessionState.running.value = previousLive
        }
    }

    private fun translated(source: String) = when (source) {
        FIRST -> "Câu đầu tiên."
        SECOND -> "Câu thứ hai."
        UNSTABLE -> "Câu cần xem lại."
        OPEN -> "Câu kết thúc."
        CORRECTED -> "Câu đã sửa nguồn."
        else -> error("Unexpected NMT input")
    }

    private companion object {
        const val FIRST = "第一句话"
        const val SECOND = "第二句话"
        const val UNSTABLE = "继续走吧"
        const val OPEN = "准备出发"
        const val CORRECTED = "不是第一句"
    }
}
