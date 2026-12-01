package dev.munia.android

import org.junit.Assert.*
import org.junit.Test

class EditorSnapshotTest {
    @Test fun appliesOriginToBothEndsAndPreservesReversedSelection() {
        val snapshot = EditorSnapshot.from("abcd", 10, 3, 1)!!
        assertEquals(EditorSelection(13, 11), snapshot.selection)
        assertEquals("a", snapshot.beforeCursor)
        assertFalse(snapshot.collapsed)
        assertTrue(snapshot.containsText(CompositionRange(11, 13), "bc"))
        val cropped = snapshot.window(before = 0, after = 0)
        assertEquals(11, cropped.offset)
        assertEquals("bc", cropped.text)
        assertEquals(snapshot.selection, cropped.selection)
    }

    @Test fun rejectsUnknownInvalidAndOverflowedCoordinates() {
        assertNull(EditorSnapshot.from("abc", -1, 0, 0))
        assertNull(EditorSnapshot.from("abc", 0, -1, 2))
        assertNull(EditorSnapshot.from("abc", 0, 2, 4))
        assertNull(EditorSnapshot.from("abc", Int.MAX_VALUE - 1, 2, 3))
        assertNull(EditorSnapshot.from(null, 0, 0, 0))
    }

    @Test fun detectsRegionalIndicatorParityAmbiguityInAClippedWindow() {
        val run = "🇦".repeat(65)
        assertEquals(2, lastGraphemeLength(run))
        assertEquals(4, lastGraphemeLength(run.takeLast(128)))
        assertTrue(regionalRunReachesEdge(run.takeLast(128)))
        assertTrue(regionalRunReachesEdge(run.takeLast(127)))
        assertTrue(regionalRunReachesEdge(run.takeLast(128) + " "))
        assertFalse(regionalRunReachesEdge("a" + run))
        assertFalse(regionalRunReachesEdge(run + "a"))
    }
}
