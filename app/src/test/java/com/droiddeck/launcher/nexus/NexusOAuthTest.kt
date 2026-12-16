package com.droiddeck.launcher.nexus

import android.content.Context
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import com.droiddeck.launcher.BuildConfig
import com.droiddeck.launcher.stores.CredentialCipher
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import javax.crypto.spec.SecretKeySpec

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class NexusOAuthTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val posts = mutableListOf<Pair<String, Map<String, String>>>()
    private var now = 1_000_000L
    private val user = NexusApi.User("Tester", premium = false, avatar = null)

    @Before fun setUp() {
        File(context.filesDir, "nexus").deleteRecursively()
        NexusAccount.signOut(context)
        NexusAccount.keys = CredentialCipher.KeyProvider { SecretKeySpec(ByteArray(32) { it.toByte() }, "AES") }
        NexusAccount.clock = { now }
        NexusOAuth.clock = { now }
        NexusOAuth.whoAmI = { user }
        NexusAccount.whoAmI = { user }
        NexusOAuth.post = { url, fields -> posts += url to fields; """{"access_token":"AT1","refresh_token":"RT1","expires_in":3600}""" }
        NexusAccount.renew = { NexusOAuth.refresh(it) }
    }

    @After fun tearDown() {
        NexusAccount.signOut(context)
        NexusOAuth.cancel(context)
        NexusAccount.clock = System::currentTimeMillis
        NexusOAuth.clock = System::currentTimeMillis
        NexusOAuth.post = NexusApi::postForm
        NexusOAuth.whoAmI = NexusApi::userInfo
        NexusAccount.whoAmI = NexusApi::userInfo
        NexusAccount.keys = CredentialCipher.Keystore
    }

    private fun callback(query: String) = Uri.parse("${NexusOAuth.REDIRECT}?$query")

    private fun started(): Uri = Uri.parse(NexusOAuth.start(context))

    @Test fun theChallengeIsRfc7636sS256() {
        assertEquals("E9Melhoa2OwvFrEMTJguCHaoeK1t8URWbuGJSstw-cM", NexusOAuth.challenge("dBjftJeZ4CVP-mB92K27uhbUJU1p1r_wW1gFWFOEjXk"))
    }

    @Test fun theAuthorizePageAsksForACodeWithPkce() {
        val page = started()
        assertEquals("https://users.nexusmods.com/oauth/authorize", page.buildUpon().clearQuery().build().toString())
        assertEquals("code", page.getQueryParameter("response_type"))
        assertEquals("S256", page.getQueryParameter("code_challenge_method"))
        assertEquals("openid profile email", page.getQueryParameter("scope"))
        assertEquals(NexusOAuth.REDIRECT, page.getQueryParameter("redirect_uri"))
        assertTrue(NexusOAuth.status.value is NexusOAuth.Status.Waiting)
    }

    @Test fun onlyTheCallbackIsTakenForOne() {
        assertTrue(NexusOAuth.isCallback(callback("code=x&state=y")))
        assertFalse(NexusOAuth.isCallback(Uri.parse("nxm://skyrimspecialedition/mods/1/files/2?key=k&expires=1")))
        assertFalse(NexusOAuth.isCallback(Uri.parse("droiddeck://settings/nexus")))
    }

    @Test fun theRedirectIsTheOneNexusRegisteredAndIsNotADownloadLink() {
        assertEquals("nxm://oauth/callback", NexusOAuth.REDIRECT)
        assertTrue(NexusOAuth.isCallback(callback("code=x&state=y")))
        assertNull(NexusInstaller.parseLink(callback("code=x&state=y")))
    }

    @Test fun aDefaultBuildUsesTheRegisteredClient() {
        // A build given its own -PnexusOAuthClient, or a suffixed dev build, is not the default one.
        assumeTrue(BuildConfig.NEXUS_OAUTH_CLIENT_IS_DEFAULT)
        assertEquals("droiddeck", BuildConfig.NEXUS_OAUTH_CLIENT)
        assertEquals("droiddeck", NexusOAuth.client)
    }

    @Test fun theCallbackSignsIn() {
        val page = started()
        NexusOAuth.complete(context, callback("code=CODE&state=${page.getQueryParameter("state")}"))

        val (url, fields) = posts.single()
        assertEquals("https://users.nexusmods.com/oauth/token", url)
        assertEquals("authorization_code", fields["grant_type"])
        assertEquals("CODE", fields["code"])
        assertEquals(page.getQueryParameter("code_challenge"), NexusOAuth.challenge(fields.getValue("code_verifier")))
        assertEquals("AT1", (NexusAccount.credential(context) as NexusApi.Credential.Bearer).token)
        assertEquals("Tester", NexusAccount.user.value?.name)
        assertTrue(NexusOAuth.status.value is NexusOAuth.Status.Idle)
    }

    @Test fun aCallbackForAnotherRequestIsIgnoredAndTheWaitingOneStillFinishes() {
        val state = started().getQueryParameter("state")
        NexusOAuth.complete(context, callback("code=CODE&state=someone-else"))
        assertTrue(NexusOAuth.status.value is NexusOAuth.Status.Waiting)
        assertTrue(posts.isEmpty())
        assertNull(NexusAccount.credential(context))
        NexusOAuth.complete(context, callback("code=CODE&state=$state"))
        assertEquals("AT1", (NexusAccount.credential(context) as NexusApi.Credential.Bearer).token)
    }

    @Test fun aRepeatedCallbackDoesNotDropTheSignInStillFinishing() {
        val state = started().getQueryParameter("state")
        NexusOAuth.post = { _, _ ->
            NexusOAuth.complete(context, callback("code=CODE&state=$state"))
            """{"access_token":"AT1","refresh_token":"RT1","expires_in":3600}"""
        }
        NexusOAuth.complete(context, callback("code=CODE&state=$state"))
        assertEquals("AT1", (NexusAccount.credential(context) as NexusApi.Credential.Bearer).token)
        assertTrue(NexusOAuth.status.value is NexusOAuth.Status.Idle)
    }

    @Test fun aLateCallbackAfterARestartStillShowsItsFailure() {
        val state = started().getQueryParameter("state")
        val pending = File(context.filesDir, "nexus/oauth-pending.json")
        val saved = pending.readText()
        NexusOAuth.cancel(context)
        pending.writeText(saved)
        now += 11 * 60_000L
        NexusOAuth.complete(context, callback("code=CODE&state=$state"))
        assertTrue(NexusOAuth.status.value is NexusOAuth.Status.Failed)
        assertTrue(posts.isEmpty())
    }

    @Test fun aCallbackAfterCancelChangesNothing() {
        val state = started().getQueryParameter("state")
        NexusOAuth.cancel(context)
        NexusOAuth.complete(context, callback("code=CODE&state=$state"))
        assertTrue(NexusOAuth.status.value is NexusOAuth.Status.Idle)
        assertTrue(posts.isEmpty())
        assertNull(NexusAccount.credential(context))
    }

    @Test fun aSignInCancelledWhileItsCodeIsTradedSavesNothing() {
        val state = started().getQueryParameter("state")
        NexusOAuth.post = { _, _ -> NexusOAuth.cancel(context); """{"access_token":"AT1","refresh_token":"RT1","expires_in":3600}""" }
        NexusOAuth.complete(context, callback("code=CODE&state=$state"))
        assertNull(NexusAccount.credential(context))
        assertTrue(NexusOAuth.status.value is NexusOAuth.Status.Idle)
    }

    @Test fun aNewerSignInKeepsItsWaitWhenAnOlderOneFails() {
        val first = started().getQueryParameter("state")
        NexusOAuth.post = { _, _ -> started(); throw NexusApi.HttpError(400, "invalid_grant") }
        NexusOAuth.complete(context, callback("code=CODE&state=$first"))
        assertTrue(NexusOAuth.status.value is NexusOAuth.Status.Waiting)
    }

    @Test fun aRenewalDoesNotHandOverAnAccountThatChangedMeanwhile() {
        NexusAccount.signIn(context, NexusAccount.Tokens("AT0", "RT0", now + 10_000), user)
        NexusAccount.renew = { NexusAccount.signOut(context); NexusAccount.Tokens("AT9", "RT9", now + 3_600_000) }
        assertThrows(NexusApi.HttpError::class.java) { NexusAccount.credential(context) }
        assertNull(NexusAccount.credential(context))
    }

    @Test fun aCallbackIsHonouredOnce() {
        val state = started().getQueryParameter("state")
        NexusOAuth.complete(context, callback("code=CODE&state=$state"))
        NexusAccount.signOut(context)
        NexusOAuth.complete(context, callback("code=CODE&state=$state"))
        assertEquals(1, posts.size)
        assertNull(NexusAccount.credential(context))
    }

    @Test fun aLateCallbackIsRefused() {
        val state = started().getQueryParameter("state")
        now += 11 * 60_000L
        NexusOAuth.complete(context, callback("code=CODE&state=$state"))
        assertTrue(NexusOAuth.status.value is NexusOAuth.Status.Failed)
        assertTrue(posts.isEmpty())
    }

    @Test fun aRefusalFromTheSiteShowsItsReason() {
        val state = started().getQueryParameter("state")
        NexusOAuth.complete(context, callback("error=access_denied&error_description=The%20user%20denied&state=$state"))
        assertEquals("The user denied", (NexusOAuth.status.value as NexusOAuth.Status.Failed).message)
    }

    @Test fun anExpiredTokenIsRenewedKeepingTheRefreshToken() {
        NexusAccount.signIn(context, NexusAccount.Tokens("OLD", "RT0", now + 30_000), user)
        NexusOAuth.post = { url, fields -> posts += url to fields; """{"access_token":"AT2","expires_in":3600}""" }

        assertEquals("AT2", (NexusAccount.credential(context) as NexusApi.Credential.Bearer).token)
        assertEquals("refresh_token", posts.single().second["grant_type"])
        assertEquals("RT0", posts.single().second["refresh_token"])

        now += 3600_000L
        assertEquals("AT2", (NexusAccount.credential(context) as NexusApi.Credential.Bearer).token)
        assertEquals("RT0", posts.last().second["refresh_token"])
    }

    @Test fun aRenewalTheSiteRefusesSignsOut() {
        NexusAccount.signIn(context, NexusAccount.Tokens("OLD", "RT0", now - 1), user)
        NexusOAuth.post = { _, _ -> throw NexusApi.HttpError(400, "invalid_grant") }
        assertThrows(NexusApi.HttpError::class.java) { NexusAccount.credential(context) }
        assertNull(NexusAccount.credential(context))
        assertNull(NexusAccount.user.value)
    }

    @Test fun aPersonalKeyIsStillUsedAsIs() {
        File(context.filesDir, "nexus").mkdirs()
        File(context.filesDir, "nexus/account.json").writeText(
            org.json.JSONObject().put("key", CredentialCipher.seal("PERSONAL", NexusAccount.keys)).toString())
        assertEquals("PERSONAL", (NexusAccount.credential(context) as NexusApi.Credential.Key).key)
    }
}
