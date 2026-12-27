package com.ollie.tvstream

import android.content.Context
import android.content.Intent
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

@Composable
fun DetailScreen(
    entry: MediaEntry,
    sites: List<SiteConfig> = emptyList(),
    activeSiteId: String = "",
    onSelectSite: ((String) -> Unit)? = null,
    onBack: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var detail by remember { mutableStateOf<DetailInfo?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var reload by remember { mutableIntStateOf(0) }
    var resolving by remember { mutableStateOf<String?>(null) }
    var resolveStatus by remember { mutableStateOf("Opening mirror page…") }
    var resolveJob by remember { mutableStateOf<Job?>(null) }
    var actionError by remember { mutableStateOf<String?>(null) }
    var fallbackWebTarget by remember { mutableStateOf<Pair<String, String>?>(null) }
    var selectedFilter by remember(entry.url) { mutableStateOf("All") }
    var liveMap by remember { mutableStateOf<Map<String, StreamCandidate>>(emptyMap()) }
    var mergedServers by remember { mutableStateOf<List<ServerLink>>(emptyList()) }
    var selectedSeason by remember(entry.url) { mutableStateOf<Int?>(null) }
    var episodePicker by remember(entry.url) { mutableStateOf<EpisodePickerState?>(null) }
    var checkingLive by remember { mutableStateOf(false) }
    var searchingOtherSites by remember { mutableStateOf(false) }
    var checkedCount by remember { mutableIntStateOf(0) }
    var totalToCheck by remember { mutableIntStateOf(0) }
    val probedUrls = remember(entry.url) {
        java.util.Collections.newSetFromMap(java.util.concurrent.ConcurrentHashMap<String, Boolean>())
    }
    val startedProbeUrls = remember(entry.url) {
        java.util.Collections.newSetFromMap(java.util.concurrent.ConcurrentHashMap<String, Boolean>())
    }
    val probeSem = remember(entry.url) { Semaphore(6) }

    LaunchedEffect(entry.url, reload) {
        detail = null
        error = null
        actionError = null
        liveMap = emptyMap()
        mergedServers = emptyList()
        selectedSeason = null
        episodePicker = null
        probedUrls.clear()
        startedProbeUrls.clear()
        checkingLive = false
        searchingOtherSites = false
        checkedCount = 0
        totalToCheck = 0
        Recents.add(context, entry)
        try {
            detail = Repo.detail(entry.url, force = reload > 0)
        } catch (e: Exception) {
            error = e.message ?: "Load failed"
        }
    }

    // Discovery: primary site links + cross-site matches for every available season.
    LaunchedEffect(detail) {
        val d = detail ?: return@LaunchedEffect
        // NetMirror episodes resolve directly from the JSON API on tap; skip the HTML mirror live-probe.
        if (NetMirror.isNmUrl(entry.url)) {
            mergedServers = d.servers
            liveMap = d.servers.associate { it.url to StreamCandidate(url = it.url, host = "netmirror", isVerifiedVideo = true) }
            selectedSeason = null
            checkingLive = false
            searchingOtherSites = false
            checkedCount = 0
            totalToCheck = 0
            return@LaunchedEffect
        }
        val isDiscoverEntry = Cinemeta.isCmUrl(entry.url)
        val expectedMovieTitle = d.title.ifBlank { entry.title }
        val detailSeason = Repo.parseSeason(expectedMovieTitle)
        val primaryCandidates = if (isDiscoverEntry) emptyList() else {
            Repo.filter4kAnd1080p(d.servers).take(12).map { srv ->
                if (srv.season == null && detailSeason != null) srv.copy(season = detailSeason) else srv
            }
        }
        mergedServers = primaryCandidates
        if (selectedSeason == null && detailSeason != null) selectedSeason = detailSeason
        val primarySiteId = if (isDiscoverEntry) {
            ""
        } else {
            primaryCandidates.firstOrNull()?.siteId
                ?: Repo.siteIdForUrl(entry.url)
                ?: Repo.cfg.id
        }

        searchingOtherSites = true
        val accumulated = ArrayList<ServerLink>(primaryCandidates)
        val seenLiveUrls = primaryCandidates.mapTo(HashSet()) { it.url }
        fun appendBatch(batch: List<ServerLink>) {
            val fresh = synchronized(accumulated) {
                val added = batch.filter { seenLiveUrls.add(it.url) }
                if (added.isNotEmpty()) {
                    accumulated.addAll(added)
                    // Round-robin across source sites so fast sites show first without flooding.
                    val bySite = LinkedHashMap<String, ArrayDeque<ServerLink>>()
                    for (srv in accumulated.drop(primaryCandidates.size)) {
                        bySite.getOrPut(srv.siteId ?: srv.source.orEmpty()) { ArrayDeque() }.addLast(srv)
                    }
                    val interleaved = buildList {
                        while (bySite.values.any { it.isNotEmpty() }) {
                            for (q in bySite.values) if (q.isNotEmpty()) add(q.removeFirst())
                        }
                    }.take(48)
                    primaryCandidates + interleaved
                } else null
            }
            if (fresh != null) {
                scope.launch {
                    mergedServers = fresh
                    if (selectedSeason == null) {
                        selectedSeason = fresh.mapNotNull { it.season }.minOrNull()
                    }
                }
            }
        }
        val webAssistJob = if (isDiscoverEntry) {
            scope.launch {
                val assisted = Repo.fetchWebDetailServers(entry.url)
                if (assisted.isNotEmpty()) appendBatch(Repo.filter4kAnd1080p(assisted))
            }
        } else null
        val extraRaw = runCatching {
            Repo.searchOtherSitesForServers(
                title = expectedMovieTitle,
                year = d.year,
                primarySiteId = primarySiteId,
                primaryUrl = entry.url,
                onBatch = { batch -> appendBatch(batch) }
            )
        }.getOrDefault(emptyList())
        appendBatch(extraRaw)
        webAssistJob?.join()
        searchingOtherSites = false
        if (selectedSeason == null) {
            selectedSeason = mergedServers.mapNotNull { it.season }.minOrNull()
        }
    }

    // Live HTTP Range validation launched per-link so arriving sites NEVER cancel in-flight probes.
    LaunchedEffect(mergedServers, selectedSeason, entry.url) {
        if (NetMirror.isNmUrl(entry.url)) return@LaunchedEffect
        val d = detail ?: return@LaunchedEffect
        val expectedMovieTitle = d.title.ifBlank { entry.title }
        val season = selectedSeason ?: mergedServers.mapNotNull { it.season }.minOrNull()
        val seasonServers = mergedServers.filter { srv ->
            (season == null || srv.season == null || srv.season == season) &&
                !Repo.isArchivePack(srv.name) && !Repo.isArchivePack(srv.url)
        }
        totalToCheck = seasonServers.size
        checkedCount = seasonServers.count { probedUrls.contains(it.url) }
        val newTargets = seasonServers.filter { !probedUrls.contains(it.url) && startedProbeUrls.add(it.url) }
        if (newTargets.isEmpty()) {
            checkingLive = seasonServers.any { !probedUrls.contains(it.url) }
            return@LaunchedEffect
        }
        checkingLive = true
        for (srv in newTargets) {
            scope.launch {
                try {
                    val hit = runCatching {
                        probeSem.withPermit { Repo.validateServerLive(srv, expectedTitle = expectedMovieTitle) }
                    }.getOrNull()
                    if (hit != null) {
                        liveMap = liveMap + (srv.url to hit)
                    }
                } finally {
                    probedUrls.add(srv.url)
                    val curSeason = selectedSeason ?: mergedServers.mapNotNull { it.season }.minOrNull()
                    val curList = mergedServers.filter { s ->
                        (curSeason == null || s.season == null || s.season == curSeason) &&
                            !Repo.isArchivePack(s.name) && !Repo.isArchivePack(s.url)
                    }
                    totalToCheck = curList.size
                    checkedCount = curList.count { probedUrls.contains(it.url) }
                    checkingLive = curList.any { !probedUrls.contains(it.url) }
                }
            }
        }
    }

    fun cancelResolve() {
        resolveJob?.cancel()
        resolveJob = null
        resolving = null
    }

    fun playServer(server: ServerLink, allowFallback: Boolean = false, useVlc: Boolean = false) {
        if (resolving != null) return
        actionError = null
        fallbackWebTarget = null
        // 0ms fast path for BOTH ExoPlayer and VLC when this link is already verified live!
        val ready = liveMap[server.url]
        if (ready != null && ready.isVerifiedVideo && !ready.isHtml && ready.url.startsWith("http")) {
            val title = detail?.title?.ifBlank { entry.title } ?: entry.title
            if (useVlc) {
                openInVlc(context, ready.url, title, ready.referer.ifBlank { server.url })
            } else {
                val mergedRanked = ArrayList<StreamCandidate>()
                mergedRanked.add(ready)
                val seenStreamUrls = HashSet<String>().apply { add(ready.url) }
                val backupCandidates = liveMap.values
                    .filter { it.isVerifiedVideo && !it.isHtml && seenStreamUrls.add(it.url) }
                    .sortedBy { if (it.latencyMs > 0L) it.latencyMs else Long.MAX_VALUE }
                    .take(4)
                mergedRanked.addAll(backupCandidates)
                val labels = mergedRanked.map { c ->
                    buildList {
                        if (c.isHls) add("HLS")
                        val sz = formatBytes(c.contentLengthBytes)
                        if (sz.isNotBlank()) add(sz)
                        if (c.latencyMs > 0L) add("${c.latencyMs} ms")
                    }.joinToString(" · ")
                }
                openPlayer(
                    context = context,
                    streams = mergedRanked.map { it.url },
                    labels = labels,
                    referers = mergedRanked.map { it.referer },
                    mimes = mergedRanked.map { it.mimeType.orEmpty() },
                    sizes = mergedRanked.map { it.contentLengthBytes },
                    seekables = mergedRanked.map { it.seekable },
                    fallbackFrame = ready.referer.ifBlank { server.url },
                    referer = ready.referer.ifBlank { server.url },
                    title = title,
                    progressKey = entry.url
                )
            }
            return
        }
        resolving = "${serverProviderName(server)} · ${cleanStreamLabel(server.name, 0)}"
        resolveStatus = if (useVlc) "Starting VLC…" else "Starting video…"
        val job = scope.launch {
            try {
                val verifiedQueueSource = mergedServers
                    .filter { liveMap.containsKey(it.url) }
                val queue = if (allowFallback && verifiedQueueSource.size > 1) {
                    val extras = verifiedQueueSource
                        .filter { it.url != server.url }
                        .sortedByDescending {
                            val live = liveMap[it.url]
                            Repo.scoreFor4kThen1080p(it) + (if (live?.seekable == true) 40 else 0) +
                                (if ((live?.latencyMs ?: 0L) > 0L) (60 - ((live?.latencyMs ?: 0L) / 50L).toInt()).coerceIn(-40, 60) else 0)
                        }
                        .take(2)
                    listOf(server) + extras
                } else {
                    listOf(server)
                }

                var finalResult: ResolveResult? = null
                var finalServer = server
                val expectedPlayTitle = detail?.title?.ifBlank { entry.title } ?: entry.title
                for ((idx, candidate) in queue.withIndex()) {
                    finalServer = candidate
                    resolving = "${serverProviderName(candidate)} · ${cleanStreamLabel(candidate.name, idx)}"
                    if (idx > 0) resolveStatus = "Trying next link (${idx + 1}/${queue.size})…"
                    val r = Repo.resolve(
                        serverUrl = candidate.url,
                        siteId = candidate.siteId,
                        expectedSizeGb = parseServerMeta(candidate.name).sizeGb,
                        expectedTitle = expectedPlayTitle,
                        onStatus = { statusText -> resolveStatus = statusText }
                    )
                    finalResult = r
                    if (r.streams.isNotEmpty()) break
                }

                resolving = null
                resolveJob = null
                val result = finalResult ?: return@launch
                val title = detail?.title?.ifBlank { entry.title } ?: entry.title
                if (result.streams.isNotEmpty()) {
                    // A season archive resolves to one verified file per episode: let the user pick one.
                    val episodes = buildEpisodeList(result.ranked)
                    if (episodes.size >= 2) {
                        episodePicker = EpisodePickerState(
                            title = title,
                            provider = serverProviderName(finalServer),
                            quality = parseServerMeta(finalServer.name).quality,
                            referer = finalServer.url,
                            episodes = episodes
                        )
                        return@launch
                    }
                    if (useVlc) {
                        val best = result.ranked.firstOrNull { it.isVerifiedVideo && !it.isHtml } ?: result.ranked.first()
                        openInVlc(context, best.url, title, best.referer.ifBlank { finalServer.url })
                        return@launch
                    }
                    // Append verified live backup candidates from other rows so PlayerActivity
                    // auto-switches cleanly if a signed workers.dev URL returns HTTP 403 at play time.
                    val mergedRanked = ArrayList<StreamCandidate>(result.ranked)
                    val seenStreamUrls = mergedRanked.mapTo(HashSet()) { it.url }
                    val backupCandidates = liveMap.values
                        .filter { it.isVerifiedVideo && !it.isHtml && seenStreamUrls.add(it.url) }
                        .sortedBy { if (it.latencyMs > 0L) it.latencyMs else Long.MAX_VALUE }
                        .take(4)
                    mergedRanked.addAll(backupCandidates)
                    val labels = ArrayList(
                        mergedRanked.map { c ->
                            buildList {
                                if (c.isHls) add("HLS")
                                val sz = formatBytes(c.contentLengthBytes)
                                if (sz.isNotBlank()) add(sz)
                                if (c.latencyMs > 0L) add("${c.latencyMs} ms")
                            }.joinToString(" · ")
                        }
                    )
                    openPlayer(
                        context = context,
                        streams = mergedRanked.map { it.url },
                        labels = labels,
                        referers = mergedRanked.map { it.referer },
                        mimes = mergedRanked.map { it.mimeType.orEmpty() },
                        sizes = mergedRanked.map { it.contentLengthBytes },
                        seekables = mergedRanked.map { it.seekable },
                        fallbackFrame = result.frames.firstOrNull() ?: finalServer.url,
                        referer = finalServer.url,
                        title = title,
                        progressKey = entry.url
                    )
                } else {
                    val fallback = result.frames.firstOrNull() ?: finalServer.url
                    fallbackWebTarget = fallback to finalServer.url
                    actionError = if (result.failedHosts.isNotEmpty()) {
                        "No playable stream found — host(s) unreachable / timed out: ${result.failedHosts.joinToString(", ")}. Try another link."
                    } else {
                        "No direct stream found on this link. Try another 1080p link."
                    }
                }
            } catch (_: CancellationException) {
                resolving = null
                resolveJob = null
            } catch (e: Exception) {
                resolving = null
                resolveJob = null
                actionError = "Resolve failed: ${e.message}"
            }
        }
        resolveJob = job
    }

    fun playEpisode(picker: EpisodePickerState, episode: EpisodeItem, useVlc: Boolean = false) {
        actionError = null
        fallbackWebTarget = null
        val ranked = episode.streams
        val best = ranked.firstOrNull()
        val frame = picker.referer.ifBlank { best?.referer.orEmpty() }
        if (useVlc && best != null) {
            openInVlc(context, best.url, "${picker.title} · ${episode.label}", best.referer.ifBlank { frame })
            episodePicker = null
            return
        }
        openPlayer(
            context = context,
            streams = ranked.map { it.url },
            labels = ranked.map { streamQualityLabel(it) },
            referers = ranked.map { it.referer },
            mimes = ranked.map { it.mimeType.orEmpty() },
            sizes = ranked.map { it.contentLengthBytes },
            seekables = ranked.map { it.seekable },
            fallbackFrame = frame,
            referer = frame,
            title = "${picker.title} · ${episode.label}",
            progressKey = "${entry.url}#${episode.key}"
        )
        episodePicker = null
    }

    Box(modifier = Modifier.fillMaxSize()) {
        val d = detail
        if (d == null && error == null) {
            DetailSkeleton(onBack = onBack)
        } else if (d == null) {
            Column(
                modifier = Modifier.fillMaxSize(),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center
            ) {
                Text("Couldn't load this title", style = MaterialTheme.typography.headlineMedium)
                Spacer(Modifier.height(8.dp))
                Text(error ?: "Unknown error", color = TextMuted, fontSize = 14.sp)
                Spacer(Modifier.height(16.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Button(
                        onClick = { reload++ },
                        colors = ButtonDefaults.buttonColors(containerColor = Accent)
                    ) { Text("Retry") }
                    Button(
                        onClick = onBack,
                        colors = ButtonDefaults.buttonColors(containerColor = SurfaceHigh)
                    ) { Text("Back") }
                }
            }
        } else {
            val playFocus = remember { FocusRequester() }
            var initialFocusRequested by remember(entry.url) { mutableStateOf(false) }
            val availableSeasons = remember(mergedServers) {
                mergedServers.mapNotNull { it.season }.distinct().sorted()
            }
            val candidatesHiRes = remember(mergedServers, selectedSeason) {
                Repo.filter4kAnd1080p(mergedServers).filter { srv ->
                    selectedSeason == null || srv.season == null || srv.season == selectedSeason
                }
            }
            val verifiedServers = remember(candidatesHiRes, liveMap) {
                candidatesHiRes
                    .filter { liveMap.containsKey(it.url) }
                    .sortedByDescending { s ->
                        val live = liveMap[s.url]
                        Repo.scoreFor4kThen1080p(s) +
                            (if (live?.seekable == true) 40 else 0) +
                            (if ((live?.latencyMs ?: 0L) > 0L) (60 - ((live?.latencyMs ?: 0L) / 50L).toInt()).coerceIn(-40, 60) else 0)
                    }
            }
            // ONLY show verified LIVE 1080p links that actually return real playable video bytes.
            // Because a link is only added AFTER passing live probe, it NEVER disappears and NEVER
            // throws "No direct stream found" on tap — and both ExoPlayer & VLC launch in 0ms!
            val displayServers = verifiedServers
            val bestServer = remember(verifiedServers, liveMap) {
                Repo.pickBestServer(verifiedServers, liveMap)
            }
            val parsedList = remember(displayServers) { displayServers.map { it to parseServerMeta(it.name) } }
            val visibleServers = parsedList
            val savedProgress = remember(entry.url) { ProgressStore.get(context, entry.url) }

            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(bottom = 44.dp)
            ) {
                item(key = "header") {
                    DetailHeader(
                        entry = entry,
                        detail = d,
                        liveCount = verifiedServers.size,
                        checkingLive = checkingLive,
                        onBack = onBack
                    )
                }

                if (availableSeasons.size > 1) {
                    item(key = "seasons") {
                        LazyRow(
                            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 4.dp),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            items(availableSeasons.size) { i ->
                                val s = availableSeasons[i]
                                CategoryChip(
                                    text = "Season $s",
                                    selected = selectedSeason == s,
                                    onClick = {
                                        if (selectedSeason != s) {
                                            selectedSeason = s
                                            selectedFilter = "All"
                                        }
                                    }
                                )
                            }
                        }
                    }
                }

                if (bestServer != null) {
                    val bestMeta = parseServerMeta(bestServer.name)
                    item(key = "play") {
                        var playFocused by remember { mutableStateOf(false) }
                        Column(
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(10.dp)
                            ) {
                                Button(
                                    onClick = { playServer(bestServer, allowFallback = true) },
                                    colors = ButtonDefaults.buttonColors(
                                        containerColor = if (playFocused) FocusRing else Accent,
                                        contentColor = if (playFocused) Bg else Color.White
                                    ),
                                    shape = RoundedCornerShape(10.dp),
                                    contentPadding = PaddingValues(horizontal = 20.dp, vertical = 12.dp),
                                    modifier = Modifier
                                        .focusRequester(playFocus)
                                        .onFocusChanged { playFocused = it.isFocused }
                                ) {
                                    Icon(Icons.Rounded.PlayArrow, contentDescription = null)
                                    Spacer(Modifier.width(6.dp))
                                    Text(
                                        text = if (savedProgress != null && savedProgress.positionMs >= 15_000L) "Resume Best" else "Play Best",
                                        fontSize = 15.sp,
                                        fontWeight = FontWeight.Bold
                                    )
                                }
                                OutlinedButton(
                                    onClick = { playServer(bestServer, allowFallback = true, useVlc = true) },
                                    shape = RoundedCornerShape(10.dp),
                                    contentPadding = PaddingValues(horizontal = 14.dp, vertical = 12.dp)
                                ) {
                                    Text(
                                        text = "Play in VLC",
                                        color = Color(0xFFFFA726),
                                        fontSize = 13.5.sp,
                                        fontWeight = FontWeight.Bold
                                    )
                                }
                            }
                            Column {
                                Text(
                                    text = buildString {
                                        append("Smart pick")
                                        bestMeta.quality?.let { append(" · $it") }
                                        bestMeta.sizeLabel?.let { append(" · $it") }
                                    },
                                    color = TextPrimary,
                                    fontSize = 13.sp,
                                    fontWeight = FontWeight.SemiBold
                                )
                                Text(
                                    text = "${serverProviderName(bestServer)} · ${cleanStreamLabel(bestServer.name, 0)}",
                                    color = TextMuted,
                                    fontSize = 12.sp,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        }
                    }

                    item(key = "servers_title") {
                        Row(
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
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
                                text = if (checkingLive || searchingOtherSites) "1080p Links" else "Verified 1080p Links",
                                style = MaterialTheme.typography.titleLarge
                            )
                            Spacer(Modifier.width(10.dp))
                            if (checkingLive) {
                                CircularProgressIndicator(
                                    color = Accent,
                                    strokeWidth = 2.dp,
                                    modifier = Modifier.size(14.dp)
                                )
                                Spacer(Modifier.width(6.dp))
                                Text(
                                    text = if (searchingOtherSites) {
                                        "Checking sources… $checkedCount/$totalToCheck · ${verifiedServers.size} live"
                                    } else {
                                        "Checking $checkedCount/$totalToCheck · ${verifiedServers.size} live"
                                    },
                                    color = Accent,
                                    fontSize = 12.5.sp
                                )
                            } else {
                                Text(
                                    text = "${verifiedServers.size} verified live",
                                    color = FastGreen,
                                    fontSize = 12.5.sp
                                )
                            }
                        }
                    }

                    itemsIndexed(visibleServers, key = { _, pair -> pair.first.url }) { index, (server, meta) ->
                        ServerRow(
                            index = index,
                            server = server,
                            meta = meta,
                            liveCandidate = liveMap[server.url],
                            isChecking = false,
                            isUnverified = false,
                            isRecommended = server.url == bestServer.url,
                            onClick = { playServer(server) },
                            onPlayVlc = { playServer(server, useVlc = true) }
                        )
                    }

                    if (!actionError.isNullOrBlank()) {
                        item(key = "action_error") {
                            Column(
                                modifier = Modifier
                                    .padding(horizontal = 40.dp, vertical = 10.dp)
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(10.dp))
                                    .background(WarnAmber.copy(alpha = 0.14f))
                                    .border(1.dp, WarnAmber.copy(alpha = 0.45f), RoundedCornerShape(10.dp))
                                    .padding(14.dp)
                            ) {
                                Text(
                                    text = actionError.orEmpty(),
                                    color = WarnAmber,
                                    fontSize = 13.5.sp,
                                    lineHeight = 19.sp
                                )
                                Spacer(Modifier.height(10.dp))
                                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                    val altServer = verifiedServers.firstOrNull { it.url != fallbackWebTarget?.second }
                                    if (altServer != null) {
                                        Button(
                                            onClick = { playServer(altServer) },
                                            colors = ButtonDefaults.buttonColors(containerColor = Accent)
                                        ) {
                                            Text("Try next quality")
                                        }
                                    }
                                    fallbackWebTarget?.let { (fbUrl, fbRef) ->
                                        OutlinedButton(
                                            onClick = {
                                                val title = detail?.title?.ifBlank { entry.title } ?: entry.title
                                                openWebPlayer(context, fbUrl, fbRef, title, entry.url)
                                            }
                                        ) {
                                            Text("Open link page")
                                        }
                                    }
                                }
                            }
                        }
                    }
                } else {
                    item(key = "no_servers") {
                        Column(
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 18.dp),
                            verticalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            if (checkingLive || searchingOtherSites) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                                ) {
                                    CircularProgressIndicator(color = Accent, strokeWidth = 2.5.dp, modifier = Modifier.size(18.dp))
                                    Text(
                                        text = if (searchingOtherSites && totalToCheck == 0) {
                                            "Searching 1080p servers…"
                                        } else {
                                            "Checking real playback… ($checkedCount/$totalToCheck)"
                                        },
                                        color = TextPrimary,
                                        fontSize = 14.sp
                                    )
                                }
                            } else {
                                Text(
                                    text = "कोई वर्किंग 1080p लिंक नहीं मिला। थोड़ी देर बाद फिर ट्राई करें।",
                                    color = WarnAmber,
                                    fontSize = 14.sp
                                )
                            }
                        }
                    }
                }
            }

            LaunchedEffect(entry.url) {
                if (!initialFocusRequested && d.servers.isNotEmpty()) {
                    initialFocusRequested = true
                    runCatching { playFocus.requestFocus() }
                }
            }
        }

        if (resolving != null) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(Color(0xE00A0C12)),
                contentAlignment = Alignment.Center
            ) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    CircularProgressIndicator(color = Accent, strokeWidth = 3.dp)
                    Spacer(Modifier.height(16.dp))
                    Text(
                        text = resolveStatus,
                        style = MaterialTheme.typography.titleMedium
                    )
                    Spacer(Modifier.height(4.dp))
                    Text(
                        text = resolving.orEmpty(),
                        color = TextMuted,
                        fontSize = 13.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(horizontal = 40.dp)
                    )
                    Spacer(Modifier.height(18.dp))
                    OutlinedButton(onClick = { cancelResolve() }) {
                        Icon(Icons.Rounded.Close, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("Cancel")
                    }
                }
            }
        }

        episodePicker?.let { picker ->
            EpisodePickerOverlay(
                picker = picker,
                onSelect = { ep -> playEpisode(picker, ep, useVlc = false) },
                onSelectVlc = { ep -> playEpisode(picker, ep, useVlc = true) },
                onDismiss = { episodePicker = null }
            )
        }
    }
}

