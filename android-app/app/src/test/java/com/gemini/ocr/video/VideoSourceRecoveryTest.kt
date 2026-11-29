package com.gemini.ocr.video

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.pm.ProviderInfo
import android.database.Cursor
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.ParcelFileDescriptor
import androidx.test.core.app.ApplicationProvider
import com.gemini.ocr.batch.BatchItem
import com.gemini.ocr.batch.BatchKind
import com.gemini.ocr.batch.BatchStore
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowContentResolver
import org.robolectric.shadows.ShadowMediaMetadataRetriever
import org.robolectric.shadows.util.DataSource
import java.io.File
import java.security.MessageDigest
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class VideoSourceRecoveryTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val store = VideoStore(context)

    @Test fun movedMediaRequiresTheAttestedBytesAndKeepsTheWholeCheckpoint() = runBlocking {
        val bytes = byteArrayOf(1, 2, 3, 4)
        val before = media(bytes)
        val original = Uri.fromFile(before)
        val project = store.save(project(original).copy(speech = JSONObject().put("sourceSha", sha(bytes))))
        val wrong = Uri.fromFile(media(byteArrayOf(1, 2, 3, 5))).also(::metadata)
        val moved = File(before.parentFile, "renamed-${UUID.randomUUID()}.mp4")
        assertTrue(before.renameTo(moved))
        val selected = Uri.fromFile(moved).also(::metadata)
        assertTrue(VideoSourceRecovery.isUnavailable(context, original))
        val jobs = VideoJobs(context)
        assertTrue(runCatching { jobs.relinkSource(project.id, project.uri, wrong, true) }.exceptionOrNull() is IllegalArgumentException)
        assertEquals(project.json().toString(), store.load(project.id).json().toString())
        val restored = jobs.relinkSource(project.id, project.uri, selected, false)
        assertEquals(selected.toString(), restored.uri)
        assertEquals(selected.toString(), restored.originalSourceUri)
        assertEquals(checkpoint(project), checkpoint(store.load(project.id)))
        assertFalse(VideoSourceRecovery.isUnavailable(context, selected))
        assertTrue(runCatching { jobs.relinkSource(project.id, project.uri, selected, true) }.exceptionOrNull() is IllegalStateException)
    }

    @Test fun deletedLegacyMediaRequiresExplicitOriginalAndExistingSizeAndGeometryChecks() = runBlocking {
        val before = media(byteArrayOf(1, 2, 3))
        val original = Uri.fromFile(before)
        val project = store.save(project(original))
        val batch = BatchStore(context)
        val member = batch.create("Movie", BatchKind.SERIES)
        batch.save(member.copy(items = listOf(BatchItem(project.id, "source.mp4", bytes = before.length()))))
        File(store.folder(project.id), "batch-owner").writeText(member.id)
        assertTrue(before.delete())
        val problem = assertThrows(VideoSourceUnavailable::class.java) { VideoSourceRecovery.requireReadable(context, original) }
        assertEquals("SOURCE_MISSING", VideoStagedPipeline.errorCode(problem))
        val jobs = VideoJobs(context)
        val selected = Uri.fromFile(media(byteArrayOf(1, 2, 3))).also(::metadata)
        val wrongSize = Uri.fromFile(media(byteArrayOf(1, 2))).also(::metadata)
        val wrongGeometry = Uri.fromFile(media(byteArrayOf(1, 2, 3))).also { metadata(it, 1280) }
        assertTrue(runCatching { jobs.relinkSource(project.id, project.uri, selected, false) }.exceptionOrNull() is IllegalArgumentException)
        for (bad in listOf(wrongSize, wrongGeometry)) {
            assertTrue(runCatching { jobs.relinkSource(project.id, project.uri, bad, true) }.exceptionOrNull() is IllegalArgumentException)
            assertEquals(project.json().toString(), store.load(project.id).json().toString())
        }
        val restored = jobs.relinkSource(project.id, project.uri, selected, true)
        assertEquals(checkpoint(project), checkpoint(restored))
        assertEquals(member.id, File(store.folder(restored.id), "batch-owner").readText())
    }

    @Test fun revokedDocumentPermissionIsDistinctAndReselectingTheSameDocumentKeepsProgress() = runBlocking {
        val file = media(byteArrayOf(1, 2, 3))
        val provider = DocumentFixture(file)
        provider.attachInfo(context, ProviderInfo().apply { authority = "source-recovery-fixture" })
        ShadowContentResolver.registerProviderInternal("source-recovery-fixture", provider)
        val uri = Uri.parse("content://source-recovery-fixture/video/original")
        metadata(uri)
        val project = store.save(project(uri))
        assertFalse(VideoSourceRecovery.isUnavailable(context, uri))
        provider.revoked = true
        val problem = assertThrows(VideoSourceUnavailable::class.java) { VideoSourceRecovery.requireReadable(context, uri) }
        assertEquals("SOURCE_PERMISSION", VideoStagedPipeline.errorCode(problem))
        assertFalse(problem.message.orEmpty().contains(uri.toString()))
        provider.revoked = false
        context.contentResolver.takePersistableUriPermission(uri, android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
        val restored = VideoJobs(context).relinkSource(project.id, project.uri, uri, true)
        assertEquals(checkpoint(project), checkpoint(restored))
        assertEquals(uri.toString(), restored.uri)
    }

    private fun project(uri: Uri) = VideoProject(UUID.randomUUID().toString(), "Tập thử", uri.toString(),
        4000L, 640, 360, sourceMode = VideoSourceMode.OCR, stage = VideoStage.PAUSED, scanMs = 1500,
        progress = 37, carry = JSONObject().put("scanLast", 1499),
        cues = listOf(VideoCue("one", 100, 1000, "你好", "Chào bạn", approved = true),
            VideoCue("two", 1100, 1400, "再见", "Tạm biệt")),
        pipeline = VideoPipelineCheckpoint().record(BatchPipelineStage.EXTRACT, "PAUSED", 1500),
        exportedMp4 = File(context.cacheDir, "existing-${UUID.randomUUID()}.mp4").also { it.writeText("saved") }.path)

    private fun checkpoint(project: VideoProject) = project.json().apply {
        remove("uri"); remove("originalSourceUri"); remove("updatedAt")
    }.toString()

    private fun media(bytes: ByteArray) = File.createTempFile("source-recovery-", ".mp4", context.cacheDir).apply { writeBytes(bytes) }

    private fun sha(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private fun metadata(uri: Uri, width: Int = 640) {
        val source = DataSource.toDataSource(context, uri)
        ShadowMediaMetadataRetriever.addMetadata(source, MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH, width.toString())
        ShadowMediaMetadataRetriever.addMetadata(source, MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT, "360")
        ShadowMediaMetadataRetriever.addMetadata(source, MediaMetadataRetriever.METADATA_KEY_DURATION, "4000")
    }

    private class DocumentFixture(private val file: File) : ContentProvider() {
        var revoked = false
        override fun onCreate() = true
        override fun getType(uri: Uri) = "video/mp4"
        override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
            if (revoked) throw SecurityException("fixture revoked")
            return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
        }
        override fun query(uri: Uri, projection: Array<out String>?, selection: String?,
            selectionArgs: Array<out String>?, sortOrder: String?): Cursor? = null
        override fun insert(uri: Uri, values: ContentValues?): Uri? = null
        override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?) = 0
        override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?) = 0
    }
}
