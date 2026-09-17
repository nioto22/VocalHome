package com.aprouxdev.vocalhome.shortcut

import android.content.Intent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ShortcutsLaunchActionTest {

    @Test
    fun knownActionsAreReturned() {
        assertEquals(Shortcuts.LAUNCH_START, Shortcuts.launchAction(0, Shortcuts.LAUNCH_START))
        assertEquals(Shortcuts.LAUNCH_STOP, Shortcuts.launchAction(Intent.FLAG_ACTIVITY_NEW_TASK, Shortcuts.LAUNCH_STOP))
    }

    @Test
    fun missingOrUnknownActionIsNull() {
        assertNull(Shortcuts.launchAction(0, null))
        assertNull(Shortcuts.launchAction(0, "toggle"))
    }

    @Test
    fun relaunchFromRecentsNeverReplaysTheAction() {
        val fromHistory = Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY or Intent.FLAG_ACTIVITY_NEW_TASK
        assertNull(Shortcuts.launchAction(fromHistory, Shortcuts.LAUNCH_START))
        assertNull(Shortcuts.launchAction(fromHistory, Shortcuts.LAUNCH_STOP))
    }
}
