package com.gemini.ocr.video

import android.content.Context
import android.util.JsonReader
import android.util.JsonToken
import com.gemini.ocr.settings.AppSettings

import com.gemini.ocr.network.GeminiGenerationMetrics
import com.gemini.ocr.network.PhoneTranslationCache
import com.gemini.ocr.network.StandaloneTranslator
import com.gemini.ocr.network.TranslationOutputGuard
import com.gemini.ocr.network.singleAttemptBody
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.io.StringReader
import java.util.concurrent.TimeUnit

/** Official video text requests use IDs, while Live keeps its existing response contract. */
internal class VideoTranslationClient(private val context: Context? = null) {
    data class Result(val accepted: Map<String, String>, val missingIds: List<String>, val model: String,
        val elapsedMs: Long, val quotaWaitMs: Long = 0, val tokens: GeminiGenerationMetrics? = null,
        val needsReviewIds: Set<String> = emptySet(), val truncated: Boolean = false)

    suspend fun translate(apiKey: String, batch: VideoTranslationPlan.Batch, profile: String, glossary: String,
                          onRetry: suspend (Int, Long, String) -> Unit = { _, _, _ -> },
                          batchQuota: Boolean = false,
                          quotaAffinity: String = batch.cueIds.firstOrNull().orEmpty(),
                          beforeDispatch: suspend () -> Unit): Result = withContext(Dispatchers.IO) {
        require(batch.cueIds.distinct().size == batch.cueIds.size && batch.cueIds.size == batch.texts.size)
        val fullPayload=if(batch.fullDialogue)buildRequest(batch,profile,glossary) else null
        val started = System.nanoTime()
        overrideResponseForTest?.let { override ->
            check(com.gemini.ocr.BuildConfig.DEBUG)
            beforeDispatch()
            return@withContext parseResponse(override(batch), batch, glossary, StandaloneTranslator.FAST_MODEL,
                (System.nanoTime() - started) / 1_000_000L)
        }
        // Keep the established offline/mock verification seam; it does not spend API quota.
        if (StandaloneTranslator.overrideGeminiTranslator != null || StandaloneTranslator.overrideMt60TranslatorForVerification != null) {
            beforeDispatch()
            val outcome = StandaloneTranslator.translateWithGemini(apiKey = apiKey, texts = batch.texts,
                profile = profile, glossaryRaw = glossary, saveToSelfLearningBank = false, deferSideEffects = true,
                cacheNamespace = "video-private", contextItems = emptyList(), applyLegacyOcrCorrection = false,
                videoTranslationContext = batch.videoContext, videoMaxOutputTokens = batch.maxOutputTokens)
            return@withContext Result(batch.cueIds.zip(outcome.translations).toMap(), emptyList(), outcome.modelUsed,
                outcome.elapsedMs, outcome.quotaWaitMs, outcome.generationMetrics)
        }
        if (!batchQuota) {
            val keyReady = context?.let { AppSettings(it).hasGeminiVideoKey() } ?: apiKey.isNotBlank()
            require(keyReady) { "Chưa có khóa Gemini API. Mở Tùy chỉnh để cấu hình." }
        }
        val payload = fullPayload ?: buildRequest(batch, profile, glossary)
        val operation: suspend (String) -> String = { selectedKey ->
            StandaloneTranslator.beforeNetworkCallForTest?.invoke()
            val request = Request.Builder().url("https://generativelanguage.googleapis.com/v1beta/models/${StandaloneTranslator.FAST_MODEL}:generateContent")
                .header("x-goog-api-key", selectedKey)
                .post(singleAttemptBody(payload.toRequestBody("application/json; charset=utf-8".toMediaType()))).build()
            VideoApiRecovery.exchange(requestClient(batch.fullDialogue), request, batchQuota = batchQuota)
        }
        val body = when {
            batchQuota -> VideoGeminiAccounts.requestBatch(context, apiKey, quotaAffinity, beforeDispatch) { selected ->
                val override = overrideBatchExchangeForTest
                if (override == null) operation(selected.key)
                else {
                    check(com.gemini.ocr.BuildConfig.DEBUG)
                    override(batch, selected.slot)
                }
            }
            context == null -> VideoApiRecovery.run(beforeDispatch, onRetry = onRetry) { operation(apiKey) }
            else -> VideoGeminiAccounts.request(context, apiKey, beforeDispatch, onRetry, operation)
        }
        parseResponse(body, batch, glossary, StandaloneTranslator.FAST_MODEL, (System.nanoTime() - started) / 1_000_000L)
    }

