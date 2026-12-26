package com.droiddeck.launcher.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.StringWriter

class LogRedactorTest {
    private fun redacted(line: String): String =
        LogRedactor.redact(line).also { assertEquals("second pass", it, LogRedactor.redact(it)) }

    @get:Rule val tmp = TemporaryFolder()

    @Test fun labelledJwtIsRedacted() {
        val out = redacted("Using JWT 25484942796017334")
        assertFalse(out.contains("25484942796017334"))
        assertTrue(out.contains("<redacted:jwt>"))
    }

    @Test fun secretPairKeepsItsKey() {
        val out = redacted("GET /x?sessionid=abcdef123456 200")
        assertFalse(out.contains("abcdef123456"))
        assertTrue(out.contains("sessionid="))
    }

    @Test fun plainKeyValueSurvives() {
        assertEquals("language key=english", redacted("language key=english"))
    }

    @Test fun steamIdIsMaskedNotDeleted() {
        assertEquals("user 76561********1234", redacted("user 76561198012341234"))
    }

    @Test fun steamAccountIdInPathsIsRedacted() {
        assertEquals(
            "Uploading /home/u/.steam/steam/userdata/<redacted:account>/config/localconfig.vdf",
            redacted("Uploading /home/u/.steam/steam/userdata/52075506/config/localconfig.vdf"),
        )
        assertEquals(
            "Steam Controller Configs/<redacted:account>/config/x.vdf",
            redacted("Steam Controller Configs/52075506/config/x.vdf"),
        )
        assertEquals("userdata/0/config", redacted("userdata/0/config"))
        assertEquals("userdata/<redacted:account>/config", redacted("userdata/12/config"))
        assertEquals("Steam Controller Configs/<redacted:account>/x", redacted("Steam Controller Configs/1/x"))
        assertEquals("userdata/<redacted:account>/config", redacted("userdata/76561198012341234/config"))
    }

    @Test fun spacedAccountAndFamilyGroupIdsAreRedacted() {
        assertEquals("Account ID: <redacted:account>", redacted("Account ID: 52075506"))
        assertEquals("Family Group ID: <redacted:account>", redacted("Family Group ID: 9876543"))
        assertEquals("account id mismatch", redacted("account id mismatch"))
    }

    @Test fun webApiKeyIsRedactedButDepotChunkIsKept() {
        val key = "0123456789abcdef0123456789abcdef"
        val chunk = "0123456789abcdef0123456789abcdef01234567"
        assertFalse(redacted("key $key").contains(key))
        assertTrue(redacted("chunk $chunk").contains(chunk))
    }

    @Test fun emailIsRedacted() {
        assertEquals("login <redacted:email> ok", redacted("login someone@example.com ok"))
    }

    @Test fun onlyLoaderDiagnosticsKeepHidlSharedLibraryNames() {
        val library = "android.hardware.graphics.mapper@4.0.so"
        val line = "dlopen failed: library \"$library\" not found"
        val pathLine = "dlopen failed: library \"/vendor/lib64/hw/$library\" not found"

        assertEquals(line, redacted(line))
        assertEquals(line, LogRedactor.redactForShare(line))
        assertEquals(pathLine, redacted(pathLine))
        assertEquals(pathLine, LogRedactor.redactForShare(pathLine))
    }

    @Test fun privacyRulesOverrideTheHidlSharedLibraryException() {
        val library = "android.hardware.graphics.mapper@4.0.so"
        assertEquals("token=<redacted:token>", redacted("token=$library"))
        assertEquals("username=<redacted:account>", redacted("username=$library"))
        assertEquals("{\"password\":\"<redacted:token>\"}", redacted("{\"password\":\"$library\"}"))
        assertEquals("{\"password\":\"<redacted:token>\"}", LogRedactor.redactForShare("{\"password\":\"$library\"}"))
        assertEquals("{\"password\":\"<redacted:token>\"}", redacted("{\"password\":\"don't-use-$library\"}"))
        assertEquals("{\"password\":\"<redacted:token>\"}", LogRedactor.redactForShare("{\"password\":\"don't-use-$library\"}"))

        val mixed = "dlopen failed: library \"$library\" not found; token=abcdef123456; contact=alice!$library; {\"password\":\"library \\\"$library\\\" not found\"}"
        val expected = "dlopen failed: library \"$library\" not found; token=<redacted:token>; contact=alice!<redacted:email>; {\"password\":\"<redacted:token>\"}"
        assertEquals(expected, redacted(mixed))
        assertEquals(expected, LogRedactor.redactForShare(mixed))

        val root = java.nio.file.Files.createTempDirectory("hidl-redactor").toFile()
        val users = java.io.File(root, "loginusers.vdf")
        users.writeText("\"AccountName\" \"$library\"")
        try {
            LogRedactor.learnAccounts(users)
            assertEquals("<redacted:account>", redacted(library))
        } finally {
            LogRedactor.learnAccounts()
            root.deleteRecursively()
        }
    }

