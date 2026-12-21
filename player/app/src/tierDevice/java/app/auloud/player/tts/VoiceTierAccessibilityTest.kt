package app.auloud.player.tierbench

import android.app.UiAutomation
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import app.auloud.player.BuildConfig
import app.auloud.player.tts.VoiceTier
import org.junit.Assert.assertTrue
import org.junit.Test

/** Exercises the tier choices through the Android accessibility tree. */
class VoiceTierAccessibilityTest {
    @Test
    fun tierAvailabilityAndSelectionAreAccessible() {
        ActivityScenario.launch(TierActivity::class.java).use {
            val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
            automation.waitForIdle(300, 5_000)

            val tiers = listOf(
                VoiceTier.Automatic to "Automatic",
                VoiceTier.Light to "Light",
                VoiceTier.Balanced to "Balanced",
                VoiceTier.High to "High",
            )
            val nodes = tiers.associate { (tier, label) ->
                val node = tierNode(automation, label)
                val expectedEnabled = tier !in setOf(VoiceTier.Balanced, VoiceTier.High) || BuildConfig.FLAVOR == "full"
                assertTrue("$label enabled state should match ${BuildConfig.FLAVOR}", node.isEnabled == expectedEnabled)
                tier to node
            }

            assertTrue("Light starts selected", isSelected(nodes.getValue(VoiceTier.Light)))
            assertTrue("Automatic starts unselected", !isSelected(nodes.getValue(VoiceTier.Automatic)))
            assertTrue("Automatic must expose click", nodes.getValue(VoiceTier.Automatic).isClickable)
            assertTrue(
                "Clicking Automatic through its accessibility node must select it",
                nodes.getValue(VoiceTier.Automatic).performAction(AccessibilityNodeInfo.ACTION_CLICK),
            )

            val automatic = nodes.getValue(VoiceTier.Automatic)
            val light = nodes.getValue(VoiceTier.Light)
            repeat(50) {
                if (automatic.refresh() && light.refresh() && isSelected(automatic) && !isSelected(light)) {
                    return@use
                }
                Thread.sleep(100)
            }
            error("Selection did not move from Light to Automatic. Automatic=$automatic Light=$light")
        }
    }

    private fun isSelected(node: AccessibilityNodeInfo): Boolean = node.isChecked || node.isSelected

    private fun tierNode(automation: UiAutomation, label: String): AccessibilityNodeInfo {
        val trace = StringBuilder()
        fun visit(node: AccessibilityNodeInfo, parent: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
            val radio = if (node.isCheckable || node.className == "android.widget.RadioButton") node else parent
            val text = node.text?.toString().orEmpty()
            val description = node.contentDescription?.toString().orEmpty()
            trace.appendLine("${node.className}: $text / $description checked=${node.isCheckable}")
            if (radio != null && (text.startsWith(label) || description.startsWith(label))) return radio
            for (index in 0 until node.childCount) {
                val child = node.getChild(index) ?: continue
                visit(child, radio)?.let { return it }
            }
            return null
        }
        repeat(30) {
            trace.clear()
            val root = automation.rootInActiveWindow
            if (root?.packageName == "app.auloud.player.tierbench") {
                visit(root, null)?.let { return it }
            } else {
                trace.append("The isolated activity is not in the foreground.")
            }
            Thread.sleep(100)
        }
        error("Missing $label radio button in the test activity: $trace")
    }
}