    companion object {
        internal const val COMPACT_TARGETS_REVISION = "video-ocr-targets-v1"
        @Volatile internal var overrideResponseForTest: (suspend (VideoTranslationPlan.Batch) -> String)? = null
        @Volatile internal var overrideBatchExchangeForTest: (suspend (VideoTranslationPlan.Batch, Int) -> String)? = null
        internal fun withCompactTargets(batch: VideoTranslationPlan.Batch): VideoTranslationPlan.Batch {
            require(!batch.fullDialogue)
            val context = JSONObject(batch.videoContext).put("promptRevision", COMPACT_TARGETS_REVISION)
            return batch.copy(videoContext = context.toString(), compactTargets = true)
        }
        internal fun requestClient(fullDialogue:Boolean)=StandaloneTranslator.httpClientForRequest(true,true).let{client->
            if(!fullDialogue)client else client.newBuilder().readTimeout(240,TimeUnit.SECONDS)
                .callTimeout(240,TimeUnit.SECONDS).writeTimeout(60,TimeUnit.SECONDS).build()
        }
        internal fun buildRequest(batch: VideoTranslationPlan.Batch, profile: String, glossary: String): String {
            require(batch.cueIds.size == batch.texts.size && batch.cueIds.distinct().size == batch.cueIds.size)
            if(batch.fullDialogue)return fullDialogueRequest(batch,profile,glossary)
            val context = JSONObject(batch.videoContext)
            val targets = context.getJSONArray("targets")
            require(targets.length() == batch.cueIds.size)
            for (index in batch.cueIds.indices) {
                val target = targets.getJSONObject(index)
                if (batch.compactTargets) require(target.getString("source") == batch.texts[index])
                target.put("id", batch.cueIds[index])
            }
            val request = JSONObject(StandaloneTranslator.buildGeminiRequestJson(batch.texts, profile = profile,
                glossary = PhoneTranslationCache.parseGlossary(glossary), contextItems = emptyList(),
                structuredOutput = true, videoTranslationContext = context.toString(), videoMaxOutputTokens = batch.maxOutputTokens,
                videoTargetsContainSource = batch.compactTargets))
            val parts = request.getJSONObject("systemInstruction").getJSONArray("parts")
            parts.put(JSONObject().put("text", "Hợp đồng trả lời video: trả JSON {\"translations\":[{\"id\":\"ID câu nguồn\",\"translation\":\"bản Việt\"}]}. Sao chép đúng ID từ targets. Mỗi ID đúng một lần. Chỉ dịch targets; không đổi ID, timestamp hoặc nguồn. Không suy ID từ thứ tự và không trả mảng chuỗi. Nếu không dịch được một câu, bỏ ID đó; không tự tạo bản dịch để đủ số lượng."))
            val item = JSONObject().put("type", "OBJECT").put("properties", JSONObject()
                .put("id", JSONObject().put("type", "STRING").put("enum", JSONArray(batch.cueIds)))
                .put("translation", JSONObject().put("type", "STRING")))
                .put("required", JSONArray().put("id").put("translation"))
            request.getJSONObject("generationConfig").put("responseSchema", JSONObject().put("type", "OBJECT")
                .put("properties", JSONObject().put("translations", JSONObject().put("type", "ARRAY").put("items", item)))
                .put("required", JSONArray().put("translations")))
            return request.toString()
        }

        private fun fullDialogueRequest(batch:VideoTranslationPlan.Batch,profile:String,glossary:String):String {
            require(batch.indices.isNotEmpty() && batch.indices.size==batch.cueIds.size &&
                batch.indices.distinct().size==batch.indices.size && batch.indices.sorted()==batch.indices)
            require(batch.maxOutputTokens in VideoBatchRequestBudget.MIN_OUTPUT_TOKENS..VideoFullDialoguePlan.MAX_OUTPUT_TOKENS)
            require(batch.videoContext.toByteArray(Charsets.UTF_8).size<=VideoFullDialoguePlan.MAX_CONTEXT_BYTES)
            val context=JSONObject(batch.videoContext)
            val targets=context.getJSONArray("targetIds")
            require((0 until targets.length()).map{targets.getString(it)}==batch.cueIds)
            val dialogue=context.getJSONArray("dialogue")
            val byId=HashMap<String,JSONObject>()
            for(index in 0 until dialogue.length()){
                val row=dialogue.getJSONObject(index)
                require(byId.put(row.getString("id"),row)==null)
            }
            batch.cueIds.forEachIndexed{index,id->
                val row=requireNotNull(byId[id])
                require(row.getInt("index")==batch.indices[index] && row.getString("source")==batch.texts[index])
            }
            // Reuse model settings, with one video-only instruction contract. Live and legacy
            // batches retain their own prompts; source occurs only in dialogue.
            val request=JSONObject(StandaloneTranslator.buildGeminiRequestJson(listOf("video"),profile=profile,
                structuredOutput=true,videoTranslationContext="{}",videoMaxOutputTokens=8192))
            request.put("systemInstruction",JSONObject().put("parts",JSONArray().put(
                JSONObject().put("text",VideoDialoguePrompt.system(profile)))))
            val terms=PhoneTranslationCache.parseGlossary(glossary)
            context.put("promptRevision",VideoDialoguePrompt.REVISION).put("profile",profile).put("glossary",JSONObject(terms))
            val userPart=JSONObject().put("text","Phần hội thoại, ngữ cảnh và các ID cần dịch (JSON dữ liệu):\n"+context.toString())
            val user=JSONObject().put("role","user").put("parts",JSONArray().put(userPart))
            request.put("contents",JSONArray().put(user))
            val item=JSONObject().put("type","OBJECT").put("properties",JSONObject()
                .put("id",JSONObject().put("type","STRING").apply {
                    // Small staged groups can constrain IDs without a very large enum schema.
                    if (batch.cueIds.size <= 64) put("enum", JSONArray(batch.cueIds))
                })
                .put("translation",JSONObject().put("type","STRING")))
                .put("required",JSONArray().put("id").put("translation"))
            request.getJSONObject("generationConfig").put("maxOutputTokens",batch.maxOutputTokens)
                .put("responseSchema",JSONObject().put("type","OBJECT").put("properties",JSONObject()
                    .put("translations",JSONObject().put("type","ARRAY").put("items",item)))
                    .put("required",JSONArray().put("translations")))
            return request.toString().also{require(it.toByteArray(Charsets.UTF_8).size<=2*1024*1024){
                "Hội thoại và từ điển quá lớn cho một yêu cầu; nguồn đã lưu, chưa gửi dữ liệu."
            }}
        }

        internal fun parseResponse(body: String, batch: VideoTranslationPlan.Batch, glossary: String,
                                   model: String, elapsedMs: Long = 0, quotaWaitMs: Long = 0): Result {
            var reason = VideoResponseFailureReason.ENVELOPE
            try {
                reason = VideoResponseFailureReason.SIZE_LIMIT
                require(if(batch.fullDialogue)body.toByteArray(Charsets.UTF_8).size<=2*1024*1024 else body.length<=512*1024)
                reason = VideoResponseFailureReason.ENVELOPE
                checkJsonStringEncoding(body)
                val root = strictJsonObject(body)
                if (root.optJSONObject("promptFeedback")?.optString("blockReason").orEmpty()
                        .let { it.isNotBlank() && it != "BLOCK_REASON_UNSPECIFIED" })
                    throw VideoApiException("TEXT_BLOCKED", detail = "Dịch vụ từ chối nhóm nội dung; bản dịch trước được giữ.")
                val candidates = root.getJSONArray("candidates")
                require(candidates.length() == 1)
                val candidate = candidates.getJSONObject(0)
                if (candidate.optString("finishReason") in setOf("SAFETY", "RECITATION", "BLOCKLIST", "PROHIBITED_CONTENT", "SPII"))
                    throw VideoApiException("TEXT_BLOCKED", detail = "Dịch vụ từ chối nhóm nội dung; bản dịch trước được giữ.")
                reason = VideoResponseFailureReason.FINISH_REASON
                require(candidate.optString("finishReason") in setOf("", "STOP", "MAX_TOKENS"))
                val truncated = (batch.fullDialogue || batch.compactTargets) && candidate.optString("finishReason") == "MAX_TOKENS"
                reason = VideoResponseFailureReason.EMPTY_CONTENT
                val allowEmptyCutoff = batch.compactTargets && truncated
                val parts = if (allowEmptyCutoff)
                    candidate.optJSONObject("content")?.optJSONArray("parts") ?: JSONArray()
                else candidate.getJSONObject("content").getJSONArray("parts")
                val raw = buildString { for (i in 0 until parts.length()) {
                    val part = parts.getJSONObject(i)
                    if (!part.optBoolean("thought", false)) append(part.optString("text"))
                } }
                require(raw.isNotBlank() || allowEmptyCutoff)
                reason = VideoResponseFailureReason.JSON_SYNTAX
                val sources = batch.cueIds.zip(batch.texts).toMap()
                val rows = if (allowEmptyCutoff && raw.isBlank()) JSONArray() else responseRows(raw, truncated, sources.keys)
                reason = VideoResponseFailureReason.SCHEMA
                require(rows.length() <= batch.cueIds.size)
                val seen = HashSet<String>()
                val accepted = linkedMapOf<String, String>()
                val terms = PhoneTranslationCache.parseGlossary(glossary)
                for (index in 0 until rows.length()) {
                    val row = rows.getJSONObject(index)
                    val id = row.get("id") as? String ?: error("Invalid ID type")
                    if (!sources.containsKey(id)) throw InvalidResponsePart(VideoResponseFailureReason.UNKNOWN_ID)
                    if (!seen.add(id)) throw InvalidResponsePart(VideoResponseFailureReason.DUPLICATE_ID)
                    val rawTranslation = row.opt("translation") as? String ?: continue
                    val text = rawTranslation.trim()
                    if (text.isBlank() || text.length > 8000) continue
                    val source = sources.getValue(id)
                    val processed = runCatching {
                        TranslationOutputGuard.validateModelOutput("zh", listOf(source), listOf(text), terms)
                        StandaloneTranslator.applyGlossaryPostProcess(listOf(source), listOf(text), glossary, enrichWithBank = false).single()
                    }.getOrNull() ?: continue
                    accepted[id] = processed
                }
                // Even valid closing JSON can contain a sentence cut by the token budget.
                // Return order is independent of target order: keep the final RETURNED row
                // pending when every requested ID appeared, rather than guess the target ID.
                if(truncated && accepted.size==batch.cueIds.size && rows.length()>0)
                    accepted.remove(rows.getJSONObject(rows.length()-1).getString("id"))
                return Result(accepted, batch.cueIds.filterNot(accepted::containsKey), model, elapsedMs,
                    quotaWaitMs, GeminiGenerationMetrics.fromResponse(body),truncated=truncated)
            } catch (error: VideoApiException) { throw error }
            catch (error: Exception) {
                val safeReason = (error as? InvalidResponsePart)?.reason ?: reason
                throw VideoApiException("TEXT_INVALID_RESPONSE", splitAllowed = !batch.fullDialogue,
                    detail = "${safeReason.label}. Bản dịch trước và nguồn được giữ.", responseReason = safeReason)
            }
        }

        private class InvalidResponsePart(val reason: VideoResponseFailureReason) : Exception()

        /** JSONObject accepts relaxed syntax, trailing content and repeated member names. */
        private fun strictJsonObject(text: String): JSONObject {
            JsonReader(StringReader(text)).use { reader ->
                require(reader.peek() == JsonToken.BEGIN_OBJECT)
                reader.consumeJsonValue()
                require(reader.peek() == JsonToken.END_DOCUMENT)
            }
            return JSONObject(text)
        }

        private fun checkJsonStringEncoding(text: String) {
            // Android JsonReader decodes some invalid string escapes even in non-lenient mode.
            var quoted = false
            var escaped = false
            var hexDigits = 0
            for (char in text) when {
                hexDigits > 0 -> {
                    require(char in '0'..'9' || char in 'a'..'f' || char in 'A'..'F')
                    hexDigits--
                }
                escaped -> {
                    require(char in "\"\\/bfnrtu")
                    if (char == 'u') hexDigits = 4
                    escaped = false
                }
                char == '"' -> quoted = !quoted
                quoted -> {
                    require(char >= ' ')
                    escaped = char == '\\'
                }
            }
        }

        private fun JsonReader.consumeJsonValue(depth: Int = 0, onRootId: ((String) -> Unit)? = null) {
            require(depth <= 32)
            when (peek()) {
                JsonToken.BEGIN_OBJECT -> {
                    beginObject()
                    val names = HashSet<String>()
                    while (hasNext()) {
                        val name = nextName()
                        if (!names.add(name)) throw InvalidResponsePart(
                            if (name == "id") VideoResponseFailureReason.DUPLICATE_ID else VideoResponseFailureReason.SCHEMA)
                        if (onRootId != null && name == "id") {
                            if (peek() != JsonToken.STRING) throw InvalidResponsePart(VideoResponseFailureReason.SCHEMA)
                            onRootId(nextString())
                        } else consumeJsonValue(depth + 1)
                    }
                    endObject()
                }
                JsonToken.BEGIN_ARRAY -> {
                    beginArray()
                    while (hasNext()) consumeJsonValue(depth + 1)
                    endArray()
                }
                JsonToken.STRING, JsonToken.NUMBER -> nextString()
                JsonToken.BOOLEAN -> nextBoolean()
                JsonToken.NULL -> nextNull()
                else -> throw InvalidResponsePart(VideoResponseFailureReason.JSON_SYNTAX)
            }
        }

        /** Only a provider-declared token cutoff permits accepting complete prefix objects.
         * No guessed IDs, string repair, prose extraction or salvage of malformed complete rows. */
        private fun responseRows(raw: String, truncated: Boolean, targetIds: Set<String>): JSONArray {
            val json=VideoApiRecovery.jsonText(raw)
            // Also validate what is visible in a cut-off tail before salvaging complete rows.
            checkJsonStringEncoding(json)
            val complete = try { strictJsonObject(json) }
            catch (error: InvalidResponsePart) { throw error }
            catch (error: Exception) {
                if (!truncated) throw error
                null
            }
            if (complete != null) return complete.optJSONArray("translations")
                ?: throw InvalidResponsePart(VideoResponseFailureReason.SCHEMA)
            if (!truncated) throw InvalidResponsePart(VideoResponseFailureReason.JSON_SYNTAX)
            val prefix=Regex("^\\s*\\{\\s*\"translations\"\\s*:\\s*\\[").find(json)
            require(prefix!=null){"Unexpected truncated response shape"}
            val rows=JSONArray();var position=prefix.range.last+1;var afterComma=false
            while(true){
                while(position<json.length && json[position].isWhitespace())position++
                if(position==json.length)return rows
                if(json[position]==']'){
                    require(!afterComma){"Trailing comma is not a truncated row"}
                    require(json.substring(position+1).trim().let{it.isEmpty() || it=="}"})
                    return rows
                }
                require(json[position]=='{'){"Invalid truncated row"}
                afterComma=false
                val start=position;var depth=0;var string=false;var escaped=false
                while(position<json.length){
                    val c=json[position++]
                    if(string){if(escaped)escaped=false else if(c=='\\')escaped=true else if(c=='\"')string=false}
                    else when(c){'\"'->string=true;'{'->depth++;'}'->{depth--;if(depth==0)break}}
                }
                val row = json.substring(start, position)
                if (depth != 0 || string) {
                    // A cut row cannot be committed, but its already-complete ID can expose
                    // an ambiguous response. Reject that evidence before saving earlier rows.
                    try {
                        JsonReader(StringReader(row)).use { reader ->
                            reader.consumeJsonValue { id ->
                                if (id !in targetIds) throw InvalidResponsePart(VideoResponseFailureReason.UNKNOWN_ID)
                                if ((0 until rows.length()).any { rows.getJSONObject(it).opt("id") == id })
                                    throw InvalidResponsePart(VideoResponseFailureReason.DUPLICATE_ID)
                            }
                        }
                    } catch (_: IOException) { /* An unfinished value cannot be committed. */ }
                    return rows
                }
                rows.put(strictJsonObject(row))
                while(position<json.length && json[position].isWhitespace())position++
                if(position==json.length)return rows
                if(json[position]==']')continue
                require(json[position++]==','){"Invalid row separator"}
                afterComma=true
            }
        }
    }
}
