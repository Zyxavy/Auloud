package app.auloud.player.library

import org.junit.Assert.assertEquals
import org.junit.Test

class ImportErrorsTest {
    @Test
    fun pdfFailuresUseTheReasonAfterTheFilename() {
        assertEquals(
            "This PDF requires a password. Choose a copy that opens without one.",
            ImportErrors.headlineForOne("book.pdf: cannot read PDF (Cannot decrypt PDF, the password is incorrect)")
        )
        assertEquals(
            "This PDF could not be read.",
            ImportErrors.headlineForOne("password.pdf: cannot read PDF (invalid header)")
        )
    }
}
