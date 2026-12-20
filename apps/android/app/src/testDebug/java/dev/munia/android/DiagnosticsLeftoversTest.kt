package dev.munia.android

import java.io.File
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class DiagnosticsLeftoversTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun aBuildWithoutDiagnosticsDeletesAnEarlierBuildsLog() {
        val log = File(temp.root, "$DIAGNOSTICS_DIRECTORY/share").apply { mkdirs() }
        File(log, "munia-diagnostics.log").writeText("timings")
        val kept = File(temp.root, "other").apply { writeText("kept") }

        assertTrue(deleteDiagnosticsLeftovers(temp.root))

        assertFalse(File(temp.root, DIAGNOSTICS_DIRECTORY).exists())
        assertTrue(kept.exists())
        assertTrue(deleteDiagnosticsLeftovers(temp.root))
    }
}
