package com.nuvio.app.features.player.desktop

import androidx.compose.ui.graphics.Color
import com.nuvio.app.features.player.SubtitleAppearance
import com.nuvio.app.features.player.SubtitleStyleState
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class NativePlayerOutlineShadowTest {
    private fun style(outlineEnabled: Boolean, shadowSize: Int) = SubtitleStyleState(
        outlineColor = Color.Red,
        outlineEnabled = outlineEnabled,
        outlineWidth = 3,
        appearance = SubtitleAppearance(shadowEnabled = true, shadowOpacity = 60, shadowSize = shadowSize),
    )

    @Test
    fun `shadow settings leave the outline unchanged`() {
        for (shadowSize in 1..8) {
            val shadow = style(outlineEnabled = true, shadowSize = shadowSize).toMpvSubtitleShadow()

            assertEquals(0f, shadow.blur)
            assertEquals("#FFFF0000", shadow.outlineColor)
            assertEquals(3f, shadow.outlineSize)
            assertEquals(shadowSize.toFloat(), shadow.offset)
            assertEquals("#99000000", shadow.color)
        }
    }

    @Test
    fun `shadow stays soft without an outline`() {
        val shadow = style(outlineEnabled = false, shadowSize = 4).toMpvSubtitleShadow()

        assertTrue(shadow.blur > 0f)
        assertEquals("#00000000", shadow.outlineColor)
        assertEquals(1f, shadow.outlineSize)
    }
}
