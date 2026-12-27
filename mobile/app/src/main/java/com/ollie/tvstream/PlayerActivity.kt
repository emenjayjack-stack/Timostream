package com.ollie.tvstream

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.net.TrafficStats
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.util.Log
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import android.view.animation.AccelerateInterpolator
import android.view.animation.DecelerateInterpolator
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.SeekParameters
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.upstream.DefaultAllocator
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy
import androidx.media3.extractor.DefaultExtractorsFactory
import androidx.media3.extractor.ExtractorsFactory
import androidx.media3.extractor.mkv.MatroskaExtractor
import androidx.media3.ui.PlayerView
import coil.Coil
import java.util.Locale

@UnstableApi
class PlayerActivity : AppCompatActivity() {

    private var player: ExoPlayer? = null
    private lateinit var playerView: PlayerView
    private lateinit var seekBadge: TextView
    private lateinit var status: TextView

    private val streams = ArrayList<String>()
    private val streamLabels = ArrayList<String>()
    private val streamReferers = ArrayList<String>()
    private val streamMimes = ArrayList<String>()
    private var streamSizes = LongArray(0)
    private var streamSeekables = BooleanArray(0)
    // Default 1x direct HTTP/2 avoids Cloudflare R2 HTTP 429 rate limits; user can toggle Turbo 2x on HUD.
    private var turboEnabled = false
    private var proxy: ParallelStreamProxy? = null
    private var usingProxyForCurrent = false
    private var index = 0
    private var referer: String = ""
    private var fallbackFrame: String = ""
    private var userAgent: String = ""
    private var movieTitle: String = ""
    private var progressKey: String = ""
    private var pendingResumeMs: Long = 0L
    private var openedWebFallback = false
    private var subtitlesDisabled = false

    private val handler = Handler(Looper.getMainLooper())
    private var bufferingStartedAt = 0L
    private var lastReportedPos = 0L
    private var triedCount = 0
    private var retry429Count = 0
    private var lastRxBytes = -1L
    private var lastRxTimeMs = 0L
    private var lastProgressSaveMs = 0L
    private var currentSpeedText = ""
    private val showInterp = DecelerateInterpolator()
    private val hideInterp = AccelerateInterpolator()

    private val hideSeekBadge = Runnable {
        seekBadge.animate().cancel()
        seekBadge.animate()
            .alpha(0f)
            .scaleX(0.94f)
            .scaleY(0.94f)
            .setDuration(220L)
            .setInterpolator(hideInterp)
            .withEndAction {
                seekBadge.visibility = View.GONE
            }
            .start()
    }

