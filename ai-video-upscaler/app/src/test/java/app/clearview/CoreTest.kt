package app.clearview

import app.clearview.core.*
import app.clearview.core.Target
import org.junit.Assert.*
import org.junit.Test

class CoreTest {
    @Test fun outputFitsTargetAndKeepsAspect() {
        assertEquals(Dimensions(3840, 2160), Planner.outputSize(1920, 1080, Target.UHD_4K))
        assertEquals(Dimensions(2160, 3840), Planner.outputSize(720, 1280, Target.UHD_4K))
        assertEquals(Dimensions(3840, 1600), Planner.outputSize(1920, 800, Target.UHD_4K))
        assertEquals(Dimensions(2880, 2160), Planner.outputSize(640, 480, Target.UHD_4K))
        assertEquals("never shrinks", Dimensions(3840, 2160), Planner.outputSize(3840, 2160, Target.FULL_HD))
        assertEquals("even sizes", 0, Planner.outputSize(639, 481, Target.SOURCE).run { width % 2 + height % 2 })
    }

    @Test fun plansPickScale() {
        fun p(w: Int, h: Int, e: Engine) = Planner.plan(w, h, Target.UHD_4K, e)
        assertEquals("fast_x2", p(1920, 1080, Engine.FAST).modelAsset)
        assertEquals("fast_x3", p(1280, 720, Engine.FAST).modelAsset)
        assertEquals("fast_x4", p(854, 480, Engine.FAST).modelAsset)
        assertEquals(Dimensions(960, 540), p(1920, 1080, Engine.DETAIL).work)
        assertEquals(Dimensions(854, 480), p(854, 480, Engine.DETAIL).work)
        assertNull(p(3840, 2160, Engine.FAST).modelAsset)
        assertEquals(Dimensions(480, 270), Planner.plan(1920, 1080, Target.SOURCE, Engine.DETAIL).work)
        val limited = Planner.plan(2560, 1440, Target.UHD_4K, Engine.FAST, 4096)
        assertTrue(limited.work.width * limited.scale <= 4096)
    }

    @Test fun tilesCoverEveryPixelWithContext() {
        for (overlap in listOf(8, 16)) for (len in 1..2100) {
            val s = Tiling.starts(len, 288, overlap)
            val c = Tiling.cuts(s, len, 288)
            assertEquals(0, c.first()); assertEquals(len, c.last())
            for (i in s.indices) {
                assertTrue(c[i + 1] > c[i])
                if (i > 0) assertTrue("len $len", c[i] - s[i] >= overlap)
                if (i < s.lastIndex) assertTrue("len $len", s[i] + 288 - c[i + 1] >= overlap)
                if (len > 288) assertTrue(s[i] + 288 <= len)
            }
        }
        assertEquals(7, Tiling.starts(1920, 288, 8).size)
        assertEquals(2, Tiling.starts(540, 288, 16).size)
    }

    @Test fun autoEnhanceLiftsDarkAndLeavesGoodAlone() {
        val dark = AutoEnhance.analyse(IntArray(10000) { val v = 10 + it % 40; v shl 16 or (v shl 8) or v })
        assertTrue(dark.exposure > .2f && dark.shadows > .1f && dark.contrast > .2f)
        val blue = AutoEnhance.analyse(IntArray(10000) { val v = it % 200; v shl 16 or (v shl 8) or (v + 25) })
        assertTrue(blue.warmth > 0)
        val good = AutoEnhance.analyse(IntArray(10000) { val v = it % 220; v + 30 shl 16 or (v shl 8) or v })
        assertTrue(good.exposure in -.1f..0.1f && good.contrast < .1f)
    }

    @Test fun bitrateIsSane() {
        val hevc4k = Planner.bitrate(Dimensions(3840, 2160), 30f, true)
        assertTrue(hevc4k in 25_000_000..45_000_000)
        assertTrue(Planner.bitrate(Dimensions(3840, 2160), 60f, true) < hevc4k * 2)
    }
}