private data class EpisodeItem(
    val key: String,
    val label: String,
    val season: Int?,
    val episode: Int?,
    val streams: List<StreamCandidate>
)

private data class EpisodePickerState(
    val title: String,
    val provider: String,
    val quality: String?,
    val referer: String,
    val episodes: List<EpisodeItem>
)

private data class EpisodeMark(val season: Int?, val episode: Int?)

private val EP_SXXEYY_RX = Regex("""\bS(\d{1,2})[\s._-]?E(\d{1,3})\b""", RegexOption.IGNORE_CASE)
private val EP_WORD_RX = Regex(
    """\b(?:season[\s._-]?(\d{1,2})[\s._-]?)?(?:episode|ep)[\s._-]?(\d{1,3})\b""",
    RegexOption.IGNORE_CASE
)
private val EP_SHORT_RX = Regex("""\bE(\d{2,3})\b""", RegexOption.IGNORE_CASE)

private fun episodeMark(raw: String): EpisodeMark? {
    EP_SXXEYY_RX.find(raw)?.let { m ->
        return EpisodeMark(m.groupValues[1].toIntOrNull(), m.groupValues[2].toIntOrNull())
    }
    EP_WORD_RX.find(raw)?.let { m ->
        return EpisodeMark(m.groupValues[1].toIntOrNull(), m.groupValues[2].toIntOrNull())
    }
    EP_SHORT_RX.find(raw)?.let { m ->
        return EpisodeMark(null, m.groupValues[1].toIntOrNull())
    }
    return null
}

