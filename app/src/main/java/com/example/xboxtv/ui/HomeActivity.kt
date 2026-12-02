package com.example.xboxtv.ui

import android.content.Intent
import android.os.Bundle
import android.webkit.CookieManager
import android.webkit.WebStorage
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.viewModels
import androidx.compose.animation.Crossfade
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.Border
import androidx.tv.material3.Button
import androidx.tv.material3.ButtonDefaults
import androidx.tv.material3.ClickableSurfaceDefaults
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Surface
import androidx.tv.material3.Text
import androidx.tv.material3.darkColorScheme
import coil.compose.AsyncImage
import com.example.xboxtv.XboxTvApp
import com.example.xboxtv.api.Product
import com.example.xboxtv.auth.LoginActivity
import com.example.xboxtv.settings.AppSettings
import com.example.xboxtv.settings.SettingsCatalog
import com.example.xboxtv.stream.StreamActivity

private val XboxGreen = Color(0xFF107C10)
private val Bg = Color(0xFF0E0F11)

sealed interface Screen {
    data object Home : Screen
    data class Detail(val item: GameItem) : Screen
    data object Search : Screen
    data object Settings : Screen
}

class HomeActivity : ComponentActivity() {
    private val vm: HomeViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val app = XboxTvApp.instance
        if (!app.tokenStore.isLoggedIn()) {
            goToLogin()
            return
        }
        if (app.auth.needsRenewal()) {
            // Microsoft sign-in is about to expire (24h limit): renew it silently now rather than
            // failing later, e.g. while starting a game.
            startActivity(LoginActivity.renewIntent(this))
            finish()
            return
        }
        setContent {
            MaterialTheme(colorScheme = darkColorScheme(primary = XboxGreen, background = Bg, surface = Color(0xFF1B1D21))) {
                var stack by remember { mutableStateOf(listOf<Screen>(Screen.Home)) }
                fun push(s: Screen) { stack = stack + s }
                BackHandler(enabled = stack.size > 1) { stack = stack.dropLast(1) }
                if (vm.needsLogin) LaunchedEffect(Unit) { goToLogin(renew = vm.loginExpired) }
                Box(Modifier.fillMaxSize().background(Bg)) {
                    Crossfade(targetState = stack.last(), label = "screen") { screen ->
                        when (screen) {
                            Screen.Home -> HomeScreen(vm, onOpen = { push(Screen.Detail(it)) },
                                onSearch = { push(Screen.Search) }, onSettings = { push(Screen.Settings) })
                            is Screen.Detail -> DetailScreen(vm, screen.item, onPlay = ::play)
                            Screen.Search -> SearchScreen(vm, onOpen = { push(Screen.Detail(it)) })
                            Screen.Settings -> SettingsScreen(onLogout = ::logout)
                        }
                    }
                }
            }
        }
    }

    private fun play(item: GameItem) {
        startActivity(StreamActivity.intent(this, item.titleId, item.product.title))
    }

    private fun goToLogin(renew: Boolean = false) {
        startActivity(if (renew) LoginActivity.renewIntent(this) else Intent(this, LoginActivity::class.java))
        finish()
    }

    private fun logout() {
        XboxTvApp.instance.tokenStore.clear()
        CookieManager.getInstance().removeAllCookies(null)
        WebStorage.getInstance().deleteAllData()
        goToLogin()
    }
}

// ============================================================================ Home

