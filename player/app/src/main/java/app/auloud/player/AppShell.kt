package app.auloud.player

import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.DrawerValue
import androidx.compose.material3.ModalDrawerSheet
import androidx.compose.material3.ModalNavigationDrawer
import androidx.compose.material3.NavigationDrawerItem
import androidx.compose.material3.rememberDrawerState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import app.auloud.player.library.navChromeFor
import app.auloud.player.settings.PrefsNavStore
import kotlinx.coroutines.launch
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import app.auloud.player.library.NavChrome
import app.auloud.player.reader.ReaderMode
import app.auloud.player.ui.AppBarAction
import app.auloud.player.ui.AuloudIcon

/** RD4: plain string routes. */
const val ROUTE_LIBRARY = "library"
const val ROUTE_BOOK = "book/{bookId}/{continueMode}"
const val ROUTE_SETTINGS = "settings"
const val ROUTE_RECEIVE = "receive"
const val ROUTE_SPIKE = "spike"
const val ARG_BOOK_ID = "bookId"
const val ARG_CONTINUE_MODE = "continueMode"
internal const val GENERATE_AUDIO = "generate"
internal fun generateAudioRoute(bookId: String) = "book/$bookId/$GENERATE_AUDIO"

fun bookRoute(bookId: String, continueMode: ReaderMode? = null) = "book/$bookId/${continueMode?.name ?: "open"}"

/** One of the three shell destinations. */
class NavTab(
    val label: String,
    val icon: Int,
    val selected: Boolean,
    val enabled: Boolean,
    val onClick: () -> Unit
)

@Composable
internal fun LibraryNavigation(tabs: List<NavTab>, content: @Composable (openMenu: (() -> Unit)?) -> Unit) {
    val context = LocalContext.current
    val store = remember(context) { PrefsNavStore.fromContext(context) }
    var collapsed by remember(store) { mutableStateOf(store.railCollapsed()) }
    fun setCollapsed(value: Boolean) {
        collapsed = value
        store.setRailCollapsed(value)
    }
    BoxWithConstraints(Modifier.fillMaxSize()) {
        if (navChromeFor(maxWidth.value.toInt()) == NavChrome.Rail) {
            Row(Modifier.fillMaxSize()) {
                if (!collapsed) AppNavChrome(NavChrome.Rail, tabs) { setCollapsed(true) }
                content(if (collapsed) ({ setCollapsed(false) }) else null)
            }
        } else {
            val drawer = rememberDrawerState(DrawerValue.Closed)
            val scope = rememberCoroutineScope()
            ModalNavigationDrawer(
                drawerState = drawer,
                gesturesEnabled = drawer.isOpen,
                drawerContent = {
                    ModalDrawerSheet(drawerState = drawer) {
                        tabs.filter { it.enabled }.forEach { tab ->
                            NavigationDrawerItem(
                                label = { Text(tab.label) },
                                icon = { AuloudIcon(tab.icon, null) },
                                selected = tab.selected,
                                onClick = { scope.launch { drawer.close(); tab.onClick() } }
                            )
                        }
                    }
                }
            ) { content { scope.launch { drawer.open() } } }
        }
    }
}

/** The tabs as a bottom bar (compact) or a left rail (600 dp and up). Labels are always visible. */
@Composable
fun AppNavChrome(chrome: NavChrome, tabs: List<NavTab>, onHideRail: () -> Unit = {}) {
    if (chrome == NavChrome.Rail) {
        NavigationRail(header = { AppBarAction(R.drawable.ic_menu, "Hide navigation", onHideRail) }) {
            tabs.forEach { tab ->
                NavigationRailItem(
                    selected = tab.selected,
                    onClick = tab.onClick,
                    icon = { AuloudIcon(tab.icon, null) },
                    label = {
                        // 80 dp rail: a long label wraps to two lines inside a margin instead of touching the edge.
                        Text(
                            tab.label,
                            modifier = Modifier.padding(horizontal = 4.dp),
                            style = MaterialTheme.typography.labelSmall,
                            textAlign = TextAlign.Center,
                            maxLines = 2
                        )
                    },
                    enabled = tab.enabled,
                    alwaysShowLabel = true
                )
            }
        }
    } else {
        NavigationBar {
            tabs.forEach { tab ->
                NavigationBarItem(
                    selected = tab.selected,
                    onClick = tab.onClick,
                    icon = { AuloudIcon(tab.icon, null) },
                    label = { Text(tab.label) },
                    enabled = tab.enabled,
                    alwaysShowLabel = true
                )
            }
        }
    }
}
