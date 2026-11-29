package com.gemini.ocr.video

import com.gemini.ocr.SessionState
import com.gemini.ocr.batch.BatchOfflineTextAdmission
import com.gemini.ocr.batch.BatchPlaybackPriority
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.Channel

/** Only the closed, durable timeline is a queue. One notification and one group can be in memory. */
internal class VideoOfflineOcrDrafts(private val admission: BatchOfflineTextAdmission, private val glossary: String) {
    private val updates = Channel<Unit>(Channel.CONFLATED)

    fun checkpointSaved() { updates.trySend(Unit) }
    fun close() { updates.close() }

    suspend fun translate(next: suspend () -> List<VideoCue>, save: suspend (List<Translation>) -> Unit) {
        VideoOfflineTranslator().use { translator ->
            var modelReady = false
            for (update in updates) {
                while (!foregroundPriority()) {
                    val cues = next()
                    if (cues.isEmpty()) break
                    val results = ArrayList<Translation>(cues.size)
                    var failed = false
                    val admitted = admission.tryRun {
                        try {
                            if (!modelReady) modelReady = VideoOfflineTranslator.ready()
                            if (modelReady) for (cue in cues) {
                                if (foregroundPriority()) break
                                val value = translator.translateSubtitle(cue.source, glossary)
                                require(value.isNotBlank() && value.length <= 8000)
                                results += Translation(cue, value)
                            }
                        } catch (cancel: CancellationException) {
                            throw cancel
                        } catch (_: Exception) {
                            // Extraction can still finish. The normal stage reports any model error.
                            failed = true
                        }
                        if (results.isNotEmpty()) save(results)
                    }
                    if (admitted && (failed || !modelReady)) return
                    if (results.isEmpty()) break
                }
            }
        }
    }

    data class Translation(val source: VideoCue, val text: String)

    companion object {
        private const val DRAFT = "offline-ocr-draft"
        private const val GROUP_SIZE = 12
        private val unsettled = setOf("OCR_UNSTABLE_SINGLE_FRAME", "OCR_SHORT_QUORUM", "OCR_UNCERTAIN_INTERVAL",
            "LOW_OCR_CONFIDENCE", "OCR_UNCERTAIN")

        private fun foregroundPriority() = SessionState.running.value || BatchPlaybackPriority.current.restricted()

        fun pending(project: VideoProject): List<VideoCue> = project.cues.asSequence().filter { cue ->
            cue.origin == "OCR" && cue.endMs <= project.scanMs && cue.endMs > cue.startMs && cue.source.isNotBlank() &&
                !cue.protectedText && cue.translation.isBlank() && cue.qualityFlags.none { it in unsettled } &&
                (cue.ocrConfidence == null || cue.ocrConfidence >= .75f)
        }.take(GROUP_SIZE).toList()

        fun accept(cues: List<VideoCue>, results: List<Translation>): List<VideoCue> {
            val byId = results.associateBy { it.source.id }
            return cues.map { cue ->
                val result = byId[cue.id]
                if (result == null || cue.protectedText || cue.translation.isNotBlank() ||
                    !sameOccurrence(cue, result.source) || cue.version != result.source.version) cue
                else withDraft(cue, result.text)
            }
        }

        /** A fresh OCR snapshot has the decoder's old translation fields for its closed prefix. */
        fun retain(saved: List<VideoCue>, scanned: List<VideoCue>): List<VideoCue> {
            if (saved === scanned) return scanned
            val drafts = saved.asSequence().filter(::isDraft).associateBy { it.id }
            if (drafts.isEmpty() && scanned.none(::isDraft)) return scanned
            return scanned.map { cue ->
                val previous = drafts[cue.id]
                when {
                    cue.protectedText -> cue
                    previous != null && sameOccurrence(previous, cue) && previous.version == cue.version &&
                        previous.correctedZh == cue.correctedZh -> withDraft(cue, previous.translation)
                    isDraft(cue) -> clearDraft(cue)
                    else -> cue
                }
            }
        }

        /** CLEAN can revise the version for metadata alone. Keep only matching text and occurrences. */
        fun reconcile(before: List<VideoCue>, cleaned: List<VideoCue>): List<VideoCue> {
            val drafts = before.asSequence().filter(::isDraft).associateBy { it.id }
            if (drafts.isEmpty() && cleaned.none(::isDraft)) return cleaned
            return cleaned.map { cue ->
                val previous = drafts[cue.id]
                when {
                    cue.protectedText -> cue
                    previous != null && sameOccurrence(previous, cue) ->
                        withDraft(cue, previous.translation).copy(refinementState = "")
                    isDraft(cue) -> clearDraft(cue)
                    else -> cue
                }
            }
        }

        private fun isDraft(cue: VideoCue) = cue.refinementState == DRAFT && cue.translation.isNotBlank()

        fun needsReconciliation(cue: VideoCue) = !cue.protectedText && isDraft(cue)

        private fun sameOccurrence(a: VideoCue, b: VideoCue) = a.id == b.id && a.source == b.source &&
            a.startMs == b.startMs && a.endMs == b.endMs && a.origin == b.origin &&
            a.rawZh.ifBlank { a.source } == b.rawZh.ifBlank { b.source }

        private fun withDraft(cue: VideoCue, text: String) = if (isDraft(cue) && cue.translation == text) cue else cue.copy(
            translation = text, localDraft = text, draftVi = text, model = VideoOfflineTranslator.MODEL,
            refinementState = DRAFT, error = ""
        )

        private fun clearDraft(cue: VideoCue) = cue.copy(translation = "", localDraft = "", draftVi = "",
            polishedVi = "", model = "", refinementState = "", error = "")
    }
}
