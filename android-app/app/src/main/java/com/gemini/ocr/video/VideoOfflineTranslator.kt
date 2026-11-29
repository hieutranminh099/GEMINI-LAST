package com.gemini.ocr.video

import com.gemini.ocr.BuildConfig
import com.gemini.ocr.network.StandaloneTranslator
import com.google.mlkit.common.model.DownloadConditions
import com.google.mlkit.common.model.RemoteModelManager
import com.google.mlkit.nl.translate.TranslateLanguage
import com.google.mlkit.nl.translate.TranslateRemoteModel
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.TranslatorOptions
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext

/** This route never calls downloadModelIfNeeded or any cloud translator during processing. */
class VideoOfflineTranslator : AutoCloseable {
    private val client = lazy { Translation.getClient(TranslatorOptions.Builder()
        .setSourceLanguage(TranslateLanguage.CHINESE).setTargetLanguage(TranslateLanguage.VIETNAMESE).build()) }
    private val translator by client
    suspend fun prepare() { translator.downloadModelIfNeeded(DownloadConditions.Builder().build()).await() }
    suspend fun translate(text:String):String {
        currentCoroutineContext().ensureActive()
        val override = overrideTranslateForTest
        val result = if (override == null) withContext(NonCancellable) { translator.translate(text).await() }
        else {
            check(BuildConfig.DEBUG)
            override(text)
        }
        currentCoroutineContext().ensureActive()
        require(result.isNotBlank()){ "Model offline không trả bản dịch." };return result.trim()
    }
    override fun close() { if (client.isInitialized()) translator.close() }
    companion object {
        const val MODEL="ML Kit zh→vi 17.0.3 (thử nghiệm)"
        @Volatile internal var overrideReadyForTest: (suspend () -> Boolean)? = null
        @Volatile internal var overrideTranslateForTest: (suspend (String) -> String)? = null
        suspend fun ready():Boolean {
            overrideReadyForTest?.let { check(BuildConfig.DEBUG); return it() }
            val manager=RemoteModelManager.getInstance()
            return listOf(TranslateLanguage.CHINESE,TranslateLanguage.VIETNAMESE).all { language ->
                manager.isModelDownloaded(TranslateRemoteModel.Builder(language).build()).await()
            }
        }
    }
}

private val subtitleLineBreak = Regex("\\s*\\n\\s*")

internal suspend fun VideoOfflineTranslator.translateSubtitle(source: String, glossary: String, reusableDraft: String? = null): String {
    val raw = reusableDraft ?: translate(source.replace(subtitleLineBreak, " "))
    return StandaloneTranslator.applyGlossaryPostProcess(listOf(source), listOf(raw), glossary, enrichWithBank = false).single()
}
