package org.gnosisvpn.stub

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Owner rules: an APK that sends its log to the developer says "debug" and "logging" in its file
 * name, and the release title and the first line of the notes say so (2026-11-23). Every release
 * also publishes the same build without any logging code (2026-12-03): built with -PnoRelay,
 * checked with RELAY=0, named -debug-no-logging.apk. Downloading one must never be possible
 * without seeing which it is.
 */
class ReleaseNamingTest {
    private val wf = File("../.github/workflows/release.yml").readText()

    @Test fun theApkFileNamesSayWhetherTheyLog() {
        val logging = Regex("""\bout=(.+\.apk)""").findAll(wf).map { it.groupValues[1] }.toList()
        val nolog = Regex("""\bnolog=(.+\.apk)""").findAll(wf).map { it.groupValues[1] }.toList()
        assertEquals("one APK with logging (out=...)", 1, logging.size)
        assertEquals("one APK without logging (nolog=...)", 1, nolog.size)
        assertTrue("APK name ${logging[0]} must end in -debug-logging.apk", logging[0].endsWith("-debug-logging.apk"))
        assertTrue("APK name ${nolog[0]} must end in -debug-no-logging.apk", nolog[0].endsWith("-debug-no-logging.apk"))
        val create = wf.lines().first { it.contains("gh release create") }
        val published = Regex("""\$\{?(\w+)\}?(?=[ "])""").findAll(create).map { it.groupValues[1] }.filter { it.startsWith("APK") }.toSet()
        assertEquals("only the two APKs and their checksums are published", setOf("APK", "APK_NOLOG"), published)
        assertTrue("no other .apk may be published", !Regex("""gh release create[^\n]*\.apk""").containsMatchIn(wf))
    }

    @Test fun theNoLoggingApkIsBuiltWithoutTheRelayAndCheckedForIt() {
        val build = wf.substringAfter("name: Build and check the APK without logging").substringBefore("- uses:")
        assertTrue("built with -PnoRelay", build.contains("assembleDebug -PphoneOnly -PnoRelay"))
        assertTrue("checked with RELAY=0", build.contains("RELAY=0 PHONE_ONLY=1 sh scripts/check-apk.sh"))
        assertTrue("copied after its own build", build.indexOf("-PnoRelay") < build.indexOf("nolog="))
    }

    /** Owner rule (2026-12-16): a release with exit mode is labelled -dgen everywhere, and its title and notes say what that is. */
    @Test fun aReleaseWithExitModeSaysSo() {
        val create = wf.lines().first { it.contains("gh release create") }
        assertTrue("the title names it: $create", create.contains("\$EXIT_TITLE"))
        assertTrue(wf.contains("EXIT_TITLE= WITH EXIT MODE"))
        assertTrue("the notes explain it", wf.contains("**THIS BUILD CONTAINS AN EXIT (-dgen).**"))
        val check = File("../scripts/check-apk.sh").readText()
        assertTrue("check-apk.sh refuses an exit without the label, and the label without an exit", check.contains("*-dgen)") && check.contains("exit mode is built in, but the version does not say -dgen"))
    }

    @Test fun theReleaseTitleAndNotesSayWhichLogs() {
        val create = wf.lines().first { it.contains("gh release create") }
        assertTrue("release title must say logging is on in one: $create", create.contains("with logging on, and without logging"))
        assertTrue("the notes must open with the logging warning", wf.contains("**TWO DEBUG BUILDS; ONE HAS LOGGING ON.**"))
    }
}
