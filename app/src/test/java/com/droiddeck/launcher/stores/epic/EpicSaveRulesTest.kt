package com.droiddeck.launcher.stores.epic

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class EpicSaveRulesTest {
    @Test fun aDirectoryPatternMatchesEverythingUnderTheFolderOnly() {
        val r = EpicSaveRules("Saves/", "")
        assertTrue(r.allows("Saves/slot1.sav"))
        assertTrue(r.allows("Saves/nested/deep/slot2.sav"))
        assertFalse(r.allows("MySaves/slot1.sav"))
        assertFalse(r.allows("Saves"))
        assertFalse(r.allows("Saves.txt"))
    }

    @Test fun aPlainPatternMatchesNamesThatEndWithIt() {
        val r = EpicSaveRules("slot.sav", "")
        assertTrue(r.allows("slot.sav"))
        assertTrue(r.allows("Dir/slot.sav"))
        assertTrue(r.allows("Dir/myslot.sav"))
        assertFalse(r.allows("Dir/slot2.sav"))
        assertFalse(r.allows("slot.sav.bak"))
    }

    @Test fun wildcardsSpanPathSeparators() {
        val r = EpicSaveRules("*.json", "")
        assertTrue(r.allows("a.json"))
        assertTrue(r.allows("Deep/Dir/x.json"))
        assertFalse(r.allows("Deep/Dir/x.json.bak"))
        assertFalse(r.allows("Deep/Dir/x.sav"))
        val q = EpicSaveRules("slot?.sav", "")
        assertTrue(q.allows("slot1.sav"))
        assertTrue(q.allows("slot/.sav"))
        assertFalse(q.allows("slot12.sav"))
        val c = EpicSaveRules("slot[0-9].sav", "")
        assertTrue(c.allows("slot7.sav"))
        assertFalse(c.allows("slotA.sav"))
    }

    @Test fun aCharacterClassMatchesFnmatchNotRegexSemantics() {
        // fnmatch's negation is `[!...]`; a leading `^` is a class member, not a negation.
        val caret = EpicSaveRules("slot[^a].sav", "")
        assertTrue(caret.allows("slot^.sav"))
        assertTrue(caret.allows("slota.sav"))
        assertFalse(caret.allows("slotb.sav"))
        val negate = EpicSaveRules("slot[!a].sav", "")
        assertTrue(negate.allows("slotb.sav"))
        assertFalse(negate.allows("slota.sav"))
    }

    @Test fun everythingIsCaseInsensitive() {
        assertTrue(EpicSaveRules("*.JSON", "").allows("Dir/x.json"))
        assertTrue(EpicSaveRules("SAVES/", "").allows("saves/a.dat"))
        assertTrue(EpicSaveRules("Slot.SAV", "").allows("Dir/slot.sav"))
        assertTrue(EpicSaveRules("", "*.Tmp").allows("keep.sav"))
        assertFalse(EpicSaveRules("", "*.Tmp").allows("junk.TMP"))
    }

    @Test fun characterClassesKeepLiteralAmpersandsAndRejectInvalidRanges() {
        assertTrue(EpicSaveRules("slot[a&&b].sav", "").allows("slot&.sav"))
        assertFalse(EpicSaveRules("", "slot[a&&b].sav").allows("slotb.sav"))
        assertFalse(EpicSaveRules("slot[z-a].sav", "").allows("slotx.sav"))
        assertTrue(EpicSaveRules("", "slot[z-a].sav").allows("slotx.sav"))
    }

    @Test fun anEmptyIncludeAllowsEverything() {
        assertTrue(EpicSaveRules("", "").allows("anything.bin"))
        assertTrue(EpicSaveRules(EpicSaveRules.parse(""), EpicSaveRules.parse("")).allows("Deep/anything.bin"))
        assertTrue(EpicSaveRules(emptyList(), emptyList()).allows("anything.bin"))
    }

    @Test fun anExcludeHitWinsOverTheInclude() {
        val r = EpicSaveRules("*.json", "cache/")
        assertFalse(r.allows("cache/state.json"))
        assertTrue(r.allows("saves/state.json"))
        assertFalse(r.allows("cache/whatever.txt"))
    }

    @Test fun excludeAloneFiltersWithoutAnInclude() {
        val r = EpicSaveRules("", "*.tmp")
        assertTrue(r.allows("a.sav"))
        assertTrue(r.allows("Deep/b.sav"))
        assertFalse(r.allows("a.tmp"))
    }

    @Test fun commaSeparatedPatternsAreSplitAndTrimmed() {
        assertEquals(listOf("*.json", "*.sav"), EpicSaveRules.parse(" *.json , *.sav ,,"))
        assertEquals(emptyList<String>(), EpicSaveRules.parse(""))
        assertEquals(emptyList<String>(), EpicSaveRules.parse(" , , "))
        val r = EpicSaveRules("*.json,*.sav", "")
        assertTrue(r.allows("x.sav"))
        assertTrue(r.allows("y.json"))
        assertFalse(r.allows("z.txt"))
    }

    @Test fun directoryPatternsNormalizeBackslashesAndCollapseStars() {
        val r = EpicSaveRules("Saves\\", "Cache\\,*.**tmp")
        assertTrue(r.allows("Saves/slot1.sav"))
        assertTrue(r.allows("Saves\\slot2.sav"))
        assertFalse(r.allows("Cache/a.sav"))
        assertFalse(r.allows("Saves/x.tmp"))
        assertTrue(EpicSaveRules.fnmatch("a****b", "axxxb"))
        assertFalse(EpicSaveRules.fnmatch("a****b", "axxxc"))
        val multiStar = "*a*a*a*a*a*a*a*a*a*a*b"
        assertFalse(EpicSaveRules.fnmatch(multiStar, "a".repeat(80) + "c"))
        assertTrue(EpicSaveRules.fnmatch(multiStar, "a".repeat(20) + "b"))
        assertTrue(EpicSaveRules.fnmatch("slot[!0-2].sav", "slot3.sav"))
        assertFalse(EpicSaveRules.fnmatch("slot[!0-2].sav", "slot1.sav"))
    }
}
