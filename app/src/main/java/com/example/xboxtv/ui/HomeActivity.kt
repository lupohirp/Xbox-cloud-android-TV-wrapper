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
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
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
    var res by remember { mutableStateOf(s.resolution) }
    var codec by remember { mutableStateOf(s.codecProfile) }
    var bitrate by remember { mutableStateOf(s.maxBitrateKbps) }
    var stats by remember { mutableStateOf(s.showStats) }
    var vib by remember { mutableStateOf(s.vibration) }
    var sharp by remember { mutableStateOf(s.sharpness) }
    val first = remember { FocusRequester() }
    @Composable
    fun row(label: String, value: String, modifier: Modifier = Modifier, onClick: () -> Unit) {
        Surface(
            onClick = onClick,
            modifier = modifier.fillMaxWidth().height(64.dp),
            shape = ClickableSurfaceDefaults.shape(RoundedCornerShape(8.dp)),
            scale = ClickableSurfaceDefaults.scale(focusedScale = 1.02f),
            colors = ClickableSurfaceDefaults.colors(containerColor = Color(0xFF1B1D21), focusedContainerColor = Color(0xFF2A2E35)),
            border = ClickableSurfaceDefaults.border(focusedBorder = Border(BorderStroke(2.dp, XboxGreen), shape = RoundedCornerShape(8.dp))),
        ) {
            Row(Modifier.fillMaxSize().padding(horizontal = 20.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(label, color = Color.White, fontSize = 17.sp, modifier = Modifier.weight(1f))
                Text(value, color = Color(0xFF5DC21E), fontSize = 17.sp, fontWeight = FontWeight.Bold)
            }
        }
    }
    LazyColumn(Modifier.fillMaxSize().padding(horizontal = 120.dp), contentPadding = PaddingValues(vertical = 40.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)) {
        item { Text("Impostazioni", color = Color.White, fontSize = 30.sp, fontWeight = FontWeight.Bold, modifier = Modifier.padding(bottom = 12.dp)) }
        item {
            row("Risoluzione stream", res.label, Modifier.focusRequester(first)) {
                res = AppSettings.Resolution.entries[(res.ordinal + 1) % AppSettings.Resolution.entries.size]
                s.resolution = res
            }
        }
        item {
            row("Profilo codec video", codec.label) {
                codec = AppSettings.CodecProfile.entries[(codec.ordinal + 1) % AppSettings.CodecProfile.entries.size]
                s.codecProfile = codec
            }
        }
        item {
            val opts = listOf(0, 8000, 12000, 15000, 20000)
            row("Bitrate massimo", if (bitrate == 0) "Automatico" else "${bitrate / 1000} Mbps") {
                bitrate = opts[(opts.indexOf(bitrate).coerceAtLeast(0) + 1) % opts.size]
                s.maxBitrateKbps = bitrate
            }
        }
        item {
            row("Nitidezza video", if (sharp == 0) "OFF" else "$sharp/10") {
                sharp = if (sharp >= 10) 0 else (sharp / 2 + 1) * 2
                s.sharpness = sharp
            }
        }
        item { row("Statistiche durante il gioco", if (stats) "ON" else "OFF") { stats = !stats; s.showStats = stats } }
        item { row("Vibrazione controller", if (vib) "ON" else "OFF") { vib = !vib; s.vibration = vib } }
        item { Spacer(Modifier.height(16.dp)) }
        item { row("Esci dall'account Microsoft", "", onClick = onLogout) }
        item {
            Text("Durante il gioco: tasto Stadia = Guida Xbox; doppio tocco Stadia, Cattura/Assistente o Indietro sul telecomando = impostazioni streaming.",
                color = Color(0xFF9AA4B2), fontSize = 13.sp, modifier = Modifier.padding(top = 16.dp))
        }
    }
    LaunchedEffect(Unit) { runCatching { first.requestFocus() } }
}