/** Groups verified episode files by SxxEyy / Episode N; empty when a single stream has no episode siblings. */
private fun buildEpisodeList(ranked: List<StreamCandidate>): List<EpisodeItem> {
    val playable = ranked.filter { it.isVerifiedVideo && !it.isHtml }
    if (playable.size < 2) return emptyList()
    val grouped = LinkedHashMap<String, MutableList<StreamCandidate>>()
    val marks = HashMap<String, EpisodeMark>()
    for (c in playable) {
        val raw = c.fileName?.takeIf { it.isNotBlank() } ?: c.url
        val mark = episodeMark(raw) ?: continue
        val ep = mark.episode ?: continue
        val key = if (mark.season != null) "s${mark.season}e$ep" else "e$ep"
        grouped.getOrPut(key) { ArrayList() }.add(c)
        marks[key] = mark
    }
    if (grouped.size < 2) return emptyList()
    return grouped.entries
        .sortedWith(
            compareBy(
                { marks[it.key]?.season ?: Int.MAX_VALUE },
                { marks[it.key]?.episode ?: Int.MAX_VALUE }
            )
        )
        .map { (key, streams) ->
            val mark = marks[key]
            val label = when {
                mark?.season != null -> String.format(
                    java.util.Locale.US,
                    "S%02dE%02d",
                    mark.season,
                    mark.episode ?: 0
                )
                else -> "Episode ${mark?.episode ?: 0}"
            }
            EpisodeItem(
                key = key,
                label = label,
                season = mark?.season,
                episode = mark?.episode,
                streams = streams
            )
        }
}

