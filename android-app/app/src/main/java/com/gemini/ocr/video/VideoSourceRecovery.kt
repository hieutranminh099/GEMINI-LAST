package com.gemini.ocr.video

import android.content.Context
import android.net.Uri
import com.gemini.ocr.movie.MovieSourceAccess
import com.gemini.ocr.movie.MovieVerifiedMetadata
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException

internal class VideoSourceUnavailable(val code: String, message: String, cause: Exception? = null) :
    IllegalArgumentException("[$code] $message", cause)

/** Recovery compares existing media identity and changes the selected URI only after validation. */
internal object VideoSourceRecovery {
    val failureCodes = setOf("SOURCE_MISSING", "SOURCE_PERMISSION", "SOURCE_UNAVAILABLE")
    private val sha256 = Regex("[0-9a-f]{64}")

    fun requireReadable(context: Context, uri: Uri) {
        try {
            require(uri.scheme in setOf("file", "content")) { "Đường dẫn video nguồn không hợp lệ." }
            val stream = if (uri.scheme == "file") File(requireNotNull(uri.path)).inputStream()
                else context.contentResolver.openInputStream(uri) ?: throw FileNotFoundException()
            stream.use { if (it.read() < 0) throw IOException("Empty media") }
        } catch (e: SecurityException) {
            throw VideoSourceUnavailable("SOURCE_PERMISSION", "Android không có quyền đọc video nguồn. Phụ đề và tiến độ đã lưu được giữ.", e)
        } catch (e: FileNotFoundException) {
            throw VideoSourceUnavailable("SOURCE_MISSING", "Không tìm thấy video nguồn. Tệp có thể đã bị di chuyển hoặc xóa. Tiến độ đã lưu được giữ.", e)
        } catch (e: IOException) {
            throw VideoSourceUnavailable("SOURCE_UNAVAILABLE", "Chưa đọc được video nguồn. Phụ đề và tiến độ đã lưu được giữ.", e)
        } catch (e: IllegalArgumentException) {
            throw VideoSourceUnavailable("SOURCE_UNAVAILABLE", "Không còn truy cập được vị trí video nguồn. Tiến độ đã lưu được giữ.", e)
        }
    }

    fun isUnavailable(context: Context, uri: Uri): Boolean = try {
        requireReadable(context, uri)
        false
    } catch (_: IllegalArgumentException) {
        true
    }

    suspend fun verify(context: Context, project: VideoProject, selected: Uri, size: Long, confirmedOriginal: Boolean) {
        requireReadable(context, selected)
        val expectedHash = project.speech.optString("sourceSha").takeIf(sha256::matches)
            ?: VideoBatchOcrReuse.attestedSourceHash(context, project)
        val original = Uri.parse(project.uri)
        val sameUri = selected.normalizeScheme() == original.normalizeScheme()
        val originalDigest = if (!sameUri && expectedHash == null && !isUnavailable(context, original))
            MovieSourceAccess.inspect(context, original) else null
        require(expectedHash != null || originalDigest != null || confirmedOriginal) {
            "Dự án cũ chưa có mã kiểm tra nội dung video. Xác nhận bạn chọn đúng bản gốc của tập này."
        }
        val verifiedDigest = if (expectedHash != null || originalDigest != null) {
            val digest = MovieSourceAccess.inspect(context, selected)
            require((expectedHash == null || digest.first == expectedHash) && (originalDigest == null || digest == originalDigest)) {
                "Nội dung tệp đã chọn khác video nguồn đã lưu. Chọn đúng bản gốc của tập này."
            }
            digest
        } else null
        if (size > 0) {
            val actualSize = verifiedDigest?.second ?: knownSize(context, selected) ?: MovieSourceAccess.inspect(context, selected).second
            require(size == actualSize) { "Dung lượng tệp đã chọn khác video nguồn. Chọn đúng bản gốc của tập này." }
        }
        val metadata = if (verifiedDigest != null) MovieVerifiedMetadata.process.get(verifiedDigest) { VideoDecoder.metadata(context, selected) }
            else VideoDecoder.metadata(context, selected)
        require(metadata.durationMs == project.durationMs && metadata.width == project.width && metadata.height == project.height) {
            "Thời lượng hoặc kích thước video đã chọn khác nguồn. Chọn đúng bản gốc để giữ các mốc phụ đề."
        }
    }

    private fun knownSize(context: Context, uri: Uri): Long? = when (uri.scheme) {
        "file" -> File(requireNotNull(uri.path)).length().takeIf { it > 0 }
        else -> try {
            context.contentResolver.openAssetFileDescriptor(uri, "r")?.use { it.length.takeIf { bytes -> bytes > 0 } }
        } catch (_: FileNotFoundException) { null }
    }
}
