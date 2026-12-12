package com.reiniertutoriales.vireolumatv.activity.main

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.drawable.AdaptiveIconDrawable
import android.graphics.drawable.Drawable
import android.os.Build
import com.reiniertutoriales.vireolumatv.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, qualifiers = "mdpi")
class BrandResourcesTest {
    @Config(sdk = [24, 25])
    @Test fun legacyTvLaunchersKeepTheirRequiredLogicalSizes() {
        val app = RuntimeEnvironment.getApplication()
        val icon = app.getDrawable(R.mipmap.ic_launcher)!!
        assertEquals(80, icon.intrinsicWidth)
        assertEquals(80, icon.intrinsicHeight)
        val banner = app.getDrawable(R.mipmap.tv_banner)!!
        assertEquals(160, banner.intrinsicWidth)
        assertEquals(90, banner.intrinsicHeight)
    }

    @Test fun inAppArtworkCoversItsComposeBoundsAtMdpi() {
        val app = RuntimeEnvironment.getApplication()
        val mark = app.getDrawable(R.drawable.brand_lockup)!!
        assertEquals(240, mark.intrinsicWidth)
        assertEquals(103, mark.intrinsicHeight)
        val symbol = app.getDrawable(R.drawable.brand_symbol)!!
        assertEquals(26, symbol.intrinsicWidth)
        assertEquals(26, symbol.intrinsicHeight)
    }

    @Test fun materialBrandPairsKeepReadableContrast() {
        val app = RuntimeEnvironment.getApplication()
        fun luminance(color: Int): Double {
            fun channel(shift: Int): Double {
                val value = (color shr shift and 255) / 255.0
                return if (value <= 0.04045) value / 12.92 else Math.pow((value + 0.055) / 1.055, 2.4)
            }
            return 0.2126 * channel(16) + 0.7152 * channel(8) + 0.0722 * channel(0)
        }
        for ((foreground, background) in listOf(
            R.color.brand_foreground to R.color.brand_on_primary,
            R.color.brand_on_container to R.color.brand_container,
            R.color.on_surface to R.color.background,
            R.color.on_surface_variant to R.color.surface_high,
        )) {
            val a = luminance(app.getColor(foreground))
            val b = luminance(app.getColor(background))
            assertTrue((maxOf(a, b) + 0.05) / (minOf(a, b) + 0.05) >= 4.5)
        }
    }

    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Config(sdk = [26, 28, 33, 37])
    @Test fun adaptiveIconAndBannerRenderTheApprovedPalette() {
        val app = RuntimeEnvironment.getApplication()
        val icon = app.getDrawable(R.mipmap.ic_launcher)!!
        val banner = app.getDrawable(R.mipmap.tv_banner)!!
        assertTrue(icon is AdaptiveIconDrawable)
        assertTrue(banner is AdaptiveIconDrawable)
        val background = app.getColor(R.color.brand_background)
        fun render(name: String, drawable: Drawable, width: Int, height: Int) {
            val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            try {
                drawable.setBounds(0, 0, width, height)
                drawable.draw(Canvas(bitmap))
                val pixels = IntArray(width * height)
                bitmap.getPixels(pixels, 0, width, 0, 0, width, height)
                assertTrue("Visible mark in $name", pixels.count { (it shr 8 and 255) > 100 && (it and 255) > 100 && (it shr 16 and 255) < 40 } > width * height / 100)
                assertTrue("Full-bleed backdrop in $name", pixels.count { it == background } > width * height / 100)
                val output = File("build/reports/ui/brand-$name-api-${Build.VERSION.SDK_INT}.png")
                output.parentFile!!.mkdirs()
                output.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
            } finally { bitmap.recycle() }
        }
        render("icon", icon, 320, 320)
        render("banner", banner, 640, 360)
        render("internal", app.getDrawable(R.drawable.brand_logo)!!, 320, 320)
        render("about", app.getDrawable(R.drawable.brand_lockup)!!, 960, 413)
    }
}
