package com.ollie.tvstream

import android.os.Bundle
import android.os.SystemClock
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Dns
import androidx.compose.material.icons.rounded.History
import androidx.compose.material.icons.rounded.Home
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.TimeUnit

private val MobileDanger = Color(0xFFEF4444)

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        CfBridge.attach(this)
        Repo.init(this)
        setContent {
            TvTheme {
                TimoStreamMobileApp()
            }
        }
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= TRIM_MEMORY_RUNNING_LOW) {
            runCatching { coil.Coil.imageLoader(this).memoryCache?.clear() }
        }
    }
}

sealed interface MobileScreen {
    data object Home : MobileScreen
    data object Search : MobileScreen
    data object Recent : MobileScreen
    data object Servers : MobileScreen
    data class Detail(val entry: MediaEntry) : MobileScreen
}

data class SitePingStatus(
    val ok: Boolean,
    val label: String,
    val latencyMs: Long = 0L
)

private val pingClient: OkHttpClient by lazy {
    OkHttpClient.Builder()
        .connectTimeout(7, TimeUnit.SECONDS)
        .readTimeout(8, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()
}

private suspend fun pingSite(site: SiteConfig): SitePingStatus = withContext(Dispatchers.IO) {
    val t0 = SystemClock.elapsedRealtime()
    try {
        val req = Request.Builder()
            .url(site.baseUrl)
            .header("User-Agent", site.userAgent)
            .header("Referer", site.referer.ifBlank { site.baseUrl })
            .build()
        pingClient.newCall(req).execute().use { resp ->
            val ms = SystemClock.elapsedRealtime() - t0
            val code = resp.code
            val snippet = if (code in listOf(403, 503)) resp.body?.string()?.take(2500).orEmpty().lowercase() else ""
            val isCf = snippet.contains("just a moment") || snippet.contains("cf-turnstile") || snippet.contains("attention required")
            when {
                isCf -> SitePingStatus(false, "Not Active · challenge", ms)
                code in 200..399 -> SitePingStatus(true, "Active · ${ms}ms", ms)
                else -> SitePingStatus(false, "Not Active · HTTP $code", ms)
            }
        }
    } catch (e: Exception) {
        val ms = SystemClock.elapsedRealtime() - t0
        val low = e.message.orEmpty().lowercase()
        val reason = when {
            low.contains("timeout") -> "timeout"
            low.contains("unable to resolve") || low.contains("unknown host") -> "DNS error"
            else -> "unreachable"
        }
        SitePingStatus(false, "Not Active · $reason", ms)
    }
}

@Composable
fun TimoStreamMobileApp() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val backStack = remember { mutableStateListOf<MobileScreen>(MobileScreen.Home) }
    val current = backStack.last()

    var activeSiteId by remember { mutableStateOf(Repo.activeModeId) }
    var rows by remember { mutableStateOf<List<Row>?>(null) }
    var loading by remember { mutableStateOf(true) }
    var reload by remember { mutableIntStateOf(0) }
    var catTab by remember { mutableStateOf("all") } // "all" | "movie" | "series"
    var recents by remember { mutableStateOf<List<MediaEntry>>(emptyList()) }
    var progressMap by remember { mutableStateOf<Map<String, WatchProgress>>(emptyMap()) }
    var lastBackMs by remember { mutableStateOf(0L) }

    var searchQuery by remember { mutableStateOf("") }
    var searchResults by remember { mutableStateOf<List<MediaEntry>>(emptyList()) }
    var searching by remember { mutableStateOf(false) }
    var searchError by remember { mutableStateOf<String?>(null) }
    var searchJob by remember { mutableStateOf<kotlinx.coroutines.Job?>(null) }

    fun triggerSearch(rawQuery: String, showSpinner: Boolean = true) {
        val clean = rawQuery.trim()
        searchJob?.cancel()
        if (clean.isEmpty()) {
            searchResults = emptyList()
            searchError = null
            searching = false
            return
        }
        // Instant 0ms local matches from already-loaded catalog rows while network search runs.
        val localHits = rows.orEmpty()
            .flatMap { it.items }
            .distinctBy { it.url }
            .filter { it.title.contains(clean, ignoreCase = true) }
            .take(12)
        if (localHits.isNotEmpty() && searchResults.isEmpty()) {
            searchResults = localHits
        }
        searchJob = scope.launch {
            if (showSpinner && localHits.isEmpty()) searching = true
            searchError = null
            try {
                val row = Repo.search(clean)
                if (searchQuery.trim() == clean) {
                    searchResults = if (row.items.isNotEmpty()) row.items else localHits
                    searchError = if (searchResults.isEmpty()) row.error else null
                }
            } catch (_: kotlinx.coroutines.CancellationException) {
                // Superseded by newer keystroke
            } catch (e: Exception) {
                if (searchQuery.trim() == clean && localHits.isEmpty()) {
                    searchResults = emptyList()
                    searchError = e.message ?: "Search failed"
                }
            } finally {
                if (searchQuery.trim() == clean) searching = false
            }
        }
    }

    // Live search-as-you-type (matches web app behavior): 280ms debounce after 2+ characters.
    LaunchedEffect(searchQuery, current) {
        if (current !is MobileScreen.Search) return@LaunchedEffect
        val clean = searchQuery.trim()
        if (clean.isEmpty()) {
            searchJob?.cancel()
            searchResults = emptyList()
            searchError = null
            searching = false
            return@LaunchedEffect
        }
        if (clean.length < 2) return@LaunchedEffect
        kotlinx.coroutines.delay(280L)
        triggerSearch(clean, showSpinner = true)
    }

    var sites by remember { mutableStateOf(Repo.sites) }
    val pingMap = remember { mutableStateMapOf<String, SitePingStatus>() }
    var pinging by remember { mutableStateOf(false) }
    var syncingRemote by remember { mutableStateOf(false) }

    val appVersionName = remember { UpdateChecker.currentVersionName(context) }
    var checkingUpdate by remember { mutableStateOf(false) }
    var availableUpdate by remember { mutableStateOf<AppUpdateInfo?>(null) }
    var downloadingUpdate by remember { mutableStateOf(false) }
    var downloadProgress by remember { mutableStateOf(0f) }
    var updateError by remember { mutableStateOf<String?>(null) }
    var downloadedApk by remember { mutableStateOf<java.io.File?>(null) }

    fun openDetail(entry: MediaEntry) {
        backStack.add(MobileScreen.Detail(entry))
    }

    fun selectTab(screen: MobileScreen) {
        backStack.clear()
        backStack.add(screen)
        if (screen is MobileScreen.Recent) {
            recents = Recents.load(context)
            progressMap = ProgressStore.loadAll(context)
        }
    }

    suspend fun runPingAll() {
        if (pinging) return
        pinging = true
        try {
            val curSites = Repo.sites
            sites = curSites
            coroutineScope {
                curSites.map { site ->
                    async(Dispatchers.IO) { site.id to pingSite(site) }
                }.awaitAll().forEach { (id, st) -> pingMap[id] = st }
            }
        } finally {
            pinging = false
        }
    }

    suspend fun checkForUpdates(manual: Boolean) {
        if (checkingUpdate) return
        checkingUpdate = true
        try {
            val res = UpdateChecker.checkLatest(context)
            res.onSuccess { info ->
                if (info != null) {
                    updateError = null
                    downloadedApk = null
                    downloadProgress = 0f
                    availableUpdate = info
                } else if (manual) {
                    Toast.makeText(context, "Already up to date (v$appVersionName)", Toast.LENGTH_SHORT).show()
                }
            }.onFailure { err ->
                if (manual) {
                    Toast.makeText(context, "Update check failed: ${err.message}", Toast.LENGTH_SHORT).show()
                }
            }
        } finally {
            checkingUpdate = false
        }
    }

    LaunchedEffect(activeSiteId, reload) {
        val isManual = reload > 0
        if (!isManual) {
            val cachedData = withContext(Dispatchers.IO) {
                Triple(
                    Repo.loadCachedRows(activeSiteId),
                    Recents.load(context),
                    ProgressStore.loadAll(context)
                )
            }
            recents = cachedData.second
            progressMap = cachedData.third
            if (cachedData.first != null) {
                rows = cachedData.first
                loading = false
                if (!Repo.isCacheStale(activeSiteId)) return@LaunchedEffect
            } else {
                loading = true
            }
        } else {
            loading = true
        }
        val fresh = Repo.loadRowsProgressive(force = isManual) { partial ->
            if (partial.isNotEmpty()) {
                scope.launch {
                    rows = partial
                    loading = false
                }
            }
        }
        if (fresh.any { it.items.isNotEmpty() } || rows == null) rows = fresh
        loading = false
    }

    // Defer background pings & update checks so cold start gives 100% bandwidth to catalog + posters.
    LaunchedEffect(Unit) {
        kotlinx.coroutines.delay(5_500L)
        checkForUpdates(manual = false)
        kotlinx.coroutines.delay(3_000L)
        sites = Repo.sites
        if (pingMap.isEmpty()) runPingAll()
    }

    LaunchedEffect(current) {
        if (current is MobileScreen.Servers) {
            sites = Repo.sites
            if (pingMap.isEmpty() && !pinging) runPingAll()
        }
    }

    BackHandler(enabled = true) {
        if (backStack.size > 1) {
            backStack.removeAt(backStack.lastIndex)
            recents = Recents.load(context)
            progressMap = ProgressStore.loadAll(context)
        } else if (current !is MobileScreen.Home) {
            selectTab(MobileScreen.Home)
        } else {
            val now = SystemClock.elapsedRealtime()
            if (now - lastBackMs < 2000L) {
                (context as? ComponentActivity)?.finish()
            } else {
                lastBackMs = now
                Toast.makeText(context, "Press Back again to exit", Toast.LENGTH_SHORT).show()
            }
        }
    }

    val inactiveCount = sites.count { pingMap[it.id]?.ok == false }

    if (current is MobileScreen.Detail) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Bg)
                .statusBarsPadding()
                .navigationBarsPadding()
        ) {
            DetailScreen(
                entry = current.entry,
                sites = sites,
                activeSiteId = activeSiteId,
                onSelectSite = { sid ->
                    if (Repo.switchSite(sid)) {
                        activeSiteId = sid
                        rows = Repo.loadCachedRows(sid)
                        reload = 0
                        selectTab(MobileScreen.Home)
                    }
                },
                onBack = {
                    if (backStack.size > 1) backStack.removeAt(backStack.lastIndex)
                    recents = Recents.load(context)
                    progressMap = ProgressStore.loadAll(context)
                }
            )
        }
        return
    }

    Scaffold(
        containerColor = Bg,
        bottomBar = {
            MobileBottomBar(
                current = current,
                inactiveCount = inactiveCount,
                hasPings = pingMap.isNotEmpty(),
                onSelect = ::selectTab
            )
        }
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .statusBarsPadding()
        ) {
            when (current) {
                is MobileScreen.Home -> {
                    MobileHomeScreen(
                        activeSiteId = activeSiteId,
                        rows = rows.orEmpty(),
                        recents = recents,
                        progressMap = progressMap,
                        loading = loading,
                        catTab = catTab,
                        onCatTab = { catTab = it },
                        onRefresh = { reload++ },
                        onOpen = ::openDetail
                    )
                }
                is MobileScreen.Search -> {
                    MobileSearchScreen(
                        query = searchQuery,
                        onQuery = { searchQuery = it },
                        results = searchResults,
                        searching = searching,
                        error = searchError,
                        progressMap = progressMap,
                        onSearch = { q -> triggerSearch(q, showSpinner = true) },
                        onOpen = ::openDetail
                    )
                }
                is MobileScreen.Recent -> {
                    MobileRecentScreen(
                        recents = recents,
                        progressMap = progressMap,
                        onOpen = ::openDetail
                    )
                }
                is MobileScreen.Servers -> {
                    MobileServersScreen(
                        sites = sites,
                        activeSiteId = activeSiteId,
                        pingMap = pingMap,
                        pinging = pinging,
                        syncingRemote = syncingRemote,
                        appVersionName = appVersionName,
                        checkingUpdate = checkingUpdate,
                        onPingAll = { scope.launch { runPingAll() } },
                        onSyncRemote = {
                            if (!syncingRemote) {
                                syncingRemote = true
                                scope.launch {
                                    val (ok, msg) = Repo.syncRemoteConfig(Repo.getRemoteConfigUrl())
                                    syncingRemote = false
                                    sites = Repo.sites
                                    Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
                                    if (ok) runPingAll()
                                }
                            }
                        },
                        onCheckUpdate = { scope.launch { checkForUpdates(manual = true) } },
                        onSelectSite = { sid ->
                            if (Repo.switchSite(sid)) {
                                activeSiteId = sid
                                rows = Repo.loadCachedRows(sid)
                                reload = 0
                                selectTab(MobileScreen.Home)
                            }
                        },
                        onSaveDomain = { sid, url ->
                            if (Repo.updateSiteDomain(sid, url)) {
                                sites = Repo.sites
                                Toast.makeText(context, "Saved domain — checking…", Toast.LENGTH_SHORT).show()
                                scope.launch {
                                    val updated = Repo.siteForId(sid)
                                    pingMap[sid] = pingSite(updated)
                                }
                            }
                        },
                        onReset = {
                            Repo.resetConfigs()
                            sites = Repo.sites
                            pingMap.clear()
                            scope.launch { runPingAll() }
                            Toast.makeText(context, "Servers reset to default", Toast.LENGTH_SHORT).show()
                        }
                    )
                }
                else -> Unit
            }
        }
    }

    val pendingUpdate = availableUpdate
    if (pendingUpdate != null) {
        AlertDialog(
            onDismissRequest = {
                if (!downloadingUpdate) availableUpdate = null
            },
            containerColor = Surface,
            titleContentColor = TextPrimary,
            textContentColor = TextMuted,
            title = {
                Text(
                    text = "Update Available (${pendingUpdate.tagName})",
                    fontWeight = FontWeight.Bold,
                    fontSize = 17.sp
                )
            },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = if (pendingUpdate.notes.isNotBlank()) pendingUpdate.notes
                        else "A newer version of TimoStream Mobile is ready to install.",
                        fontSize = 13.sp,
                        color = TextMuted
                    )
                    if (downloadingUpdate) {
                        LinearProgressIndicator(
                            progress = { downloadProgress.coerceIn(0f, 1f) },
                            modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(4.dp)),
                            color = Accent,
                            trackColor = Stroke
                        )
                        Text(
                            text = "Downloading… ${(downloadProgress * 100).toInt()}%",
                            fontSize = 12.sp,
                            color = Color(0xFF93C5FD)
                        )
                    }
                    if (!updateError.isNullOrBlank()) {
                        Text(text = updateError!!, fontSize = 12.sp, color = MobileDanger)
                    }
                }
            },
            dismissButton = {
                TextButton(
                    enabled = !downloadingUpdate,
                    onClick = { availableUpdate = null }
                ) {
                    Text("Later", color = TextMuted)
                }
            },
            confirmButton = {
                Button(
                    enabled = !downloadingUpdate,
                    colors = ButtonDefaults.buttonColors(containerColor = Accent),
                    onClick = {
                        val readyApk = downloadedApk
                        if (readyApk != null && readyApk.exists()) {
                            val launched = UpdateChecker.launchInstaller(context, readyApk)
                            if (!launched) {
                                Toast.makeText(
                                    context,
                                    "Allow 'Install unknown apps' then tap Install again",
                                    Toast.LENGTH_LONG
                                ).show()
                            }
                            return@Button
                        }
                        downloadingUpdate = true
                        updateError = null
                        downloadProgress = 0f
                        scope.launch {
                            val res = UpdateChecker.downloadApk(context, pendingUpdate) { p ->
                                downloadProgress = p
                            }
                            downloadingUpdate = false
                            res.onSuccess { file ->
                                downloadedApk = file
                                val launched = UpdateChecker.launchInstaller(context, file)
                                if (!launched) {
                                    Toast.makeText(
                                        context,
                                        "Allow 'Install unknown apps' then tap Install",
                                        Toast.LENGTH_LONG
                                    ).show()
                                }
                            }.onFailure { err ->
                                updateError = "Download failed: ${err.message}"
                            }
                        }
                    }
                ) {
                    Text(
                        text = when {
                            downloadingUpdate -> "Downloading…"
                            downloadedApk != null -> "Install"
                            else -> "Update Now"
                        },
                        fontWeight = FontWeight.Bold
                    )
                }
            }
        )
    }
}

