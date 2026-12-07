package com.minitv.live

import com.minitv.live.ui.channelSwipeDelta
import org.junit.Assert.assertEquals
import org.junit.Test

class TouchUiTest {
    @Test fun horizontalSwipesChangeChannelsOnlyInPortrait() {
        assertEquals(1, channelSwipeDelta(-180f, 80f, verticalOnly = false))
        assertEquals(-1, channelSwipeDelta(180f, 80f, verticalOnly = false))
        assertEquals(0, channelSwipeDelta(-180f, 80f, verticalOnly = true))
        assertEquals(0, channelSwipeDelta(180f, 80f, verticalOnly = true))
    }

    @Test fun verticalSwipesWorkInBothOrientations() {
        for (verticalOnly in listOf(false, true)) {
            assertEquals(1, channelSwipeDelta(30f, -180f, verticalOnly))
            assertEquals(-1, channelSwipeDelta(30f, 180f, verticalOnly))
            assertEquals(0, channelSwipeDelta(10f, 60f, verticalOnly))
        }
    }
}
