package com.folio.translator

import android.app.Activity
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.clickable
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.LibraryBooks
import androidx.compose.material.icons.outlined.MenuBook
import androidx.compose.material.icons.outlined.Translate
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.view.WindowCompat

/** Translate-tab form state; lives in the shell so it survives tab switches. */
class TForm {
    var docId by mutableStateOf<String?>(null)
    var mode by mutableStateOf(Mode.BOOK)
    var lang by mutableStateOf(Lang.ROMAN_URDU)
    var all by mutableStateOf(true)
    var from by mutableStateOf("1")
    var to by mutableStateOf("20")
}

@Composable
fun FolioRoot() {
    var theme by remember { mutableStateOf(Repo.theme) }
    FolioTheme(theme) { Shell { n -> Repo.theme = n; theme = n } }
}

@Composable
private fun Shell(setTheme: (String) -> Unit) {
    val pal = LocalPal.current
    val view = LocalView.current
    SideEffect {
        val w = (view.context as Activity).window
        w.statusBarColor = pal.bg.toArgb()
        w.navigationBarColor = pal.bg.toArgb()
        val c = WindowCompat.getInsetsController(w, view)
        c.isAppearanceLightStatusBars = !pal.dark
        c.isAppearanceLightNavigationBars = !pal.dark
    }
    var tab by rememberSaveable { mutableIntStateOf(0) }
    var readerId by rememberSaveable { mutableStateOf<String?>(null) }
    val form = remember { TForm() }

    Column(Modifier.fillMaxSize().background(pal.bg)) {
        Box(Modifier.weight(1f).fillMaxWidth()) {
            AnimatedContent(
                targetState = tab,
                transitionSpec = {
                    (fadeIn(spring(stiffness = Spring.StiffnessMediumLow)) +
                        slideInVertically(spring(dampingRatio = 0.7f, stiffness = Spring.StiffnessMediumLow)) { it / 24 }) togetherWith
                        fadeOut(spring(stiffness = Spring.StiffnessMedium))
                },
                label = "tab"
            ) { t ->
                when (t) {
                    0 -> LibraryScreen(
                        onOpen = { readerId = it; tab = 2 },
                        onTheme = { setTheme(if (pal.dark) "light" else "dark") }
                    )
                    1 -> TranslateScreen(form) { readerId = it; tab = 2 }
                    else -> ReaderScreen(readerId)
                }
            }
        }
        Box(Modifier.fillMaxWidth().height(1.dp).background(pal.bd))
        Row(Modifier.fillMaxWidth().height(64.dp).background(pal.bg)) {
            val items = listOf(
                "Library" to Icons.Outlined.LibraryBooks,
                "Translate" to Icons.Outlined.Translate,
                "Reader" to Icons.Outlined.MenuBook
            )
            items.forEachIndexed { i, (label, icon) ->
                val sel = i == tab
                val sc by animateFloatAsState(if (sel) 1.12f else 1f, spring(dampingRatio = 0.5f, stiffness = 300f), label = "nav")
                Column(
                    Modifier.weight(1f).fillMaxSize().clickable(
                        interactionSource = remember { MutableInteractionSource() }, indication = null
                    ) { tab = i },
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = androidx.compose.foundation.layout.Arrangement.Center
                ) {
                    Icon(
                        icon, label, tint = if (sel) pal.ac else pal.mu,
                        modifier = Modifier.size(22.dp).graphicsLayer { scaleX = sc; scaleY = sc }
                    )
                    Text(label, fontSize = 11.sp, color = if (sel) pal.ac else pal.mu)
                }
            }
        }
    }
}
