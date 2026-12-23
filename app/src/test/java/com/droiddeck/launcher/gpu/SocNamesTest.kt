package com.droiddeck.launcher.gpu

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SocNamesTest {
    private fun props(vararg pairs: Pair<String, String>): (String) -> String = { pairs.toMap()[it].orEmpty() }

    @Test fun theModelIsFoundWhereVendorsPutIt() {
        assertEquals("SG8350P", SocNames.model(props("ro.vendor.qti.soc_model" to "SG8350P", "ro.fota.platform" to "MSM_13.0")))
        assertEquals("QCS8550", SocNames.model(props("ro.soc.model" to "QCS8550", "ro.vendor.qti.soc_model" to "other")))
        assertEquals("", SocNames.model(props("ro.fota.platform" to "MSM_13.0")))
        assertEquals("QTI SM8750P", SocNames.model(props("ro.soc.model" to "unknown", "ro.vendor.qti.soc_model" to "QTI SM8750P")))
    }

    @Test fun knownModelsAndPlatformsGetTheirNames() {
        assertEquals("Snapdragon 8 Gen 2", SocNames.name("QCS8550", ""))
        assertEquals("Snapdragon G3x Gen 2", SocNames.name("SG8275", "kalama"))
        assertEquals("Snapdragon G3 Gen 3", SocNames.name("SG8350P", "pineapple"))
        assertEquals("Snapdragon 730G", SocNames.name("SM7150-AB", "sm6150"))
        assertEquals("Snapdragon 730", SocNames.name("SDM730", "sm6150"))
        assertEquals("Snapdragon 870", SocNames.name("SM8250-AC", "kona"))
        assertEquals("Snapdragon 855+/860", SocNames.name("SM8150-AC", "msmnile"))
        assertEquals("Snapdragon 888+", SocNames.name("SM8350-AC", "lahaina"))
        assertEquals("Snapdragon 732G", SocNames.name("SM7150-AC", "sm6150"))
        assertEquals("Snapdragon 8 Gen 3", SocNames.name("SM8650-AC", "pineapple"))
        assertEquals("Snapdragon 8 Elite", SocNames.name("SM8750-AC", "sun"))
        assertEquals("Snapdragon 8 Elite Gen 5 (SM8850-AC)", SocNames.label("SM8850-AC", "canoe"))
        assertNull(SocNames.name("UNKNOWN", "sm6150"))
        assertNull(SocNames.name("UNKNOWN", "sm7150"))
        assertNull(SocNames.name("XYZ123", "nowhere"))
        assertEquals("Snapdragon 8 Gen 2 (QCS8550)", SocNames.label("QCS8550", ""))
        assertEquals("Snapdragon G3x Gen 2 (SG8275)", SocNames.label("SG8275", "kalama"))
        assertEquals("Snapdragon G3 Gen 3 (SG8350P)", SocNames.label("SG8350P", "pineapple"))
        assertEquals("XYZ123", SocNames.label("XYZ123", ""))
    }
    @Test fun platformFamilyOnlyForPhonePartsOrNoModel() {
        assertEquals("Dragonwing Q-7790", SocNames.name("CQ7790S", "sun"))
        assertNull(SocNames.name("CQ1234X", "sun"))
        assertEquals("Snapdragon 8 Elite family", SocNames.name("SM9999", "sun"))
        assertEquals("Snapdragon 8 Elite family", SocNames.name("", "sun"))
        assertEquals("Snapdragon 8 Elite Gen 5 family", SocNames.name("", "canoe"))
    }

    @Test fun qtiPrefixIsNormalizedWithoutGuessingOtherModelVariants() {
        assertEquals("Snapdragon 8 Elite Extreme Gen 6", SocNames.name("SM8975", ""))
        assertEquals("Snapdragon 8 Elite Extreme Gen 6", SocNames.name("QTI SM8975", ""))
        assertEquals("Snapdragon 8 Elite Extreme Gen 6", SocNames.name(" qti sm8975 ", ""))
        assertEquals("Snapdragon 8 Elite Extreme Gen 6 (QTI SM8975)", SocNames.label("QTI SM8975", ""))
        assertEquals("Snapdragon 8 Elite", SocNames.name("QTI SM8750P", ""))
        assertNull(SocNames.name("SM89750", ""))
        assertNull(SocNames.name("SM8975-PRO", ""))
        assertNull(SocNames.name("Qualcomm SM8975", ""))
    }
    @Test fun plainNameNeverGuessesFromThePlatform() {
        assertEquals("Snapdragon 8 Gen 2 (SM8550)", SocNames.plainName("SM8550", "QTI"))
        assertEquals("Dragonwing Q-7790 (CQ7790S)", SocNames.plainName("CQ7790S", "Moorechip"))
        assertEquals("Moorechip CQ1234X", SocNames.plainName("CQ1234X", "Moorechip"))
        assertEquals("CQ1234X", SocNames.plainName("CQ1234X", ""))
    }
}