    @Test fun hidlSharedLibraryNamesAreRedactedOutsideLoaderDiagnostics() {
        val library = "android.hardware.graphics.mapper@4.0.so"

        assertEquals("<redacted:email>", redacted(library))
        assertEquals("<redacted:email>", LogRedactor.redactForShare(library))
        assertEquals("/vendor/lib64/hw/<redacted:email>", redacted("/vendor/lib64/hw/$library"))
        for (punctuation in listOf("!", "#", "~", "/", "=")) {
            val expected = "contact=alice$punctuation<redacted:email>"
            assertEquals(expected, redacted("contact=alice$punctuation$library"))
            assertEquals(expected, LogRedactor.redactForShare("contact=alice$punctuation$library"))
        }
        assertEquals("<redacted:email>", redacted("$library.evil"))
        assertEquals("<redacted:email>", redacted("someone@company.so"))
        assertEquals("<redacted:email>", redacted("not$library"))
        assertEquals("<redacted:email>_debug", redacted("${library}_debug"))
        assertEquals("<redacted:email>.1", redacted("${library}.1"))
        assertEquals("<redacted:email>@attacker", redacted("${library}@attacker"))
        assertEquals("<redacted:email>", redacted("android.hardware.graphics.mapper@4.0.software"))
        assertEquals("<redacted:email>", redacted("android.hardware.graphics.mapper@4.0.so.evil"))
    }

    @Test fun loaderContextRequiresExactWordsAndABoundedAndroidPath() {
        val library = "android.hardware.graphics.mapper@4.0.so"
        val valid = "library \"/system/lib64/$library\" not found: needed by app"
        assertEquals(valid, redacted(valid))
        assertEquals(valid, LogRedactor.redactForShare(valid))
        for (line in listOf(
            "not_library \"$library\" not found",
            "library \"$library\" not found_suffix",
            "library \"/home/user/$library\" not found",
            "library \"relative/$library\" not found",
            "library \"/vendor/invalid!/$library\" not found",
            "library \"/vendor/" + "a/".repeat(2050) + "$library\" not found",
        )) {
            val expected = line.replace(library, "<redacted:email>")
            assertEquals(expected, redacted(line))
            assertEquals(expected, LogRedactor.redactForShare(line))
        }
    }

    @Test fun clockTimeIsNotAnAddress() {
        val line = "[2026-09-27 10:03:05] Startup"
        assertEquals(line, redacted(line))
    }

    @Test fun macAddressesAreRedactedInAnyLog() {
        assertEquals("  mac <redacted:mac>", redacted("  mac 02:ab:cd:ef:12:34"))
        assertEquals("controller <redacted:mac> connected", redacted("controller A2-B3-C4-D5-E6-F7 connected"))
        assertEquals("mac=<redacted:mac>, peer=<redacted:mac>", redacted("mac=02:ab:cd:ef:12:34, peer=a2:b3:c4:d5:e6:f7"))
        assertEquals("MAC:<redacted:mac>", redacted("MAC:02:ab:cd:ef:12:34"))
        assertEquals("MacAddress:<redacted:mac>", redacted("MacAddress:A2-B3-C4-D5-E6-F7"))
        assertEquals("{\"mac_address\":\"<redacted:mac>\"}", redacted("{\"mac_address\":\"02:ab:cd:ef:12:34\"}"))
    }

    @Test fun macRedactionPreservesOtherDiagnosticValues() {
        val line = "[12:34:56] server ab:cd:ef:12:34:56:78:90 partial=ab:cd:ef:12:34 mixed=ab:cd-ef:12:34:56"
        assertEquals(line, redacted(line))
    }

    @Test fun labelledDeviceIdentifiersAreRedacted() {
        for (label in listOf("Serial number", "serial_number", "serialNumber", "serial", "device_serial", "Controller Serial", "ANDROID_ID", "build.serial")) {
            assertEquals("$label: <redacted:serial>", redacted("$label: controller-123456"))
        }
        assertEquals("Serial number: <redacted:serial> connected", redacted("Serial number: 12345678901234567 connected"))
        assertEquals("{\"serial_number\":\"<redacted:serial>\",\"result\":0}", redacted("{\"serial_number\":\"controller 123456\",\"result\":0}"))
        assertEquals("device_serial = '<redacted:serial>'", redacted("device_serial = 'controller 123456'"))
    }

    @Test fun serialRedactionPreservesUnlabelledDiagnostics() {
        val line = "serial port initialized; serial_number_count=2; controller=12345678901234567"
        assertEquals(line, redacted(line))
    }

