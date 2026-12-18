package app.auloud.player.reader

import android.os.Bundle
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Test

class DeviceSearchBenchmarkTest {
    @Test
    fun pairedSearchBenchmark() {
        val runner = InstrumentationRegistry.getInstrumentation()
        SearchBenchmark.run(runner.targetContext.filesDir) { row ->
            runner.sendStatus(0, Bundle().apply { putString("searchMeasurements", row) })
        }
    }
}