@Composable
private fun MobileTopHeader(onRefresh: (() -> Unit)? = null) {
    val ctx = LocalContext.current
    val ver = remember { UpdateChecker.currentVersionName(ctx).removeSuffix("-mobile") }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = "Timo",
                color = Accent,
                fontSize = 22.sp,
                fontWeight = FontWeight.ExtraBold
            )
            Text(
                text = "Stream",
                color = TextPrimary,
                fontSize = 22.sp,
                fontWeight = FontWeight.ExtraBold
            )
            Spacer(Modifier.width(8.dp))
            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(999.dp))
                    .background(Accent.copy(alpha = 0.2f))
                    .padding(horizontal = 8.dp, vertical = 2.dp)
            ) {
                Text("v$ver", color = Color(0xFF93C5FD), fontSize = 11.sp, fontWeight = FontWeight.Bold)
            }
        }
        if (onRefresh != null) {
            IconButton(onClick = onRefresh) {
                Icon(Icons.Rounded.Refresh, contentDescription = "Refresh", tint = TextMuted)
            }
        }
    }
}

@Composable
private fun MobileHomeScreen(
    activeSiteId: String,
    rows: List<Row>,
    recents: List<MediaEntry>,
    progressMap: Map<String, WatchProgress>,
    loading: Boolean,
    catTab: String,
    onCatTab: (String) -> Unit,
    onRefresh: () -> Unit,
    onOpen: (MediaEntry) -> Unit
) {
    val scope = rememberCoroutineScope()
    val listState = rememberLazyListState()
    val isSeriesTab = catTab == "series"

    val filteredRows = remember(rows, catTab) {
        rows.filter { r ->
            if (r.items.isEmpty()) return@filter false
            val isSeriesRow = r.title.contains("series", ignoreCase = true) ||
                r.items.firstOrNull()?.url?.startsWith("cm://series/") == true
            when (catTab) {
                "movie" -> !isSeriesRow
                "series" -> isSeriesRow
                else -> true
            }
        }
    }
    val hero = filteredRows.firstOrNull()?.items?.firstOrNull()

    val baseWallItems = remember(filteredRows, catTab) {
        when (catTab) {
            "series" -> filteredRows.firstOrNull()?.items.orEmpty()
            else -> filteredRows.firstOrNull { !it.title.contains("series", ignoreCase = true) }?.items
                ?: filteredRows.firstOrNull()?.items.orEmpty()
        }
    }

    var extraWallItems by remember(activeSiteId, catTab) { mutableStateOf<List<MediaEntry>>(emptyList()) }
    var nextPageToLoad by remember(activeSiteId, catTab) { mutableIntStateOf(2) }
    var loadingMore by remember(activeSiteId, catTab) { mutableStateOf(false) }
    var loadMoreFailed by remember(activeSiteId, catTab) { mutableStateOf(false) }
    var reachedEnd by remember(activeSiteId, catTab) { mutableStateOf(false) }
    var emptyStreak by remember(activeSiteId, catTab) { mutableIntStateOf(0) }

    val allWallItems = remember(baseWallItems, extraWallItems) {
        val seen = HashSet<String>()
        val out = ArrayList<MediaEntry>(baseWallItems.size + extraWallItems.size)
        for (it in baseWallItems) if (seen.add(it.url)) out.add(it)
        for (it in extraWallItems) if (seen.add(it.url)) out.add(it)
        out
    }
    val chunkedWall = remember(allWallItems) { allWallItems.chunked(3) }

    fun loadNextPage() {
        if (loadingMore || reachedEnd || baseWallItems.isEmpty()) return
        loadingMore = true
        loadMoreFailed = false
        val page = nextPageToLoad
        scope.launch {
            try {
                val more = kotlinx.coroutines.withTimeoutOrNull(10_000L) {
                    Repo.loadLatestPage(page, isSeries = isSeriesTab)
                }
                if (more == null) {
                    loadMoreFailed = true
                    return@launch
                }
                val existing = allWallItems.mapTo(HashSet()) { it.url }
                val freshUnique = more.filter { existing.add(it.url) }
                if (freshUnique.isEmpty()) {
                    emptyStreak++
                    if (emptyStreak >= 2 || more.isEmpty()) {
                        reachedEnd = true
                    } else {
                        nextPageToLoad = page + 1
                    }
                } else {
                    emptyStreak = 0
                    extraWallItems = extraWallItems + freshUnique
                    nextPageToLoad = page + 1
                }
            } catch (_: Exception) {
                loadMoreFailed = true
            } finally {
                loadingMore = false
            }
        }
    }

    val shouldLoadMore by remember {
        derivedStateOf {
            val info = listState.layoutInfo
            val lastVisible = info.visibleItemsInfo.lastOrNull()?.index ?: 0
            info.totalItemsCount > 3 && lastVisible >= info.totalItemsCount - 3
        }
    }
    LaunchedEffect(shouldLoadMore, nextPageToLoad, activeSiteId, catTab, baseWallItems.size) {
        if (shouldLoadMore && !loadingMore && !reachedEnd && !loadMoreFailed && baseWallItems.isNotEmpty()) {
            loadNextPage()
        }
    }

    LazyColumn(
        state = listState,
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(bottom = 24.dp),
        verticalArrangement = Arrangement.spacedBy(18.dp)
    ) {
        item {
            Column {
                MobileTopHeader(onRefresh = onRefresh)
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    listOf("all" to "All", "movie" to "Movies", "series" to "Web Series").forEach { (id, label) ->
                        val active = catTab == id
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(999.dp))
                                .background(if (active) Accent else Surface)
                                .border(1.dp, if (active) Accent else Stroke, RoundedCornerShape(999.dp))
                                .clickable { onCatTab(id) }
                                .padding(horizontal = 16.dp, vertical = 8.dp)
                        ) {
                            Text(
                                text = label,
                                color = if (active) Color.White else TextMuted,
                                fontSize = 13.sp,
                                fontWeight = FontWeight.SemiBold
                            )
                        }
                    }
                }
            }
        }

        if (hero != null) {
            item {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp)
                        .height(210.dp)
                        .clip(RoundedCornerShape(16.dp))
                        .background(Surface)
                        .border(1.dp, Stroke, RoundedCornerShape(16.dp))
                        .clickable { onOpen(hero) }
                ) {
                    if (!hero.poster.isNullOrBlank()) {
                        AsyncImage(
                            model = hero.poster,
                            contentDescription = hero.title,
                            contentScale = ContentScale.Crop,
                            modifier = Modifier.fillMaxSize()
                        )
                    }
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .background(
                                Brush.verticalGradient(
                                    0f to Color(0x220A0C12),
                                    0.45f to Color(0x880A0C12),
                                    1f to Color(0xF50A0C12)
                                )
                            )
                    )
                    Column(
                        modifier = Modifier
                            .align(Alignment.BottomStart)
                            .padding(16.dp)
                    ) {
                        hero.source?.takeIf { it.isNotBlank() }?.let {
                            Text(it, color = Color(0xFF93C5FD), fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
                            Spacer(Modifier.height(4.dp))
                        }
                        Text(
                            text = hero.title,
                            color = TextPrimary,
                            fontSize = 20.sp,
                            fontWeight = FontWeight.ExtraBold,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis
                        )
                        Spacer(Modifier.height(10.dp))
                        Button(
                            onClick = { onOpen(hero) },
                            colors = ButtonDefaults.buttonColors(containerColor = Accent),
                            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
                            shape = RoundedCornerShape(10.dp)
                        ) {
                            Icon(Icons.Rounded.PlayArrow, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(6.dp))
                            Text("View Working Links", fontSize = 13.sp, fontWeight = FontWeight.Bold)
                        }
                    }
                }
            }
        }

        if (recents.isNotEmpty() && catTab == "all") {
            item {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    SectionHeading("Continue Watching")
                    LazyRow(
                        contentPadding = PaddingValues(horizontal = 16.dp),
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        items(recents.take(12), key = { "rec_${it.url}" }) { entry ->
                            MobilePosterTile(
                                entry = entry,
                                progress = progressMap[entry.url]?.fraction ?: 0f,
                                modifier = Modifier.width(114.dp),
                                onClick = { onOpen(entry) }
                            )
                        }
                    }
                }
            }
        }

        if (loading && filteredRows.isEmpty()) {
            item {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 48.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        CircularProgressIndicator(color = Accent)
                        Spacer(Modifier.height(10.dp))
                        Text("Loading catalog…", color = TextMuted, fontSize = 13.sp)
                    }
                }
            }
        }

        items(filteredRows, key = { it.title }) { row ->
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                SectionHeading(row.title)
                LazyRow(
                    contentPadding = PaddingValues(horizontal = 16.dp),
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    items(row.items, key = { "${row.title}_${it.url}" }) { entry ->
                        MobilePosterTile(
                            entry = entry,
                            progress = progressMap[entry.url]?.fraction ?: 0f,
                            modifier = Modifier.width(116.dp),
                            onClick = { onOpen(entry) }
                        )
                    }
                }
            }
        }

        if (chunkedWall.isNotEmpty()) {
            item(key = "endless_heading") {
                SectionHeading(
                    if (isSeriesTab) "More Web Series (${allWallItems.size}+)"
                    else "More Movies (${allWallItems.size}+)"
                )
            }
            items(
                count = chunkedWall.size,
                key = { rIdx -> "wall_${activeSiteId}_${catTab}_$rIdx" }
            ) { rIdx ->
                val rowItems = chunkedWall[rIdx]
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp),
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    for (entry in rowItems) {
                        MobilePosterTile(
                            entry = entry,
                            progress = progressMap[entry.url]?.fraction ?: 0f,
                            modifier = Modifier.weight(1f),
                            onClick = { onOpen(entry) }
                        )
                    }
                    repeat(3 - rowItems.size) {
                        Spacer(modifier = Modifier.weight(1f))
                    }
                }
            }
            item(key = "endless_footer") {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 14.dp),
                    contentAlignment = Alignment.Center
                ) {
                    when {
                        loadingMore -> {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(10.dp)
                            ) {
                                CircularProgressIndicator(
                                    color = Accent,
                                    strokeWidth = 2.5.dp,
                                    modifier = Modifier.size(18.dp)
                                )
                                Text("Loading more titles…", color = TextMuted, fontSize = 12.5.sp)
                            }
                        }
                        loadMoreFailed -> {
                            OutlinedButton(onClick = { loadNextPage() }) {
                                Text("Tap to load more", fontSize = 12.5.sp)
                            }
                        }
                        reachedEnd -> {
                            Text("End of catalog", color = TextMuted, fontSize = 12.sp)
                        }
                        else -> {
                            OutlinedButton(onClick = { loadNextPage() }) {
                                Text("Load more", fontSize = 12.5.sp)
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun MobileSearchScreen(
    query: String,
    onQuery: (String) -> Unit,
    results: List<MediaEntry>,
    searching: Boolean,
    error: String?,
    progressMap: Map<String, WatchProgress>,
    onSearch: (String) -> Unit,
    onOpen: (MediaEntry) -> Unit
) {
    val kb = LocalSoftwareKeyboardController.current
    Column(modifier = Modifier.fillMaxSize()) {
        MobileTopHeader()
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp)
                .clip(RoundedCornerShape(14.dp))
                .background(Surface)
                .border(1.dp, Stroke, RoundedCornerShape(14.dp))
                .padding(horizontal = 14.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(Icons.Rounded.Search, contentDescription = null, tint = TextMuted, modifier = Modifier.size(20.dp))
            Spacer(Modifier.width(10.dp))
            Box(modifier = Modifier.weight(1f)) {
                if (query.isEmpty()) {
                    Text("Search movies or web series…", color = TextMuted, fontSize = 14.sp)
                }
                BasicTextField(
                    value = query,
                    onValueChange = onQuery,
                    singleLine = true,
                    textStyle = TextStyle(color = TextPrimary, fontSize = 15.sp),
                    cursorBrush = SolidColor(Accent),
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                    keyboardActions = KeyboardActions(onSearch = {
                        kb?.hide()
                        onSearch(query)
                    }),
                    modifier = Modifier.fillMaxWidth()
                )
            }
            if (query.isNotEmpty()) {
                Icon(
                    Icons.Rounded.Close,
                    contentDescription = "Clear",
                    tint = TextMuted,
                    modifier = Modifier
                        .size(20.dp)
                        .clickable { onQuery("") }
                )
                Spacer(Modifier.width(8.dp))
            }
            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(8.dp))
                    .background(Accent)
                    .clickable {
                        kb?.hide()
                        onSearch(query)
                    }
                    .padding(horizontal = 12.dp, vertical = 6.dp)
            ) {
                Text("Go", color = Color.White, fontSize = 12.sp, fontWeight = FontWeight.Bold)
            }
        }
        Spacer(Modifier.height(14.dp))

        when {
            searching -> {
                Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        CircularProgressIndicator(color = Accent)
                        Spacer(Modifier.height(8.dp))
                        Text("Searching across servers…", color = TextMuted, fontSize = 13.sp)
                    }
                }
            }
            results.isEmpty() -> {
                Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Text(
                        text = error ?: if (query.isBlank()) "Start typing a movie or series name…" else "No results found.",
                        color = TextMuted,
                        fontSize = 14.sp
                    )
                }
            }
            else -> {
                LazyVerticalGrid(
                    columns = GridCells.Fixed(3),
                    contentPadding = PaddingValues(horizontal = 16.dp, vertical = 4.dp),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                    modifier = Modifier.fillMaxSize()
                ) {
                    items(results, key = { it.url }) { entry ->
                        MobilePosterTile(
                            entry = entry,
                            progress = progressMap[entry.url]?.fraction ?: 0f,
                            modifier = Modifier.fillMaxWidth(),
                            onClick = { onOpen(entry) }
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun MobileRecentScreen(
    recents: List<MediaEntry>,
    progressMap: Map<String, WatchProgress>,
    onOpen: (MediaEntry) -> Unit
) {
    Column(modifier = Modifier.fillMaxSize()) {
        MobileTopHeader()
        SectionHeading("Recent History")
        Spacer(Modifier.height(10.dp))
        if (recents.isEmpty()) {
            Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Text("No recently watched titles yet.", color = TextMuted, fontSize = 14.sp)
            }
        } else {
            LazyVerticalGrid(
                columns = GridCells.Fixed(3),
                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
                modifier = Modifier.fillMaxSize()
            ) {
                items(recents, key = { it.url }) { entry ->
                    MobilePosterTile(
                        entry = entry,
                        progress = progressMap[entry.url]?.fraction ?: 0f,
                        modifier = Modifier.fillMaxWidth(),
                        onClick = { onOpen(entry) }
                    )
                }
            }
        }
    }
}

@Composable
private fun MobileServersScreen(
    sites: List<SiteConfig>,
    activeSiteId: String,
    pingMap: Map<String, SitePingStatus>,
    pinging: Boolean,
    syncingRemote: Boolean,
    appVersionName: String,
    checkingUpdate: Boolean,
    onPingAll: () -> Unit,
    onSyncRemote: () -> Unit,
    onCheckUpdate: () -> Unit,
    onSelectSite: (String) -> Unit,
    onSaveDomain: (String, String) -> Unit,
    onReset: () -> Unit
) {
    val activeCnt = sites.count { pingMap[it.id]?.ok == true }
    val downCnt = sites.count { pingMap[it.id]?.ok == false }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column {
                        Text("Servers", color = TextPrimary, fontSize = 22.sp, fontWeight = FontWeight.ExtraBold)
                        Text(
                            text = if (pingMap.isEmpty()) "Checking servers…" else "Active: $activeCnt · Not Active: $downCnt · v$appVersionName",
                            color = if (downCnt > 0) MobileDanger else FastGreen,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(onClick = onReset, contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)) {
                            Text("Reset", fontSize = 12.sp)
                        }
                        Button(
                            onClick = onPingAll,
                            enabled = !pinging,
                            colors = ButtonDefaults.buttonColors(containerColor = Accent),
                            contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp)
                        ) {
                            Text(if (pinging) "Checking…" else "Ping All", fontSize = 12.sp, fontWeight = FontWeight.Bold)
                        }
                    }
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    OutlinedButton(
                        onClick = onSyncRemote,
                        enabled = !syncingRemote,
                        modifier = Modifier.weight(1f),
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp)
                    ) {
                        Text(if (syncingRemote) "Syncing…" else "Sync Servers", fontSize = 12.sp)
                    }
                    OutlinedButton(
                        onClick = onCheckUpdate,
                        enabled = !checkingUpdate,
                        modifier = Modifier.weight(1f),
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp)
                    ) {
                        Text(if (checkingUpdate) "Checking…" else "Check Update", fontSize = 12.sp)
                    }
                }
            }
        }

        item {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(if (activeSiteId == Cinemeta.SITE_ID) Accent.copy(alpha = 0.2f) else Surface)
                    .border(1.dp, if (activeSiteId == Cinemeta.SITE_ID) Accent else Stroke, RoundedCornerShape(12.dp))
                    .clickable { onSelectSite(Cinemeta.SITE_ID) }
                    .padding(14.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column {
                    Text("Discover (All ${sites.size} Servers)", color = TextPrimary, fontWeight = FontWeight.Bold, fontSize = 14.sp)
                    Text("Recommended unified movies & series catalog", color = TextMuted, fontSize = 12.sp)
                }
                if (activeSiteId == Cinemeta.SITE_ID) {
                    Text("Active", color = FastGreen, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                }
            }
        }

        items(sites, key = { it.id }) { site ->
            var domainText by remember(site.baseUrl) { mutableStateOf(site.baseUrl) }
            val ping = pingMap[site.id]
            val isDown = ping != null && !ping.ok
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(if (isDown) MobileDanger.copy(alpha = 0.08f) else Surface)
                    .border(1.dp, if (isDown) MobileDanger.copy(alpha = 0.5f) else Stroke, RoundedCornerShape(12.dp))
                    .padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = site.name,
                        color = TextPrimary,
                        fontWeight = FontWeight.Bold,
                        fontSize = 14.sp,
                        modifier = Modifier.clickable { onSelectSite(site.id) }
                    )
                    val pillColor = when {
                        ping == null -> WarnAmber
                        ping.ok -> FastGreen
                        else -> MobileDanger
                    }
                    Row(
                        modifier = Modifier
                            .clip(RoundedCornerShape(999.dp))
                            .background(pillColor.copy(alpha = 0.16f))
                            .border(1.dp, pillColor.copy(alpha = 0.45f), RoundedCornerShape(999.dp))
                            .padding(horizontal = 8.dp, vertical = 3.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(5.dp)
                    ) {
                        Box(modifier = Modifier.size(6.dp).clip(CircleShape).background(pillColor))
                        Text(
                            text = ping?.label ?: "Checking…",
                            color = pillColor,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    BasicTextField(
                        value = domainText,
                        onValueChange = { domainText = it },
                        singleLine = true,
                        textStyle = TextStyle(color = TextPrimary, fontSize = 12.5.sp),
                        cursorBrush = SolidColor(Accent),
                        modifier = Modifier
                            .weight(1f)
                            .clip(RoundedCornerShape(8.dp))
                            .background(Bg)
                            .border(1.dp, Stroke, RoundedCornerShape(8.dp))
                            .padding(horizontal = 10.dp, vertical = 8.dp)
                    )
                    OutlinedButton(
                        onClick = { onSaveDomain(site.id, domainText) },
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
                    ) {
                        Text("Save", fontSize = 12.sp)
                    }
                }
            }
        }
    }
}

