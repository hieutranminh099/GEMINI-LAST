package com.gemini.ocr.video

import android.net.Uri
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import com.gemini.ocr.ui.StatusNotice
import com.gemini.ocr.video.sync.CloudVideoSnapshot
import com.gemini.ocr.video.sync.VideoCloudSync
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun rememberVideoSourceUnavailable(project: VideoProject?): State<Boolean?> {
    val context = LocalContext.current
    val lifecycle = (context as? ComponentActivity)?.lifecycle
    var checks by remember { mutableIntStateOf(0) }
    DisposableEffect(lifecycle) {
        val observer = LifecycleEventObserver { _, event -> if (event == Lifecycle.Event.ON_RESUME) checks++ }
        lifecycle?.addObserver(observer)
        onDispose { lifecycle?.removeObserver(observer) }
    }
    return produceState<Boolean?>(null, project?.uri, project?.stage, checks) {
        value = null
        value = project?.let { withContext(Dispatchers.IO) { VideoSourceRecovery.isUnavailable(context, Uri.parse(it.uri)) } }
    }
}

@Composable
internal fun VideoSourceRecoveryPanel(
    project: VideoProject, jobs: VideoJobs, enabled: Boolean, onStatus: (String, Boolean) -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val unavailable by rememberVideoSourceUnavailable(project)
    val sync = remember { VideoCloudSync.get(context) }
    val drive by sync.state.collectAsState()
    var confirmLocal by rememberSaveable(project.id) { mutableStateOf(false) }
    var pickingUri by rememberSaveable(project.id) { mutableStateOf("") }
    var working by remember(project.id) { mutableStateOf(false) }
    var backups by remember(project.id) { mutableStateOf<List<CloudVideoSnapshot>>(emptyList()) }
    var backupAccount by remember(project.id) { mutableStateOf("") }

    fun action(block: suspend () -> Unit) { scope.launch {
        working = true
        try { block() }
        catch (cancel: CancellationException) { throw cancel }
        catch (e: Exception) { onStatus(e.message ?: "Chưa liên kết được video nguồn. Tiến độ đã lưu được giữ.", true) }
        finally { working = false }
    } }
    suspend fun relink(expected: String, selected: Uri) {
        jobs.relinkSource(project.id, expected, selected, confirmedOriginal = true)
        onStatus("Đã chọn lại video nguồn. Phụ đề, mốc thời gian và tiến độ đã lưu được giữ.", false)
    }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { selected ->
        val expected = pickingUri
        pickingUri = ""
        if (selected != null && expected.isNotBlank()) action { relink(expected, selected) }
    }

    if (unavailable == true) Column(Modifier.fillMaxWidth().testTag("video_source_unavailable")) {
        StatusNotice("Không đọc được video nguồn của ${project.title}. Tệp có thể đã bị di chuyển, xóa hoặc mất quyền truy cập.", error = true)
        OutlinedButton(enabled = enabled && !working && pickingUri.isBlank(), onClick = { confirmLocal = true },
            modifier = Modifier.testTag("video_relink_source")) { Text("Chọn lại video nguồn") }
        if (drive.accountEmail.isNotBlank()) OutlinedButton(enabled = enabled && !working && !drive.busy, onClick = {
            val account = drive.accountEmail
            action {
                val copies = sync.listCloud().filter { it.projectId == project.id }
                check(sync.state.value.accountEmail == account) { "Tài khoản Drive đã thay đổi. Mở lại danh sách bản sao." }
                backupAccount = account
                backups = copies
                if (copies.isEmpty()) onStatus("Chưa có bản Drive của video này trong tài khoản đang chọn.", false)
            }
        }, modifier = Modifier.testTag("video_relink_drive")) { Text("Tìm bản Drive của video này") }
        if (working) LinearProgressIndicator(Modifier.fillMaxWidth())
    }

    if (confirmLocal) AlertDialog(onDismissRequest = { confirmLocal = false }, title = { Text("Chọn đúng video gốc") },
        text = { Text("Chọn tệp gốc của ${project.title}. Ứng dụng kiểm tra thời lượng, kích thước và dung lượng nếu đã lưu. Với dự án cũ chưa có mã kiểm tra nội dung, bạn cần xác nhận đây là đúng bản gốc của tập này.") },
        confirmButton = { TextButton(onClick = {
            confirmLocal = false
            pickingUri = project.uri
            picker.launch(arrayOf("video/*"))
        }) { Text("Chọn bản gốc") } }, dismissButton = { TextButton(onClick = { confirmLocal = false }) { Text("Hủy") } })

    val latest = backups.maxByOrNull { it.updatedAt }
    if (latest != null) AlertDialog(onDismissRequest = { backups = emptyList() }, title = { Text("Dùng bản Drive của video này") },
        text = { Text("Tải bản lưu ${latest.title} thành một bản riêng trên máy. Sau khi kiểm tra nguồn, dự án hiện tại sẽ dùng video đã tải và giữ phụ đề đang có.") },
        confirmButton = { TextButton(onClick = {
            val account = backupAccount
            val expected = project.uri
            backups = emptyList()
            action {
                check(sync.state.value.accountEmail == account) { "Tài khoản Drive đã thay đổi. Mở lại danh sách bản sao." }
                val restored = sync.restore(latest)
                check(sync.state.value.accountEmail == account) { "Tài khoản Drive đã thay đổi. Dự án hiện tại vẫn được giữ." }
                relink(expected, Uri.parse(restored.uri))
            }
        }) { Text("Tải và dùng video nguồn") } }, dismissButton = { TextButton(onClick = { backups = emptyList() }) { Text("Hủy") } })
}
