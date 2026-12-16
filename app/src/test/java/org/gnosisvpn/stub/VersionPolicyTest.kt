package org.gnosisvpn.stub

import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Owner decision (2026-11-19): until further notice every release stays in the 0.0.x range.
 * versionCode keeps rising (it only has to grow so an update installs over the previous build).
 * A build with exit mode says so in its version: 0.0.x-dgen (owner decision, 2026-12-16).
 */
class VersionPolicyTest {
    @Test fun versionNameStaysIn00x() {
        assertTrue("versionName ${BuildConfig.VERSION_NAME} must be 0.0.x", Regex("""0\.0\.\d+(-dgen)?""").matches(BuildConfig.VERSION_NAME))
    }
}
