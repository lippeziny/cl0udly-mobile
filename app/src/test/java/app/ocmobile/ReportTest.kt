package app.ocmobile

import app.ocmobile.data.Report
import app.ocmobile.data.Updater
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ReportTest {
    @Test fun `report title uses the first line capped at 72 chars`() {
        assertEquals("App freezes on send", Report.title("  App freezes on send \nmore detail"))
        assertEquals("Bug report from the app", Report.title("   "))
        assertEquals("x".repeat(72) + "…", Report.title("x".repeat(90)))
    }

    @Test fun `a dotted beta tag is newer than the previous stable and older than its stable`() {
        assertTrue(Updater.compare("v0.0.26-beta.1", "v0.0.25") > 0)
        assertTrue(Updater.compare("v0.0.26-beta.2", "v0.0.26-beta.1") > 0)
        assertTrue(Updater.compare("v0.0.26", "v0.0.26-beta.2") > 0)
    }
}
