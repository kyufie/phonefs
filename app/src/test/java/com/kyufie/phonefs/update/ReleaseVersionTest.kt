package com.kyufie.phonefs.update

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ReleaseVersionTest {

    @Test
    fun `parses versions with or without v prefix`() {
        assertEquals(SemanticVersion(0, 1, 0), SemanticVersion.parse("0.1.0"))
        assertEquals(SemanticVersion(0, 1, 0), SemanticVersion.parse("v0.1.0"))
        assertEquals(SemanticVersion(1, 2, 3, preRelease = "rc1"), SemanticVersion.parse("v1.2.3-rc1"))
        assertEquals(SemanticVersion(1, 2, 3), SemanticVersion.parse("v1.2.3+build42"))
        assertEquals(
            SemanticVersion(1, 2, 3, preRelease = "beta.1"),
            SemanticVersion.parse("v1.2.3-beta.1+exp.sha")
        )
        assertNull(SemanticVersion.parse("0.1"))
        assertNull(SemanticVersion.parse("1.2.3-"))
        assertNull(SemanticVersion.parse("1.2.3+"))
        assertNull(SemanticVersion.parse("latest"))
    }

    @Test
    fun `compares versions numerically and orders prerelease per semver`() {
        val v010 = SemanticVersion.parse("0.1.0")!!
        val v020 = SemanticVersion.parse("v0.2.0")!!
        val v0100 = SemanticVersion.parse("v0.10.0")!!
        val v020Alpha = SemanticVersion.parse("v0.2.0-alpha")!!
        val v020Alpha1 = SemanticVersion.parse("v0.2.0-alpha.1")!!
        val v020AlphaBeta = SemanticVersion.parse("v0.2.0-alpha.beta")!!
        val v020Rc1 = SemanticVersion.parse("v0.2.0-rc1")!!
        val v020Rc2 = SemanticVersion.parse("v0.2.0-rc2")!!
        val v020RcDot2 = SemanticVersion.parse("v0.2.0-rc.2")!!
        val v020RcDot10 = SemanticVersion.parse("v0.2.0-rc.10")!!
        val v020Build = SemanticVersion.parse("v0.2.0+20261228")!!

        assertTrue(v020 > v010)
        assertTrue(v0100 > v020)
        assertTrue(v020 > v020Rc1)
        assertTrue(v020Rc1 > v010)
        assertTrue(v020Rc2 > v020Rc1)
        assertTrue(v020Alpha1 > v020Alpha)
        assertTrue(v020AlphaBeta > v020Alpha1)
        assertTrue(v020RcDot10 > v020RcDot2)
        assertEquals(0, v010.compareTo(SemanticVersion.parse("v0.1.0")!!))
        assertEquals(0, v020.compareTo(v020Build))
    }

    @Test
    fun `extracts tag from version json`() {
        assertEquals("v0.2.0", parseReleaseTag("""{"tag":"v0.2.0"}"""))
        assertEquals("v1.0.0", parseReleaseTag("""{ "tag" : "v1.0.0" }"""))
        assertNull(parseReleaseTag("""{"version":"v0.2.0"}"""))
        assertNull(parseReleaseTag("""{"tag":"invalid"}"""))
        assertNull(parseReleaseTag(""))
    }
}
