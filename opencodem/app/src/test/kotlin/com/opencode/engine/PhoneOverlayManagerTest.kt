package com.opencode.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class PhoneOverlayManagerTest {
    @Before
    fun setup() {
        PhoneOverlayManager.shutdown()
    }

    @Test
    fun initialStateIsHidden() {
        assertFalse(PhoneOverlayManager.isVisible)
        assertFalse(PhoneOverlayManager.showConfirmCancel)
    }

    @Test
    fun onStartActionShowsOverlayAndResetsFlags() {
        assertTrue(PhoneOverlayManager.handleControl("/overlay/start", "one"))
        assertTrue(PhoneOverlayManager.isVisible)
        assertFalse(PhoneOverlayManager.isTemporarilyHidden)
        assertFalse(PhoneOverlayManager.showConfirmCancel)
    }

    @Test
    fun startHiddenAndEndRestoreVisibility() {
        assertTrue(PhoneOverlayManager.handleControl("/overlay/start?hidden=1", "one"))
        assertTrue(PhoneOverlayManager.isVisible)
        assertTrue(PhoneOverlayManager.isTemporarilyHidden)
        assertTrue(PhoneOverlayManager.handleControl("/overlay/end", "one"))
        assertFalse(PhoneOverlayManager.isTemporarilyHidden)
        assertTrue(PhoneOverlayManager.isVisible)
    }

    @Test
    fun cancelRequestTogglesConfirmState() {
        assertTrue(PhoneOverlayManager.handleControl("/overlay/start", "one"))
        PhoneOverlayManager.requestCancel()
        assertTrue(PhoneOverlayManager.showConfirmCancel)

        PhoneOverlayManager.dismissCancelPrompt()
        assertFalse(PhoneOverlayManager.showConfirmCancel)
    }

    @Test
    fun modePersistsUntilOwnerFinishesAndAllowsPermissionPrompts() {
        assertTrue(PhoneOverlayManager.handleControl("/overlay/begin", "one"))
        assertFalse(PhoneOverlayManager.handleControl("/overlay/finish", "two"))
        PhoneOverlayManager.waitingForUser(setOf("one"))
        assertTrue(PhoneOverlayManager.isTemporarilyHidden)
        assertTrue(PhoneOverlayManager.handleControl("/overlay/start", "one"))
        assertFalse(PhoneOverlayManager.isTemporarilyHidden)
        assertTrue(PhoneOverlayManager.handleControl("/overlay/end", "one"))
        assertTrue(PhoneOverlayManager.isVisible)
        PhoneOverlayManager.finishSession("two")
        assertTrue(PhoneOverlayManager.isVisible)
        assertTrue(PhoneOverlayManager.handleControl("/overlay/finish", "one"))
        assertFalse(PhoneOverlayManager.isVisible)
    }

    @Test
    fun cancellationRejectsLateCompletion() {
        assertTrue(PhoneOverlayManager.handleControl("/overlay/start", "one"))
        PhoneOverlayManager.requestCancel()
        PhoneOverlayManager.confirmCancel()
        assertFalse(PhoneOverlayManager.handleControl("/overlay/end", "one"))
        assertFalse(PhoneOverlayManager.isVisible)
    }

    @Test
    fun dismissResetsAllState() {
        assertTrue(PhoneOverlayManager.handleControl("/overlay/start", "one"))
        PhoneOverlayManager.requestCancel()
        PhoneOverlayManager.shutdown()

        assertFalse(PhoneOverlayManager.isVisible)
        assertFalse(PhoneOverlayManager.showConfirmCancel)
    }

    @Test
    fun dispatchAccessibilityActionReturns503WhenServiceNotAvailable() {
        OpencodeAccessibilityService.instance = null
        val (code, response) = PhoneOverlayManager.dispatchAccessibilityAction("""{"action":"tap","x":10,"y":20}""")
        assertEquals(503, code)
        assertTrue(response.contains("OpencodeAccessibilityService is not enabled"))
    }
}