@Composable
private fun HomeScreen(vm: HomeViewModel, onOpen: (GameItem) -> Unit, onSearch: () -> Unit, onSettings: () -> Unit) {
    var focused by remember { mutableStateOf<GameItem?>(null) }
    val firstCard = remember { FocusRequester() }

    Box(Modifier.fillMaxSize()) {
        Crossfade(targetState = focused?.product?.background ?: focused?.product?.poster, label = "bg") { url ->
            if (url != null) {
                AsyncImage(model = url, contentDescription = null, contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize())
            }
        }
        Box(Modifier.fillMaxSize().background(Brush.horizontalGradient(listOf(Bg, Bg.copy(alpha = 0.85f), Color.Transparent))))
        Box(Modifier.fillMaxSize().background(Brush.verticalGradient(0.35f to Color.Transparent, 0.62f to Bg.copy(alpha = 0.92f), 1f to Bg)))

        Column(Modifier.fillMaxSize()) {
            TopBar(vm, onSearch, onSettings)
            HeroInfo(focused?.product, Modifier.padding(start = 48.dp, top = 8.dp).height(170.dp))
            when {
                vm.loading -> CenterText("Caricamento del catalogo…")
                vm.error != null -> Column(Modifier.padding(48.dp)) {
                    Text(vm.error ?: "", color = Color.White)
                    Spacer(Modifier.height(16.dp))
                    Button(onClick = { vm.load() }) { Text("Riprova") }
                }
                else -> LazyColumn(
                    contentPadding = PaddingValues(bottom = 48.dp),
                    verticalArrangement = Arrangement.spacedBy(20.dp),
                ) {
                    itemsIndexed(vm.rows, key = { _, r -> r.title }) { rowIndex, row ->
                        Column {
                            Text(row.title, color = Color.White, fontSize = 18.sp, fontWeight = FontWeight.SemiBold,
                                modifier = Modifier.padding(start = 48.dp, bottom = 8.dp))
                            LazyRow(
                                contentPadding = PaddingValues(horizontal = 48.dp),
                                horizontalArrangement = Arrangement.spacedBy(14.dp),
                            ) {
                                itemsIndexed(row.items, key = { _, g -> row.title + g.product.productId }) { i, game ->
                                    val mod = if (rowIndex == 0 && i == 0) Modifier.focusRequester(firstCard) else Modifier
                                    GameCard(game, mod, onFocus = { focused = game }, onClick = { onOpen(game) })
                                }
                            }
                        }
                    }
                }
            }
        }
    }
    // Grab initial focus once; a background refresh must not yank focus back to the first card.
    var initialFocusDone by remember { mutableStateOf(false) }
    LaunchedEffect(vm.rows) {
        if (vm.rows.isNotEmpty() && !initialFocusDone) {
            focused = focused ?: vm.rows.first().items.firstOrNull()
            runCatching { firstCard.requestFocus() }
            initialFocusDone = true
        }
    }
}

@Composable
private fun TopBar(vm: HomeViewModel, onSearch: () -> Unit, onSettings: () -> Unit) {
    Row(Modifier.fillMaxWidth().padding(horizontal = 48.dp, vertical = 20.dp), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(34.dp).clip(CircleShape).background(XboxGreen), contentAlignment = Alignment.Center) {
            Text("X", color = Color.White, fontWeight = FontWeight.Black, fontSize = 18.sp)
        }
        Spacer(Modifier.width(12.dp))
        Text("Cloud Gaming", color = Color.White, fontSize = 20.sp, fontWeight = FontWeight.Bold)
        if (vm.refreshing) {
            Spacer(Modifier.width(14.dp))
            Text("aggiornamento…", color = Color(0xFF9AA4B2), fontSize = 13.sp)
        }
        Spacer(Modifier.weight(1f))
        PillButton("Cerca", onSearch)
        Spacer(Modifier.width(12.dp))
        PillButton("Impostazioni", onSettings)
        Spacer(Modifier.width(20.dp))
        vm.profile?.let { p ->
            if (p.avatarUrl != null) {
                AsyncImage(model = p.avatarUrl, contentDescription = null, modifier = Modifier.size(36.dp).clip(CircleShape))
                Spacer(Modifier.width(10.dp))
            }
            Column {
                Text(p.gamertag, color = Color.White, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
                p.gamerscore?.let { Text("G $it", color = Color(0xFFB8C0CC), fontSize = 12.sp) }
            }
        }
    }
}

@Composable
private fun PillButton(label: String, onClick: () -> Unit) {
    Button(onClick = onClick, contentPadding = PaddingValues(horizontal = 18.dp, vertical = 6.dp)) {
        Text(label, fontSize = 14.sp)
    }
}