@Composable
private fun SectionHeading(title: String) {
    Row(
        modifier = Modifier.padding(horizontal = 16.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            modifier = Modifier
                .width(3.dp)
                .height(16.dp)
                .clip(RoundedCornerShape(2.dp))
                .background(Accent)
        )
        Spacer(Modifier.width(8.dp))
        Text(
            text = title,
            color = TextPrimary,
            fontSize = 16.sp,
            fontWeight = FontWeight.Bold
        )
    }
}

@Composable
private fun MobilePosterTile(
    entry: MediaEntry,
    progress: Float,
    modifier: Modifier = Modifier,
    onClick: () -> Unit
) {
    val imgModel = rememberSizedImage(entry.poster, 240, 360)
    Box(
        modifier = modifier
            .aspectRatio(2f / 3f)
            .clip(RoundedCornerShape(10.dp))
            .background(Surface)
            .border(1.dp, Stroke.copy(alpha = 0.6f), RoundedCornerShape(10.dp))
            .clickable(onClick = onClick)
    ) {
        if (imgModel != null) {
            AsyncImage(
                model = imgModel,
                contentDescription = entry.title,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize()
            )
        }
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(
                    Brush.verticalGradient(
                        0f to Color.Transparent,
                        0.55f to Color.Transparent,
                        1f to Color(0xEC07090F)
                    )
                )
        )
        Column(
            modifier = Modifier
                .align(Alignment.BottomStart)
                .fillMaxWidth()
                .padding(8.dp)
        ) {
            Text(
                text = entry.title,
                color = Color.White,
                fontSize = 11.5.sp,
                fontWeight = FontWeight.Bold,
                lineHeight = 14.sp,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )
            entry.source?.takeIf { it.startsWith("★") || it.matches(Regex("""^(19|20)\d{2}$""")) }?.let {
                Text(
                    text = it,
                    color = Color(0xFF93C5FD),
                    fontSize = 10.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
        if (progress > 0f) {
            Box(
                modifier = Modifier
                    .align(Alignment.BottomStart)
                    .fillMaxWidth()
                    .height(3.dp)
                    .background(Color(0x55FFFFFF))
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth(progress.coerceIn(0f, 1f))
                        .height(3.dp)
                        .background(Accent)
                )
            }
        }
    }
}

@Composable
fun NavIcon(
    onClick: () -> Unit,
    icon: ImageVector,
    description: String,
    modifier: Modifier = Modifier
) {
    Box(
        modifier = modifier
            .size(40.dp)
            .clip(CircleShape)
            .background(Surface.copy(alpha = 0.85f))
            .border(1.dp, Stroke, CircleShape)
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center
    ) {
        Icon(icon, contentDescription = description, tint = TextPrimary, modifier = Modifier.size(20.dp))
    }
}

@Composable
private fun MobileBottomBar(
    current: MobileScreen,
    inactiveCount: Int,
    hasPings: Boolean,
    onSelect: (MobileScreen) -> Unit
) {
    val navItems: List<Triple<MobileScreen, String, ImageVector>> = listOf(
        Triple(MobileScreen.Home, "Home", Icons.Rounded.Home),
        Triple(MobileScreen.Search, "Search", Icons.Rounded.Search),
        Triple(MobileScreen.Recent, "Recent", Icons.Rounded.History),
        Triple(MobileScreen.Servers, "Servers", Icons.Rounded.Dns)
    )
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(RailBg)
            .navigationBarsPadding()
    ) {
        HorizontalDivider(color = Stroke, thickness = 1.dp)
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(62.dp),
            horizontalArrangement = Arrangement.SpaceAround,
            verticalAlignment = Alignment.CenterVertically
        ) {
            navItems.forEach { (screen, label, icon) ->
                val active = current::class == screen::class
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .clip(RoundedCornerShape(10.dp))
                        .clickable { onSelect(screen) }
                        .padding(vertical = 6.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Box {
                            Icon(
                                icon,
                                contentDescription = label,
                                tint = if (active) Accent else TextMuted,
                                modifier = Modifier.size(22.dp)
                            )
                            if (screen is MobileScreen.Servers && hasPings) {
                                if (inactiveCount > 0) {
                                    Box(
                                        modifier = Modifier
                                            .align(Alignment.TopEnd)
                                            .size(15.dp)
                                            .clip(CircleShape)
                                            .background(MobileDanger),
                                        contentAlignment = Alignment.Center
                                    ) {
                                        Text(
                                            text = inactiveCount.toString(),
                                            color = Color.White,
                                            fontSize = 9.sp,
                                            fontWeight = FontWeight.ExtraBold
                                        )
                                    }
                                } else {
                                    Box(
                                        modifier = Modifier
                                            .align(Alignment.TopEnd)
                                            .size(8.dp)
                                            .clip(CircleShape)
                                            .background(FastGreen)
                                    )
                                }
                            }
                        }
                        Spacer(Modifier.height(2.dp))
                        Text(
                            text = label,
                            color = if (active) Color.White else TextMuted,
                            fontSize = 10.5.sp,
                            fontWeight = if (active) FontWeight.Bold else FontWeight.Medium
                        )
                    }
                }
            }
        }
    }
}
