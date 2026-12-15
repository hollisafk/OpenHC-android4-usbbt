package io.github.gcbond.openhc.platform.media

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CallVolumeStateTest {

    @Test
    fun nothingActiveAtStart() {
        assertFalse(CallVolumeState().active)
    }

    @Test
    fun callPhaseAloneIsEnough() {
        val state = CallVolumeState()
        val owner = Any()
        state.setCallPhase(owner, true)
        assertTrue(state.active)
        state.setCallPhase(owner, false)
        assertFalse(state.active)
    }

    @Test
    fun soundingTrackAloneIsEnough() {
        val state = CallVolumeState()
        val owner = Any()
        state.setCallTrack(owner, true)
        assertTrue(state.active)
        state.setCallTrack(owner, false)
        assertFalse(state.active)
    }

    @Test
    fun oneSourceStoppingDoesNotClearTheOther() {
        val state = CallVolumeState()
        val owner = Any()
        state.setCallPhase(owner, true)
        state.setCallTrack(owner, true)
        state.setCallPhase(owner, false)
        assertTrue(state.active)
        state.setCallTrack(owner, false)
        assertFalse(state.active)
    }

    @Test
    fun clearDropsBothSourcesOfThatOwner() {
        val state = CallVolumeState()
        val a = Any()
        val b = Any()
        state.setCallPhase(a, true)
        state.setCallTrack(a, true)
        state.setCallPhase(b, true)
        state.clear(a)
        assertTrue(state.active)
        state.clear(b)
        assertFalse(state.active)
    }

    @Test
    fun repeatedSetIsIdempotent() {
        val state = CallVolumeState()
        val owner = Any()
        state.setCallPhase(owner, true)
        state.setCallPhase(owner, true)
        state.setCallPhase(owner, false)
        assertFalse(state.active)
    }
}

class CallVolumeKeysTest {

    @Test
    fun volumeKeysAreRecognized() {
        assertTrue(CallVolumeKeys.isVolumeKey(24))
        assertTrue(CallVolumeKeys.isVolumeKey(25))
        assertFalse(CallVolumeKeys.isVolumeKey(26))
        assertFalse(CallVolumeKeys.isVolumeKey(87))
    }

    @Test
    fun notInCallLetsTheSystemHandleIt() {
        assertNull(CallVolumeKeys.adjust(inCall = false, keyCode = 24))
        assertNull(CallVolumeKeys.adjust(inCall = false, keyCode = 25))
    }

    @Test
    fun inCallUpAndDownAdjustCallVolume() {
        assertEquals(CallVolumeKeys.ADJUST_RAISE, CallVolumeKeys.adjust(inCall = true, keyCode = 24))
        assertEquals(CallVolumeKeys.ADJUST_LOWER, CallVolumeKeys.adjust(inCall = true, keyCode = 25))
    }

    @Test
    fun otherKeysAreNeverSwallowed() {
        assertNull(CallVolumeKeys.adjust(inCall = true, keyCode = 26))
        assertNull(CallVolumeKeys.adjust(inCall = true, keyCode = 4))
    }
}