    @Test fun redactingTwiceChangesNothing() {
        val lines = listOf(
            "Using JWT 25484942796017334",
            "token=abcdefghijklmnop sessionid=qrstuvwxyz123",
            "user 76561198012341234 [U:1:52075506]",
            "external address 2607:f8b0:4005:80a::200e",
            "OnLoginStateChange someaccount 2 1 0 0",
            "mac 02:ab:cd:ef:12:34 controller A2-B3-C4-D5-E6-F7",
            "MAC:02:ab:cd:ef:12:34",
            "Serial number: 12345678901234567",
            "{\"ANDROID_ID\":\"0123456789abcdef\"}",
        )
        for (line in lines) {
            val once = redacted(line)
            assertEquals(once, redacted(once))
        }
    }

    @Test fun loginStateLineLosesAnEmailAccount() {
        val line = "[2026-10-07 21:14:03] SteamUI: INFO: Login: OnLoginStateChange someone.masked@example.com 2 1 0 0"
        val out = redacted(line)
        assertFalse(out.contains("someone.masked"))
        assertFalse(out.contains("example.com"))
        assertEquals("[2026-10-07 21:14:03] SteamUI: INFO: Login: OnLoginStateChange <redacted:account> 2 1 0 0", out)
        assertEquals(out, LogRedactor.redactForShare(line))
    }

    @Test fun loginStateLineLosesAPlainAccountName() {
        val line = "[2026-10-07 21:14:03] SteamUI: INFO: Login: OnLoginStateChange maskeduser42 2 1 0 0"
        val out = redacted(line)
        assertFalse(out.contains("maskeduser42"))
        assertEquals("[2026-10-07 21:14:03] SteamUI: INFO: Login: OnLoginStateChange <redacted:account> 2 1 0 0", out)
        assertEquals(out, LogRedactor.redactForShare(line))
    }

    @Test fun loginStateWithoutAnAccountIsKept() {
        val line = "SteamUI: INFO: Login: OnLoginStateChange  0 1 0 0"
        assertEquals(line, redacted(line))
    }

    @Test fun accountNameFieldsAreRedacted() {
        val lines = listOf(
            "\t\"AccountName\"\t\t\"maskeduser42\"",
            "account_name=maskeduser42 remember=1",
            "{\"login\":\"maskeduser42\",\"persist\":1}",
            "auth: login=maskeduser42&remember=1",
            "accountName: maskeduser42",
            "{\"username\": \"masked user 42\"}",
            "[Clubs] {Main} Club membership subscription created: |accountId=maskeduser42",
        )
        for (line in lines) {
            val out = LogRedactor.redactForShare(line)
            assertFalse(out, out.contains("maskeduser42") || out.contains("masked user"))
            assertTrue(out, out.contains("<redacted:account>"))
            assertEquals(out, LogRedactor.redactForShare(out))
        }
    }

    @Test fun loginAsAWordIsNotAField() {
        for (line in listOf("SteamUI: INFO: Login: OnLoginStateChange  0 1 0 0", "login refresh pending", "Login: state 5")) {
            assertEquals(line, redacted(line))
        }
    }

    @Test fun privateAddressesLeaveTheZipPublicOnesStay() {
        assertEquals("I/LinuxNetworkLink: resolver: <lan-address> <lan-address> 8.8.8.8",
            LogRedactor.redactForShare("I/LinuxNetworkLink: resolver: 192.168.1.1 10.0.0.138 8.8.8.8"))
        assertEquals("gateway <lan-address>:53 link <lan-address> lan <lan-address>",
            LogRedactor.redactForShare("gateway 172.16.4.20:53 link 169.254.10.2 lan 172.31.255.254"))
        for (line in listOf(
            "connecting to CM 162.254.193.47:27017",
            "public 172.32.0.1 and 11.0.0.1 and 193.168.1.1",
            "Windows 10.0.19041.1 build 10.0.19045",
            "Proton 10.0-3, driver 25.1.0.4",
        )) assertEquals(line, LogRedactor.redactForShare(line))
        val once = LogRedactor.redactForShare("resolver: 192.168.0.1")
        assertEquals(once, LogRedactor.redactForShare(once))
    }

    @Test fun steamAccountIdWithASpaceIsRedacted() {
        assertEquals("\tAccount ID: <redacted:account>", redacted("\tAccount ID: 123456789"))
    }