@Composable
private fun HeroInfo(p: Product?, modifier: Modifier) {
    Column(modifier.width(640.dp)) {
        if (p == null) return@Column
        Text(p.title, color = Color.White, fontSize = 34.sp, fontWeight = FontWeight.Bold, maxLines = 2, overflow = TextOverflow.Ellipsis)
        Spacer(Modifier.height(6.dp))
        val meta = listOfNotNull(p.publisher, p.categories.take(2).joinToString(" · ").ifBlank { null }).joinToString("  |  ")
        Text(meta, color = Color(0xFFCFD6DF), fontSize = 15.sp, maxLines = 1)
    }
}

@Composable
private fun GameCard(game: GameItem, modifier: Modifier = Modifier, onFocus: () -> Unit, onClick: () -> Unit) {
    Surface(
        onClick = onClick,
        modifier = modifier.width(150.dp).height(225.dp).onFocusChanged { if (it.isFocused) onFocus() },
        shape = ClickableSurfaceDefaults.shape(RoundedCornerShape(10.dp)),
        scale = ClickableSurfaceDefaults.scale(focusedScale = 1.08f),
        border = ClickableSurfaceDefaults.border(
            focusedBorder = Border(BorderStroke(3.dp, Color.White), shape = RoundedCornerShape(10.dp))
        ),
        colors = ClickableSurfaceDefaults.colors(containerColor = Color(0xFF22252A), focusedContainerColor = Color(0xFF22252A)),
    ) {
        AsyncImage(
            model = game.product.poster ?: game.product.tile,
            contentDescription = game.product.title,
            contentScale = ContentScale.Crop,
            modifier = Modifier.fillMaxSize(),
        )
    }
}

@Composable
private fun CenterText(text: String) {
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { Text(text, color = Color.White, fontSize = 18.sp) }
}

// ============================================================================ Detail

