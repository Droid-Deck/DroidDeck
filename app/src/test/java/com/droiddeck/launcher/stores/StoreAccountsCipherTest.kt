package com.droiddeck.launcher.stores

import android.app.Application
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.security.SecureRandom
import javax.crypto.SecretKey
import javax.crypto.spec.SecretKeySpec

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = Application::class)
class StoreAccountsCipherTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private fun newKey(): SecretKey = SecretKeySpec(ByteArray(32).also { SecureRandom().nextBytes(it) }, "AES")
    private val key = newKey()
    private val fake = CredentialCipher.KeyProvider { key }
    private val broken = CredentialCipher.KeyProvider { throw java.security.KeyStoreException("no keystore") }

    private val creds = JSONObject().put("access_token", "AT-secret-123456").put("refresh_token", "RT-secret-654321")
        .put("account_id", "acct-1").put("display_name", "Someone").put("expires_at", 1_900_000_000_000L)

    private fun file(store: Store) = StoreAccounts.credentialsFile(app, store)

    @Before fun setUp() { StoreAccounts.keys = fake; StoreAccounts.keystoreFailed = false }
    @After fun tearDown() {
        StoreAccounts.keys = CredentialCipher.Keystore; StoreAccounts.keystoreFailed = false
        for (store in Store.entries) StoreAccounts.clear(app, store)
    }

    @Test fun envelopeRoundTrips() {
        val envelope = CredentialCipher.seal(creds.toString(), fake)
        assertEquals(1, envelope.getInt("v"))
        assertEquals("AES/GCM", envelope.getString("alg"))
        assertFalse(envelope.toString().contains("secret"))
        assertEquals(creds.toString(), CredentialCipher.open(envelope, fake))
        assertFalse(envelope.getString("iv") == CredentialCipher.seal(creds.toString(), fake).getString("iv"))
    }

    @Test fun writtenCredentialsAreSealedOnDisk() {
        StoreAccounts.write(app, Store.EPIC, creds)
        val text = file(Store.EPIC).readText()
        assertFalse(text.contains("AT-secret") || text.contains("RT-secret") || text.contains("Someone"))
        assertTrue(CredentialCipher.isEnvelope(JSONObject(text)))
        assertEquals(creds.toString(), StoreAccounts.read(app, Store.EPIC).toString())
        assertEquals("Someone", StoreAccounts.signedInAs(app, Store.EPIC))
        assertFalse(File(file(Store.EPIC).path + ".tmp").exists())
    }

    @Test fun aPlainFileFromAnEarlierBuildIsSealedAndStaysSignedIn() {
        for (store in Store.entries) file(store).writeText(creds.toString())
        File(file(Store.GOG).path + ".tmp").writeText(creds.toString())

        StoreAccounts.encryptAll(app)

        for (store in Store.entries) {
            val text = file(store).readText()
            assertTrue(store.id, CredentialCipher.isEnvelope(JSONObject(text)))
            assertFalse(store.id, text.contains("secret"))
            assertEquals(store.id, creds.toString(), StoreAccounts.read(app, store).toString())
        }
        assertFalse(File(file(Store.GOG).path + ".tmp").exists())
    }

    @Test fun aTamperedFileReadsAsSignedOutAndIsDeleted() {
        StoreAccounts.write(app, Store.GOG, creds)
        val envelope = JSONObject(file(Store.GOG).readText())
        val ct = android.util.Base64.decode(envelope.getString("ct"), android.util.Base64.NO_WRAP)
        ct[0] = (ct[0].toInt() xor 1).toByte()
        file(Store.GOG).writeText(envelope.put("ct", android.util.Base64.encodeToString(ct, android.util.Base64.NO_WRAP)).toString())

        assertNull(StoreAccounts.read(app, Store.GOG))
        assertNull(StoreAccounts.signedInAs(app, Store.GOG))
        assertFalse(file(Store.GOG).exists())
    }

    @Test fun aFileSealedUnderALostKeyReadsAsSignedOutAndIsDeleted() {
        StoreAccounts.write(app, Store.AMAZON, creds)
        val other = newKey()
        StoreAccounts.keys = CredentialCipher.KeyProvider { other }
        assertNull(StoreAccounts.read(app, Store.AMAZON))
        assertFalse(file(Store.AMAZON).exists())
    }

    @Test fun garbageReadsAsSignedOut() {
        file(Store.EPIC).writeText("{\"v\":1,\"alg\":\"AES/GCM\",\"iv\":\"!!\",\"ct\":\"??\"}")
        assertNull(StoreAccounts.read(app, Store.EPIC))
        file(Store.EPIC).writeText("not json")
        assertNull(StoreAccounts.read(app, Store.EPIC))
    }

    @Test fun withoutAKeystoreCredentialsStayPlainAndTheNextStartSealsThem() {
        StoreAccounts.keys = broken
        StoreAccounts.write(app, Store.EPIC, creds)
        assertEquals(creds.toString(), file(Store.EPIC).readText())
        assertEquals(creds.toString(), StoreAccounts.read(app, Store.EPIC).toString())
        assertTrue(StoreAccounts.keystoreFailed)

        StoreAccounts.keys = fake
        StoreAccounts.keystoreFailed = false
        StoreAccounts.encryptAll(app)
        assertTrue(CredentialCipher.isEnvelope(JSONObject(file(Store.EPIC).readText())))
        assertEquals(creds.toString(), StoreAccounts.read(app, Store.EPIC).toString())
    }

    @Test fun xboxNeverFallsBackToPlaintextWhenKeystoreFails() {
        StoreAccounts.keys = broken
        org.junit.Assert.assertThrows(IllegalStateException::class.java) {
            StoreAccounts.write(app, Store.XBOX, JSONObject().put("username", "test@example.test").put("slots", JSONObject().put("user-tokens", "synthetic-secret")))
        }
        assertFalse(file(Store.XBOX).exists())
        StoreAccounts.keys = fake
        StoreAccounts.write(app, Store.XBOX, creds)
        assertTrue(CredentialCipher.isEnvelope(JSONObject(file(Store.XBOX).readText())))
    }

    @Test fun xboxUsernameAndBackendSlotsAreEncryptedTogether() {
        val xbox = JSONObject().put("username", "test@example.test").put("slots", JSONObject().put("user-tokens", "synthetic-secret"))
        StoreAccounts.write(app, Store.XBOX, xbox)
        assertFalse(file(Store.XBOX).readText().contains("synthetic-secret"))
        assertFalse(file(Store.XBOX).readText().contains("test@example.test"))
        assertEquals("test@example.test", StoreAccounts.signedInAs(app, Store.XBOX))
    }

    @Test fun rockstarNeverFallsBackToPlaintextWhenKeystoreFails() {
        StoreAccounts.keys = broken
        org.junit.Assert.assertThrows(IllegalStateException::class.java) {
            StoreAccounts.write(app, Store.ROCKSTAR, JSONObject().put("access_token", "synthetic-secret"))
        }
        assertFalse(file(Store.ROCKSTAR).exists())
        StoreAccounts.keys = fake
        StoreAccounts.write(app, Store.ROCKSTAR, creds)
        assertTrue(CredentialCipher.isEnvelope(JSONObject(file(Store.ROCKSTAR).readText())))
    }

    @Test fun steamWebCookiesRequireEncryptionAndASealFailurePreservesThePreviousRecord() {
        val account = JSONObject()
            .put("steam_id", "76561198000000001")
            .put("display_name", "Steam account")
            .put("steam_login_secure", "76561198000000001%7C%7Csecret")
            .put("session_id", "session-secret")
        StoreAccounts.write(app, Store.STEAM, account)
        val previous = file(Store.STEAM).readText()

        StoreAccounts.keys = broken
        assertFalse(StoreAccounts.writeEncrypted(app, Store.STEAM, account.put("steam_id", "76561198000000002")))
        assertEquals(previous, file(Store.STEAM).readText())
        org.junit.Assert.assertThrows(IllegalStateException::class.java) {
            StoreAccounts.write(app, Store.STEAM, account)
        }
        assertEquals(previous, file(Store.STEAM).readText())
        assertFalse(file(Store.STEAM).readText().contains("secret"))
    }

    @Test fun aCredentialRevisionCannotApplyAfterTheAccountRecordChanges() {
        val revision = StoreAccounts.revision(Store.STEAM)
        StoreAccounts.write(app, Store.STEAM, JSONObject().put("steam_id", "76561198000000001"))
        var applied = false

        assertFalse(StoreAccounts.ifRevisionUnchanged(Store.STEAM, revision) { applied = true })
        assertFalse(applied)

        val current = StoreAccounts.revision(Store.STEAM)
        assertTrue(StoreAccounts.ifRevisionUnchanged(Store.STEAM, current) { applied = true })
        assertTrue(applied)
    }

    @Test fun xboxShowsTheGamertagElseAMaskedEmail() {
        StoreAccounts.write(app, Store.XBOX, JSONObject().put("username", "player@example.test"))
        assertEquals("p•••@example.test", StoreAccounts.displayName(app, Store.XBOX))
        StoreAccounts.write(app, Store.XBOX, JSONObject().put("username", "player@example.test").put("gamertag", "Some Gamertag"))
        assertEquals("Some Gamertag", StoreAccounts.displayName(app, Store.XBOX))
        assertEquals("player@example.test", StoreAccounts.signedInAs(app, Store.XBOX))
        StoreAccounts.write(app, Store.EPIC, creds)
        assertEquals("Someone", StoreAccounts.displayName(app, Store.EPIC))
        assertEquals("n•••", StoreAccounts.maskEmail("nickname"))
    }

    @Test fun xboxDisplayNameDoesNotRevealEmailWhenCredentialsAreTemporarilyUnavailable() {
        StoreAccounts.write(app, Store.XBOX, JSONObject().put("username", "player@example.test"))
        StoreAccounts.keys = Flaky(key, 1) { java.security.ProviderException("busy") }
        assertEquals(Store.XBOX.label, StoreAccounts.displayName(app, Store.XBOX))
        assertTrue(StoreAccounts.isUnavailable(Store.XBOX))
        assertTrue(file(Store.XBOX).exists())
    }

    @Test fun signOutRemovesTheFile() {
        StoreAccounts.write(app, Store.GOG, creds)
        StoreAccounts.clear(app, Store.GOG)
        assertFalse(file(Store.GOG).exists())
        assertNull(StoreAccounts.read(app, Store.GOG))
    }

    @Test fun conditionalSteamRelabelCannotRecreateAnAccountClearedBySignOut() {
        val account = JSONObject()
            .put("steam_id", "76561198000000001")
            .put("display_name", "Old name")
            .put("steam_login_secure", "session-cookie")
        StoreAccounts.write(app, Store.STEAM, account)

        StoreAccounts.clear(app, Store.STEAM)
        val updated = StoreAccounts.updateIf(app, Store.STEAM, { it.optString("steam_id") == "76561198000000001" }) {
            it.put("display_name", "New name")
        }

        assertFalse(updated)
        assertNull(StoreAccounts.read(app, Store.STEAM))
    }

    @Test fun conditionalSteamRelabelPreservesTheCurrentWebSession() {
        StoreAccounts.write(app, Store.STEAM, JSONObject()
            .put("steam_id", "76561198000000001")
            .put("display_name", "Old name")
            .put("steam_login_secure", "current-session-cookie"))

        val updated = StoreAccounts.updateIf(app, Store.STEAM, { it.optString("steam_id") == "76561198000000001" }) {
            it.put("display_name", "New name")
        }

        assertTrue(updated)
        val saved = StoreAccounts.read(app, Store.STEAM)
        assertEquals("New name", saved?.optString("display_name"))
        assertEquals("current-session-cookie", saved?.optString("steam_login_secure"))
    }

    @Test fun conditionalSteamRelabelSkipsWhenSecureStorageIsUnavailable() {
        StoreAccounts.write(app, Store.STEAM, JSONObject()
            .put("steam_id", "76561198000000001")
            .put("display_name", "Old name")
            .put("steam_login_secure", "current-session-cookie"))
        val previous = file(Store.STEAM).readText()
        StoreAccounts.keys = object : CredentialCipher.KeyProvider {
            override fun key(): SecretKey = throw java.security.KeyStoreException("keystore cannot seal")
            override fun existing(): SecretKey = this@StoreAccountsCipherTest.key
        }

        val updated = StoreAccounts.updateIf(app, Store.STEAM, { it.optString("steam_id") == "76561198000000001" }) {
            it.put("display_name", "New name")
        }

        assertFalse(updated)
        assertEquals(previous, file(Store.STEAM).readText())
        assertFalse(file(Store.STEAM).readText().contains("current-session-cookie"))
        StoreAccounts.keys = fake
        StoreAccounts.keystoreFailed = false
        assertEquals("Old name", StoreAccounts.read(app, Store.STEAM)?.optString("display_name"))
    }

    @Test fun steamCredentialsFromThePreviousStoreIdAreMigrated() {
        val previous = File(File(File(app.filesDir, "stores"), "steam-account"), "credentials.json")
        previous.parentFile?.mkdirs()
        previous.writeText(JSONObject().put("steam_id", "76561198000000001").put("display_name", "GuideAhon").toString())

        assertEquals("GuideAhon", StoreAccounts.signedInAs(app, Store.STEAM))
        assertTrue(file(Store.STEAM).isFile)
        assertFalse(previous.exists())
    }

    @Test fun steamSignOutRemovesCanonicalAndLegacyCredentialsAndTemporaryFiles() {
        val current = file(Store.STEAM)
        val legacy = File(File(File(app.filesDir, "stores"), "steam-account"), "credentials.json")
        current.writeText(creds.toString())
        legacy.parentFile?.mkdirs()
        legacy.writeText(creds.toString())
        File(current.path + ".tmp").writeText("pending")
        File(legacy.path + ".tmp").writeText("pending")

        StoreAccounts.clear(app, Store.STEAM)

        assertFalse(current.exists())
        assertFalse(legacy.exists())
        assertFalse(File(current.path + ".tmp").exists())
        assertFalse(File(legacy.path + ".tmp").exists())
        assertNull(StoreAccounts.read(app, Store.STEAM))
    }

    private class Flaky(private val key: SecretKey, var failures: Int, private val error: () -> Exception) : CredentialCipher.KeyProvider {
        override fun key(): SecretKey = key
        override fun existing(): SecretKey { if (failures > 0) { failures--; throw error() }; return key }
    }

    @Test fun aTransientKeystoreFailureKeepsTheFileAndALaterReadSucceeds() {
        StoreAccounts.write(app, Store.EPIC, creds)
        val sealed = file(Store.EPIC).readText()
        for (error in listOf<() -> Exception>(
            { java.security.ProviderException("busy") },
            { java.security.KeyStoreException("keystore down") },
            { java.security.InvalidKeyException("not now") },
            { java.io.IOException("read") },
        )) {
            StoreAccounts.keys = Flaky(key, 1, error)
            assertNull(StoreAccounts.read(app, Store.EPIC))
            assertTrue(StoreAccounts.isUnavailable(Store.EPIC))
            assertEquals(sealed, file(Store.EPIC).readText())
            assertEquals("Epic sign-in could not be read: try again.", StoresState.notSignedInLine(Store.EPIC))

            assertEquals(creds.toString(), StoreAccounts.read(app, Store.EPIC).toString())
            assertFalse(StoreAccounts.isUnavailable(Store.EPIC))
            assertEquals("Someone", StoreAccounts.signedInAs(app, Store.EPIC))
            assertEquals("Epic session expired: sign in again.", StoresState.notSignedInLine(Store.EPIC))
        }
    }

    @Test fun signedInAsKeepsTheStoreWhileItsSignInIsUnavailable() {
        StoreAccounts.write(app, Store.GOG, creds)
        StoreAccounts.keys = Flaky(key, 5) { java.security.ProviderException("busy") }
        assertEquals("GOG", StoreAccounts.signedInAs(app, Store.GOG))
        assertTrue(file(Store.GOG).exists())
    }

    @Test fun aKeyGoneFromTheKeystoreReadsAsSignedOutAndIsDeleted() {
        StoreAccounts.write(app, Store.AMAZON, creds)
        StoreAccounts.keys = object : CredentialCipher.KeyProvider {
            override fun key(): SecretKey = newKey()
            override fun existing(): SecretKey = throw CredentialCipher.KeyMissing()
        }
        assertNull(StoreAccounts.read(app, Store.AMAZON))
        assertFalse(StoreAccounts.isUnavailable(Store.AMAZON))
        assertFalse(file(Store.AMAZON).exists())
    }

    @Test
    fun teeEnvelopesUseTheCurrentKeyAndOlderOnesTheLegacyKey() {
        val legacy = SecretKeySpec(ByteArray(32) { 7 }, "AES")
        val keys = object : CredentialCipher.KeyProvider {
            override fun key(): SecretKey = key
            override fun legacy(): SecretKey = legacy
            override val version: Int get() = CredentialCipher.VERSION_TEE
        }
        val old = CredentialCipher.seal("old", CredentialCipher.KeyProvider { legacy })
        assertEquals(CredentialCipher.VERSION, old.getInt("v"))
        assertEquals("old", CredentialCipher.open(old, keys))
        val new = CredentialCipher.seal("new", keys)
        assertEquals(CredentialCipher.VERSION_TEE, new.getInt("v"))
        assertEquals("new", CredentialCipher.open(new, keys))
    }
}