    @Test fun steamUserdataAndConfigPathsLoseTheAccountId() {
        assertEquals("saved to '/root/.local/share/Steam/userdata/<redacted:account>/7/remotecache.vdf'",
            redacted("saved to '/root/.local/share/Steam/userdata/123456789/7/remotecache.vdf'"))
        assertEquals("/Steam Controller Configs/<redacted:account>/config/x.vdf",
            redacted("/Steam Controller Configs/123456789/config/x.vdf"))
        assertEquals("File is in sync <redacted:account>/config/a.vdf", redacted("File is in sync 123456789/config/a.vdf"))
        assertEquals("AutoCloud checking local state for user <redacted:account>",
            redacted("AutoCloud checking local state for user 123456789"))
    }

    @Test fun steamFamilyGroupAndOwnersAreRedacted() {
        assertEquals("Loaded cached family info for account <redacted:account> ( groupID=<redacted:family>, name=\"<redacted:family>', role=1)",
            redacted("Loaded cached family info for account 123456789 ( groupID=999999, name=\"My Family', role=1)"))
        assertEquals("Loaded cached family info for account <redacted:account> ( groupID=<redacted:family>, name=\"<redacted:family>\", role=1)",
            redacted("Loaded cached family info for account 123456789 ( groupID=999999, name=\"O'Brien Family\", role=1)"))
        assertEquals("Loaded cached family info for account <redacted:account> ( groupID=<redacted:family>, name=\"<redacted:family>', role=1)",
            redacted("Loaded cached family info for account 123456789 ( groupID=999999, name=\"O'Brien Family', role=1)"))
        assertEquals("Loaded cached family info for account <redacted:account> ( groupID=<redacted:family>, name=\"<redacted:family>\", role=1)",
            redacted("Loaded cached family info for account 123456789 ( groupID=999999, name=\"O\\\"Brien's Family\", role=1)"))
        assertEquals("Loaded cached family info for account <redacted:account> ( groupID=<redacted:family>, name='<redacted:family>', role=1)",
            redacted("Loaded cached family info for account 123456789 ( groupID=999999, name='My Family', role=1)"))
        assertEquals("changed : available owner 0, preferred owner <redacted:account>, current player <redacted:account>",
            redacted("changed : available owner 0, preferred owner 55555555, current player 55555555"))
    }

    @Test fun learnAccountsAndFamilyNameWithApostropheAreRedacted() {
        val users = File.createTempFile("loginusers", ".vdf").apply {
            deleteOnExit()
            writeText("\"AccountName\"\t\t\"obrien_player\"")
        }
        LogRedactor.learnAccounts(users)
        try {
            assertEquals(
                "Loaded cached family info for account <redacted:account> ( groupID=<redacted:family>, name=\"<redacted:family>\", role=1) owner=<redacted:account>",
                redacted("Loaded cached family info for account 123456789 ( groupID=999999, name=\"O'Brien Family\", role=1) owner=obrien_player")
            )
        } finally {
            LogRedactor.learnAccounts()
            users.delete()
        }
    }

    @Test fun steamRemotePlayPeersAreRedacted() {
        assertEquals("Adding peer server '<redacted:host>' (192.168.1.5:27036)",
            redacted("Adding peer server 'MY-PC' (192.168.1.5:27036)"))
        assertEquals("Received broadcast message from client <redacted:client> (<redacted:host>): <redacted:client>:27036",
            redacted("Received broadcast message from client 17200000000000000000 (MY-PC): 17200000000000000000:27036"))
        assertEquals("Loaded client id: <redacted:client>", redacted("Loaded client id: 17200000000000000000"))
    }

    @Test fun steamIdentifierRulesAreIdempotent() {
        for (line in listOf(
            "\tAccount ID: 123456789",
            "saved to '/root/.local/share/Steam/userdata/123456789/7/remotecache.vdf'",
            "Loaded cached family info for account 123456789 ( groupID=999999, name=\"My Family', role=1)",
            "Received broadcast message from client 17200000000000000000 (MY-PC): 17200000000000000000:27036",
        )) {
            val once = redacted(line)
            assertEquals(once, redacted(once))
        }
    }

    @Test fun anOversizedDirectInputIsWithheldBeforeRegex() {
        val secret = "sessionid=abcdef123456"
        val line = "x".repeat(LogRedactor.MAX_LINE_LENGTH) + secret
        assertEquals(LogRedactor.OVERSIZED_LINE, redacted(line))
        assertEquals(LogRedactor.OVERSIZED_LINE, LogRedactor.redactForShare(line))
    }

    @Test fun streamWithholdsAnOversizedLogicalLineWholeAndContinues() {
        val secret = "sessionid=abcdef123456"
        val src = tmp.newFile("oversized.log")
        src.writeText(
            "before\r" +
                "x".repeat(LogRedactor.MAX_LINE_LENGTH - 3) + secret + "\r\n" +
                "after $secret"
        )
        val out = StringWriter()

        LogRedactor.scrubTo(src, out)

        assertEquals(
            "before\n${LogRedactor.OVERSIZED_LINE}\nafter sessionid=<redacted:token>\n",
            out.toString(),
        )
        assertFalse(out.toString().contains("abcdef123456"))
    }

