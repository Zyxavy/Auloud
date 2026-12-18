package app.auloud.player.bundle

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class FixtureVerdictsTest {
    @Test
    fun allSharedFixturesAgreeOnValidityAndKeepTheirDiagnostics() {
        val spec = File("../../spec")
        val fixtures = File(spec, "fixtures")
        val rows = File(spec, "fixture-verdicts.tsv").readLines().drop(1).map { it.split('\t') }
        val names = fixtures.listFiles().orEmpty().filter { File(it, "manifest.json").isFile }.map { it.name }
        assertTrue(names.isNotEmpty())
        assertEquals(names.sorted(), rows.map { it.first() })
        for ((name, scribeFile, rule, diagnostic) in rows) {
            val dir = File(fixtures, name)
            val parse = BundleParser.parse(dir)
            val errors = if (parse.isFailure) {
                listOf(parse.exceptionOrNull()?.message ?: "manifest.json: parse failed")
            } else {
                BundleValidator.validate(
                    dir,
                    parse.getOrThrow(),
                    readText = { path -> File(path).takeIf { it.isFile }?.readText() },
                    hashSource = true
                )
            }
            val label = "$name (Scribe $scribeFile $rule), Player $errors"
            assertEquals(label, diagnostic == "-", errors.isEmpty())
            if (diagnostic != "-") assertTrue(label, errors.any { diagnostic in it.replace('\n', ' ') })
        }
    }
}