@Composable
private fun DetailScreen(vm: HomeViewModel, item: GameItem, onPlay: (GameItem) -> Unit) {
    val product by produceState(initialValue = item.product, item) { vm.details(item.product.productId)?.let { value = it } }
    val playFocus = remember { FocusRequester() }
    Box(Modifier.fillMaxSize()) {
        AsyncImage(model = product.background, contentDescription = null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
        Box(Modifier.fillMaxSize().background(Brush.horizontalGradient(listOf(Bg, Bg.copy(alpha = 0.9f), Bg.copy(alpha = 0.2f)))))
        Box(Modifier.fillMaxSize().background(Brush.verticalGradient(0.55f to Color.Transparent, 1f to Bg)))
        LazyColumn(contentPadding = PaddingValues(48.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
            item {
                Text(product.title, color = Color.White, fontSize = 40.sp, fontWeight = FontWeight.Bold,
                    modifier = Modifier.width(760.dp))
            }
            item {
                val meta = listOfNotNull(product.publisher, product.releaseYear, product.rating).joinToString("  ·  ")
                Text(meta, color = Color(0xFFCFD6DF), fontSize = 16.sp)
            }
            if (product.categories.isNotEmpty()) item {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    product.categories.forEach {
                        Box(Modifier.clip(RoundedCornerShape(50)).background(Color(0x33FFFFFF)).padding(horizontal = 12.dp, vertical = 4.dp)) {
                            Text(it, color = Color.White, fontSize = 13.sp)
                        }
                    }
                }
            }
            item {
                Row(horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                    Button(
                        onClick = { onPlay(item) },
                        modifier = Modifier.focusRequester(playFocus),
                        colors = ButtonDefaults.colors(containerColor = XboxGreen, contentColor = Color.White,
                            focusedContainerColor = Color(0xFF16A016), focusedContentColor = Color.White),
                        contentPadding = PaddingValues(horizontal = 36.dp, vertical = 12.dp),
                    ) { Text("▶  Gioca", fontSize = 18.sp, fontWeight = FontWeight.Bold) }
                }
            }
            (product.shortDescription ?: product.description)?.let { d ->
                item { Text(d, color = Color(0xFFE2E6EB), fontSize = 15.sp, maxLines = 6, overflow = TextOverflow.Ellipsis, modifier = Modifier.width(760.dp)) }
            }
            if (product.screenshots.isNotEmpty()) item {
                Column {
                    Text("Immagini", color = Color.White, fontSize = 18.sp, fontWeight = FontWeight.SemiBold)
                    Spacer(Modifier.height(8.dp))
                    LazyRow(horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                        items(product.screenshots) { url ->
                            Surface(
                                onClick = {},
                                modifier = Modifier.width(320.dp).height(180.dp),
                                shape = ClickableSurfaceDefaults.shape(RoundedCornerShape(8.dp)),
                                scale = ClickableSurfaceDefaults.scale(focusedScale = 1.05f),
                            ) {
                                AsyncImage(model = url, contentDescription = null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
                            }
                        }
                    }
                }
            }
            product.developer?.let { item { Text("Sviluppatore: $it", color = Color(0xFF9AA4B2), fontSize = 13.sp) } }
        }
    }
    LaunchedEffect(Unit) { runCatching { playFocus.requestFocus() } }
}

// ============================================================================ Search

@Composable
private fun SearchScreen(vm: HomeViewModel, onOpen: (GameItem) -> Unit) {
    var query by remember { mutableStateOf("") }
    val field = remember { FocusRequester() }
    Column(Modifier.fillMaxSize().padding(48.dp)) {
        Text("Cerca", color = Color.White, fontSize = 30.sp, fontWeight = FontWeight.Bold)
        Spacer(Modifier.height(16.dp))
        BasicTextField(
            value = query,
            onValueChange = { query = it },
            singleLine = true,
            textStyle = androidx.compose.ui.text.TextStyle(color = Color.White, fontSize = 20.sp),
            cursorBrush = SolidColor(Color.White),
            modifier = Modifier.fillMaxWidth().focusRequester(field)
                .clip(RoundedCornerShape(8.dp)).background(Color(0xFF22252A)).padding(16.dp),
            decorationBox = { inner ->
                if (query.isEmpty()) Text("Nome del gioco…", color = Color(0xFF7C8591), fontSize = 20.sp)
                inner()
            },
        )
        Spacer(Modifier.height(24.dp))
        val results = vm.search(query)
        LazyVerticalGrid(
            columns = GridCells.Adaptive(150.dp),
            horizontalArrangement = Arrangement.spacedBy(14.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
            contentPadding = PaddingValues(8.dp),
        ) {
            items(results, key = { it.product.productId }) { g -> GameCard(g, onFocus = {}, onClick = { onOpen(g) }) }
        }
    }
    LaunchedEffect(Unit) { runCatching { field.requestFocus() } }
}

// ============================================================================ Settings

@Composable
private fun SettingsScreen(onLogout: () -> Unit) {
    val s = XboxTvApp.instance.settings
    // Bumped on every change so the rows re-read their values from AppSettings.
    var tick by remember { mutableIntStateOf(0) }
    val first = remember { FocusRequester() }

    LazyColumn(Modifier.fillMaxSize().padding(horizontal = 120.dp), contentPadding = PaddingValues(vertical = 40.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)) {
        item {
            Column(Modifier.padding(bottom = 8.dp)) {
                Text("Impostazioni", color = Color.White, fontSize = 30.sp, fontWeight = FontWeight.Bold)
                Text("↑↓ scegli · ←→ cambia valore · ★ consigliato", color = Color(0xFF9AA4B2), fontSize = 14.sp)
            }
        }
        SettingsCatalog.Section.entries.forEach { section ->
            val settings = SettingsCatalog.all.filter { it.section == section }
            if (settings.isEmpty()) return@forEach
            item { SectionHeader(section.title) }
            settings.forEach { setting ->
                item {
                    val isFirst = setting === SettingsCatalog.all.first()
                    SettingRow(setting, s, tick, if (isFirst) Modifier.focusRequester(first) else Modifier) { tick++ }
                }
            }
        }
        item { SectionHeader("Account") }
        item {
            SettingSurface(onClick = onLogout) {
                Column(Modifier.weight(1f)) {
                    Text("Esci dall'account Microsoft", color = Color.White, fontSize = 18.sp, fontWeight = FontWeight.Bold)
                    Text("Al prossimo avvio dovrai accedere di nuovo.", color = Color(0xFF9AA4B2), fontSize = 14.sp)
                }
            }
        }
        item {
            Text("Durante il gioco: tasto Stadia = Guida Xbox; doppio tocco Stadia, Cattura/Assistente o Indietro sul telecomando = queste impostazioni.",
                color = Color(0xFF9AA4B2), fontSize = 13.sp, modifier = Modifier.padding(top = 16.dp))
        }
    }
    LaunchedEffect(Unit) { runCatching { first.requestFocus() } }
}

@Composable
private fun SectionHeader(title: String) {
    Text(title.uppercase(), color = Color(0xFF5DC21E), fontSize = 14.sp, fontWeight = FontWeight.Bold,
        modifier = Modifier.padding(top = 18.dp, bottom = 2.dp))
}

@Composable
private fun SettingSurface(modifier: Modifier = Modifier, onClick: () -> Unit, content: @Composable RowScope.() -> Unit) {
    Surface(
        onClick = onClick,
        modifier = modifier.fillMaxWidth(),
        shape = ClickableSurfaceDefaults.shape(RoundedCornerShape(8.dp)),
        scale = ClickableSurfaceDefaults.scale(focusedScale = 1.01f),
        colors = ClickableSurfaceDefaults.colors(containerColor = Color(0xFF1B1D21), focusedContainerColor = Color(0xFF2A2E35)),
        border = ClickableSurfaceDefaults.border(focusedBorder = Border(BorderStroke(2.dp, XboxGreen), shape = RoundedCornerShape(8.dp))),
    ) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 14.dp), verticalAlignment = Alignment.CenterVertically, content = content)
    }
}