    private val stallWatchdog = object : Runnable {
        override fun run() {
            val exo = player ?: return
            val nowMs = android.os.SystemClock.elapsedRealtime()
            val rxBytes = if (usingProxyForCurrent) -1L else TrafficStats.getUidRxBytes(Process.myUid())
            if (usingProxyForCurrent) {
                val p = proxy
                if (p != null && nowMs > lastRxTimeMs && lastRxTimeMs > 0L) {
                    val deltaSec = (nowMs - lastRxTimeMs) / 1000.0
                    val pulled = p.drainUpstreamBytes()
                    if (exo.playbackState == Player.STATE_BUFFERING) {
                        val mbps = (pulled / (1024.0 * 1024.0)) / deltaSec
                        currentSpeedText = String.format(Locale.US, "2x · %.1f MB/s", mbps)
                    }
                }
            } else if (rxBytes >= 0L && lastRxBytes >= 0L && nowMs > lastRxTimeMs) {
                if (exo.playbackState == Player.STATE_BUFFERING) {
                    val deltaBytes = (rxBytes - lastRxBytes).coerceAtLeast(0L)
                    val deltaSec = (nowMs - lastRxTimeMs) / 1000.0
                    val mbps = (deltaBytes / (1024.0 * 1024.0)) / deltaSec
                    currentSpeedText = String.format(Locale.US, "%.1f MB/s", mbps)
                }
            }
            lastRxBytes = rxBytes
            lastRxTimeMs = nowMs

            if (exo.playbackState == Player.STATE_BUFFERING) {
                if (bufferingStartedAt == 0L) bufferingStartedAt = nowMs
                val waitedSec = (nowMs - bufferingStartedAt) / 1000L
                val curPos = exo.currentPosition
                if (curPos != lastReportedPos) {
                    lastReportedPos = curPos
                    bufferingStartedAt = nowMs
                } else if (waitedSec >= STALL_TIMEOUT_SEC && streams.size > 1 && triedCount < streams.size) {
                    switchToNextMirror("Mirror slow — switching…")
                    return
                } else if (waitedSec >= 3L) {
                    val spd = if (currentSpeedText.isNotBlank()) " · $currentSpeedText" else ""
                    showStatus("Buffering… ${waitedSec}s$spd")
                }
            } else {
                bufferingStartedAt = 0L
            }

            // Throttle SharedPreferences writes to every 15s to prevent queued-work-looper OOM/stutter.
            if (exo.isPlaying && progressKey.isNotBlank() && nowMs - lastProgressSaveMs >= PROGRESS_SAVE_INTERVAL_MS) {
                lastProgressSaveMs = nowMs
                ProgressStore.save(this@PlayerActivity, progressKey, exo.currentPosition, exo.duration)
            }
            handler.postDelayed(this, 1500L)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Repo.init(this)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContentView(R.layout.activity_player)
        enterFullscreen()

        playerView = findViewById(R.id.player_view)
        seekBadge = findViewById(R.id.seek_badge)
        status = findViewById(R.id.player_status)

        intent.getStringArrayListExtra("streams")?.let { streams.addAll(it) }
        intent.getStringArrayListExtra("streamLabels")?.let { streamLabels.addAll(it) }
        intent.getStringArrayListExtra("streamReferers")?.let { streamReferers.addAll(it) }
        intent.getStringArrayListExtra("streamMimes")?.let { streamMimes.addAll(it) }
        intent.getLongArrayExtra("streamSizes")?.let { streamSizes = it }
        intent.getBooleanArrayExtra("streamSeekables")?.let { streamSeekables = it }
        referer = intent.getStringExtra("referer").orEmpty()
        fallbackFrame = intent.getStringExtra("fallbackFrame").orEmpty()
        userAgent = intent.getStringExtra("userAgent").orEmpty()
        movieTitle = intent.getStringExtra("title").orEmpty()
        progressKey = intent.getStringExtra("progressKey").orEmpty()
        if (userAgent.isBlank()) userAgent = Repo.cfg.userAgent

        if (streams.isEmpty()) {
            finish()
            return
        }

        if (progressKey.isNotBlank()) {
            val saved = ProgressStore.get(this, progressKey)
            if (saved != null && saved.positionMs >= 15_000L && saved.fraction < 0.96f) {
                pendingResumeMs = saved.positionMs
            }
        }

        // Top HUD overlay intentionally removed for a clean video surface.
        // Hook ExoPlayer's bottom Settings & Subtitle buttons directly, matching TattuRepo.
        bindBottomControllerButtons()
    }

    private fun bindBottomControllerButtons() {
        playerView.post {
            val settingsBtn = playerView.findViewById<View>(androidx.media3.ui.R.id.exo_settings)
            settingsBtn?.setOnClickListener {
                showUnifiedSettingsDialog()
            }
            val subsBtn = playerView.findViewById<View>(androidx.media3.ui.R.id.exo_subtitle)
            subsBtn?.setOnClickListener {
                showSubtitleDialog()
            }
        }
    }

    override fun onStart() {
        super.onStart()
        // Pause all background mirror probes while playing to protect RAM, bandwidth, and stability.
        Repo.playbackActive = true
        // Free Coil poster bitmaps before allocating ExoPlayer buffers on low-RAM Android TVs.
        runCatching { Coil.imageLoader(this).memoryCache?.clear() }
        if (turboEnabled && proxy == null) {
            proxy = ParallelStreamProxy(Repo.scraper.playerStreamClient).also { it.start() }
        }
        if (player == null) initPlayer()
    }

    override fun onStop() {
        super.onStop()
        Repo.playbackActive = false
        handler.removeCallbacks(stallWatchdog)
        handler.removeCallbacks(hideSeekBadge)
        seekBadge.animate().cancel()
        player?.let { exo ->
            if (progressKey.isNotBlank()) {
                ProgressStore.save(this, progressKey, exo.currentPosition, exo.duration)
            }
            exo.release()
        }
        player = null
        playerView.player = null
        proxy?.stop()
        proxy = null
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_DOWN) {
            val controllerOpen = playerView.isControllerFullyVisible
            when (event.keyCode) {
                KeyEvent.KEYCODE_MEDIA_REWIND -> {
                    seekBy(-SEEK_STEP_MS)
                    return true
                }
                KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> {
                    seekBy(SEEK_STEP_MS)
                    return true
                }
                KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> {
                    player?.let { it.playWhenReady = !it.playWhenReady }
                    return true
                }
                KeyEvent.KEYCODE_DPAD_LEFT -> {
                    if (!controllerOpen) {
                        seekBy(-SEEK_STEP_MS)
                        return true
                    }
                }
                KeyEvent.KEYCODE_DPAD_RIGHT -> {
                    if (!controllerOpen) {
                        seekBy(SEEK_STEP_MS)
                        return true
                    }
                }
                KeyEvent.KEYCODE_DPAD_UP,
                KeyEvent.KEYCODE_DPAD_DOWN -> {
                    if (!controllerOpen) {
                        playerView.showController()
                        return true
                    }
                }
                KeyEvent.KEYCODE_BACK -> {
                    if (controllerOpen) {
                        playerView.hideController()
                        return true
                    }
                }
                KeyEvent.KEYCODE_MENU,
                KeyEvent.KEYCODE_M -> {
                    showUnifiedSettingsDialog()
                    return true
                }
                KeyEvent.KEYCODE_A -> {
                    showAudioDialog()
                    return true
                }
                KeyEvent.KEYCODE_S -> {
                    toggleSubtitlesQuick()
                    return true
                }
                KeyEvent.KEYCODE_N -> {
                    if (streams.size > 1) {
                        switchToNextMirror("Switching mirror…")
                        return true
                    }
                }
            }
        }
        return super.dispatchKeyEvent(event)
    }

