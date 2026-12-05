package app.auloud.player

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import app.auloud.player.battery.BatterySettingsIntents
import app.auloud.player.battery.PrefsBatteryPromptStore
import app.auloud.player.ui.theme.AuloudTheme
import app.auloud.player.ui.theme.ThemeMode

/** RD10a: the pages of the first-run flow, in order. */
enum class FirstRunPage { Welcome, Books, Battery }

/** The battery page is skipped when Auloud is already exempt from battery optimization. */
fun firstRunPages(exemptionGranted: Boolean): List<FirstRunPage> =
    if (exemptionGranted) listOf(FirstRunPage.Welcome, FirstRunPage.Books)
    else FirstRunPage.values().toList()

/**
 * RD10a: three short pages shown once on a fresh install. [onDone] fires when the last
 * page is finished by either button. Storage permissions are not asked here.
 */
@Composable
fun FirstRunScreen(onAddFolder: () -> Unit, onDone: () -> Unit) {
    val context = LocalContext.current.applicationContext
    val pages = remember { firstRunPages(BatterySettingsIntents.isExemptionGranted(context)) }
    var page by rememberSaveable { mutableIntStateOf(0) }
    val last = pages.lastIndex
    val next: () -> Unit = { if (page < last) page++ else onDone() }
    BackHandler(enabled = page > 0) { page-- }

    when (pages[page]) {
        FirstRunPage.Welcome -> FirstRunPageLayout(
            headline = "Auloud",
            body = "Turn your books into audiobooks and listen with the screen off.",
            primary = "Get started",
            onPrimary = next
        )
        FirstRunPage.Books -> FirstRunPageLayout(
            headline = null,
            body = "Auloud keeps books in its own folder. You can also add a folder you already use.",
            primary = "Use Auloud's folder",
            onPrimary = next,
            secondary = "Add a folder",
            onSecondary = {
                onAddFolder()
                next()
            }
        )
        FirstRunPage.Battery -> {
            val markShown = { PrefsBatteryPromptStore.fromContext(context).markShown() }
            FirstRunPageLayout(
                headline = null,
                body = "Android may pause Auloud to save battery when the screen is off. Allow Auloud to keep playing?",
                primary = "Open battery settings",
                onPrimary = {
                    BatterySettingsIntents.openBatterySettings(context)
                    markShown()
                    onDone()
                },
                secondary = "Not now",
                onSecondary = {
                    markShown()
                    onDone()
                },
                secondaryIsText = true
            )
        }
    }
}

@Composable
private fun FirstRunPageLayout(
    headline: String?,
    body: String,
    primary: String,
    onPrimary: () -> Unit,
    secondary: String? = null,
    onSecondary: () -> Unit = {},
    secondaryIsText: Boolean = false
) {
    Column(
        Modifier.fillMaxSize().padding(24.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Column(
            Modifier.weight(1f).widthIn(max = 560.dp),
            verticalArrangement = Arrangement.Center,
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            if (headline != null) {
                Text(headline, style = MaterialTheme.typography.displaySmall, textAlign = TextAlign.Center)
                Spacer(Modifier.padding(8.dp))
            }
            Text(body, style = MaterialTheme.typography.bodyLarge, textAlign = TextAlign.Center)
        }
        Column(
            Modifier.widthIn(max = 560.dp).fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Button(onClick = onPrimary, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                Text(primary)
            }
            if (secondary != null) {
                if (secondaryIsText) {
                    TextButton(onClick = onSecondary, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                        Text(secondary)
                    }
                } else {
                    OutlinedButton(onClick = onSecondary, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                        Text(secondary)
                    }
                }
            }
        }
    }
}

@Preview(showBackground = true)
@Composable
private fun FirstRunLight() = FirstRunPreview(ThemeMode.Light)

@Preview(showBackground = true)
@Composable
private fun FirstRunDark() = FirstRunPreview(ThemeMode.Dark)

@Composable
private fun FirstRunPreview(mode: ThemeMode) {
    AuloudTheme(mode) {
        Surface(color = MaterialTheme.colorScheme.background) {
            FirstRunPageLayout(
                headline = "Auloud",
                body = "Turn your books into audiobooks and listen with the screen off.",
                primary = "Get started",
                onPrimary = {}
            )
        }
    }
}
