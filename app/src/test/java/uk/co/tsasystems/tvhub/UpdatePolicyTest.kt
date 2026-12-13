package uk.co.tsasystems.tvhub

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import uk.co.tsasystems.tvhub.update.Remote

class UpdatePolicyTest {
    private val release = Remote(100, "1.0", "stable", "https://example.org/app.apk", "af".repeat(32), "", "")

    @Test fun changeOfChannelOrVersionInvalidatesCachedBuild() {
        assertTrue(release.eligible("stable", 99))
        assertFalse(release.eligible("beta", 99))
        assertFalse(release.eligible("stable", 100))
        assertFalse(release.eligible("stable", 101))
    }

    @Test fun malformedOrAbsentChecksumCannotBeOffered() {
        for (digest in listOf("", "0".repeat(63), "g".repeat(64), "a".repeat(65))) {
            assertFalse(release.copy(sha256 = digest).eligible("stable", 99))
        }
    }
}
