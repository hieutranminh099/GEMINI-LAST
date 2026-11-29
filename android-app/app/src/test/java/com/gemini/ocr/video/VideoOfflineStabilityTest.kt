package com.gemini.ocr.video

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.gemini.ocr.SessionState
import com.gemini.ocr.batch.BatchDelivery
import com.gemini.ocr.batch.BatchItem
import com.gemini.ocr.batch.BatchJobs
import com.gemini.ocr.batch.BatchKind
import com.gemini.ocr.batch.BatchStore
import com.gemini.ocr.batch.BatchWorkflowUi
import com.gemini.ocr.network.StandaloneTranslator
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class VideoOfflineStabilityTest {
    @Test fun legacy1163Of10454ResumesPastEmptyCuesAndExportsAfterManualRepair() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val store = VideoStore(context)
        val batches = BatchStore(context)
        val duration = 79 * 60_000L
        val savedCount = 1_163
        val total = 10_454
        val unrecoverable = (0..10).map { savedCount + it * 801 }.toSet()
        val interjections = listOf("-啊", "啊,", "、啊", "阿,")
        val edgeInputs = interjections.mapIndexed { index, source -> savedCount + 1 + index to source }.toMap()
        fun source(index: Int) = edgeInputs[index] ?: if (index in unrecoverable) "无译内容 $index" else "原文 $index"
        fun machine(index: Int) = when (edgeInputs[index]) {
            "-啊", "啊,", "、啊" -> "À."
            "阿," -> "A."
            else -> "Bản dịch $index."
        }
        fun manual(index: Int) = "Đã bổ sung $index."
        val rows = List(total) { index ->
            val start = index * 449L
            val text = source(index)
            val value = if (index < savedCount) "Đã lưu $index." else ""
            VideoCue("cue-$index", start, start + 241L, text, translation = value, approved = index == 0,
                origin = "OCR", model = if (index == 0) "user-edited" else "", rawZh = text, correctedZh = text,
                draftVi = value, localDraft = value)
        }
        val previousPipeline = VideoPipelineCheckpoint().record(BatchPipelineStage.EXTRACT, "COMPLETE", duration)
            .record(BatchPipelineStage.CLEAN, "COMPLETE", total.toLong())
            .record(BatchPipelineStage.TRANSLATE, "NEEDS_REVIEW", savedCount.toLong(), "STAGE_NEEDS_REVIEW")
        val seed = store.save(VideoProject(UUID.randomUUID().toString(), "Synthetic 79 minutes", "file:///unused.mp4",
            duration, 640, 360, sourceMode = VideoSourceMode.OCR, translationMode = VideoTranslationMode.OFFLINE,
            cues = rows, scanMs = duration, pipeline = previousPipeline, progress = 11, stage = VideoStage.FAILED,
            resumeStage = VideoStage.TRANSLATING, message = "Model offline không trả bản dịch."))
        val batch = batches.create("Resume long offline movie", BatchKind.MOVIE_PARTS).let {
            batches.save(it.copy(items = listOf(BatchItem(seed.id, seed.title, durationMs = duration,
                state = "NEEDS_REVIEW", stage = BatchPipelineStage.TRANSLATE, stageStatus = "NEEDS_REVIEW",
                error = seed.message, errorCode = "STAGE_NEEDS_REVIEW")), state = "FAILED",
                sourceMode = VideoSourceMode.OCR, translationMode = VideoTranslationMode.OFFLINE,
                delivery = BatchDelivery.SOURCE_LIBRARY))
        }
        val calls = mutableListOf<String>()
        val previousReady = VideoOfflineTranslator.overrideReadyForTest
        val previousNmt = VideoOfflineTranslator.overrideTranslateForTest
        val previousScan = VideoDecoder.overrideDraftScanForTest
        val previousNetwork = StandaloneTranslator.beforeNetworkCallForTest
        val previousLive = SessionState.running.value
        try {
            SessionState.running.value = false
            StandaloneTranslator.beforeNetworkCallForTest = { error("Unexpected network in offline fixture") }
            VideoDecoder.overrideDraftScanForTest = { _, _, _ -> error("Rescanned a completed legacy checkpoint") }
            VideoOfflineTranslator.overrideReadyForTest = { true }
            VideoOfflineTranslator.overrideTranslateForTest = { text ->
                calls += text
                when {
                    text == "啊" -> "À."
                    text == "阿" -> "A."
                    text in interjections || text.startsWith("无译内容") -> ""
                    else -> machine(text.substringAfterLast(' ').toInt().also { check(it >= savedCount) })
                }
            }
            runBatch(context, batch.id)
            val partial = store.load(seed.id)
            assertEquals(10_443, VideoStageProgress.translatedCueCount(partial))
            assertEquals("FAILED", batches.load(batch.id).state)
            assertEquals(OFFLINE_EMPTY_TRANSLATION, partial.pipeline.task(BatchPipelineStage.TRANSLATE).errorCode)
            assertEquals(99, partial.progress)
            assertFalse(store.exportFile(seed.id, "srt").exists())
            assertEquals(unrecoverable.map { "cue-$it" }, partial.cues.filter { it.translation.isBlank() }.map { it.id })
            assertTrue(partial.cues.filter { it.translation.isBlank() }.all {
                it.error.isNotBlank() && OFFLINE_EMPTY_TRANSLATION in it.qualityFlags
            })
            assertEquals(rows.take(savedCount), partial.cues.take(savedCount))
            edgeInputs.forEach { (index, input) ->
                assertEquals(input, partial.cues[index].source)
                assertEquals(machine(index), partial.cues[index].translation)
                assertEquals(1, calls.count { it == input })
            }
            val firstPassCalls = calls.size
            assertEquals(total - savedCount + interjections.size, firstPassCalls)

            val editJobs = VideoJobs(context)
            val last = unrecoverable.last()
            for (index in unrecoverable - last) editJobs.updateCue(seed.id, partial.cues[index].copy(translation = manual(index), approved = true))
            calls.clear()
            runBatch(context, batch.id)
            assertEquals(listOf(source(last)), calls)
            val stillMissing = store.load(seed.id)
            assertFalse(VideoStageProgress.completed(stillMissing, BatchPipelineStage.FINISH))
            assertEquals(10_453, VideoStageProgress.translatedCueCount(stillMissing))
            editJobs.updateCue(seed.id, stillMissing.cues[last].copy(translation = manual(last), approved = true))

            val finished = store.load(seed.id)
            assertEquals(100, finished.progress)
            assertTrue(VideoStageProgress.completed(finished, BatchPipelineStage.FINISH))
            assertEquals(total, VideoStageProgress.translatedCueCount(finished))
            assertEquals(0, finished.cloudCalls)
            assertEquals(rows.map(::identity), finished.cues.map(::identity))
            assertEquals(rows.first(), finished.cues.first())
            assertEquals(total, finished.cues.size)
            finished.cues.forEachIndexed { index, cue ->
                assertEquals(when {
                    index < savedCount -> rows[index].translation
                    index in unrecoverable -> manual(index)
                    else -> machine(index)
                }, cue.translation)
                if (index in unrecoverable) {
                    assertTrue(cue.approved)
                    assertEquals("", cue.error)
                    assertFalse(OFFLINE_EMPTY_TRANSLATION in cue.qualityFlags)
                }
            }
            val srt = store.exportFile(seed.id, "srt").readText()
            val parsed = VideoSubtitles.parse("completed.srt", srt.toByteArray(Charsets.UTF_8), duration)
            assertEquals(finished.cues.map { Triple(it.startMs, it.endMs, it.translation) },
                parsed.map { Triple(it.startMs, it.endMs, it.source) })
            val presented = BatchWorkflowUi.afterOfflineEdits(batches.load(batch.id), listOf(finished))
            assertEquals("REVIEW", presented.state)
            assertEquals(1f, BatchWorkflowUi.progress(presented, listOf(finished)), 0f)
            println("Offline long fixture: saved 1,163 → 10,443/10,454 with $firstPassCalls fake calls; kept 11 unresolved IDs; 1 call for final missing ID on resume; manual repair exported 10,454 SRT cues at 100%, 0 cloud calls")
        } finally {
            VideoOfflineTranslator.overrideReadyForTest = previousReady
            VideoOfflineTranslator.overrideTranslateForTest = previousNmt
            VideoDecoder.overrideDraftScanForTest = previousScan
            StandaloneTranslator.beforeNetworkCallForTest = previousNetwork
            SessionState.running.value = previousLive
        }
    }

    private fun identity(cue: VideoCue) = listOf(cue.id, cue.source, cue.rawZh, cue.startMs, cue.endMs)

    private suspend fun runBatch(context: Context, id: String) {
        val jobs = BatchJobs(context, VideoJobs(context))
        val done = CompletableDeferred<Unit>()
        try {
            jobs.start(id)
            jobs.execute(id) { done.complete(Unit) }
            withTimeout(120_000) { done.await() }
        } finally {
            if (jobs.busy.value != null) {
                jobs.cancel()
                withTimeout(15_000) { done.await() }
            }
        }
    }
}
