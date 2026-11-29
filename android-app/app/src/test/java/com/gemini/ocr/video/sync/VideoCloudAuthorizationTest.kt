package com.gemini.ocr.video.sync

import android.app.Activity
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import androidx.work.WorkManager
import com.google.android.gms.auth.api.identity.AuthorizationResult
import com.google.android.gms.common.api.ApiException
import com.google.android.gms.common.api.Status
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.IOException

/** Offline Google callback/userinfo contracts; not a real Google account authorization. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk=[28])
class VideoCloudAuthorizationTest {
    private lateinit var context:Context
    private lateinit var server:MockWebServer
    @Before fun setup(){
        context=ApplicationProvider.getApplicationContext()
        context.getSharedPreferences("video-google-sync",Context.MODE_PRIVATE).edit().clear().commit()
        runCatching{WorkManager.initialize(context,Configuration.Builder().setMinimumLoggingLevel(android.util.Log.ERROR).build())}
        server=MockWebServer();server.start()
    }
    @After fun close(){server.shutdown()}
    @Suppress("DEPRECATION")
    private fun result(scopes: List<String> = listOf(VideoCloudSync.APPDATA_SCOPE), token: String? = "offline-test-token",
                       pending: PendingIntent? = null) = AuthorizationResult(null, token, null, scopes, null, pending)
    private fun sync(decoder:(Intent)->AuthorizationResult = {result()})=
        VideoCloudSync(context,userInfoUrl=server.url("/userinfo"),authorizationResultFromIntent=decoder)
    private suspend fun failure(block:suspend ()->Unit):IOException {
        try{block();fail("authorization must fail")}catch(e:IOException){return e}
        throw AssertionError("unreachable")
    }
    @Test fun cancelledActivityStillParsesGoogleDeveloperErrorAndPersistsSpecificCode()=runBlocking {
        var parsed=false
        val sync=sync{parsed=true;throw ApiException(Status(10,"sensitive-server-text"))}
        val error=failure{sync.completeAuthorization(Intent(),Activity.RESULT_CANCELED)}
        assertTrue(parsed)
        assertTrue(error.message.orEmpty().contains("callback/10"))
        assertTrue(error.message.orEmpty().contains(context.packageName))
        assertFalse(error.message.orEmpty().contains("sensitive-server-text"))
        assertTrue(sync.state.value.authorizationRequired)
        assertEquals(error.message,sync.state.value.message)
        assertTrue(sync.state.value.accountEmail.isBlank())
    }
    @Test fun emptyCancelledResultReportsCallbackCodeRatherThanLeavingStaleStatus()=runBlocking {
        val sync=sync()
        val error=failure{sync.completeAuthorization(null,Activity.RESULT_CANCELED)}
        assertTrue(error.message.orEmpty().contains("NO_RESULT_0"))
        assertEquals(error.message,sync.state.value.message)
        assertTrue(sync.state.value.authorizationRequired)
        assertEquals(0,server.requestCount)
    }
    @Test fun verifiedGoogleResultCommitsAccountAndDoesNotEnableUploads()=runBlocking {
        server.enqueue(MockResponse().setBody("""{"email":"verified@example.com"}"""))
        val sync=sync()
        sync.completeAuthorization(Intent(),Activity.RESULT_OK)
        assertEquals("verified@example.com",sync.state.value.accountEmail)
        assertFalse(sync.state.value.authorizationRequired)
        assertFalse(sync.state.value.enabled)
        assertTrue(sync.state.value.message.startsWith("Đã kết nối Google Drive"))
        assertEquals("Bearer offline-test-token",server.takeRequest().getHeader("Authorization"))
        val prefs=context.getSharedPreferences("video-google-sync",Context.MODE_PRIVATE)
        assertFalse(prefs.all.values.any{it.toString().contains("offline-test-token")})
    }
    @Test fun partialConsentWithoutDriveCannotBecomeConnectedOrContactUserinfo()=runBlocking {
        val sync=sync{result(scopes=listOf("openid","email"))}
        val error=failure{sync.completeAuthorization(Intent())}
        assertTrue(error.message.orEmpty().contains("DRIVE_SCOPE_MISSING"))
        assertTrue(sync.state.value.accountEmail.isBlank())
        assertEquals(0,server.requestCount)
    }
    @Test fun missingAccessTokenCannotBecomeConnected()=runBlocking {
        val sync=sync{result(token="")}
        assertTrue(failure{sync.completeAuthorization(Intent())}.message.orEmpty().contains("NO_ACCESS_TOKEN"))
        assertTrue(sync.state.value.accountEmail.isBlank())
        assertEquals(0,server.requestCount)
    }
    @Test fun userinfoHttpFailureShowsSafeStatusAndPreservesPreviouslyVerifiedAccount()=runBlocking {
        context.getSharedPreferences("video-google-sync",Context.MODE_PRIVATE).edit()
            .putString("account","previous@example.com").commit()
        server.enqueue(MockResponse().setResponseCode(403).setBody("private-debug-body"))
        val sync=sync()
        val error=failure{sync.completeAuthorization(Intent())}
        assertTrue(error.message.orEmpty().contains("USERINFO_HTTP_403"))
        assertFalse(error.message.orEmpty().contains("private-debug-body"))
        assertEquals("previous@example.com",sync.state.value.accountEmail)
        assertFalse(sync.state.value.authorizationRequired)
    }
    @Test fun malformedUserinfoCannotCommitAnAccount()=runBlocking {
        server.enqueue(MockResponse().setBody("""{"sub":"not-an-email"}"""))
        val sync=sync()
        assertTrue(failure{sync.completeAuthorization(Intent())}.message.orEmpty().contains("USERINFO_INVALID"))
        assertTrue(sync.state.value.accountEmail.isBlank())
    }
    @Test fun internalCallbackErrorIsAmbiguousAndKeepsPreviousConsent() = runBlocking {
        rememberPreviousAccount()
        val sync = sync { throw ApiException(Status(8, "private-provider-detail")) }
        val playback = sync.playbackAccountGuard("previous@example.com")
        val error = failure { sync.completeAuthorization(Intent(), Activity.RESULT_CANCELED) }
        assertTrue(error.message.orEmpty().contains("callback/8"))
        assertTrue(error.message.orEmpty().contains("chưa xác định nguyên nhân"))
        assertFalse(error.message.orEmpty().contains("private-provider-detail"))
        assertNull(error.cause)
        assertEquals("previous@example.com", sync.state.value.accountEmail)
        assertTrue(sync.state.value.enabled)
        assertFalse(sync.state.value.authorizationRequired)
        playback()
        assertEquals(0, server.requestCount)
    }

    @Test fun cancelledActivityNeverVerifiesEvenWhenIntentLooksSuccessful() = runBlocking {
        rememberPreviousAccount()
        val sync = sync()
        val error = failure { sync.completeAuthorization(Intent(), Activity.RESULT_CANCELED) }
        assertTrue(error.message.orEmpty().contains("CANCELLED_0"))
        assertEquals("previous@example.com", sync.state.value.accountEmail)
        assertTrue(sync.state.value.enabled)
        assertFalse(sync.state.value.authorizationRequired)
        assertEquals(0, server.requestCount)
    }

    @Test fun verifiedSwitchChangesAccountWithoutTransferringUploadConsent() = runBlocking {
        rememberPreviousAccount()
        server.enqueue(MockResponse().setBody("""{"email":"next@example.com"}"""))
        val sync = sync()
        val oldPlayback = sync.playbackAccountGuard("previous@example.com")
        sync.completeAuthorization(Intent())
        assertEquals("next@example.com", sync.state.value.accountEmail)
        assertFalse(sync.state.value.enabled)
        assertFalse(sync.state.value.authorizationRequired)
        try { oldPlayback(); fail("Previous playback session must be invalidated") }
        catch (error: DrivePlaybackException) { assertEquals(DrivePlaybackFailure.ACCOUNT, error.failure) }
    }

    @Test fun rejectedDriveTokenIsClearedAndRefreshedExactlyOnce() = runBlocking {
        rememberPreviousAccount()
        server.enqueue(MockResponse().setResponseCode(401))
        server.enqueue(MockResponse().setBody("""{"files":[]}"""))
        val cleared = mutableListOf<String>()
        var requests = 0
        val sync = VideoCloudSync(context, driveApi = server.url("/drive/v3/"),
            requestAuthorization = { request ->
                assertEquals("previous@example.com", request.account?.name)
                assertEquals(setOf(VideoCloudSync.APPDATA_SCOPE, "openid", "email"),
                    request.requestedScopes.map { it.scopeUri }.toSet())
                result(token = "fake-token-${++requests}")
            }, clearRejectedToken = { cleared += it })
        assertTrue(sync.listCloud().isEmpty())
        assertEquals(2, requests)
        assertEquals(listOf("fake-token-1"), cleared)
        assertEquals("Bearer fake-token-1", server.takeRequest().getHeader("Authorization"))
        assertEquals("Bearer fake-token-2", server.takeRequest().getHeader("Authorization"))
        assertEquals("previous@example.com", sync.state.value.accountEmail)
        assertFalse(sync.state.value.authorizationRequired)
        assertFalse(context.getSharedPreferences("video-google-sync", Context.MODE_PRIVATE).all.values
            .any { it.toString().contains("fake-token") })
    }

    @Test fun repeated401RequiresExplicitAuthorizationAndStopsFurtherRequests() = runBlocking {
        rememberPreviousAccount()
        repeat(2) { server.enqueue(MockResponse().setResponseCode(401)) }
        var requests = 0
        var clears = 0
        val sync = VideoCloudSync(context, driveApi = server.url("/drive/v3/"),
            requestAuthorization = { result(token = "fixture-${++requests}") }, clearRejectedToken = { clears++ })
        assertTrue(failure { sync.listCloud() } is DriveAuthorizationRequired)
        assertTrue(sync.state.value.authorizationRequired)
        assertTrue(sync.state.value.enabled)
        assertTrue(failure { sync.listCloud() } is DriveAuthorizationRequired)
        assertEquals(2, requests)
        assertEquals(1, clears)
        assertEquals(2, server.requestCount)
        assertTrue(sync.runQueued("unread-while-auth-required", "previous@example.com"))
    }

    @Test fun offlineRefreshRetainsVerifiedAccountAndDoesNotRequireConsent() = runBlocking {
        rememberPreviousAccount()
        val sync = VideoCloudSync(context, driveApi = server.url("/drive/v3/"),
            requestAuthorization = { throw ApiException(Status(7, "private-network-error")) })
        val error = failure { sync.listCloud() }
        assertTrue(error.message.orEmpty().contains("refresh/7"))
        assertFalse(error.message.orEmpty().contains("private-network-error"))
        assertEquals("previous@example.com", sync.state.value.accountEmail)
        assertTrue(sync.state.value.enabled)
        assertFalse(sync.state.value.authorizationRequired)
        assertEquals(0, server.requestCount)
    }

    @Test fun missingDriveGrantOnSilentRefreshStopsBeforeNetwork() = runBlocking {
        rememberPreviousAccount()
        var requests = 0
        val sync = VideoCloudSync(context, driveApi = server.url("/drive/v3/"),
            requestAuthorization = { requests++; result(scopes = listOf("openid", "email")) })
        assertTrue(failure { sync.listCloud() } is DriveAuthorizationRequired)
        assertTrue(sync.state.value.authorizationRequired)
        assertEquals("previous@example.com", sync.state.value.accountEmail)
        assertEquals(1, requests)
        assertEquals(0, server.requestCount)
    }

    @Test fun lateTokenFromPreviousAccountCannotReachDriveAfterAccountSwitch() = runBlocking {
        rememberPreviousAccount()
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val sync = VideoCloudSync(context, driveApi = server.url("/drive/v3/"), requestAuthorization = {
            entered.complete(Unit)
            release.await()
            result()
        })
        val oldOperation = async { failure { sync.listCloud() } }
        withTimeout(5_000) { entered.await() }
        sync.rememberVerifiedAccount("next@example.com")
        release.complete(Unit)
        assertTrue(oldOperation.await() is DriveAccountChanged)
        assertEquals("next@example.com", sync.state.value.accountEmail)
        assertFalse(sync.state.value.authorizationRequired)
        assertFalse(sync.state.value.enabled)
        assertEquals(0, server.requestCount)
    }

    @Test fun lateConsentAfterDisconnectCannotRebindTheDevice() = runBlocking {
        rememberPreviousAccount()
        val pending = PendingIntent.getActivity(context, 41, Intent(), PendingIntent.FLAG_IMMUTABLE)
        val sync = VideoCloudSync(context, userInfoUrl = server.url("/userinfo"),
            authorizationResultFromIntent = { result() }, requestAuthorization = { result(pending = pending) })
        assertEquals(pending, sync.authorize())
        sync.disconnect()
        assertTrue(failure { sync.completeAuthorization(Intent()) } is DriveAccountChanged)
        assertTrue(sync.state.value.accountEmail.isBlank())
        assertFalse(sync.state.value.enabled)
        assertEquals(0, server.requestCount)
    }

    private fun rememberPreviousAccount() {
        context.getSharedPreferences("video-google-sync", Context.MODE_PRIVATE).edit()
            .putString("account", "previous@example.com").putBoolean("enabled", true).commit()
    }

    @Test fun oversizedUserinfoIsRejectedBeforeAccountCommit()=runBlocking {
        server.enqueue(MockResponse().setBody("x".repeat(65537)))
        val sync=sync()
        assertTrue(failure{sync.completeAuthorization(Intent())}.message.orEmpty().contains("USERINFO_TOO_LARGE"))
        assertTrue(sync.state.value.accountEmail.isBlank())
    }
}