private fun streamQualityLabel(c: StreamCandidate): String = buildList {
    if (c.isHls) add("HLS")
    val sz = formatBytes(c.contentLengthBytes)
    if (sz.isNotBlank()) add(sz)
    if (c.latencyMs > 0L) add("${c.latencyMs} ms")
}.joinToString(" · ")

@Composable
private fun EpisodePickerOverlay(
    picker: EpisodePickerState,
    onSelect: (EpisodeItem) -> Unit,
    onSelectVlc: (EpisodeItem) -> Unit,
    onDismiss: () -> Unit
) {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color(0xE60A0C12)),
        contentAlignment = Alignment.Center
    ) {
        Column(
            modifier = Modifier
                .padding(horizontal = 16.dp, vertical = 24.dp)
                .fillMaxWidth(0.95f)
                .clip(RoundedCornerShape(16.dp))
                .background(Surface)
                .border(1.dp, Stroke, RoundedCornerShape(16.dp))
                .padding(18.dp)
        ) {
            Text("Select Episode", style = MaterialTheme.typography.headlineSmall)
            Spacer(Modifier.height(4.dp))
            Text(
                text = buildString {
                    append(picker.title)
                    append(" · ")
                    append(picker.provider)
                    picker.quality?.let { append(" · $it") }
                    append(" · ${picker.episodes.size} episodes")
                },
                color = TextMuted,
                fontSize = 13.sp,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )
            Spacer(Modifier.height(14.dp))
            LazyColumn(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 420.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                itemsIndexed(picker.episodes, key = { _, ep -> ep.key }) { idx, ep ->
                    EpisodeRow(
                        index = idx,
                        episode = ep,
                        onClick = { onSelect(ep) },
                        onPlayVlc = { onSelectVlc(ep) }
                    )
                }
            }
            Spacer(Modifier.height(14.dp))
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                OutlinedButton(onClick = onDismiss) { Text("Cancel") }
            }
        }
    }
}