    @Test fun sharedStreamDistinguishesOversizedAndUnsupportedLines() {
        val src = tmp.newFile("shared-lines.log")
        src.writeText(
            "x".repeat(LogRedactor.MAX_LINE_LENGTH + 1) + "\n" +
                "private-prefix\u0000private-suffix\n" +
                "after sessionid=abcdef123456\n"
        )
        val out = StringWriter()

        assertTrue(LogRedactor.scrubForShare(src, out))

        assertEquals(
            "${LogRedactor.OVERSIZED_LINE}\n" +
                "<unsupported or oversized line withheld>\n" +
                "after sessionid=<redacted:token>\n",
            out.toString(),
        )
    }

    @Test fun aMaximumLengthLineBeforeCrLfIsStillScrubbed() {
        val src = tmp.newFile("maximum.log")
        val line = "x ".repeat(LogRedactor.MAX_LINE_LENGTH / 2)
        src.writeText(line + "\r\n")
        val out = StringWriter()

        LogRedactor.scrubTo(src, out)

        assertEquals(line + "\n", out.toString())
        assertFalse(out.toString().contains(LogRedactor.OVERSIZED_LINE))
    }

    @Test fun streamingScrubStopsBetweenInputChunks() {
        val src = tmp.newFile("cancelled.log")
        src.writeText("first safe line\n" + "x".repeat(20_000) + " sessionid=abcdef123456\n")
        val out = StringWriter()
        var checks = 0

        val complete = LogRedactor.scrubTo(src, out) { ++checks >= 4 }

        assertFalse(complete)
        assertFalse(out.toString().contains("abcdef123456"))
        assertTrue(checks >= 4)
    }

    @Test fun manyLearnedAccountsKeepBoundariesAndLiteralNames() {
        val users = tmp.newFile("loginusers.vdf")
        users.writeText((0 until 40).joinToString("\n") {
            "\"AccountName\" \"probe_account_$it\""
        } + "\n\"PersonaName\" \"Player.+[40]\"\n")
        try {
            LogRedactor.learnAccounts(users)
            assertEquals("owner=<redacted:account> persona=<redacted:account>",
                redacted("owner=probe_account_39 persona=Player.+[40]"))
            assertEquals("owner=probe_account_390", redacted("owner=probe_account_390"))
        } finally {
            LogRedactor.learnAccounts(tmp.root.resolve("missing-users"))
        }
    }

    @Test fun oversizedAccountMetadataIsRejectedWithoutForgettingKnownNames() {
        val users = tmp.newFile("known-loginusers.vdf")
        val oversized = tmp.newFile("oversized-loginusers.vdf")
        users.writeText("\"AccountName\" \"previous_player\"")
        java.io.RandomAccessFile(oversized, "rw").use {
            it.setLength(LogRedactor.MAX_LEARN_INPUT_BYTES.toLong() + 1)
        }
        try {
            assertTrue(LogRedactor.learnAccounts(users))
            assertFalse(LogRedactor.learnAccounts(oversized))
            assertEquals("<redacted:account>", redacted("previous_player"))
        } finally {
            LogRedactor.learnAccounts()
        }
    }

    @Test fun repeatedIncompleteAccountLearningKeepsOnlyABoundedRecentSet() {
        val users = tmp.newFile("changing-loginusers.vdf")
        val oversized = tmp.newFile("unreadable-loginusers.vdf")
        java.io.RandomAccessFile(oversized, "rw").use {
            it.setLength(LogRedactor.MAX_LEARN_INPUT_BYTES.toLong() + 1)
        }
        try {
            LogRedactor.learnAccounts()
            repeat(3) { batch ->
                users.writeText((0 until 1024).joinToString("\n") {
                    "\"AccountName\" \"round${batch}player${it.toString().padStart(4, '0')}\""
                })
                assertFalse(LogRedactor.learnAccounts(users, oversized))
            }
            assertEquals("<redacted:account>", redacted("round2player0000"))
            assertEquals("<redacted:account>", redacted("round1player0000"))
            assertEquals("round0player0000", redacted("round0player0000"))
        } finally {
            LogRedactor.learnAccounts()
        }
    }

    @Test fun oversizedAddressMetadataIsRejectedWithoutForgettingKnownAddresses() {
        val link = tmp.newFile("known-network")
        val oversized = tmp.newFile("oversized-network")
        link.writeText("addr 203.0.113.40 24\n")
        java.io.RandomAccessFile(oversized, "rw").use {
            it.setLength(LogRedactor.MAX_LEARN_INPUT_BYTES.toLong() + 1)
        }
        try {
            assertTrue(LogRedactor.learnOwnAddresses(link))
            assertFalse(LogRedactor.learnOwnAddresses(oversized))
            assertEquals("<redacted:ip>", redacted("203.0.113.40"))
        } finally {
            LogRedactor.learnOwnAddresses(tmp.root.resolve("missing-network"))
        }
    }

