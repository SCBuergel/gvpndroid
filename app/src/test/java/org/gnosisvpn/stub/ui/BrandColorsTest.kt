package org.gnosisvpn.stub.ui

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** The app wears the launcher icon's colors, and its text stays readable on them. */
class BrandColorsTest {
    private val navy = Color(0xFF1A1751)
    private val pink = Color(0xFFFF4288)

    private fun contrast(a: Color, b: Color): Double {
        val (hi, lo) = listOf(a.luminance() + .05, b.luminance() + .05).sortedDescending()
        return hi / lo
    }

    private fun res(path: String) = File("src/main/res/$path").readText()

    @Test fun iconAndAppShareNavyAndPink() {
        assertTrue(res("values/colors.xml").contains("""name="launcher_bg">#1A1751<"""))
        assertTrue(res("drawable/ic_launcher_fg.xml").contains("""fillColor="#FFFF4288""""))
        for (p in listOf(LightPal, DarkPal)) { assertEquals(pink, p.pc); assertEquals(navy, p.onPc); assertEquals(pink, p.sync) }
        assertEquals(navy, LightPal.primary)
    }

    @Test fun iconsDrawTheLogosOwl() {
        for (f in listOf("ic_launcher_fg", "ic_owl")) assertTrue(f, res("drawable/$f.xml").contains(LogoPaths.P2))
    }

    /** The window's color before the first frame is the page's: no flash at the start. */
    @Test fun windowBackgroundIsThePages() {
        fun bg(dir: String) = Color(0xFF000000 or Regex("window_bg\">#(\\w{6})").find(res("$dir/colors.xml"))!!.groupValues[1].toLong(16))
        assertEquals(LightPal.bg, bg("values")); assertEquals(DarkPal.bg, bg("values-night"))
    }

    @Test fun textIsReadable() {
        for (p in listOf(LightPal, DarkPal)) {
            val pairs = mapOf(
                "primary" to (p.onPrimary to p.primary), "go" to (p.onPc to p.pc), "tonal" to (p.onSc to p.sc),
                "ok" to (p.onOkc to p.okc), "warn" to (p.onWc to p.wc), "err" to (p.onEc to p.ec), "lav" to (p.onLavc to p.lavc), "inv" to (p.onInv to p.inv),
            ) + listOf(p.bg, p.surfLo, p.surf, p.surfHi).flatMapIndexed { i, g ->
                listOf("on" to p.on, "onV" to p.onV, "primaryT" to p.primaryT, "okT" to p.okT, "warnT" to p.warn, "errT" to p.err, "lavT" to p.lav).map { "${it.first}@$i" to (it.second to g) }
            }
            for ((k, v) in pairs) contrast(v.first, v.second).let { assertTrue("$k dark=${p.dark}: $it", it >= 4.5) }
            // shapes: the route, the signal bars, outlines
            for (g in listOf(p.bg, p.surfLo)) for ((k, v) in mapOf("sync" to p.sync, "sigOk" to p.sigOk, "outline" to p.outline))
                contrast(v, g).let { assertTrue("$k dark=${p.dark}: $it", it >= 2.9) }
        }
    }

    /** The splash screen's notice about the log relay: full size, and dark ink by day, light ink by night. */
    @Test fun splashNoticeIsReadable() {
        for ((dir, pal) in mapOf("drawable-xxxhdpi" to LightPal, "drawable-night-xxxhdpi" to DarkPal)) {
            // android.jar, which tests compile against, has no javax.imageio; the JVM that runs them does
            val img = Class.forName("javax.imageio.ImageIO").getMethod("read", File::class.java).invoke(null, File("src/debugRelay/res/$dir/splash_debug_notice.png"))
            val c = Class.forName("java.awt.image.BufferedImage")
            val w = c.getMethod("getWidth").invoke(img) as Int; val h = c.getMethod("getHeight").invoke(img) as Int
            assertEquals(dir, 800 to 320, w to h)
            val int = Int::class.java
            val px = c.getMethod("getRGB", int, int, int, int, IntArray::class.java, int, int).invoke(img, 0, 0, w, h, null, 0, w) as IntArray
            val ink = px.filter { it ushr 24 == 255 }
            assertTrue("$dir: ${ink.size} px of text", ink.size in 5_000..80_000)
            for (i in ink.toSet()) assertTrue("$dir: ${Integer.toHexString(i)}", contrast(Color(i), pal.bg) >= 7)
        }
    }
}