@Composable
private fun EpisodeRow(
    index: Int,
    episode: EpisodeItem,
    onClick: () -> Unit,
    onPlayVlc: () -> Unit
) {
    var focused by remember { mutableStateOf(false) }
    val border by animateColorAsState(if (focused) FocusRing else Stroke, tween(100), label = "epBorder")
    val bg by animateColorAsState(
        if (focused) SurfaceHigh else SurfaceHigh.copy(alpha = 0.5f),
        tween(100),
        label = "epBg"
    )
    val best = episode.streams.firstOrNull()
    val sizeLabel = formatBytes(best?.contentLengthBytes ?: -1L)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .onFocusChanged { focused = it.isFocused }
            .clip(RoundedCornerShape(10.dp))
            .background(bg)
            .border(if (focused) 2.dp else 1.dp, border, RoundedCornerShape(10.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            modifier = Modifier
                .size(30.dp)
                .clip(RoundedCornerShape(8.dp))
                .background(if (focused) Accent else SurfaceHigh),
            contentAlignment = Alignment.Center
        ) {
            Text(
                text = "${index + 1}",
                color = Color.White,
                fontSize = 12.5.sp,
                fontWeight = FontWeight.Bold
            )
        }
        Spacer(Modifier.width(14.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = episode.label,
                color = TextPrimary,
                fontSize = 15.sp,
                fontWeight = FontWeight.SemiBold
            )
            val sub = buildList {
                if (sizeLabel.isNotBlank()) add(sizeLabel)
                val host = best?.host.orEmpty()
                if (host.isNotBlank()) add(host)
                if (episode.streams.size > 1) add("${episode.streams.size} mirrors")
            }.joinToString(" · ")
            if (sub.isNotBlank()) {
                Text(
                    text = sub,
                    color = TextMuted,
                    fontSize = 12.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
        Spacer(Modifier.width(8.dp))
        Box(
            modifier = Modifier
                .clip(RoundedCornerShape(8.dp))
                .background(Color(0x28FFA726))
                .border(1.dp, Color(0x88FFA726), RoundedCornerShape(8.dp))
                .clickable(onClick = onPlayVlc)
                .padding(horizontal = 9.dp, vertical = 6.dp)
        ) {
            Text(
                text = "VLC",
                color = Color(0xFFFFB74D),
                fontSize = 11.sp,
                fontWeight = FontWeight.ExtraBold
            )
        }
        Spacer(Modifier.width(8.dp))
        Icon(
            imageVector = Icons.Rounded.PlayArrow,
            contentDescription = "Play",
            tint = if (focused) Accent else TextMuted,
            modifier = Modifier.size(22.dp)
        )
    }
}

@Composable
private fun DetailHeader(
    entry: MediaEntry,
    detail: DetailInfo,
    liveCount: Int,
    checkingLive: Boolean,
    onBack: () -> Unit
) {
    val poster = detail.poster?.takeIf { it.isNotBlank() } ?: entry.poster
    val backdropModel = rememberSizedImage(poster, 960, 540, highQuality = false)
    val posterModel = rememberSizedImage(poster, 360, 540, highQuality = true)

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(330.dp)
    ) {
        if (backdropModel != null) {
            AsyncImage(
                model = backdropModel,
                contentDescription = null,
                contentScale = ContentScale.Crop,
                alpha = 0.45f,
                modifier = Modifier.fillMaxSize()
            )
        }
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(
                    Brush.verticalGradient(
                        0f to Color(0x660A0C12),
                        0.5f to Color(0xB80A0C12),
                        1f to Bg
                    )
                )
        )
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(
                    Brush.horizontalGradient(
                        0f to Color(0xD90A0C12),
                        0.6f to Color(0x550A0C12),
                        1f to Color.Transparent
                    )
                )
        )

        NavIcon(
            onClick = onBack,
            icon = Icons.AutoMirrored.Rounded.ArrowBack,
            description = "Back",
            modifier = Modifier
                .align(Alignment.TopStart)
                .padding(start = 16.dp, top = 16.dp)
        )

        Row(
            modifier = Modifier
                .align(Alignment.BottomStart)
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 10.dp),
            verticalAlignment = Alignment.Bottom
        ) {
            Box(
                modifier = Modifier
                    .size(96.dp, 144.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .background(SurfaceHigh)
                    .border(1.dp, Stroke, RoundedCornerShape(10.dp))
            ) {
                if (posterModel != null) {
                    AsyncImage(
                        model = posterModel,
                        contentDescription = detail.title.ifBlank { entry.title },
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize()
                    )
                }
            }
            Spacer(Modifier.width(14.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = detail.title.ifBlank { entry.title },
                    style = MaterialTheme.typography.titleLarge,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    lineHeight = 23.sp
                )
                Spacer(Modifier.height(6.dp))
                LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    val headerTag = entry.source?.takeIf {
                        it.startsWith("★") || HEADER_YEAR_RX.matches(it.trim())
                    }
                    if (!headerTag.isNullOrBlank()) {
                        item { PillBadge(headerTag, Accent.copy(alpha = 0.2f), Accent, Accent.copy(alpha = 0.4f)) }
                    }
                    if (!detail.year.isNullOrBlank()) item { PillBadge("${detail.year}") }
                    item {
                        PillBadge(
                            if (checkingLive) "checking… $liveCount" else "$liveCount live",
                            if (liveCount > 0) FastGreen.copy(alpha = 0.2f) else SurfaceHigh,
                            if (liveCount > 0) FastGreen else TextMuted,
                            if (liveCount > 0) FastGreen.copy(alpha = 0.4f) else Stroke
                        )
                    }
                }
                Spacer(Modifier.height(6.dp))
                Text(
                    text = detail.synopsis.ifBlank { "No synopsis available." },
                    color = TextMuted,
                    fontSize = 12.sp,
                    lineHeight = 16.sp,
                    maxLines = 3,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
    }
}

@Composable
private fun ServerRow(
    index: Int,
    server: ServerLink,
    meta: ServerMeta,
    liveCandidate: StreamCandidate?,
    isChecking: Boolean = false,
    isUnverified: Boolean = false,
    isRecommended: Boolean,
    onClick: () -> Unit,
    onPlayVlc: () -> Unit,
    modifier: Modifier = Modifier
) {
    var focused by remember { mutableStateOf(false) }
    val border by animateColorAsState(if (focused) FocusRing else Stroke, tween(100), label = "srvBorder")
    val bg by animateColorAsState(if (focused) SurfaceHigh else Surface, tween(100), label = "srvBg")
    val scale by animateFloatAsState(if (focused) 1.012f else 1f, tween(100), label = "srvScale")

    Row(
        modifier = modifier
            .padding(horizontal = 16.dp, vertical = 5.dp)
            .fillMaxWidth()
            .graphicsLayer {
                scaleX = scale
                scaleY = scale
            }
            .onFocusChanged { focused = it.isFocused }
            .clip(RoundedCornerShape(12.dp))
            .background(bg)
            .border(if (focused) 2.dp else 1.dp, border, RoundedCornerShape(12.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            modifier = Modifier
                .size(30.dp)
                .clip(RoundedCornerShape(8.dp))
                .background(if (focused) Accent else SurfaceHigh),
            contentAlignment = Alignment.Center
        ) {
            Text(
                text = "${index + 1}",
                color = Color.White,
                fontSize = 12.5.sp,
                fontWeight = FontWeight.Bold
            )
        }
        Spacer(Modifier.width(14.dp))
        val displayLabel = remember(server.name, index) {
            cleanStreamLabel(server.name, index)
        }
        val provider = remember(server.url, server.source) { serverProviderName(server) }
        val hostLabel = remember(server.url) { serverHostLabel(server.url) }
        Column(modifier = Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                PillBadge(
                    text = provider,
                    color = Accent.copy(alpha = 0.20f),
                    textColor = Accent,
                    borderColor = Accent.copy(alpha = 0.5f)
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    text = displayLabel,
                    color = TextPrimary,
                    fontSize = 14.5.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false)
                )
            }
            Spacer(Modifier.height(4.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                if (liveCandidate != null) {
                    val liveLabel = if (liveCandidate.latencyMs > 0L) "LIVE · ${liveCandidate.latencyMs}ms" else "LIVE"
                    PillBadge(liveLabel, FastGreen.copy(alpha = 0.22f), FastGreen, FastGreen.copy(alpha = 0.5f))
                } else if (isChecking) {
                    PillBadge("Checking…", WarnAmber.copy(alpha = 0.16f), WarnAmber, WarnAmber.copy(alpha = 0.35f))
                } else if (isUnverified) {
                    PillBadge("Tap to try", SurfaceHigh, TextMuted, Stroke)
                }
                if (isRecommended) {
                    PillBadge("BEST", Accent.copy(alpha = 0.22f), Accent, Accent.copy(alpha = 0.5f))
                }
                meta.quality?.let { q ->
                    PillBadge(q, Accent.copy(alpha = 0.18f), Accent, Accent.copy(alpha = 0.38f))
                }
                val probedSize = liveCandidate?.let { formatBytes(it.contentLengthBytes) }.orEmpty().ifBlank { meta.sizeLabel.orEmpty() }
                if (probedSize.isNotBlank()) {
                    PillBadge(
                        text = probedSize,
                        color = FastGreen.copy(alpha = 0.15f),
                        textColor = FastGreen,
                        borderColor = FastGreen.copy(alpha = 0.35f)
                    )
                }
                meta.tags.forEach { tag ->
                    PillBadge(tag)
                }
                if (hostLabel.isNotBlank() && !hostLabel.equals(provider, ignoreCase = true)) {
                    PillBadge("via $hostLabel")
                } else if (meta.quality == null && meta.sizeLabel == null) {
                    PillBadge(hostOf(server.url).ifBlank { "mirror" })
                }
            }
        }
        Spacer(Modifier.width(8.dp))
        Box(
            modifier = Modifier
                .clip(RoundedCornerShape(8.dp))
                .background(Color(0x28FFA726))
                .border(1.dp, Color(0x88FFA726), RoundedCornerShape(8.dp))
                .clickable(onClick = onPlayVlc)
                .padding(horizontal = 9.dp, vertical = 6.dp)
        ) {
            Text(
                text = "VLC",
                color = Color(0xFFFFB74D),
                fontSize = 11.sp,
                fontWeight = FontWeight.ExtraBold
            )
        }
        Spacer(Modifier.width(8.dp))
        Icon(
            imageVector = Icons.Rounded.PlayArrow,
            contentDescription = "Play",
            tint = if (focused) Accent else TextMuted,
            modifier = Modifier.size(22.dp)
        )
    }
}

/** Site name the row was scraped from (ExtraMovies, 4KHDHub, ...) with a host fallback for untagged rows. */
private fun serverProviderName(server: ServerLink): String {
    val site = server.source?.trim().orEmpty()
    if (site.isNotBlank()) return site
    if (server.url.startsWith("nmplay://")) return "NetMirror"
    return hostOf(server.url).ifBlank { "Mirror" }
}

/** Host of the mirror page the row points at (mobilejsr.me, mdrive.sbs, ...), blank when none. */
private fun serverHostLabel(url: String): String {
    if (url.startsWith("nmplay://")) return ""
    return hostOf(url)
}

private val HEADER_YEAR_RX = Regex("""^(19|20)\d{2}$""")
private val PROVIDER_NOISE_RX = Regex(
    """(?:\s*[—–-]\s*Download\s+\S+|\b(?:movies4u|4khdhub|hdhub4u|moviesdrive|vegamovies|extramovies|katmoviehd|katmovie|kmhd|hubcloud|hubdrive|gdflix|v-?cloud|filepress|pixeldrain|nexdrive|fast-?dl)\b)""",
    RegexOption.IGNORE_CASE
)

private fun cleanStreamLabel(raw: String, index: Int): String {
    val cleaned = PROVIDER_NOISE_RX.replace(raw, "")
        .replace(Regex("""\s*[—–-]\s*$"""), "")
        .replace(Regex("""\s{2,}"""), " ")
        .trim()
    return cleaned.ifBlank { "Stream ${index + 1}" }
}

@Composable
private fun DetailSkeleton(onBack: () -> Unit) {
    val alpha = rememberShimmerAlpha()
    Box(modifier = Modifier.fillMaxSize()) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(330.dp)
                .background(Surface.copy(alpha = alpha))
        )
        NavIcon(
            onClick = onBack,
            icon = Icons.AutoMirrored.Rounded.ArrowBack,
            description = "Back",
            modifier = Modifier
                .align(Alignment.TopStart)
                .padding(start = 32.dp, top = 20.dp)
        )
        Row(
            modifier = Modifier
                .align(Alignment.BottomStart)
                .fillMaxWidth()
                .padding(horizontal = 40.dp, vertical = 10.dp),
            verticalAlignment = Alignment.Bottom
        ) {
            Box(
                modifier = Modifier
                    .size(136.dp, 202.dp)
                    .clip(RoundedCornerShape(12.dp))
                    .background(SurfaceHigh.copy(alpha = alpha))
            )
            Spacer(Modifier.width(24.dp))
            Column(modifier = Modifier.weight(1f)) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth(0.65f)
                        .height(26.dp)
                        .clip(RoundedCornerShape(8.dp))
                        .background(SurfaceHigh.copy(alpha = alpha))
                )
                Spacer(Modifier.height(10.dp))
                Box(
                    modifier = Modifier
                        .fillMaxWidth(0.85f)
                        .height(14.dp)
                        .clip(RoundedCornerShape(6.dp))
                        .background(SurfaceHigh.copy(alpha = alpha))
                )
            }
        }
    }
}

