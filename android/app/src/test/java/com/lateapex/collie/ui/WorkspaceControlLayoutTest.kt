package com.lateapex.collie.ui

import android.widget.Button
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class WorkspaceControlLayoutTest {
    @Test
    fun ordinaryWindowKeepsActionsOnOneRow() {
        assertFalse(WorkspaceControlLayout.isCompact(400, 1f))
        assertEquals(Int.MAX_VALUE, WorkspaceControlLayout.columns(400, 1f))
    }

    @Test
    fun narrowWindowUsesTwoActionColumnsToKeepRenameReadable() {
        assertTrue(WorkspaceControlLayout.isCompact(320, 1f))
        assertEquals(2, WorkspaceControlLayout.columns(320, 1f))
    }

    @Test
    fun largeTextUsesFullWidthActionRows() {
        assertTrue(WorkspaceControlLayout.isCompact(320, 2f))
        assertEquals(1, WorkspaceControlLayout.columns(320, 2f))
    }

    @Test
    fun actionRowsPreserveOrdinaryLayoutAndReflowConstrainedControls() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        fun group(columns: Int) = WorkspaceControlLayout.rows(context, List(4) { Button(context) }, columns)

        val ordinary = group(Int.MAX_VALUE)
        assertEquals(1, ordinary.childCount)
        assertEquals(4, (ordinary.getChildAt(0) as android.widget.LinearLayout).childCount)

        val narrow = group(2)
        assertEquals(2, narrow.childCount)
        assertEquals(2, (narrow.getChildAt(0) as android.widget.LinearLayout).childCount)

        val largeText = group(1)
        assertEquals(4, largeText.childCount)
        assertEquals(1, (largeText.getChildAt(0) as android.widget.LinearLayout).childCount)
    }
}