    private fun seekBy(deltaMs: Long) {
        val exo = player ?: return
        val dur = exo.duration
        val cur = exo.currentPosition.coerceAtLeast(0L)
        if (!exo.isCurrentMediaItemSeekable && dur <= 0L) {
            showSeekBadgeAnimated("Seek not indexed on this mirror")
            return
        }
        val rawTarget = cur + deltaMs
        val target = if (dur > 0L) rawTarget.coerceIn(0L, dur) else rawTarget.coerceAtLeast(0L)
        // Save target so a transient 429 retry never resets playback back to 0:00.
        pendingResumeMs = target
        exo.seekTo(target)
        val sign = if (deltaMs >= 0L) "+${deltaMs / 1000L}s" else "${deltaMs / 1000L}s"
        val curStr = formatTime(target)
        val total = if (dur > 0L) " / ${formatTime(dur)}" else ""
        showSeekBadgeAnimated("$sign  ·  $curStr$total")
    }

    private fun toggleSubtitlesQuick() {
        val exo = player ?: return
        subtitlesDisabled = !subtitlesDisabled
        exo.trackSelectionParameters = exo.trackSelectionParameters
            .buildUpon()
            .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, subtitlesDisabled)
            .build()
        showSeekBadgeAnimated(if (subtitlesDisabled) "Subtitles: OFF" else "Subtitles: ON")
    }

    private fun currentMirrorSummary(): String {
        val label = streamLabels.getOrNull(index)?.takeIf { it.isNotBlank() }
        val host = hostOf(streams[index]).ifBlank { "direct" }.substringBefore('.')
        return label?.substringBefore(" ·")?.takeIf { it.isNotBlank() } ?: "Mirror ${index + 1} ($host)"
    }

    private fun currentAudioSummary(): String {
        val exo = player ?: return "Auto (Hindi)"
        for (group in exo.currentTracks.groups) {
            if (group.type != C.TRACK_TYPE_AUDIO) continue
            for (i in 0 until group.length) {
                if (group.isTrackSelected(i)) {
                    val fmt = group.getTrackFormat(i)
                    return fmt.language?.let { Locale(it).displayLanguage }?.takeIf { it.isNotBlank() }
                        ?: fmt.label?.takeIf { it.isNotBlank() }
                        ?: "Default"
                }
            }
        }
        return "Auto (Hindi)"
    }

    private fun currentSubsSummary(): String {
        if (subtitlesDisabled) return "OFF"
        val exo = player ?: return "ON"
        for (group in exo.currentTracks.groups) {
            if (group.type != C.TRACK_TYPE_TEXT) continue
            for (i in 0 until group.length) {
                if (group.isTrackSelected(i)) {
                    val fmt = group.getTrackFormat(i)
                    return fmt.language?.let { Locale(it).displayLanguage }?.takeIf { it.isNotBlank() }
                        ?: fmt.label?.takeIf { it.isNotBlank() }
                        ?: "ON"
                }
            }
        }
        return "OFF"
    }

    /** Single unified Settings dialog launched from ExoPlayer's bottom Settings button. */
    private fun showUnifiedSettingsDialog() {
        val items = arrayOf(
            "Quality / Mirror: ${currentMirrorSummary()}",
            "Audio Language: ${currentAudioSummary()}",
            "Subtitles: ${currentSubsSummary()}",
            "Turbo Speed: ${if (turboEnabled) "2x ON" else "1x Normal"}"
        )
        AlertDialog.Builder(this)
            .setTitle(movieTitle.ifBlank { "Player Settings" })
            .setItems(items) { _, which ->
                when (which) {
                    0 -> showQualityDialog()
                    1 -> showAudioDialog()
                    2 -> showSubtitleDialog()
                    3 -> toggleTurboMode()
                }
            }
            .setNegativeButton("Close", null)
            .show()
    }

    private fun showQualityDialog() {
        val exo = player ?: return
        val labels = ArrayList<String>()
        val actions = ArrayList<() -> Unit>()
        var checked = 0

        for (i in streams.indices) {
            val host = hostOf(streams[i]).ifBlank { "direct" }.substringBefore('.')
            val custom = streamLabels.getOrNull(i)?.takeIf { it.isNotBlank() }
            val tag = if (custom != null) "$custom · $host" else "Mirror ${i + 1} · $host"
            val pos = labels.size
            labels.add(tag)
            if (i == index) checked = pos
            actions.add {
                val resumeAt = exo.currentPosition.takeIf { it > 2_000L } ?: pendingResumeMs
                if (resumeAt > 2_000L) pendingResumeMs = resumeAt
                index = i
                showSeekBadgeAnimated("Quality: ${tag.substringBefore(" ·")}")
                playIndex()
            }
        }

        val videoGroups = exo.currentTracks.groups.filter { it.type == C.TRACK_TYPE_VIDEO }
        for (group in videoGroups) {
            if (group.length <= 1) continue
            for (t in 0 until group.length) {
                val fmt = group.getTrackFormat(t)
                if (fmt.height <= 0) continue
                val pos = labels.size
                labels.add("${fmt.height}p (HLS)")
                if (group.isTrackSelected(t)) checked = pos
                actions.add {
                    exo.trackSelectionParameters = exo.trackSelectionParameters
                        .buildUpon()
                        .setOverrideForType(TrackSelectionOverride(group.mediaTrackGroup, t))
                        .build()
                    showSeekBadgeAnimated("Quality: ${fmt.height}p")
                }
            }
        }

        if (labels.isEmpty()) {
            Toast.makeText(this, "No alternate qualities available", Toast.LENGTH_SHORT).show()
            return
        }

        AlertDialog.Builder(this)
            .setTitle("Video Quality / Mirror")
            .setSingleChoiceItems(labels.toTypedArray(), checked) { dlg, which ->
                actions[which].invoke()
                dlg.dismiss()
            }
            .setNegativeButton("Back") { _, _ -> showUnifiedSettingsDialog() }
            .show()
    }

    private fun toggleTurboMode() {
        val exo = player ?: return
        turboEnabled = !turboEnabled
        if (turboEnabled && proxy == null) {
            proxy = ParallelStreamProxy(Repo.scraper.playerStreamClient).also { it.start() }
        } else if (!turboEnabled) {
            proxy?.stop()
            proxy = null
        }
        val resumeAt = exo.currentPosition.takeIf { it > 2_000L } ?: pendingResumeMs
        if (resumeAt > 2_000L) pendingResumeMs = resumeAt
        showSeekBadgeAnimated(if (turboEnabled) "Turbo 2x: ON" else "Turbo: 1x Normal")
        playIndex()
    }

    private fun showSubtitleDialog() {
        val exo = player ?: return
        val textGroups = exo.currentTracks.groups.filter { it.type == C.TRACK_TYPE_TEXT }
        val labels = ArrayList<String>()
        val actions = ArrayList<() -> Unit>()
        var checked = if (subtitlesDisabled) 0 else -1

        labels.add("Subtitles Off")
        actions.add {
            subtitlesDisabled = true
            exo.trackSelectionParameters = exo.trackSelectionParameters
                .buildUpon()
                .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
                .clearOverridesOfType(C.TRACK_TYPE_TEXT)
                .build()
            showSeekBadgeAnimated("Subtitles: OFF")
        }

        for (group in textGroups) {
            for (i in 0 until group.length) {
                val fmt = group.getTrackFormat(i)
                val lang = fmt.language?.let { Locale(it).displayLanguage }?.takeIf { it.isNotBlank() }
                    ?: "Track ${labels.size}"
                val lbl = fmt.label?.takeIf { it.isNotBlank() && it != lang }?.let { "$lang ($it)" } ?: lang
                val idx = labels.size
                labels.add(lbl)
                if (!subtitlesDisabled && group.isTrackSelected(i)) checked = idx
                actions.add {
                    subtitlesDisabled = false
                    exo.trackSelectionParameters = exo.trackSelectionParameters
                        .buildUpon()
                        .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
                        .setOverrideForType(TrackSelectionOverride(group.mediaTrackGroup, i))
                        .build()
                    showSeekBadgeAnimated("Subtitles: $lbl")
                }
            }
        }

        if (labels.size == 1) {
            toggleSubtitlesQuick()
            Toast.makeText(this, "No embedded subtitles in this stream", Toast.LENGTH_SHORT).show()
            return
        }

        AlertDialog.Builder(this)
            .setTitle("Subtitles")
            .setSingleChoiceItems(labels.toTypedArray(), checked) { dlg, which ->
                actions[which].invoke()
                dlg.dismiss()
            }
            .setNegativeButton("Back") { _, _ -> showUnifiedSettingsDialog() }
            .show()
    }

    private fun showAudioDialog() {
        val exo = player ?: return
        val audioGroups = exo.currentTracks.groups.filter { it.type == C.TRACK_TYPE_AUDIO }
        val labels = ArrayList<String>()
        val actions = ArrayList<() -> Unit>()
        var checked = -1

        for (group in audioGroups) {
            for (i in 0 until group.length) {
                val fmt = group.getTrackFormat(i)
                val lang = fmt.language?.let { Locale(it).displayLanguage }?.takeIf { it.isNotBlank() } ?: "Audio ${labels.size + 1}"
                val codec = fmt.sampleMimeType?.substringAfter('/')?.uppercase(Locale.US)?.let { " · $it" }.orEmpty()
                val ch = if (fmt.channelCount > 0) " · ${fmt.channelCount}ch" else ""
                val lbl = fmt.label?.takeIf { it.isNotBlank() && it != lang }?.let { "$lang ($it)$codec$ch" } ?: "$lang$codec$ch"
                val idx = labels.size
                labels.add(lbl)
                if (group.isTrackSelected(i)) checked = idx
                actions.add {
                    exo.trackSelectionParameters = exo.trackSelectionParameters
                        .buildUpon()
                        .setOverrideForType(TrackSelectionOverride(group.mediaTrackGroup, i))
                        .build()
                    showSeekBadgeAnimated("Audio: $lang")
                }
            }
        }

        if (labels.isEmpty()) {
            Toast.makeText(this, "No extra audio tracks available", Toast.LENGTH_SHORT).show()
            return
        }

        AlertDialog.Builder(this)
            .setTitle("Audio Language")
            .setSingleChoiceItems(labels.toTypedArray(), checked) { dlg, which ->
                actions[which].invoke()
                dlg.dismiss()
            }
            .setNegativeButton("Back") { _, _ -> showUnifiedSettingsDialog() }
            .show()
    }

    private fun enterFullscreen() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowInsetsControllerCompat(window, window.decorView).apply {
            hide(WindowInsetsCompat.Type.systemBars())
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
    }

    private fun initPlayer() {
        // CloudStream-style heap-aware LoadControl: strictly cap buffer bytes so 4K HDR Remuxes
        // never exceed Android TV's Java heap limit (fixes MiTV OutOfMemoryError at 192 MB).
        val am = getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        val isLowRam = am?.isLowRamDevice ?: false
        val heapMb = am?.largeMemoryClass ?: am?.memoryClass ?: 192
        val targetBufferMb = when {
            isLowRam || heapMb <= 256 -> 16
            heapMb <= 384 -> 24
            else -> 32
        }
        val backBufferMs = 0
        Log.d(TAG, "Player memory config: heapMb=$heapMb lowRam=$isLowRam targetBufferMb=$targetBufferMb backBufferMs=$backBufferMs")

        val allocator = DefaultAllocator(/* trimOnReset = */ true, C.DEFAULT_BUFFER_SEGMENT_SIZE)
        val loadControl = DefaultLoadControl.Builder()
            .setAllocator(allocator)
            .setBufferDurationsMs(
                /* minBufferMs = */ 10_000,
                /* maxBufferMs = */ 25_000,
                /* bufferForPlaybackMs = */ 1_500,
                /* bufferForPlaybackAfterRebufferMs = */ 3_500
            )
            .setTargetBufferBytes(targetBufferMb * 1024 * 1024)
            .setPrioritizeTimeOverSizeThresholds(false)
            .setBackBuffer(backBufferMs, false)
            .build()

        // Hardware-first for Android TV (4K HDR10 HEVC), with FFmpeg fallback for EAC3/AC3/DTS audio.
        val renderersFactory = DefaultRenderersFactory(this)
            .setExtensionRendererMode(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_ON)
            .setEnableDecoderFallback(true)

        val exo = ExoPlayer.Builder(this, renderersFactory)
            .setLoadControl(loadControl)
            .setSeekBackIncrementMs(SEEK_STEP_MS)
            .setSeekForwardIncrementMs(SEEK_STEP_MS)
            .build()

        // Instant keyframe-snapped D-pad seeking like CloudStream.
        exo.setSeekParameters(SeekParameters.CLOSEST_SYNC)

        // Prefer Hindi audio automatically from the first frame, then English fallback.
        exo.trackSelectionParameters = exo.trackSelectionParameters
            .buildUpon()
            .setPreferredAudioLanguages("hi", "hin", "en")
            .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, subtitlesDisabled)
            .build()

        player = exo
        playerView.player = exo

        exo.addListener(object : Player.Listener {
            override fun onPlaybackStateChanged(playbackState: Int) {
                when (playbackState) {
                    Player.STATE_BUFFERING -> {
                        if (bufferingStartedAt == 0L) {
                            bufferingStartedAt = android.os.SystemClock.elapsedRealtime()
                        }
                    }
                    Player.STATE_READY -> {
                        bufferingStartedAt = 0L
                        status.visibility = View.GONE
                    }
                    Player.STATE_ENDED -> {
                        if (progressKey.isNotBlank() && exo.duration > 0L) {
                            ProgressStore.save(this@PlayerActivity, progressKey, exo.duration, exo.duration)
                        }
                    }
                    else -> Unit
                }
            }

            override fun onPlayerError(error: PlaybackException) {
                Log.w(TAG, "Player error mirror=${index + 1}/${streams.size} turbo=$usingProxyForCurrent host=${hostOf(streams[index])} code=${error.errorCodeName}: ${error.message}")
                val isRateLimit = (error.cause as? HttpDataSource.InvalidResponseCodeException)?.responseCode in listOf(429, 503)
                if (isRateLimit && retry429Count < 2) {
                    retry429Count++
                    val resumeAt = exo.currentPosition.takeIf { it > 2_000L } ?: pendingResumeMs
                    if (resumeAt > 2_000L) pendingResumeMs = resumeAt
                    showStatus("Server busy (429) — retrying in ${retry429Count * 2}s…")
                    handler.postDelayed({ if (player != null) playIndex() }, retry429Count * 2000L)
                    return
                }
                retry429Count = 0
                val isNetworkOrSourceErr = error.errorCode in setOf(
                    PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
                    PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT,
                    PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS,
                    PlaybackException.ERROR_CODE_IO_UNSPECIFIED,
                    PlaybackException.ERROR_CODE_IO_INVALID_HTTP_CONTENT_TYPE,
                    PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED
                )
                if (usingProxyForCurrent && isNetworkOrSourceErr) {
                    // Seamless fallback to direct 1x HTTP only for network/proxy/rate-limit errors.
                    val resumeAt = exo.currentPosition.takeIf { it > 2_000L } ?: pendingResumeMs
                    if (resumeAt > 2_000L) pendingResumeMs = resumeAt
                    turboEnabled = false
                    proxy?.stop()
                    proxy = null
                    showStatus("Turbo fallback -> switching to 1x direct…")
                    playIndex()
                    return
                }
                if (error.errorCode == PlaybackException.ERROR_CODE_DECODING_FAILED && streams.size > 1 && triedCount < streams.size) {
                    switchToNextMirror("Decoder error — switching stream…")
                    return
                }
                if (streams.size > 1 && triedCount < streams.size) {
                    switchToNextMirror("Mirror failed (${error.errorCodeName}) — switching…")
                } else if (
                    !openedWebFallback &&
                    error.errorCode == PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED &&
                    fallbackFrame.isNotBlank()
                ) {
                    openedWebFallback = true
                    showStatus("Opening web player fallback…")
                    startActivity(
                        Intent(this@PlayerActivity, WebPlayerActivity::class.java).apply {
                            putExtra("url", fallbackFrame)
                            putExtra("referer", referer)
                            putExtra("userAgent", userAgent)
                        }
                    )
                    finish()
                } else {
                    showStatus("Playback failed (${error.errorCodeName})")
                }
            }
        })

        triedCount = 0
        playIndex()
        handler.postDelayed(stallWatchdog, 2000L)
    }

    private fun switchToNextMirror(reason: String) {
        val exo = player ?: return
        val resumeAt = exo.currentPosition.takeIf { it > 5_000L } ?: pendingResumeMs
        if (resumeAt > 5_000L) pendingResumeMs = resumeAt
        index = (index + 1) % streams.size
        showStatus(reason)
        playIndex()
    }

    private fun playIndex() {
        val exo = player ?: return
        triedCount++
        bufferingStartedAt = android.os.SystemClock.elapsedRealtime()
        lastReportedPos = 0L
        showStatus("Connecting to mirror ${index + 1}/${streams.size}…")
        val targetUrl = streams[index]
        val mime = streamMimes.getOrNull(index)?.takeIf { it.isNotBlank() }
        val perRef = streamReferers.getOrNull(index)?.takeIf { it.isNotBlank() } ?: referer
        val totalBytes = streamSizes.getOrNull(index) ?: -1L
        val isSeekable = streamSeekables.getOrNull(index) ?: false
        val isHls = mime?.contains("mpegurl", ignoreCase = true) == true ||
            targetUrl.substringBefore('?').endsWith(".m3u8", ignoreCase = true)

        // Use 4-connection localhost Range proxy for large seekable MKV/MP4 files (>= 20 MB).
        val localProxyUrl = if (turboEnabled && isSeekable && !isHls && totalBytes >= 20L * 1024 * 1024) {
            proxy?.register(targetUrl, perRef, userAgent, totalBytes, mime)
        } else null

        usingProxyForCurrent = localProxyUrl != null
        val playUrl = localProxyUrl ?: targetUrl
        val dataSourceFactory = OkHttpDataSource.Factory(Repo.scraper.playerStreamClient)
            .setUserAgent(userAgent)
            .setDefaultRequestProperties(
                buildMap {
                    if (!usingProxyForCurrent && perRef.isNotBlank()) put("Referer", perRef)
                    put("Accept-Encoding", "identity")
                }
            )
        val baseFactory = DefaultExtractorsFactory()
            .setConstantBitrateSeekingEnabled(true)
            .setConstantBitrateSeekingAlwaysEnabled(true)
        val extractorsFactory = object : ExtractorsFactory {
            override fun createExtractors() = baseFactory.createExtractors().map { ext ->
                if (ext is MatroskaExtractor && totalBytes > 0L) {
                    SeekableMatroskaExtractor(ext, totalBytes)
                } else {
                    ext
                }
            }.toTypedArray()

            override fun createExtractors(
                uri: android.net.Uri,
                responseHeaders: MutableMap<String, MutableList<String>>
            ) = baseFactory.createExtractors(uri, responseHeaders).map { ext ->
                if (ext is MatroskaExtractor && totalBytes > 0L) {
                    SeekableMatroskaExtractor(ext, totalBytes)
                } else {
                    ext
                }
            }.toTypedArray()
        }

        val retryPolicy = object : DefaultLoadErrorHandlingPolicy(4) {
            override fun getRetryDelayMsFor(loadErrorInfo: LoadErrorHandlingPolicy.LoadErrorInfo): Long {
                val ex = loadErrorInfo.exception
                if (ex is HttpDataSource.InvalidResponseCodeException && (ex.responseCode == 429 || ex.responseCode == 503)) {
                    return (loadErrorInfo.errorCount * 1500L).coerceAtMost(5000L)
                }
                return super.getRetryDelayMsFor(loadErrorInfo)
            }
        }

        val itemBuilder = MediaItem.Builder().setUri(playUrl)
        if (mime != null) itemBuilder.setMimeType(mime)
        Log.d(TAG, "playIndex ${index + 1}/${streams.size} host=${hostOf(targetUrl)} mime=$mime turbo=$usingProxyForCurrent size=${formatBytes(totalBytes)} resumeMs=$pendingResumeMs")
        val mediaSource = DefaultMediaSourceFactory(dataSourceFactory, extractorsFactory)
            .setLoadErrorHandlingPolicy(retryPolicy)
            .createMediaSource(itemBuilder.build())
        lastRxBytes = -1L
        lastRxTimeMs = android.os.SystemClock.elapsedRealtime()
        proxy?.drainUpstreamBytes()
        currentSpeedText = if (usingProxyForCurrent) "2x starting…" else ""
        val startAtMs = if (pendingResumeMs > 0L) pendingResumeMs else C.TIME_UNSET
        pendingResumeMs = 0L
        // Stop and clear any previous stream so its HTTP/1.1 socket closes immediately.
        runCatching { exo.stop() }
        runCatching { exo.clearMediaItems() }
        exo.setMediaSource(mediaSource, startAtMs)
        exo.prepare()
        exo.playWhenReady = true
    }

    private fun showSeekBadgeAnimated(text: String) {
        seekBadge.text = text
        seekBadge.animate().cancel()
        handler.removeCallbacks(hideSeekBadge)
        if (seekBadge.visibility != View.VISIBLE) {
            seekBadge.alpha = 0f
            seekBadge.scaleX = 0.9f
            seekBadge.scaleY = 0.9f
            seekBadge.visibility = View.VISIBLE
        }
        seekBadge.animate()
            .alpha(1f)
            .scaleX(1f)
            .scaleY(1f)
            .setDuration(140L)
            .setInterpolator(showInterp)
            .start()
        handler.postDelayed(hideSeekBadge, 1400L)
    }

    private fun showStatus(msg: String) {
        status.text = msg
        status.visibility = View.VISIBLE
    }

    private fun formatTime(ms: Long): String {
        val totalSec = (ms / 1000L).coerceAtLeast(0L)
        val h = totalSec / 3600L
        val m = (totalSec % 3600L) / 60L
        val s = totalSec % 60L
        return if (h > 0L) String.format(Locale.US, "%d:%02d:%02d", h, m, s)
        else String.format(Locale.US, "%02d:%02d", m, s)
    }

    companion object {
        private const val TAG = "TVStreamer"
        private const val STALL_TIMEOUT_SEC = 18L
        private const val SEEK_STEP_MS = 10_000L
        private const val PROGRESS_SAVE_INTERVAL_MS = 15_000L
    }
}
