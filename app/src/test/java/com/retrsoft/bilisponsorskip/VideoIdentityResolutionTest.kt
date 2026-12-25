package com.retrsoft.bilisponsorskip

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class VideoIdentityResolutionTest {
    @Test
    fun keepsValidBvidFromLegacyVideoDetail() {
        assertEquals(
            ResolvedVideoIdentity("BV17x411w7KC", "12345"),
            resolveVideoIdentity("  BV17x411w7KC  ", 170001L, 12345L),
        )
    }

    @Test
    fun convertsAidWhenLegacyPlayerSourceHasNoBvid() {
        assertEquals(
            ResolvedVideoIdentity("BV17x411w7KC", "67890"),
            resolveVideoIdentity(null, 170001L, 67890L),
        )
    }

    @Test
    fun fallsBackToAidWhenBvidIsInvalid() {
        assertEquals(
            ResolvedVideoIdentity("BV1Q541167Qg", "7"),
            resolveVideoIdentity("av455017605", 455017605L, 7L),
        )
    }

    @Test
    fun rejectsMissingOrInvalidIdentityParts() {
        assertNull(resolveVideoIdentity(null, null, 1L))
        assertNull(resolveVideoIdentity("BV17x411w7KC", 170001L, 0L))
        assertNull(resolveVideoIdentity(null, -1L, 1L))
    }

    @Test
    fun resolvesWhite611ModernScopeAidAndCidWhenBvidIsEmpty() {
        val resolved = resolveVideoIdentity("", 117_828_703_230_460L, 44_664_818_833L)
        assertEquals(ResolvedVideoIdentity(BvId.fromAid(117_828_703_230_460L), "44664818833"), resolved)
        // Deep-link scope events can carry only a BVID and leave cid at zero; PlayerMoss confirms them later.
        assertNull(resolveVideoIdentity("BV1Y1SWzYEH6", 0L, 0L))
    }

    @Test
    fun resolvesBothWhiteAndPinkModernScopeFieldLayouts() {
        val white = resolveModernDetailFields(
            b = "white-extra-field",
            c = 117_828_703_230_460L,
            d = "",
            e = 44_664_818_833L,
        )
        val pink = resolveModernDetailFields(
            b = 117_828_703_230_460L,
            c = "",
            d = 44_664_818_833L,
            e = "6",
        )
        assertEquals(ModernDetailFields("", 117_828_703_230_460L, 44_664_818_833L), white)
        assertEquals(white, pink)
        assertEquals(
            ModernDetailFields("BV1Y1SWzYEH6", 0L, 0L),
            resolveModernDetailFields(b = 0L, c = "BV1Y1SWzYEH6", d = 0L, e = "6"),
        )
    }
}