/** Better-xCloud-style row: title, what it does, note for the current value, ‹ value › on the right. */
@Composable
private fun SettingRow(
    setting: SettingsCatalog.Setting, s: AppSettings, tick: Int, modifier: Modifier, onChanged: () -> Unit,
) {
    // tick is a parameter: when it changes the row recomposes and re-reads the values.
    val choice = setting.current(s)
    val index = setting.index(s)
    SettingSurface(
        modifier = modifier.onPreviewKeyEvent { e ->
            if (e.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
            val delta = when (e.key) {
                Key.DirectionLeft -> -1
                Key.DirectionRight -> 1
                else -> return@onPreviewKeyEvent false
            }
            if (setting.step(s, delta)) onChanged()
            true
        },
        onClick = { if (setting.step(s, 1, wrap = true)) onChanged() },
    ) {
        Column(Modifier.weight(1f).padding(end = 24.dp)) {
            Text(setting.title, color = Color.White, fontSize = 18.sp, fontWeight = FontWeight.Bold)
            Text(setting.summary, color = Color(0xFF9AA4B2), fontSize = 14.sp, modifier = Modifier.padding(top = 2.dp))
            Text("→ ${choice.note}", color = Color(0xFFD7E3CF), fontSize = 14.sp, modifier = Modifier.padding(top = 4.dp))
            Text(setting.applies.label, color = Color(0xFF6E7681), fontSize = 12.sp, modifier = Modifier.padding(top = 4.dp))
        }
        val dim = Color(0xFF4A5059)
        Text("‹", color = if (index > 0) Color.White else dim, fontSize = 24.sp)
        Text(setting.valueLabel(s), color = Color(0xFF5DC21E), fontSize = 18.sp, fontWeight = FontWeight.Bold,
            modifier = Modifier.width(150.dp).padding(horizontal = 8.dp), textAlign = TextAlign.Center)
        Text("›", color = if (index < setting.choices.size - 1) Color.White else dim, fontSize = 24.sp)
    }
}