    @Test fun manyLearnedAddressesKeepOtherAddresses() {
        val link = tmp.newFile("droiddeck-net")
        link.writeText((1..40).joinToString("\n") { "addr 203.0.113.$it 24" })
        try {
            LogRedactor.learnOwnAddresses(link)
            assertEquals("local=<redacted:ip> server=203.0.113.200",
                redacted("local=203.0.113.40 server=203.0.113.200"))
        } finally {
            LogRedactor.learnOwnAddresses(tmp.root.resolve("missing-network"))
        }
    }

    @Test fun aSecretCutBeforeItsClosingQuoteIsMaskedToTheEnd() {
        val cases = mapOf(
            "sessionid=\"abcd1234" to "sessionid=\"<redacted:token>",
            "sessionid='abcd1234" to "sessionid='<redacted:token>",
            "sessionid=\"ab" to "sessionid=\"<redacted:token>",
            "password = \"two words & more; than" to "password = \"<redacted:token>",
            "pwd='it is \"quoted\" here" to "pwd='<redacted:token>",
            "pwd=\"a \\\" b" to "pwd=\"<redacted:token>",
            "pwd=\"abcd\\" to "pwd=\"<redacted:token>",
            "{\"token\":\"abcd1234\",\"password\":\"efgh56" to
                "{\"token\":\"<redacted:token>\",\"password\":\"<redacted:token>",
        )
        for ((line, masked) in cases) {
            assertEquals(masked, redacted(line))
            assertEquals(masked, redacted(masked))
        }
    }

    @Test fun aClosedSecretKeepsTheRestOfItsLine() {
        val cases = mapOf(
            "sessionid=\"abcd1234\" next=1" to "sessionid=\"<redacted:token>\" next=1",
            "sessionid='abcd1234' it's fine" to "sessionid='<redacted:token>' it's fine",
            "pwd=\"abc\" next=1" to "pwd=\"abc\" next=1",
            "pwd=\"\" next=1" to "pwd=\"\" next=1",
            "pwd=\"" to "pwd=\"",
            "pwd=\"ab\\\"cd\" next=1" to "pwd=\"<redacted:token>\" next=1",
        )
        for ((line, masked) in cases) assertEquals(masked, redacted(line))
    }

    @Test(timeout = 10_000) fun longLinesWithOpenQuotesAreMaskedQuickly() {
        val size = LogRedactor.MAX_LINE_LENGTH - 16
        assertEquals("pwd=\"<redacted:token>", LogRedactor.redact("pwd=\"" + "a b".repeat(size / 3)))
        assertEquals("pwd=\"<redacted:token>", LogRedactor.redact("pwd=\"" + "\\\"".repeat(size / 2)))
        val short = "pwd=\"a\" ".repeat(size / 9)
        assertEquals(short, LogRedactor.redact(short))
        val many = "pwd=\"a\" pwd='".repeat(size / 14)
        assertTrue(LogRedactor.redact(many).startsWith("pwd=\"a\" pwd='"))
    }

    @Test fun storageVolumeIdsAreMaskedButStayTellable() {
        val cases = mapOf(
            "game storage: /storage/12AB-34CD/Android/data/app" to
                "game storage: /storage/<redacted:volume-CD>/Android/data/app",
            "store games: /mnt/media_rw/12AB-34CD/Games -> /mnt/droiddeck-stores/12AB-34CD-5059b230" to
                "store games: /mnt/media_rw/<redacted:volume-CD>/Games -> /mnt/droiddeck-stores/<redacted:volume-CD>-5059b230",
            "added steam library: /mnt/media_rw/12AB-34EF -> /mnt/droiddeck-lib/2 (\"12AB-34EF (USB drive)\")" to
                "added steam library: /mnt/media_rw/<redacted:volume-EF> -> /mnt/droiddeck-lib/2 (\"<redacted:volume-EF> (USB drive)\")",
            "/storage/12AB-34CD is not attached" to "/storage/<redacted:volume-CD> is not attached",
            "/storage/12AB-34CD" to "/storage/<redacted:volume-CD>",
            "game storage: /storage/0123456789ABCDEF/Games" to "game storage: /storage/<redacted:volume-EF>/Games",
        )
        for ((line, masked) in cases) {
            assertEquals(masked, redacted(line))
            assertEquals(masked, redacted(masked))
        }
    }