fun openInVlc(
    context: Context,
    url: String,
    title: String = "",
    referer: String = ""
) {
    val uri = android.net.Uri.parse(url)
    val vlcIntent = Intent(Intent.ACTION_VIEW).apply {
        setDataAndType(uri, "video/*")
        setPackage("org.videolan.vlc")
        if (title.isNotBlank()) putExtra("title", title)
        putExtra("from_start", false)
        if (referer.isNotBlank()) {
            putExtra("http_referrer", referer)
            putExtra("headers", arrayOf("Referer", referer))
        }
        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }
    try {
        context.startActivity(vlcIntent)
    } catch (_: android.content.ActivityNotFoundException) {
        val fallback = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "video/*")
            if (title.isNotBlank()) putExtra(Intent.EXTRA_TITLE, title)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        try {
            context.startActivity(Intent.createChooser(fallback, "Open with external player"))
        } catch (_: Exception) {
            android.widget.Toast.makeText(
                context,
                "VLC install nahi hai — Play Store se VLC install karo",
                android.widget.Toast.LENGTH_LONG
            ).show()
        }
    }
}

fun openPlayer(
    context: Context,
    streams: List<String>,
    labels: List<String> = emptyList(),
    referers: List<String> = emptyList(),
    mimes: List<String> = emptyList(),
    sizes: List<Long> = emptyList(),
    seekables: List<Boolean> = emptyList(),
    fallbackFrame: String = "",
    referer: String,
    title: String = "",
    progressKey: String = ""
) {
    Repo.playbackActive = true
    context.startActivity(
        Intent(context, PlayerActivity::class.java).apply {
            putStringArrayListExtra("streams", ArrayList(streams))
            putStringArrayListExtra("streamLabels", ArrayList(labels))
            putStringArrayListExtra("streamReferers", ArrayList(referers))
            putStringArrayListExtra("streamMimes", ArrayList(mimes))
            putExtra("streamSizes", sizes.toLongArray())
            putExtra("streamSeekables", seekables.toBooleanArray())
            putExtra("fallbackFrame", fallbackFrame)
            putExtra("referer", referer)
            putExtra("userAgent", Repo.cfg.userAgent)
            putExtra("title", title)
            putExtra("progressKey", progressKey)
        }
    )
}

fun openWebPlayer(
    context: Context,
    url: String,
    referer: String,
    title: String = "",
    progressKey: String = ""
) {
    Repo.playbackActive = true
    context.startActivity(
        Intent(context, WebPlayerActivity::class.java).apply {
            putExtra("url", url)
            putExtra("referer", referer)
            putExtra("userAgent", Repo.cfg.userAgent)
            putExtra("title", title)
            putExtra("progressKey", progressKey)
        }
    )
}
