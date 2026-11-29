package com.gemini.ocr.uxbatch

import com.gemini.ocr.batch.*
import com.gemini.ocr.video.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class BatchWorkflowUiTest {
    private val item = BatchItem("video", "EP01.mp4", durationMs = 12_000)
    private fun batch(state: String = "READY") = BatchProject("batch", "Film", BatchKind.SERIES, listOf(item), state = state)
    private fun video(stage: VideoStage, progress: Int) = VideoProject("video", "EP01", "file:///fixture.mp4", 12_000, 640, 360,
        stage = stage, progress = progress)

    @Test fun completedAndConfirmedProjectsSkipTheImportWizard() {
        val reviewed = batch("REVIEW").copy(outputs = listOf(BatchOutput("1", "Film", "/fixture.mp4", 12_000)))
        assertEquals(3, BatchWorkflowUi.initialStep(reviewed, confirmed = false, running = false))
        assertEquals(3, BatchWorkflowUi.initialStep(reviewed, confirmed = true, running = false))
        assertEquals(2, BatchWorkflowUi.initialStep(batch("PAUSED"), false, false))
        assertEquals(2, BatchWorkflowUi.initialStep(batch(), false, true))
        assertEquals(0, BatchWorkflowUi.initialStep(null, false, false))
    }

    @Test fun extractionCompletionCannotBeShownAsCompletedVideo() {
        val processing = batch("RUNNING").copy(items = listOf(item.copy(state = "TRANSLATING", stage = BatchPipelineStage.EXTRACT, stageStatus = "RUNNING")))
        val source = video(VideoStage.EXTRACTING, 100).copy(scanMs = 12_000,
            cues = listOf(VideoCue("cue", 0, 1000, "你好")))
        assertEquals(.2f, BatchWorkflowUi.progress(processing, listOf(source)), .001f)
        val translating = processing.copy(items = listOf(item.copy(stage = BatchPipelineStage.TRANSLATE, stageStatus = "RUNNING")))
        val checkpoint = VideoPipelineCheckpoint().record(BatchPipelineStage.EXTRACT, "COMPLETE").record(BatchPipelineStage.CLEAN, "COMPLETE").record(BatchPipelineStage.TRANSLATE, "RUNNING")
        val awaitingTranslation = source.copy(stage = VideoStage.TRANSLATING, pipeline = checkpoint)
        assertEquals(.4f, BatchWorkflowUi.progress(translating, listOf(awaitingTranslation.copy(progress = 0))), .001f)
        assertEquals(.4f, BatchWorkflowUi.progress(translating, listOf(awaitingTranslation.copy(progress = 100))), .001f)
        assertEquals(.6f, BatchWorkflowUi.progress(translating, listOf(awaitingTranslation.copy(cues = source.cues.map {
            it.copy(translation = "Xin chào")
        }))), .001f)
        assertEquals(1f, BatchWorkflowUi.progress(batch().copy(items = listOf(item.copy(state = "DONE"))), emptyList()), .001f)
        assertEquals(4, BatchWorkflowUi.steps.size)
    }

    @Test fun partialSubtitlesRemainReachableWithoutRestartingEarlierSteps() {
        val partial = video(VideoStage.PAUSED, 20).copy(cues = listOf(VideoCue("cue", 0, 1000, "你好")))
        assertTrue(BatchWorkflowUi.reviewAvailable(batch("PAUSED"), listOf(partial)))
        assertFalse(BatchWorkflowUi.reviewAvailable(batch(), listOf(partial.copy(id = "different-project"))))
        assertEquals(0f, BatchWorkflowUi.progress(batch().copy(items = emptyList()), emptyList()), 0f)
    }

    @Test fun offlineOcrShowsSeparateProgressAndCountsOnlySavedCues() {
        val savedCues = List(9_775) { index ->
            VideoCue("cue-$index", index.toLong(), index + 1L, "你好", origin = "OCR")
        }
        val scanning = video(VideoStage.EXTRACTING, 100).copy(
            sourceMode = VideoSourceMode.OCR,
            translationMode = VideoTranslationMode.OFFLINE,
            scanMs = 11_040,
            cues = savedCues,
            carry = JSONObject().put("active", VideoCue("open", 11_000, 11_020, "你好", "Xin chào").json()),
            pipeline = VideoPipelineCheckpoint().record(BatchPipelineStage.EXTRACT, "RUNNING", 11_040)
        )
        assertEquals(BatchWorkflowUi.EpisodeProgress(92, 9_775, 0, true), BatchWorkflowUi.episodeProgress(scanning))
        assertEquals(9_775, BatchWorkflowUi.episodeProgress(scanning).pendingCues)
        val resumed = scanning.copy(cues = savedCues.mapIndexed { index, cue ->
            if (index < 100) cue.copy(translation = "Xin chào") else cue
        })
        assertEquals(BatchWorkflowUi.EpisodeProgress(92, 9_775, 100, true), BatchWorkflowUi.episodeProgress(resumed))
        assertEquals(9_675, BatchWorkflowUi.episodeProgress(resumed).pendingCues)
        assertEquals(.184f, BatchWorkflowUi.progress(batch("RUNNING"), listOf(resumed)), .001f)
    }

    @Test fun translatedPrefixCannotAdvanceCompletionWhileTheOcrStageIsStillRunning() {
        val staleDone = item.copy(state = "DONE", stage = BatchPipelineStage.FINISH, stageStatus = "COMPLETE")
        val batch = batch("RUNNING").copy(items = listOf(staleDone))
        val oldPipeline = BatchPipelineStage.entries.fold(VideoPipelineCheckpoint()) { state, stage ->
            state.record(stage, "COMPLETE")
        }
        val scanning = video(VideoStage.EXTRACTING, 100).copy(
            sourceMode = VideoSourceMode.OCR,
            translationMode = VideoTranslationMode.OFFLINE,
            scanMs = 12_000,
            cues = listOf(VideoCue("cue", 0, 1000, "你好", "Xin chào", origin = "OCR")),
            pipeline = oldPipeline.record(BatchPipelineStage.EXTRACT, "RUNNING", 12_000)
        )
        assertEquals(0, BatchWorkflowUi.episodeProgress(scanning).pendingCues)
        assertEquals(BatchWorkflowUi.CompletionCounts(0, 0, 0, 1), BatchWorkflowUi.completionCounts(batch, listOf(scanning)))
        assertEquals("RUNNING", BatchWorkflowUi.episodeState(staleDone, scanning))
        assertTrue(BatchWorkflowUi.progress(batch, listOf(scanning)) < .2f)
        val finished = scanning.copy(stage = VideoStage.REVIEW, pipeline = oldPipeline)
        assertEquals(BatchWorkflowUi.CompletionCounts(1, 1, 1, 1), BatchWorkflowUi.completionCounts(batch, listOf(finished)))
        assertEquals(1f, BatchWorkflowUi.progress(batch, listOf(finished)), 0f)
    }

    @Test fun offlineAutomaticOcrShowsScanProgressButSpeechAndCloudModesKeepTheirOwnStages() {
        val automatic = video(VideoStage.EXTRACTING, 0).copy(scanMs = 6_000,
            sourceMode = VideoSourceMode.AUTO,
            translationMode = VideoTranslationMode.OFFLINE,
            speech = JSONObject().put("probeComplete", true).put("resolvedSource", "OCR"))
        assertEquals(50, BatchWorkflowUi.episodeProgress(automatic).ocrPercent)
        assertNull(BatchWorkflowUi.episodeProgress(automatic.copy(
            speech = JSONObject().put("resolvedSource", "OCR").put("asrActive", true))).ocrPercent)
        assertNull(BatchWorkflowUi.episodeProgress(automatic.copy(translationMode = VideoTranslationMode.HYBRID)).ocrPercent)
        assertNull(BatchWorkflowUi.episodeProgress(automatic.copy(translationMode = VideoTranslationMode.GEMINI)).ocrPercent)
    }
}