    @Test fun aLongVolumeIdIsAlsoMaskedInTheLabelBesideItsPath() {
        for ((line, masked) in listOf(
            "added steam library: /mnt/media_rw/0123456789ABCDEF -> /mnt/droiddeck-lib/2 (\"0123456789ABCDEF (USB drive)\")" to
                "added steam library: /mnt/media_rw/<redacted:volume-EF> -> /mnt/droiddeck-lib/2 (\"<redacted:volume-EF> (USB drive)\")",
            "\"0123456789abcdef\" at /storage/0123456789ABCDEF/Games" to
                "\"<redacted:volume-ef>\" at /storage/<redacted:volume-EF>/Games",
            "/storage/0123456789ABCDEF /storage/FEDCBA9876543210 FEDCBA9876543210 0123456789ABCDEF" to
                "/storage/<redacted:volume-EF> /storage/<redacted:volume-10> <redacted:volume-10> <redacted:volume-EF>",
        )) assertEquals(masked, redacted(line))
        for (line in listOf(
            "/storage/0123456789ABCDEF key 0123456789ABCDEE at 0x0123456789ABCDEF",
            "/storage/0123456789ABCDEF id 0123456789ABCDEF01",
        )) assertEquals(line.replaceFirst("0123456789ABCDEF", "<redacted:volume-EF>"), redacted(line))
        for (line in listOf(
            "library \"0123456789ABCDEF (USB drive)\"",
            "/storage/emulated/0/x hash 0123456789ABCDEF",
        )) assertEquals(line, redacted(line))
    }

    @Test fun textThatOnlyLooksLikeAVolumeIdIsKept() {
        for (line in listOf(
            "controller 12AB-34CD connected",
            "/storage/emulated/0/DroidDeck/logs",
            "/storage/emulated/0/DroidDeck/2026-12-22-03-steam/session.log",
            "/storage/emulated/0/SAVE-12AB-34CD-EF.bin",
            "read /storage/emulated/0/x at 0x0123456789ABCDEF",
        )) assertEquals(line, redacted(line))
    }

    @Test fun theStoreCountryIsMasked() {
        assertEquals(
            "?LANGUAGE=english&COUNTRY=<redacted:country>&LAUNCHER_TYPE=4",
            redacted("?LANGUAGE=english&COUNTRY=XY&LAUNCHER_TYPE=4"),
        )
        for (line in listOf("COUNTRY=&LAUNCHER_TYPE=4", "country_code is 'XY'", "COUNTRY=XYZ")) {
            assertEquals(line, redacted(line))
        }
    }

    @Test fun anUnclosedQuoteIsMaskedToTheEndOfTheLine() {
        for ((line, masked) in listOf(
            "account_name=\"some player" to "account_name=\"<redacted:account>",
            "accountname='some player" to "accountname='<redacted:account>",
            "\"AccountName\"\t\t\"some player" to "\"AccountName\"\t\t\"<redacted:account>",
            "login=\"some <player" to "login=\"<redacted:account>",
            "serial=\"AB 12 CD" to "serial=\"<redacted:serial>",
            "android_id: 'ab 12" to "android_id: '<redacted:serial>",
        )) {
            assertEquals(masked, redacted(line))
            assertEquals(masked, redacted(masked))
        }
    }

