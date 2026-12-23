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
    @get:Rule val tmp = TemporaryFolder()

    @Test fun labelledJwtIsRedacted() {
        val out = LogRedactor.redact("Using JWT 25484942796017334")
        assertFalse(out.contains("25484942796017334"))
        assertTrue(out.contains("<redacted:jwt>"))
    }

    @Test fun secretPairKeepsItsKey() {
        val out = LogRedactor.redact("GET /x?sessionid=abcdef123456 200")
        assertFalse(out.contains("abcdef123456"))
        assertTrue(out.contains("sessionid="))
    }

    @Test fun plainKeyValueSurvives() {
        assertEquals("language key=english", LogRedactor.redact("language key=english"))
    }

    @Test fun steamIdIsMaskedNotDeleted() {
        assertEquals("user 76561********1234", LogRedactor.redact("user 76561198012341234"))
    }

    @Test fun steamAccountIdInPathsIsRedacted() {
        assertEquals(
            "Uploading /home/u/.steam/steam/userdata/<redacted:account>/config/localconfig.vdf",
            LogRedactor.redact("Uploading /home/u/.steam/steam/userdata/52075506/config/localconfig.vdf"),
        )
        assertEquals(
            "Steam Controller Configs/<redacted:account>/config/x.vdf",
            LogRedactor.redact("Steam Controller Configs/52075506/config/x.vdf"),
        )
        assertEquals("userdata/0/config", LogRedactor.redact("userdata/0/config"))
        assertEquals("userdata/<redacted:account>/config", LogRedactor.redact("userdata/12/config"))
        assertEquals("Steam Controller Configs/<redacted:account>/x", LogRedactor.redact("Steam Controller Configs/1/x"))
        assertEquals("userdata/<redacted:account>/config", LogRedactor.redact("userdata/76561198012341234/config"))
    }

    @Test fun spacedAccountAndFamilyGroupIdsAreRedacted() {
        assertEquals("Account ID: <redacted:account>", LogRedactor.redact("Account ID: 52075506"))
        assertEquals("Family Group ID: <redacted:account>", LogRedactor.redact("Family Group ID: 9876543"))
        assertEquals("account id mismatch", LogRedactor.redact("account id mismatch"))
    }

    @Test fun webApiKeyIsRedactedButDepotChunkIsKept() {
        val key = "0123456789abcdef0123456789abcdef"
        val chunk = "0123456789abcdef0123456789abcdef01234567"
        assertFalse(LogRedactor.redact("key $key").contains(key))
        assertTrue(LogRedactor.redact("chunk $chunk").contains(chunk))
    }

    @Test fun emailIsRedacted() {
        assertEquals("login <redacted:email> ok", LogRedactor.redact("login someone@example.com ok"))
    }

    @Test fun onlyLoaderDiagnosticsKeepHidlSharedLibraryNames() {
        val library = "android.hardware.graphics.mapper@4.0.so"
        val line = "dlopen failed: library \"$library\" not found"
        val pathLine = "dlopen failed: library \"/vendor/lib64/hw/$library\" not found"

        assertEquals(line, LogRedactor.redact(line))
        assertEquals(line, LogRedactor.redactForShare(line))
        assertEquals(pathLine, LogRedactor.redact(pathLine))
        assertEquals(pathLine, LogRedactor.redactForShare(pathLine))
    }

    @Test fun privacyRulesOverrideTheHidlSharedLibraryException() {
        val library = "android.hardware.graphics.mapper@4.0.so"
        assertEquals("token=<redacted:token>", LogRedactor.redact("token=$library"))
        assertEquals("username=<redacted:account>", LogRedactor.redact("username=$library"))
        assertEquals("{\"password\":\"<redacted:token>\"}", LogRedactor.redact("{\"password\":\"$library\"}"))
        assertEquals("{\"password\":\"<redacted:token>\"}", LogRedactor.redactForShare("{\"password\":\"$library\"}"))
        assertEquals("{\"password\":\"<redacted:token>\"}", LogRedactor.redact("{\"password\":\"don't-use-$library\"}"))
        assertEquals("{\"password\":\"<redacted:token>\"}", LogRedactor.redactForShare("{\"password\":\"don't-use-$library\"}"))

        val mixed = "dlopen failed: library \"$library\" not found; token=abcdef123456; contact=alice!$library; {\"password\":\"library \\\"$library\\\" not found\"}"
        val expected = "dlopen failed: library \"$library\" not found; token=<redacted:token>; contact=alice!<redacted:email>; {\"password\":\"<redacted:token>\"}"
        assertEquals(expected, LogRedactor.redact(mixed))
        assertEquals(expected, LogRedactor.redactForShare(mixed))

        val root = java.nio.file.Files.createTempDirectory("hidl-redactor").toFile()
        val users = java.io.File(root, "loginusers.vdf")
        users.writeText("\"AccountName\" \"$library\"")
        try {
            LogRedactor.learnAccounts(users)
            assertEquals("<redacted:account>", LogRedactor.redact(library))
        } finally {
            LogRedactor.learnAccounts()
            root.deleteRecursively()
        }
    }

    @Test fun hidlSharedLibraryNamesAreRedactedOutsideLoaderDiagnostics() {
        val library = "android.hardware.graphics.mapper@4.0.so"

        assertEquals("<redacted:email>", LogRedactor.redact(library))
        assertEquals("<redacted:email>", LogRedactor.redactForShare(library))
        assertEquals("/vendor/lib64/hw/<redacted:email>", LogRedactor.redact("/vendor/lib64/hw/$library"))
        for (punctuation in listOf("!", "#", "~", "/", "=")) {
            val expected = "contact=alice$punctuation<redacted:email>"
            assertEquals(expected, LogRedactor.redact("contact=alice$punctuation$library"))
            assertEquals(expected, LogRedactor.redactForShare("contact=alice$punctuation$library"))
        }
        assertEquals("<redacted:email>", LogRedactor.redact("$library.evil"))
        assertEquals("<redacted:email>", LogRedactor.redact("someone@company.so"))
        assertEquals("<redacted:email>", LogRedactor.redact("not$library"))
        assertEquals("<redacted:email>_debug", LogRedactor.redact("${library}_debug"))
        assertEquals("<redacted:email>.1", LogRedactor.redact("${library}.1"))
        assertEquals("<redacted:email>@attacker", LogRedactor.redact("${library}@attacker"))
        assertEquals("<redacted:email>", LogRedactor.redact("android.hardware.graphics.mapper@4.0.software"))
        assertEquals("<redacted:email>", LogRedactor.redact("android.hardware.graphics.mapper@4.0.so.evil"))
    }

    @Test fun loaderContextRequiresExactWordsAndABoundedAndroidPath() {
        val library = "android.hardware.graphics.mapper@4.0.so"
        val valid = "library \"/system/lib64/$library\" not found: needed by app"
        assertEquals(valid, LogRedactor.redact(valid))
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
            assertEquals(expected, LogRedactor.redact(line))
            assertEquals(expected, LogRedactor.redactForShare(line))
        }
    }

    @Test fun clockTimeIsNotAnAddress() {
        val line = "[2026-09-27 10:03:05] Startup"
        assertEquals(line, LogRedactor.redact(line))
    }

    @Test fun macAddressesAreRedactedInAnyLog() {
        assertEquals("  mac <redacted:mac>", LogRedactor.redact("  mac 02:ab:cd:ef:12:34"))
        assertEquals("controller <redacted:mac> connected", LogRedactor.redact("controller A2-B3-C4-D5-E6-F7 connected"))
        assertEquals("mac=<redacted:mac>, peer=<redacted:mac>", LogRedactor.redact("mac=02:ab:cd:ef:12:34, peer=a2:b3:c4:d5:e6:f7"))
        assertEquals("MAC:<redacted:mac>", LogRedactor.redact("MAC:02:ab:cd:ef:12:34"))
        assertEquals("MacAddress:<redacted:mac>", LogRedactor.redact("MacAddress:A2-B3-C4-D5-E6-F7"))
        assertEquals("{\"mac_address\":\"<redacted:mac>\"}", LogRedactor.redact("{\"mac_address\":\"02:ab:cd:ef:12:34\"}"))
    }

    @Test fun macRedactionPreservesOtherDiagnosticValues() {
        val line = "[12:34:56] server ab:cd:ef:12:34:56:78:90 partial=ab:cd:ef:12:34 mixed=ab:cd-ef:12:34:56"
        assertEquals(line, LogRedactor.redact(line))
    }

    @Test fun labelledDeviceIdentifiersAreRedacted() {
        for (label in listOf("Serial number", "serial_number", "serialNumber", "serial", "device_serial", "Controller Serial", "ANDROID_ID", "build.serial")) {
            assertEquals("$label: <redacted:serial>", LogRedactor.redact("$label: controller-123456"))
        }
        assertEquals("Serial number: <redacted:serial> connected", LogRedactor.redact("Serial number: 12345678901234567 connected"))
        assertEquals("{\"serial_number\":\"<redacted:serial>\",\"result\":0}", LogRedactor.redact("{\"serial_number\":\"controller 123456\",\"result\":0}"))
        assertEquals("device_serial = '<redacted:serial>'", LogRedactor.redact("device_serial = 'controller 123456'"))
    }

    @Test fun serialRedactionPreservesUnlabelledDiagnostics() {
        val line = "serial port initialized; serial_number_count=2; controller=12345678901234567"
        assertEquals(line, LogRedactor.redact(line))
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
            val once = LogRedactor.redact(line)
            assertEquals(once, LogRedactor.redact(once))
        }
    }

    @Test fun loginStateLineLosesAnEmailAccount() {
        val line = "[2026-10-07 21:14:03] SteamUI: INFO: Login: OnLoginStateChange someone.masked@example.com 2 1 0 0"
        val out = LogRedactor.redact(line)
        assertFalse(out.contains("someone.masked"))
        assertFalse(out.contains("example.com"))
        assertEquals("[2026-10-07 21:14:03] SteamUI: INFO: Login: OnLoginStateChange <redacted:account> 2 1 0 0", out)
        assertEquals(out, LogRedactor.redactForShare(line))
    }

    @Test fun loginStateLineLosesAPlainAccountName() {
        val line = "[2026-10-07 21:14:03] SteamUI: INFO: Login: OnLoginStateChange maskeduser42 2 1 0 0"
        val out = LogRedactor.redact(line)
        assertFalse(out.contains("maskeduser42"))
        assertEquals("[2026-10-07 21:14:03] SteamUI: INFO: Login: OnLoginStateChange <redacted:account> 2 1 0 0", out)
        assertEquals(out, LogRedactor.redactForShare(line))
    }

    @Test fun loginStateWithoutAnAccountIsKept() {
        val line = "SteamUI: INFO: Login: OnLoginStateChange  0 1 0 0"
        assertEquals(line, LogRedactor.redact(line))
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
            assertEquals(line, LogRedactor.redact(line))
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
        assertEquals("\tAccount ID: <redacted:account>", LogRedactor.redact("\tAccount ID: 123456789"))
    }

    @Test fun steamUserdataAndConfigPathsLoseTheAccountId() {
        assertEquals("saved to '/root/.local/share/Steam/userdata/<redacted:account>/7/remotecache.vdf'",
            LogRedactor.redact("saved to '/root/.local/share/Steam/userdata/123456789/7/remotecache.vdf'"))
        assertEquals("/Steam Controller Configs/<redacted:account>/config/x.vdf",
            LogRedactor.redact("/Steam Controller Configs/123456789/config/x.vdf"))
        assertEquals("File is in sync <redacted:account>/config/a.vdf", LogRedactor.redact("File is in sync 123456789/config/a.vdf"))
        assertEquals("AutoCloud checking local state for user <redacted:account>",
            LogRedactor.redact("AutoCloud checking local state for user 123456789"))
    }

    @Test fun steamFamilyGroupAndOwnersAreRedacted() {
        assertEquals("Loaded cached family info for account <redacted:account> ( groupID=<redacted:family>, name=\"<redacted:family>', role=1)",
            LogRedactor.redact("Loaded cached family info for account 123456789 ( groupID=999999, name=\"My Family', role=1)"))
        assertEquals("Loaded cached family info for account <redacted:account> ( groupID=<redacted:family>, name=\"<redacted:family>\", role=1)",
            LogRedactor.redact("Loaded cached family info for account 123456789 ( groupID=999999, name=\"O'Brien Family\", role=1)"))
        assertEquals("Loaded cached family info for account <redacted:account> ( groupID=<redacted:family>, name=\"<redacted:family>', role=1)",
            LogRedactor.redact("Loaded cached family info for account 123456789 ( groupID=999999, name=\"O'Brien Family', role=1)"))
        assertEquals("Loaded cached family info for account <redacted:account> ( groupID=<redacted:family>, name=\"<redacted:family>\", role=1)",
            LogRedactor.redact("Loaded cached family info for account 123456789 ( groupID=999999, name=\"O\\\"Brien's Family\", role=1)"))
        assertEquals("Loaded cached family info for account <redacted:account> ( groupID=<redacted:family>, name='<redacted:family>', role=1)",
            LogRedactor.redact("Loaded cached family info for account 123456789 ( groupID=999999, name='My Family', role=1)"))
        assertEquals("changed : available owner 0, preferred owner <redacted:account>, current player <redacted:account>",
            LogRedactor.redact("changed : available owner 0, preferred owner 55555555, current player 55555555"))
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
                LogRedactor.redact("Loaded cached family info for account 123456789 ( groupID=999999, name=\"O'Brien Family\", role=1) owner=obrien_player")
            )
        } finally {
            LogRedactor.learnAccounts()
            users.delete()
        }
    }

    @Test fun steamRemotePlayPeersAreRedacted() {
        assertEquals("Adding peer server '<redacted:host>' (192.168.1.5:27036)",
            LogRedactor.redact("Adding peer server 'MY-PC' (192.168.1.5:27036)"))
        assertEquals("Received broadcast message from client <redacted:client> (<redacted:host>): <redacted:client>:27036",
            LogRedactor.redact("Received broadcast message from client 17200000000000000000 (MY-PC): 17200000000000000000:27036"))
        assertEquals("Loaded client id: <redacted:client>", LogRedactor.redact("Loaded client id: 17200000000000000000"))
    }

    @Test fun steamIdentifierRulesAreIdempotent() {
        for (line in listOf(
            "\tAccount ID: 123456789",
            "saved to '/root/.local/share/Steam/userdata/123456789/7/remotecache.vdf'",
            "Loaded cached family info for account 123456789 ( groupID=999999, name=\"My Family', role=1)",
            "Received broadcast message from client 17200000000000000000 (MY-PC): 17200000000000000000:27036",
        )) {
            val once = LogRedactor.redact(line)
            assertEquals(once, LogRedactor.redact(once))
        }
    }

    @Test fun anOversizedDirectInputIsWithheldBeforeRegex() {
        val secret = "sessionid=abcdef123456"
        val line = "x".repeat(LogRedactor.MAX_LINE_LENGTH) + secret
        assertEquals(LogRedactor.OVERSIZED_LINE, LogRedactor.redact(line))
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
                LogRedactor.redact("owner=probe_account_39 persona=Player.+[40]"))
            assertEquals("owner=probe_account_390", LogRedactor.redact("owner=probe_account_390"))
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
            assertEquals("<redacted:account>", LogRedactor.redact("previous_player"))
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
            assertEquals("<redacted:account>", LogRedactor.redact("round2player0000"))
            assertEquals("<redacted:account>", LogRedactor.redact("round1player0000"))
            assertEquals("round0player0000", LogRedactor.redact("round0player0000"))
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
            assertEquals("<redacted:ip>", LogRedactor.redact("203.0.113.40"))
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
                LogRedactor.redact("local=203.0.113.40 server=203.0.113.200"))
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
            assertEquals(masked, LogRedactor.redact(line))
            assertEquals(masked, LogRedactor.redact(masked))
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
        for ((line, masked) in cases) assertEquals(masked, LogRedactor.redact(line))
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

    @Test fun learnedAccountsComeFromBothClients() {
        val root = java.nio.file.Files.createTempDirectory("redactor").toFile()
        try {
            val arm = java.io.File(root, "root/.local/share/Steam/config/loginusers.vdf")
            arm.parentFile.mkdirs()
            arm.writeText("\"users\" { \"7656\" { \"AccountName\" \"armplayer\" \"PersonaName\" \"Arm Persona\" } }")
            LogRedactor.learnFromRuntime(root)
            assertEquals("hi <redacted:account> and <redacted:account>", LogRedactor.redact("hi armplayer and Arm Persona"))
            val x64 = java.io.File(root, "root/.droiddeck-x64/.local/share/Steam/config/loginusers.vdf")
            x64.parentFile.mkdirs()
            x64.writeText("\"users\" { \"7656\" { \"AccountName\" \"x64player\" } }")
            LogRedactor.learnFromRuntime(root)
            assertEquals("<redacted:account> <redacted:account>", LogRedactor.redact("armplayer x64player"))
        } finally {
            LogRedactor.learnAccounts()
            root.deleteRecursively()
        }
    }
}