    @Test fun escapedJsonKeysAndValuesAreMasked() {
        for ((line, masked) in listOf(
            """body "{\"token\":\"ab\\\"c d\",\"n\":\"kept\"}"""" to """body "{\"token\":\"<redacted:token>\",\"n\":\"kept\"}"""",
            """{\"account_name\":\"some player\",\"n\":\"kept\"}""" to """{\"account_name\":\"<redacted:account>\",\"n\":\"kept\"}""",
            """{\\\"login\\\": \\\"some player\\\",\\\"n\\\":1}""" to """{\\\"login\\\": \\\"<redacted:account>\\\",\\\"n\\\":1}""",
            """{\"serial\":\"AB 12\",\"n\":1}""" to """{\"serial\":\"<redacted:serial>\",\"n\":1}""",
            """{\"accountid\":123456,\"n\":1}""" to """{\"accountid\":<redacted:account>,\"n\":1}""",
            """{\"account_name\":\"some player""" to """{\"account_name\":\"<redacted:account>""",
        )) {
            assertEquals(masked, redacted(line))
            assertEquals(masked, redacted(masked))
        }
        for (line in listOf("""{\"token\":\"\",\"n\":\"kept\"}""", """{\"account_name\":\"\",\"n\":\"kept\"}""")) {
            assertEquals(line, redacted(line))
        }
    }

    @Test fun aSpaceBeforeTheColonOrEqualsSignIsNotAValue() {
        for ((line, masked) in listOf(
            """{\"account_name\" : \"some player\",\"n\":1}""" to """{\"account_name\" : \"<redacted:account>\",\"n\":1}""",
            """{\"login\"  : \"some player\",\"n\":1}""" to """{\"login\"  : \"<redacted:account>\",\"n\":1}""",
            """{"account_name"  : "some player","n":1}""" to """{"account_name"  : "<redacted:account>","n":1}""",
            """"login" = "some player" x""" to """"login" = "<redacted:account>" x""",
            """{"account_name" : "","n":1}""" to """{"account_name" : "","n":1}""",
            "\"AccountName\"\t\t\"some player\"" to "\"AccountName\"\t\t\"<redacted:account>\"",
            "\"login\"\t\t\"some player\"" to "\"login\"\t\t\"<redacted:account>\"",
        )) assertEquals(masked, redacted(line))
    }

    @Test fun closedValuesKeepTheRestOfTheLine() {
        for ((line, masked) in listOf(
            "account_name=\"a b\" state=\"on\"" to "account_name=\"<redacted:account>\" state=\"on\"",
            "login='a b' it's" to "login='<redacted:account>' it's",
            "serial=\"A 1\" port=\"2" to "serial=\"<redacted:serial>\" port=\"2",
            "username=bob path=C:\\x" to "username=<redacted:account> path=C:\\x",
        )) assertEquals(masked, redacted(line))
    }

    @Test fun aValueEndingInAnEscapedBackslashLeavesNothingPrivateVisible() {
        for (key in listOf("account_name", "login", "serial", "password")) {
            for (slashes in listOf("\\\\", "\\\\\\\\")) {
                for (next in listOf("account_name", "login", "serial", "password")) {
                    val line = "{\\\"$key\\\":\\\"first priv$slashes\\\",\\\"$next\\\":\\\"other priv\\\",\\\"n\\\":1}"
                    val out = redacted(line)
                    assertFalse("$line became $out", "priv" in out)
                    assertTrue(out, out.endsWith("n\\\":1}"))
                }
            }
        }
    }

    @Test fun repeatedUnclosedAndEscapedKeysStayFast() {
        for (part in listOf("account_name='", "login=\"<", "serial=\"", "account_name\\\":\\\"<", "token\\\":\\\\\"", "\\", "login\\\\\\\"")) {
            val line = part.repeat(LogRedactor.MAX_LINE_LENGTH / part.length)
            val started = System.nanoTime()
            LogRedactor.redact(line)
            val millis = (System.nanoTime() - started) / 1_000_000
            assertTrue("$part took $millis ms", millis < 2_000)
        }
    }

    @Test fun learnedAccountsComeFromBothClients() {
        val root = java.nio.file.Files.createTempDirectory("redactor").toFile()
        try {
            val arm = java.io.File(root, "root/.local/share/Steam/config/loginusers.vdf")
            arm.parentFile.mkdirs()
            arm.writeText("\"users\" { \"7656\" { \"AccountName\" \"armplayer\" \"PersonaName\" \"Arm Persona\" } }")
            LogRedactor.learnFromRuntime(root)
            assertEquals("hi <redacted:account> and <redacted:account>", redacted("hi armplayer and Arm Persona"))
            val x64 = java.io.File(root, "root/.droiddeck-x64/.local/share/Steam/config/loginusers.vdf")
            x64.parentFile.mkdirs()
            x64.writeText("\"users\" { \"7656\" { \"AccountName\" \"x64player\" } }")
            LogRedactor.learnFromRuntime(root)
            assertEquals("<redacted:account> <redacted:account>", redacted("armplayer x64player"))
        } finally {
            LogRedactor.learnAccounts()
            root.deleteRecursively()
        }
    }

    @Test fun theCheapGatesLetEveryShapeThrough() {
        assertEquals("peer <redacted:mac> up", redacted("peer aa-bb-cc-dd-ee-ff up"))
        assertEquals("[12:00:01] <redacted:mac>", redacted("[12:00:01] aa:bb:cc:dd:ee:ff"))
        assertEquals("at 10-20 <redacted:guid>", redacted("at 10-20 01234567-89ab-cdef-0123-456789abcdef"))
        assertEquals("Account-Name = <redacted:account>", redacted("Account-Name = somebody"))
        assertEquals("accounts: 2, account ID: <redacted:account>", redacted("accounts: 2, account ID: 1234"))
        assertEquals("UserName=<redacted:account>", redacted("UserName=somebody"))
        assertEquals("Loaded client id: <redacted:client>", redacted("Loaded client id: 123456"))
        assertEquals("Adding peer server '<redacted:host>'", redacted("Adding peer server 'livingroom'"))
        assertEquals("Client <redacted:client> (<redacted:host>)", redacted("Client 123456 (livingroom)"))
        assertEquals("Guard code <redacted:code>", redacted("Guard code AB12C"))
    }
}
