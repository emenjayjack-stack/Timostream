(() => {
  const STORAGE_CATALOG = "timostream_web_catalog_v1";
  const STORAGE_PROGRESS = "timostream_web_progress_v1";
  const STORAGE_FILTER = "timostream_web_filter_v1";
  const STORAGE_QUALITY_MODE = "timostream_web_quality_mode_v1"; // "1080_only" | "max_1080" | "all"
  const STORAGE_PLAYER_MODE = "timostream_web_player_mode_v3";
  const STORAGE_AUTOPLAY = "timostream_web_autoplay_v2";
  const STORAGE_SOURCE = "timostream_web_source_v1";
  const STORAGE_ADMIN_KEY = "timostream_admin_key_v1";

  const LANGUAGE_FILTERS = [
    { id: "all", label: "All" },
    { id: "english_dual", label: "English / Dual" },
    { id: "dual", label: "Dual Audio" },
    { id: "hindi", label: "Hindi" }
  ];

  const SKIP_HOSTS = ["vgmlinks."];

  const IS_MOBILE_DEVICE = /android|iphone|ipad|ipod/i.test(navigator.userAgent || "");
  const IS_IOS_SAFARI = /iphone|ipad|ipod/i.test(navigator.userAgent || "") ||
    (navigator.platform === "MacIntel" && navigator.maxTouchPoints > 1);
  const SUPPORTS_HEVC_HVC1 = (() => {
    if (IS_IOS_SAFARI) return true;
    try {
      const v = document.createElement("video");
      return Boolean(v.canPlayType && (
        v.canPlayType('video/mp4; codecs="hvc1.1.6.L120.90"') ||
        v.canPlayType('video/mp4; codecs="hev1.1.6.L120.90"')
      ));
    } catch { return false; }
  })();

  const state = {
    apiReady: false,
    isAdmin: false,
    adminKey: localStorage.getItem(STORAGE_ADMIN_KEY) || "",
    vlcAvailable: false,
    showSourceBar: false,
    lanUrls: [],
    sites: [],
    sitePings: {},
    sitePingsAt: 0,
    sitePingsLoading: false,
    sitePingingIds: {},
    source: localStorage.getItem(STORAGE_SOURCE) || "discover",
    siteListIdx: 0,
    siteRowsData: null,
    discoverRows: [],
    searchGroups: [],
    searchTimer: null,
    loading: false,
    errorMsg: "",
    catalog: [],
    view: "home",
    search: "",
    langFilter: localStorage.getItem(STORAGE_FILTER) || "all",
    genreFilter: "All",
    qualityMode: localStorage.getItem(STORAGE_QUALITY_MODE) || "1080_only",
    defaultPlayer: localStorage.getItem(STORAGE_PLAYER_MODE) || (IS_MOBILE_DEVICE ? "vlc" : "browser"),
    autoPlayClick: localStorage.getItem(STORAGE_AUTOPLAY) === "1",
    playRequestId: 0,
    selectedItem: null,
    selectedStreamIdx: 0,
    activeStreams: [],
    all1080LoadedFor: "",
    all1080Loading: false,
    // Playback state (Direct CDN first on desktop/non-iOS with automatic proxy -> remux -> transcode fallback)
    playbackMode: IS_IOS_SAFARI ? "remux" : "direct", // "direct" | "proxy" | "remux" | "transcode"
    currentStreamObj: null,
    mediaDuration: 0,
    seekOffset: 0,
    audioIdx: 0,
    audioTracks: [],
    detailShowAllRaw: false,
    hls: null,
    hudTimer: null,
    badgeTimer: null,
    startTimer: null,
    startTimerT0: 0,
    heroTimer: null,
    handlingPop: false,
    pendingPopLayer: null,
    savedScrollY: 0,
    layerStack: [],
    seriesMeta: null,
    selectedSeason: 1,
    currentEpisode: null,
    nextEpTimer: null,
    nextEpCountdown: 0,
    nextEpTarget: null,
    nextEpPrewarmTimer: null,
    // Infinite-scroll best/hit movies & series wall
    catalogTab: "all", // "all" | "movie" | "series" | "south"
    hitWallType: "movie", // "movie" | "series"
    hitWallItems: [],
    hitWallPage: 0,
    hitWallHasMore: true,
    hitWallLoading: false,
    // Dedicated South Movies (1080p working links only) state
    southMoviesItems: [],
    southMoviesSources: [],
    southMoviesSub: "all", // "all" | "tamil" | "telugu"
    southMoviesLoading: false,
    southMoviesError: "",
    // Instant fuzzy autocomplete dropdown state
    suggestItems: [],
    suggestActiveIdx: -1,
    suggestTimer: null,
    suggestAbort: null
  };

  const $ = (id) => document.getElementById(id);

  function _snapshotBrowse() {
    return {
      view: state.view,
      source: state.source,
      catalogTab: state.catalogTab,
      siteListIdx: state.siteListIdx,
      search: state.search,
      scrollY: window.scrollY || 0
    };
  }

  function pushLayer(layerName) {
    if (state.handlingPop) return;
    const top = state.layerStack[state.layerStack.length - 1];
    if (top === layerName) return;
    if (state.layerStack.length === 0) {
      state.savedScrollY = window.scrollY || 0;
    }
    state.layerStack.push(layerName);
    try {
      history.pushState({ tsType: "layer", layer: layerName, depth: state.layerStack.length }, "");
    } catch {}
  }

  function popUiLayer(expectedLayer) {
    // If the user clicked a UI close/back button, unwind the matching history entry so mobile Back stays synced.
    if (state.handlingPop) return false;
    const top = state.layerStack[state.layerStack.length - 1];
    if (top === expectedLayer) {
      state.pendingPopLayer = expectedLayer;
      history.back();
      return true;
    }
    return false;
  }

  function pushBrowseState(replace = false) {
    if (state.handlingPop) return;
    const payload = { tsType: "browse", ..._snapshotBrowse() };
    try {
      if (replace) history.replaceState(payload, "");
      else history.pushState(payload, "");
    } catch {}
  }

  function absUrl(url) {
    if (!url) return "";
    if (url.startsWith("/")) return `${window.location.origin}${url}`;
    return url;
  }

  function isAndroidClient() {
    return /android/i.test(navigator.userAgent || "");
  }

  function vlcDeepLink(url) {
    const full = absUrl(url);
    if (isAndroidClient()) {
      const m = full.match(/^(https?):\/\/(.*)$/i);
      if (m) {
        return `intent://${m[2]}#Intent;package=org.videolan.vlc;type=video/*;scheme=${m[1].toLowerCase()};end`;
      }
    }
    return `vlc-x-callback://x-callback-url/stream?url=${encodeURIComponent(full)}`;
  }

  function is4kText(text) {
    return /\b(2160p|4k|uhd)\b/i.test(text || "");
  }

  function is1080Text(text) {
    return /\b1080p\b/i.test(text || "");
  }

  function is4kStream(stream) {
    return is4kText(`${stream.quality || ""} ${stream.label || ""} ${stream.name || ""} ${stream.fileName || ""} ${stream.url || ""}`);
  }

  function is1080Stream(stream) {
    return is1080Text(`${stream.quality || ""} ${stream.label || ""} ${stream.name || ""} ${stream.fileName || ""} ${stream.url || ""}`);
  }

  function isSkippedHost(url) {
    const low = (url || "").toLowerCase();
    return SKIP_HOSTS.some((h) => low.includes(h));
  }

  function qualityRank(stream) {
    const hay = `${stream.quality || ""} ${stream.label || ""} ${stream.name || ""} ${stream.fileName || ""} ${stream.url || ""}`;
    if (/\b1080p\b/i.test(hay)) return 4;
    if (/\b(2160p|4k|uhd)\b/i.test(hay)) return 3;
    if (/\b720p\b/i.test(hay)) return 2;
    if (/\b480p\b/i.test(hay)) return 1;
    return 0;
  }

  function getPlayableCatalogStreams(item) {
    const raw = (item.streams || []).filter((s) => s && s.url);
    let filtered = raw;
    if (state.qualityMode === "1080_only") {
      const only = raw.filter((s) => is1080Stream(s));
      filtered = only.length ? only : raw.filter((s) => !is4kStream(s));
    } else if (state.qualityMode === "max_1080") {
      filtered = raw.filter((s) => !is4kStream(s));
    }
    return [...filtered].sort((a, b) => qualityRank(b) - qualityRank(a));
  }

  function buildPlayableUrl(stream, mode, audioIdx = 0, startSec = 0) {
    if (!stream) return "";
    if (!stream.proxyUrl && !stream.streamUrl) {
      // Static catalog entry (already MP4/HLS)
      return stream.url;
    }
    const urlNoQ = (stream.url || "").split("?")[0].toLowerCase();
    const fnLow = (stream.fileName || "").toLowerCase();
    const ctLow = (stream.contentType || "").toLowerCase();
    const isHlsUrl = /\.m3u8(\?|$)/i.test(stream.url || "");
    const isMp4Friendly = ctLow.includes("mp4") ||
      (stream.type || "").toUpperCase() === "MP4" ||
      urlNoQ.endsWith(".mp4") ||
      fnLow.endsWith(".mp4");
    const isDirectBrowserFriendly = isHlsUrl || isMp4Friendly;
    if (mode === "direct") return stream.url;
    if (mode === "proxy") return absUrl(stream.proxyUrl || stream.url);
    if (mode === "remux" && isDirectBrowserFriendly && audioIdx === 0 && (startSec <= 0.5 || stream.seekable)) {
      return stream.url;
    }
    const params = new URLSearchParams({
      url: stream.url,
      referer: stream.referer || ""
    });
    if (audioIdx > 0) params.set("audio", String(audioIdx));
    if (startSec > 0.5) params.set("start", startSec.toFixed(2));
    if (mode === "transcode") params.set("mode", "transcode");
    else if (SUPPORTS_HEVC_HVC1) params.set("hevcCopy", "1");
    return `${window.location.origin}/api/stream?${params.toString()}`;
  }

  function buildExternalPlayerLinks(url) {
    const full = absUrl(url);
    const enc = encodeURIComponent(full);
    return [
      { label: "VLC", href: vlcDeepLink(full) },
      { label: "Infuse", href: `infuse://x-callback-url/play?url=${enc}` },
      { label: "Outplayer", href: `outplayer://${full}` }
    ];
  }

  function renderExternalButtons(container, url, proxyUrl) {
    container.innerHTML = "";
    const target = absUrl(url);
    for (const ext of buildExternalPlayerLinks(target)) {
      const a = document.createElement("a");
      a.className = "ext-link";
      a.href = ext.href;
      a.textContent = `Open in ${ext.label}`;
      container.appendChild(a);
    }
    if (proxyUrl) {
      const pv = document.createElement("a");
      pv.className = "ext-link proxy-btn";
      pv.href = vlcDeepLink(proxyUrl);
      pv.textContent = "VLC (Proxy)";
      container.appendChild(pv);
    }
    const copyBtn = document.createElement("button");
    copyBtn.type = "button";
    copyBtn.className = "ext-link";
    copyBtn.textContent = "Copy Link";
    copyBtn.onclick = async () => {
      try {
        await navigator.clipboard.writeText(target);
        showBadge("Link copied");
      } catch {
        prompt("Copy stream URL:", target);
      }
    };
    container.appendChild(copyBtn);
  }

  function loadProgress() {
    try {
      return JSON.parse(localStorage.getItem(STORAGE_PROGRESS) || "{}");
    } catch {
      return {};
    }
  }

  function saveProgress(id, currentTime, duration) {
    if (!id || !Number.isFinite(duration) || duration <= 0) return;
    const all = loadProgress();
    if (currentTime / duration >= 0.96) delete all[id];
    else if (currentTime >= 5) all[id] = { currentTime, duration, updatedAt: Date.now() };
    localStorage.setItem(STORAGE_PROGRESS, JSON.stringify(all));
  }

  function validateCatalog(data) {
    if (!data || !Array.isArray(data.items)) {
      throw new Error("Catalog JSON must have an 'items' array.");
    }
    for (const item of data.items) {
      if (!item.id || !item.title || !Array.isArray(item.streams)) {
        throw new Error("Each item needs id, title, and a streams array.");
      }
    }
    return data.items;
  }

  async function apiJson(path, opts) {
    const res = await fetch(path, { cache: "no-store", ...opts });
    if (!res.ok) {
      let msg = `HTTP ${res.status}`;
      try {
        const j = await res.json();
        if (j && j.error) msg = j.error;
      } catch {}
      throw new Error(msg);
    }
    return res.json();
  }

  function isLocalhostClient() {
    const h = window.location.hostname;
    return h === "localhost" || h === "127.0.0.1" || h === "::1";
  }

  async function createVlcPlaylistUrl(title, streams, firstStream = null) {
    if (!state.apiReady || !Array.isArray(streams) || !streams.length) return "";
    const ordered = [];
    const seen = new Set();
    const pushOne = (s) => {
      if (!s || !s.url || !/^https?:\/\//i.test(s.url) || seen.has(s.url)) return;
      seen.add(s.url);
      ordered.push(s);
    };
    if (firstStream) pushOne(firstStream);
    streams.forEach(pushOne);
    if (!ordered.length) return "";
    try {
      const res = await apiJson("/api/vlc-playlist", {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({ title: title || "TimoStream", streams: ordered })
      });
      if (res && res.ok && res.url) return absUrl(res.url);
    } catch {}
    return "";
  }

  async function launchVlc(stream, title, allStreams = null) {
    if (!stream || !stream.url) return false;
    const pool = Array.isArray(allStreams) && allStreams.length > 1 ? allStreams : null;
    let targetUrl = stream.url;
    let useRef = stream.referer || "";
    if (pool) {
      const m3uUrl = await createVlcPlaylistUrl(title, pool, stream);
      if (m3uUrl) {
        targetUrl = m3uUrl;
        useRef = "";
      }
    }
    // On this Windows PC, launch desktop VLC directly (with playlist or HTTP Referer + title!)
    if (state.apiReady && state.vlcAvailable && isLocalhostClient()) {
      try {
        await apiJson("/api/open-vlc", {
          method: "POST",
          headers: { "Content-Type": "application/json" },
          body: JSON.stringify({
            url: targetUrl,
            referer: useRef,
            title: title || ""
          })
        });
        return true;
      } catch {}
    }
    // On iPhone / iPad / remote devices, open VLC app via x-callback deep link (playlist lets you switch servers inside VLC!)
    window.location.href = vlcDeepLink(targetUrl);
    return true;
  }

  function adminHeaders() {
    return state.adminKey ? { "X-Admin-Key": state.adminKey } : {};
  }

  function absorbAdminParamFromUrl() {
    try {
      const u = new URL(window.location.href);
      if (!u.searchParams.has("admin")) return;
      const val = (u.searchParams.get("admin") || "").trim();
      if (!val || val === "0" || val.toLowerCase() === "off") {
        state.adminKey = "";
        localStorage.removeItem(STORAGE_ADMIN_KEY);
      } else {
        state.adminKey = val;
        localStorage.setItem(STORAGE_ADMIN_KEY, val);
      }
      u.searchParams.delete("admin");
      const clean = u.pathname + (u.search || "") + (u.hash || "");
      history.replaceState(history.state, "", clean);
    } catch {}
  }

  function syncAdminUi() {
    const btn = $("openServersBtn");
    if (btn) btn.hidden = !state.isAdmin;
    if (!state.isAdmin) {
      state.showSourceBar = false;
      if ($("serversModal")) $("serversModal").hidden = true;
    }
    updateServersNavIndicator();
  }

  async function initBackend() {
    absorbAdminParamFromUrl();
    try {
      const health = await apiJson("/api/health", { headers: adminHeaders() });
      if (health && health.ok) {
        state.apiReady = true;
        state.isAdmin = Boolean(health.isAdmin);
        state.vlcAvailable = Boolean(health.vlcAvailable);
        state.lanUrls = health.lanUrls || [];
        const sData = await apiJson("/api/sites", { headers: adminHeaders() });
        state.sites = sData.sites || [];
        const validSources = state.isAdmin
          ? new Set(["discover", "catalog", ...state.sites.map((s) => s.id)])
          : new Set(["discover", "catalog"]);
        if (!validSources.has(state.source)) state.source = "discover";
      }
    } catch {
      state.apiReady = false;
      state.isAdmin = false;
      state.source = "catalog";
    }
    syncAdminUi();
  }

  async function initCatalog() {
    const local = localStorage.getItem(STORAGE_CATALOG);
    if (local) {
      try {
        state.catalog = validateCatalog(JSON.parse(local));
        return;
      } catch {
        localStorage.removeItem(STORAGE_CATALOG);
      }
    }
    try {
      const res = await fetch("./catalog.json", { cache: "no-cache" });
      const data = await res.json();
      state.catalog = validateCatalog(data);
    } catch {
      state.catalog = [];
    }
  }

  async function loadActiveSource() {
    state.errorMsg = "";
    if (!state.apiReady || state.source === "catalog") {
      render();
      return;
    }
    state.loading = true;
    render();
    try {
      if (state.source === "discover") {
        if (!state.discoverRows.length) {
          const data = await apiJson("/api/discover");
          state.discoverRows = data.rows || [];
        }
      } else {
        const data = await apiJson(
          `/api/rows?site=${encodeURIComponent(state.source)}&list=${state.siteListIdx}`
        );
        state.siteRowsData = data;
        if (data.error) state.errorMsg = `${data.siteName}: ${data.error}`;
      }
    } catch (e) {
      state.errorMsg = e.message || "Failed to load source";
    } finally {
      state.loading = false;
      render();
    }
  }

  async function runLiveSearch(q) {
    if (!state.apiReady) {
      render();
      return;
    }
    const trimmed = q.trim();
    if (!trimmed) {
      state.searchGroups = [];
      render();
      return;
    }
    const targetSite = state.source === "discover" || state.source === "catalog" ? "all" : state.source;
    state.loading = true;
    state.errorMsg = "";
    render();
    try {
      const data = await apiJson(`/api/search?q=${encodeURIComponent(trimmed)}&site=${encodeURIComponent(targetSite)}`);
      if (state.search.trim() !== trimmed) return;
      state.searchGroups = data.groups || [];
    } catch (e) {
      state.errorMsg = e.message || "Search failed";
    } finally {
      state.loading = false;
      render();
    }
  }

  function matchesCatalogFilters(item) {
    if (state.search.trim()) {
      const q = state.search.trim().toLowerCase();
      const hay = `${item.title} ${item.description || ""} ${(item.genres || []).join(" ")} ${(item.languages || []).join(" ")}`.toLowerCase();
      if (!hay.includes(q)) return false;
    }
    const langs = (item.languages || []).map((l) => l.toLowerCase());
    if (state.langFilter === "english_dual") {
      if (!langs.some((l) => l.includes("english") || l.includes("dual"))) return false;
    } else if (state.langFilter === "dual") {
      if (!langs.some((l) => l.includes("dual"))) return false;
    } else if (state.langFilter === "hindi") {
      if (!langs.some((l) => l.includes("hindi"))) return false;
    }
    if (state.genreFilter !== "All") {
      const genres = (item.genres || []).map((g) => g.toLowerCase());
      if (!genres.includes(state.genreFilter.toLowerCase())) return false;
    }
    return true;
  }

  function renderSourceBar() {
    const bar = $("sourceBar");
    bar.hidden = !state.isAdmin || (!state.showSourceBar && state.source === "discover");
    bar.innerHTML = '<span class="chip-label">Source:</span>';
    const options = [];
    if (state.apiReady) {
      options.push({ id: "discover", label: "Discover" });
      for (const s of state.sites) {
        options.push({ id: s.id, label: s.name });
      }
    }
    options.push({ id: "catalog", label: "My Catalog" });
    for (const opt of options) {
      const btn = document.createElement("button");
      btn.className = `chip source-chip ${state.source === opt.id ? "active" : ""}`;
      btn.textContent = opt.label;
      btn.onclick = () => {
        state.source = opt.id;
        state.siteListIdx = 0;
        localStorage.setItem(STORAGE_SOURCE, opt.id);
        pushBrowseState(false);
        if (state.search.trim() && state.apiReady && opt.id !== "catalog") {
          runLiveSearch(state.search);
        } else {
          loadActiveSource();
        }
      };
      bar.appendChild(btn);
    }

    const listBar = $("siteListBar");
    if (state.apiReady && state.source !== "discover" && state.source !== "catalog" && !state.search.trim()) {
      const site = state.sites.find((s) => s.id === state.source);
      const lists = (site && site.lists) || [];
      if (lists.length > 0) {
        listBar.hidden = false;
        listBar.innerHTML = '<span class="chip-label">Category:</span>';
        lists.forEach((name, idx) => {
          const btn = document.createElement("button");
          btn.className = `chip ${state.siteListIdx === idx ? "active" : ""}`;
          btn.textContent = name;
          btn.onclick = () => {
            state.siteListIdx = idx;
            pushBrowseState(false);
            loadActiveSource();
          };
          listBar.appendChild(btn);
        });
      } else {
        listBar.hidden = true;
      }
    } else {
      listBar.hidden = true;
    }
  }

  function renderChips() {
    renderSourceBar();
    const isCatalog = state.source === "catalog" || !state.apiReady;
    $("filterBar").hidden = !isCatalog;
    $("genreBar").hidden = !isCatalog;

    if (isCatalog) {
      const filterBar = $("filterBar");
      filterBar.innerHTML = '<span class="chip-label">Language:</span>';
      for (const f of LANGUAGE_FILTERS) {
        const btn = document.createElement("button");
        btn.className = `chip ${state.langFilter === f.id ? "active" : ""}`;
        btn.textContent = f.label;
        btn.onclick = () => {
          state.langFilter = f.id;
          localStorage.setItem(STORAGE_FILTER, f.id);
          render();
        };
        filterBar.appendChild(btn);
      }

      const genreSet = new Set(["All"]);
      for (const item of state.catalog) {
        for (const g of item.genres || []) genreSet.add(g);
      }
      const genreBar = $("genreBar");
      genreBar.innerHTML = '<span class="chip-label">Genre:</span>';
      for (const g of genreSet) {
        const btn = document.createElement("button");
        btn.className = `chip ${state.genreFilter === g ? "active" : ""}`;
        btn.textContent = g;
        btn.onclick = () => {
          state.genreFilter = g;
          render();
        };
        genreBar.appendChild(btn);
      }
    }

    const qBar = $("qualityBar");
    if (qBar) {
      qBar.innerHTML = '<span class="chip-label">Links:</span>';
      [
        { id: "1080_only", label: "1080p Only (Working)" },
        { id: "max_1080", label: "1080p Max (Hide 4K)" },
        { id: "all", label: "All / 4K" }
      ].forEach((opt) => {
        const btn = document.createElement("button");
        btn.className = `chip ${state.qualityMode === opt.id ? "active" : ""}`;
        btn.textContent = opt.label;
        btn.onclick = () => {
          state.qualityMode = opt.id;
          localStorage.setItem(STORAGE_QUALITY_MODE, opt.id);
          render();
        };
        qBar.appendChild(btn);
      });
      const sep = document.createElement("span");
      sep.className = "chip-label";
      sep.style.marginLeft = "10px";
      sep.textContent = "Player:";
      qBar.appendChild(sep);
      [
        { id: "browser", label: "Web Player" },
        { id: "vlc", label: "VLC Auto" }
      ].forEach((opt) => {
        const btn = document.createElement("button");
        btn.className = `chip ${state.defaultPlayer === opt.id ? "active" : ""}`;
        btn.textContent = opt.label;
        btn.onclick = () => {
          state.defaultPlayer = opt.id;
          localStorage.setItem(STORAGE_PLAYER_MODE, opt.id);
          render();
        };
        qBar.appendChild(btn);
      });
      if (state.isAdmin) {
        const manualBtn = document.createElement("button");
        manualBtn.className = `chip ${state.showSourceBar ? "active" : ""}`;
        manualBtn.style.marginLeft = "10px";
        manualBtn.textContent = state.showSourceBar ? "Hide Servers" : "Browse Servers";
        manualBtn.onclick = () => {
          state.showSourceBar = !state.showSourceBar;
          renderSourceBar();
          manualBtn.classList.toggle("active", state.showSourceBar);
          manualBtn.textContent = state.showSourceBar ? "Hide Servers" : "Browse Servers";
        };
        qBar.appendChild(manualBtn);
      }
      const sep2 = document.createElement("span");
      sep2.className = "chip-label";
      sep2.style.marginLeft = "10px";
      sep2.textContent = "Click:";
      qBar.appendChild(sep2);
      [
        { val: false, label: "Show Links (App Style)" },
        { val: true, label: "Auto-Play Best 1080p" }
      ].forEach((opt) => {
        const btn = document.createElement("button");
        btn.className = `chip ${state.autoPlayClick === opt.val ? "active" : ""}`;
        btn.textContent = opt.label;
        btn.onclick = () => {
          state.autoPlayClick = opt.val;
          localStorage.setItem(STORAGE_AUTOPLAY, opt.val ? "1" : "0");
          render();
        };
        qBar.appendChild(btn);
      });
    }
  }

  function updateHero(hero) {
    if (!hero) {
      $("heroSection").hidden = true;
      return;
    }
    $("heroSection").hidden = false;
    const topStream = getPlayableCatalogStreams(hero)[0];
    $("heroBg").src = hero.backdrop || hero.poster || "";
    const metaParts = [
      hero.year,
      (hero.genres || []).join(" / "),
      (hero.languages || []).join(" · "),
      hero.source
    ].filter(Boolean);
    $("heroMeta").textContent = metaParts.join("  •  ");
    $("heroTitle").textContent = hero.title;
    $("heroDesc").textContent = hero.description || "";
    $("heroPlayBtn").textContent = topStream
      ? (state.defaultPlayer === "vlc" ? "Play in VLC" : "Play Now")
      : (state.autoPlayClick ? "Play Best 1080p" : "View Working Links");
    $("heroPlayBtn").onclick = () => {
      if (topStream) {
        if (state.defaultPlayer === "vlc") launchVlc(topStream, hero.title);
        else openPlayer(hero, [topStream], 0);
      } else if (state.autoPlayClick) {
        autoPlayBest1080(hero);
      } else {
        openDetail(hero);
      }
    };
    const vlcBtn = $("heroVlcBtn");
    if (topStream) {
      vlcBtn.href = vlcDeepLink(topStream.url);
      vlcBtn.hidden = state.defaultPlayer === "vlc";
    } else {
      vlcBtn.hidden = true;
    }
    $("heroInfoBtn").onclick = () => openDetail(hero);
  }

  function makeCard(item, progressMap) {
    const card = document.createElement("button");
    card.className = "poster-card";
    card.type = "button";
    const img = document.createElement("img");
    img.src = item.poster || item.backdrop || "";
    img.alt = item.title;
    img.loading = "lazy";
    img.decoding = "async";
    card.appendChild(img);

    const scrim = document.createElement("div");
    scrim.className = "card-scrim";
    const title = document.createElement("div");
    title.className = "card-title";
    title.textContent = item.title;
    scrim.appendChild(title);
    const sub = document.createElement("div");
    sub.className = "card-sub";
    sub.textContent = item.source || [item.year, (item.languages || [])[0]].filter(Boolean).join(" · ");
    scrim.appendChild(sub);
    card.appendChild(scrim);

    const prog = progressMap[item.id || item.url];
    if (prog && prog.duration > 0) {
      const bar = document.createElement("div");
      bar.className = "card-progress";
      const fill = document.createElement("span");
      fill.style.width = `${Math.min(100, (prog.currentTime / prog.duration) * 100)}%`;
      bar.appendChild(fill);
      card.appendChild(bar);
    }

    card.onmouseenter = () => {
      if (state.view === "home") {
        clearTimeout(state.heroTimer);
        state.heroTimer = setTimeout(() => updateHero(item), 180);
      }
      // Subtle hover pre-warm: quietly caches /api/play-best so clicking plays almost instantly!
      if (state.apiReady && state.autoPlayClick && item.url && !item.streams?.length) {
        clearTimeout(card._warmTimer);
        const strict = isSouthItem(item) || state.catalogTab === "south";
        card._warmTimer = setTimeout(() => {
          fetch(`/api/play-best?url=${encodeURIComponent(item.url)}&site=${encodeURIComponent(item.siteId || "")}&only1080=1${strict ? "&strict1080=1" : ""}${IS_IOS_SAFARI ? "&preferLight=1" : ""}`).catch(() => {});
        }, 650);
      }
    };
    card.onmouseleave = () => {
      clearTimeout(card._warmTimer);
    };
    card.onfocus = card.onmouseenter;
    card.onclick = () => {
      if (state.autoPlayClick) autoPlayBest1080(item);
      else openDetail(item);
    };
    return card;
  }

  function findRecentItems(progressMap) {
    const allKnown = new Map();
    for (const it of state.catalog) allKnown.set(it.id, it);
    for (const row of state.discoverRows) for (const it of row.items || []) allKnown.set(it.id, it);
    for (const it of state.southMoviesItems || []) allKnown.set(it.id, it);
    if (state.siteRowsData) for (const it of state.siteRowsData.items || []) allKnown.set(it.id, it);
    for (const g of state.searchGroups) for (const it of g.items || []) allKnown.set(it.id, it);
    return Object.entries(progressMap)
      .sort((a, b) => (b[1].updatedAt || 0) - (a[1].updatedAt || 0))
      .map(([id]) => allKnown.get(id))
      .filter(Boolean);
  }

  function isSouthItem(item) {
    return Boolean(item && (item.isSouth || item.strict1080));
  }

  async function loadSouthMovies(force = false, sub = null) {
    if (!state.apiReady) return;
    if (sub) state.southMoviesSub = sub;
    if (state.southMoviesLoading) return;
    if (!force && !sub && state.southMoviesItems.length) {
      render();
      return;
    }
    state.southMoviesLoading = true;
    state.southMoviesError = "";
    render();
    try {
      const qs = `sub=${encodeURIComponent(state.southMoviesSub || "all")}${force ? "&refresh=1" : ""}`;
      const data = await apiJson(`/api/south-movies?${qs}`);
      state.southMoviesItems = data.items || [];
      state.southMoviesSources = data.sources || [];
      if (data.error && !state.southMoviesItems.length) state.southMoviesError = data.error;
    } catch (e) {
      state.southMoviesError = e.message || "Could not load South Movies.";
      state.southMoviesItems = [];
      state.southMoviesSources = [];
    } finally {
      state.southMoviesLoading = false;
      if (state.catalogTab === "south") render();
    }
  }

  function renderHitWall(progressMap) {
    const sec = $("hitWallSection");
    if (!sec) return;
    sec.hidden = false;
    const isSeries = state.hitWallType === "series";
    $("hitWallTitle").textContent = isSeries ? "Best & Hit Web Series (IMDb 7.0+)" : "Best & Hit Movies (IMDb 6.8+)";
    $("hitTabMovies").classList.toggle("active", !isSeries);
    $("hitTabSeries").classList.toggle("active", isSeries);

    const grid = $("hitWallGrid");
    grid.innerHTML = "";
    state.hitWallItems.forEach((it) => grid.appendChild(makeCard(it, progressMap || loadProgress())));

    const st = $("hitWallStatus");
    const btn = $("loadMoreHitsBtn");
    if (state.hitWallLoading) {
      st.textContent = "Loading more hit titles…";
      btn.hidden = true;
    } else if (state.hitWallHasMore) {
      st.textContent = state.hitWallItems.length ? `${state.hitWallItems.length} hit titles loaded — scroll for more` : "";
      btn.hidden = false;
    } else {
      st.textContent = `${state.hitWallItems.length} hit titles loaded (end of list)`;
      btn.hidden = true;
    }
    if (!state.hitWallItems.length && !state.hitWallLoading && state.hitWallHasMore) {
      loadMoreHits(false);
    }
  }

  async function loadMoreHits(reset = false) {
    if (!state.apiReady || state.hitWallLoading) return;
    if (reset) {
      state.hitWallItems = [];
      state.hitWallPage = 0;
      state.hitWallHasMore = true;
    }
    if (!state.hitWallHasMore) return;
    state.hitWallLoading = true;
    const nextPage = state.hitWallPage + 1;
    const reqType = state.hitWallType;
    if ($("hitWallSection") && !$("hitWallSection").hidden) {
      $("hitWallStatus").textContent = "Loading more hit titles…";
      $("loadMoreHitsBtn").hidden = true;
    }
    try {
      const data = await apiJson(`/api/discover/more?type=${encodeURIComponent(reqType)}&page=${nextPage}`);
      if (state.hitWallType !== reqType) return;
      state.hitWallPage = nextPage;
      state.hitWallHasMore = Boolean(data.hasMore);
      const seen = new Set(state.hitWallItems.map((i) => i.id));
      for (const it of data.items || []) {
        if (!seen.has(it.id)) {
          seen.add(it.id);
          state.hitWallItems.push(it);
        }
      }
    } catch {
      state.hitWallHasMore = false;
    } finally {
      state.hitWallLoading = false;
      if (state.source === "discover" && state.view === "home" && !state.search.trim()) {
        renderHitWall(loadProgress());
      }
    }
  }

  function render() {
    document.querySelectorAll(".nav-btn[data-view]").forEach((el) => {
      el.classList.toggle("active", el.dataset.view === state.view);
    });
    renderChips();

    const progressMap = loadProgress();
    const recentItems = findRecentItems(progressMap);
    const catRows = $("categoryRows");
    catRows.innerHTML = "";
    const grid = $("posterGrid");
    grid.innerHTML = "";
    $("emptyState").hidden = true;
    $("recentSection").hidden = true;
    if ($("hitWallSection")) $("hitWallSection").hidden = true;
    $("gridSection").hidden = false;

    if (state.view === "recent") {
      updateHero(null);
      $("gridTitle").textContent = "Recent History";
      $("gridCount").textContent = `${recentItems.length} item${recentItems.length === 1 ? "" : "s"}`;
      recentItems.forEach((it) => grid.appendChild(makeCard(it, progressMap)));
      if (!recentItems.length) {
        $("emptyState").hidden = false;
        $("emptyMsg").textContent = "No recently watched titles yet.";
      }
      return;
    }

    if (state.loading) {
      updateHero(null);
      $("gridTitle").textContent = state.search.trim() ? `Searching "${state.search.trim()}"…` : "Loading…";
      $("gridCount").textContent = "";
      catRows.innerHTML = '<p class="loading-note">Loading live catalog &amp; servers…</p>';
      return;
    }

    if (state.apiReady && state.source !== "catalog" && state.search.trim()) {
      updateHero(null);
      $("gridSection").hidden = true;
      // When browsing Discover, show clean unified Movies & Web Series search rows (no raw server label noise)
      if (state.source === "discover") {
        if (state.catalogTab === "south") {
          const southQuery = state.search.trim().toLowerCase();
          const southMatches = state.southMoviesItems.filter((it) => (it.title || "").toLowerCase().includes(southQuery));
          if (southMatches.length) {
            const sec = document.createElement("section");
            sec.className = "catalog-section search-group-block";
            const head = document.createElement("div");
            head.className = "section-head";
            const h2 = document.createElement("h2");
            h2.textContent = "South Movies (1080p)";
            const cnt = document.createElement("span");
            cnt.className = "section-count";
            cnt.textContent = `${southMatches.length} title${southMatches.length === 1 ? "" : "s"}`;
            head.append(h2, cnt);
            sec.appendChild(head);
            const rowDiv = document.createElement("div");
            rowDiv.className = "card-row";
            southMatches.forEach((it) => rowDiv.appendChild(makeCard(it, progressMap)));
            sec.appendChild(rowDiv);
            catRows.appendChild(sec);
            return;
          }
        }
        const cmGroup = state.searchGroups.find((g) => g.siteId === "cinemeta");
        const cmItems = (cmGroup && cmGroup.items) || [];
        const movies = cmItems.filter((it) => !isSeriesItem(it));
        const series = cmItems.filter((it) => isSeriesItem(it));
        const sections = [];
        if (state.catalogTab !== "series" && movies.length) sections.push(["Movies", movies]);
        if (state.catalogTab !== "movie" && state.catalogTab !== "south" && series.length) sections.push(["Web Series", series]);
        if (sections.length) {
          for (const [label, items] of sections) {
            const sec = document.createElement("section");
            sec.className = "catalog-section search-group-block";
            const head = document.createElement("div");
            head.className = "section-head";
            const h2 = document.createElement("h2");
            h2.textContent = label;
            const cnt = document.createElement("span");
            cnt.className = "section-count";
            cnt.textContent = `${items.length} title${items.length === 1 ? "" : "s"}`;
            head.append(h2, cnt);
            sec.appendChild(head);
            const rowDiv = document.createElement("div");
            rowDiv.className = "card-row";
            items.forEach((it) => rowDiv.appendChild(makeCard(it, progressMap)));
            sec.appendChild(rowDiv);
            catRows.appendChild(sec);
          }
          return;
        }
      }
      let total = 0;
      for (const g of state.searchGroups) {
        const items = g.items || [];
        total += items.length;
        const sec = document.createElement("section");
        sec.className = "catalog-section search-group-block";
        const head = document.createElement("div");
        head.className = "section-head";
        const h2 = document.createElement("h2");
        h2.textContent = g.siteName;
        const cnt = document.createElement("span");
        cnt.className = "section-count";
        cnt.textContent = g.error ? `Error: ${g.error}` : `${items.length} results`;
        head.append(h2, cnt);
        sec.appendChild(head);
        if (items.length) {
          const rowDiv = document.createElement("div");
          rowDiv.className = "card-row";
          items.forEach((it) => rowDiv.appendChild(makeCard(it, progressMap)));
          sec.appendChild(rowDiv);
        }
        catRows.appendChild(sec);
      }
      if (total === 0) {
        $("gridSection").hidden = false;
        $("gridTitle").textContent = `Search: ${state.search.trim()}`;
        $("gridCount").textContent = "0 items";
        $("emptyState").hidden = false;
        $("emptyMsg").textContent = state.errorMsg || "No matching results across configured servers.";
      }
      return;
    }

    if (state.apiReady && state.source === "discover") {
      document.querySelectorAll("#topCatTabs .cat-tab").forEach((el) => {
        el.classList.toggle("active", el.dataset.cat === state.catalogTab);
      });
      if (state.catalogTab === "south") {
        const items = state.southMoviesItems || [];
        updateHero(items[0] || null);
        const recentSouth = recentItems.filter((it) => isSouthItem(it) && !isSeriesItem(it));
        if (recentSouth.length) {
          $("recentSection").hidden = false;
          const r = $("recentRow");
          r.innerHTML = "";
          recentSouth.forEach((it) => r.appendChild(makeCard(it, progressMap)));
        }
        const subBar = document.createElement("div");
        subBar.className = "chip-bar secondary";
        subBar.style.marginBottom = "10px";
        subBar.innerHTML = '<span class="chip-label">South:</span>';
        [
          { id: "all", label: "All South" },
          { id: "telugu", label: "Telugu" },
          { id: "tamil", label: "Tamil" }
        ].forEach((opt) => {
          const btn = document.createElement("button");
          btn.className = `chip ${state.southMoviesSub === opt.id ? "active" : ""}`;
          btn.textContent = opt.label;
          btn.onclick = () => loadSouthMovies(true, opt.id);
          subBar.appendChild(btn);
        });
        const refreshBtn = document.createElement("button");
        refreshBtn.className = "chip";
        refreshBtn.style.marginLeft = "auto";
        refreshBtn.textContent = state.southMoviesLoading ? "Refreshing…" : "Refresh";
        refreshBtn.disabled = state.southMoviesLoading;
        refreshBtn.onclick = () => loadSouthMovies(true);
        subBar.appendChild(refreshBtn);
        catRows.appendChild(subBar);

        if (state.southMoviesSources.length) {
          const statusRow = document.createElement("div");
          statusRow.className = "status-pills";
          statusRow.style.marginBottom = "14px";
          state.southMoviesSources.forEach((st) => {
            const pill = document.createElement("span");
            pill.className = `status-pill ${st.count > 0 ? "ok" : (st.error ? "err" : "")}`;
            pill.textContent = st.error ? `${st.siteName}: err` : `${st.siteName}: ${st.count}`;
            statusRow.appendChild(pill);
          });
          catRows.appendChild(statusRow);
        }

        $("gridSection").hidden = false;
        $("gridTitle").textContent = "South Movies · 1080p Working Links Only";
        $("gridCount").textContent = state.southMoviesLoading
          ? "Loading…"
          : `${items.length} movie${items.length === 1 ? "" : "s"}`;
        if (state.southMoviesLoading && !items.length) {
          const note = document.createElement("p");
          note.className = "loading-note";
          note.textContent = "Loading South movies from configured servers (movies only, 1080p verified links)…";
          catRows.appendChild(note);
        } else {
          items.forEach((it) => grid.appendChild(makeCard(it, progressMap)));
          if (!items.length) {
            $("emptyState").hidden = false;
            $("emptyMsg").textContent = state.southMoviesError || "No South movies returned from configured servers right now.";
          }
        }
        return;
      }
      const visibleRows = state.discoverRows.filter((row) => {
        if (!row.items || !row.items.length) return false;
        if (state.catalogTab === "movie") return (row.mediaType || "movie") === "movie";
        if (state.catalogTab === "series") return row.mediaType === "series";
        return true;
      });
      const hero = visibleRows[0]?.items?.[0] || state.discoverRows[0]?.items?.[0] || null;
      updateHero(hero);
      if (recentItems.length) {
        const filteredRecent = state.catalogTab === "all"
          ? recentItems
          : recentItems.filter((it) => (state.catalogTab === "series" ? isSeriesItem(it) : !isSeriesItem(it)));
        if (filteredRecent.length) {
          $("recentSection").hidden = false;
          const r = $("recentRow");
          r.innerHTML = "";
          filteredRecent.forEach((it) => r.appendChild(makeCard(it, progressMap)));
        }
      }
      $("gridSection").hidden = true;
      for (const row of visibleRows) {
        const sec = document.createElement("section");
        sec.className = "catalog-section";
        const head = document.createElement("div");
        head.className = "section-head";
        const h2 = document.createElement("h2");
        // Show clean short genre names on dedicated Movies / Web Series tabs
        let label = row.title;
        if (state.catalogTab === "movie") label = label.replace(/\s+Movies$/i, (m) => (/Trending|Latest/i.test(label) ? m : ""));
        if (state.catalogTab === "series") label = label.replace(/\s+Series$/i, (m) => (/Popular|Latest/i.test(label) ? m : ""));
        h2.textContent = label;
        head.appendChild(h2);
        const rowDiv = document.createElement("div");
        rowDiv.className = "card-row";
        row.items.forEach((it) => rowDiv.appendChild(makeCard(it, progressMap)));
        sec.append(head, rowDiv);
        catRows.appendChild(sec);
      }
      if (state.errorMsg || !state.discoverRows.length) {
        $("gridSection").hidden = false;
        $("gridTitle").textContent = "Discover";
        $("gridCount").textContent = "0 items";
        $("emptyState").hidden = false;
        $("emptyMsg").textContent = state.errorMsg || "Discover catalog unavailable.";
      } else {
        renderHitWall(progressMap);
      }
      return;
    }

    if (state.apiReady && state.source !== "catalog") {
      const items = (state.siteRowsData && state.siteRowsData.items) || [];
      updateHero(items[0] || null);
      const siteName = state.sites.find((s) => s.id === state.source)?.name || state.source;
      const listTitle = state.siteRowsData?.title || "Latest";
      $("gridTitle").textContent = `${siteName} · ${listTitle}`;
      $("gridCount").textContent = `${items.length} item${items.length === 1 ? "" : "s"}`;
      items.forEach((it) => grid.appendChild(makeCard(it, progressMap)));
      if (!items.length) {
        $("emptyState").hidden = false;
        $("emptyMsg").textContent = state.errorMsg || "No items returned from this server.";
      }
      return;
    }

    const filtered = state.catalog.filter(matchesCatalogFilters);
    updateHero(state.view === "home" ? filtered[0] || state.catalog[0] : null);
    if (state.view === "home" && recentItems.length > 0 && !state.search.trim()) {
      $("recentSection").hidden = false;
      const r = $("recentRow");
      r.innerHTML = "";
      recentItems.forEach((it) => r.appendChild(makeCard(it, progressMap)));
    }
    if (state.view === "home" && !state.search.trim() && state.genreFilter === "All") {
      const byGenre = new Map();
      for (const item of filtered) {
        for (const g of item.genres || []) {
          if (!byGenre.has(g)) byGenre.set(g, []);
          byGenre.get(g).push(item);
        }
      }
      for (const [genre, items] of byGenre.entries()) {
        const sec = document.createElement("section");
        sec.className = "catalog-section";
        const head = document.createElement("div");
        head.className = "section-head";
        const h2 = document.createElement("h2");
        h2.textContent = genre;
        head.appendChild(h2);
        const rowDiv = document.createElement("div");
        rowDiv.className = "card-row";
        items.forEach((it) => rowDiv.appendChild(makeCard(it, progressMap)));
        sec.append(head, rowDiv);
        catRows.appendChild(sec);
      }
    }
    $("gridTitle").textContent = state.search.trim() ? `Search: ${state.search.trim()}` : "My Catalog";
    $("gridCount").textContent = `${filtered.length} item${filtered.length === 1 ? "" : "s"}`;
    filtered.forEach((it) => grid.appendChild(makeCard(it, progressMap)));
    if (!filtered.length) {
      $("emptyState").hidden = false;
      $("emptyMsg").textContent = "No matching titles in your catalog.";
    }
  }

  function renderStreamCards(container, item, streams) {
    container.innerHTML = "";
    streams.forEach((s, idx) => {
      const box = document.createElement("div");
      box.className = "stream-item";
      const top = document.createElement("div");
      top.className = "stream-top";
      const meta = document.createElement("div");
      meta.className = "stream-meta";

      const lbl = document.createElement("span");
      lbl.className = "stream-label";
      lbl.textContent = s.fileName || s.serverName || s.label || `Stream ${idx + 1}`;

      const badges = document.createElement("div");
      badges.className = "badge-row";
      const okBadge = document.createElement("span");
      okBadge.className = "meta-badge";
      okBadge.style.background = "rgba(34, 197, 94, 0.2)";
      okBadge.style.color = "#86efac";
      okBadge.textContent = "✓ Working";
      badges.appendChild(okBadge);

      if (s.source) {
        const b = document.createElement("span");
        b.className = "meta-badge site-tag";
        b.textContent = s.source;
        badges.appendChild(b);
      }
      if (s.quality) {
        const b = document.createElement("span");
        b.className = `meta-badge q-${s.quality.toLowerCase()}`;
        b.textContent = s.quality;
        badges.appendChild(b);
      }
      if (s.sizeLabel) {
        const b = document.createElement("span");
        b.className = "meta-badge";
        b.textContent = s.sizeLabel;
        badges.appendChild(b);
      }
      if (s.type) {
        const b = document.createElement("span");
        b.className = "meta-badge";
        b.textContent = s.type;
        badges.appendChild(b);
      }
      (s.tags || []).forEach((t) => {
        const b = document.createElement("span");
        b.className = "meta-badge";
        b.textContent = t;
        badges.appendChild(b);
      });

      const hint = document.createElement("span");
      hint.className = "stream-hint";
      hint.textContent = [s.host, s.latencyMs > 0 ? `${s.latencyMs}ms` : "", s.seekable ? "Seekable" : ""]
        .filter(Boolean)
        .join(" · ");
      meta.append(lbl, badges, hint);

      const acts = document.createElement("div");
      acts.className = "resolved-actions";
      const playBtn = document.createElement("button");
      playBtn.className = "btn btn-primary btn-sm";
      playBtn.textContent = state.defaultPlayer === "vlc" ? "Open in VLC" : "▶ Play in Web";
      playBtn.onclick = () => {
        if (state.defaultPlayer === "vlc") {
          launchVlc(s, item.title);
        } else {
          $("detailModal").hidden = true;
          openPlayer(item, streams, idx);
        }
      };
      acts.appendChild(playBtn);
      top.append(meta, acts);

      const ext = document.createElement("div");
      ext.className = "ext-player-row";
      renderExternalButtons(ext, s.url, s.proxyUrl);
      box.append(top, ext);
      container.appendChild(box);
    });
  }

  function renderRawMirrors(list, item, allServers) {
    let servers = allServers.filter((s) => !isSkippedHost(s.url));
    if (state.qualityMode === "1080_only") {
      servers = servers.filter((s) => s.quality === "1080p" || is1080Text(s.name));
    } else if (state.qualityMode === "max_1080") {
      servers = servers.filter((s) => s.quality !== "4K" && !is4kText(s.name));
    }
    if (!servers.length) {
      list.innerHTML = '<p class="modal-note">No mirrors match this quality filter. Switch to "All / 4K".</p>';
      return;
    }
    servers.forEach((srv) => {
      const row = document.createElement("div");
      row.className = "stream-item";
      const top = document.createElement("div");
      top.className = "stream-top";
      const meta = document.createElement("div");
      meta.className = "stream-meta";
      const lbl = document.createElement("span");
      lbl.className = "stream-label";
      lbl.textContent = srv.name || "Mirror";
      const badges = document.createElement("div");
      badges.className = "badge-row";
      if (srv.source) {
        const b = document.createElement("span");
        b.className = "meta-badge site-tag";
        b.textContent = srv.source;
        badges.appendChild(b);
      }
      if (srv.quality) {
        const b = document.createElement("span");
        b.className = `meta-badge q-${srv.quality.toLowerCase()}`;
        b.textContent = srv.quality;
        badges.appendChild(b);
      }
      if (srv.sizeLabel) {
        const b = document.createElement("span");
        b.className = "meta-badge";
        b.textContent = srv.sizeLabel;
        badges.appendChild(b);
      }
      const hostHint = document.createElement("span");
      hostHint.className = "stream-hint";
      hostHint.textContent = srv.host || "";
      meta.append(lbl, badges, hostHint);

      const resolveBtn = document.createElement("button");
      resolveBtn.className = "btn btn-primary btn-sm";
      resolveBtn.textContent = "Resolve & Play";
      const resolvedBox = document.createElement("div");
      resolvedBox.className = "resolved-box";
      resolvedBox.hidden = true;

      resolveBtn.onclick = async () => {
        resolveBtn.disabled = true;
        resolveBtn.textContent = "Checking…";
        resolvedBox.hidden = false;
        resolvedBox.innerHTML = '<span class="loading-note">Probing stream…</span>';
        try {
          const r = await apiJson(
            `/api/resolve?url=${encodeURIComponent(srv.url)}&site=${encodeURIComponent(srv.siteId || "")}`
          );
          const verified = (r.streams || []).filter((c) => c.isVerifiedVideo);
          if (!verified.length) {
            resolvedBox.innerHTML = '<span class="modal-note">Link is not working / unavailable.</span>';
          } else {
            renderStreamCards(resolvedBox, item, verified);
          }
        } catch (e) {
          resolvedBox.innerHTML = `<span class="modal-note">Error: ${e.message}</span>`;
        } finally {
          resolveBtn.disabled = false;
          resolveBtn.textContent = "Re-check";
        }
      };

      top.append(meta, resolveBtn);
      row.append(top, resolvedBox);
      list.appendChild(row);
    });
  }

  function isSeriesItem(item) {
    return item && (item.mediaType === "series" || (item.url || "").startsWith("cm://series/"));
  }

  function pad2(n) {
    return String(n).padStart(2, "0");
  }

  function getNextEpisode(meta, curEp) {
    if (!meta || !curEp || !Array.isArray(meta.episodes)) return null;
    const idx = meta.episodes.findIndex(
      (e) => e.season === curEp.season && e.episode === curEp.episode
    );
    return idx >= 0 && idx + 1 < meta.episodes.length ? meta.episodes[idx + 1] : null;
  }

  function cancelNextEpCountdown() {
    clearInterval(state.nextEpTimer);
    state.nextEpTimer = null;
    state.nextEpTarget = null;
    $("nextEpBanner").hidden = true;
  }

  function updateSeriesPlayerControls() {
    const epBtn = $("playerEpisodesBtn");
    const nextBtn = $("playerNextEpBtn");
    const hasSeries = state.seriesMeta && Array.isArray(state.seriesMeta.episodes) && state.seriesMeta.episodes.length > 0 && Boolean(state.currentEpisode);
    epBtn.hidden = !hasSeries;
    const nxt = hasSeries ? getNextEpisode(state.seriesMeta, state.currentEpisode) : null;
    nextBtn.hidden = !nxt;
    if (nxt) {
      nextBtn.textContent = `Next S${pad2(nxt.season)}E${pad2(nxt.episode)} →`;
      nextBtn.onclick = () => playSeriesEpisode(state.seriesMeta, nxt.season, nxt.episode);
    }
  }

  function scheduleNextEpPrewarm(meta, epObj) {
    clearTimeout(state.nextEpPrewarmTimer);
    const nxt = getNextEpisode(meta, epObj);
    if (!nxt || !state.apiReady) return;
    state.nextEpPrewarmTimer = setTimeout(() => {
      const qs = new URLSearchParams({
        url: meta.url,
        site: meta.siteId || "cinemeta",
        only1080: state.qualityMode === "all" ? "0" : "1",
        season: String(nxt.season),
        episode: String(nxt.episode)
      });
      fetch(`/api/play-best?${qs.toString()}`).catch(() => {});
    }, 3500);
  }

  function startNextEpCountdown() {
    const nxt = getNextEpisode(state.seriesMeta, state.currentEpisode);
    if (!nxt || $("playerModal").hidden) return;
    cancelNextEpCountdown();
    state.nextEpTarget = nxt;
    state.nextEpCountdown = 5;
    const renderBanner = () => {
      $("nextEpTitle").textContent = `S${pad2(nxt.season)}E${pad2(nxt.episode)} · ${nxt.title} (${state.nextEpCountdown}s)`;
    };
    renderBanner();
    $("nextEpBanner").hidden = false;
    state.nextEpTimer = setInterval(() => {
      state.nextEpCountdown -= 1;
      if (state.nextEpCountdown <= 0) {
        const target = state.nextEpTarget;
        cancelNextEpCountdown();
        if (target && state.seriesMeta) {
          playSeriesEpisode(state.seriesMeta, target.season, target.episode);
        }
      } else {
        renderBanner();
      }
    }, 1000);
  }

  function renderSeasonEpisodePicker(seasonSelectEl, epList, meta, activeSeason, onSelectSeason, onPickEp) {
    const seasons = meta.seasons || [];
    seasonSelectEl.innerHTML = "";
    seasons.forEach((sn) => {
      const opt = document.createElement("option");
      opt.value = String(sn);
      const count = (meta.episodes || []).filter((e) => e.season === sn).length;
      opt.textContent = `Season ${sn} (${count} ep${count === 1 ? "" : "s"})`;
      opt.selected = activeSeason === sn;
      seasonSelectEl.appendChild(opt);
    });
    seasonSelectEl.onchange = (e) => {
      const sn = Number(e.target.value) || seasons[0] || 1;
      onSelectSeason(sn);
    };

    const eps = (meta.episodes || []).filter((e) => e.season === activeSeason);
    const progMap = loadProgress();
    epList.innerHTML = "";
    if (!eps.length) {
      epList.innerHTML = '<p class="modal-note">No episodes listed for this season.</p>';
      return;
    }
    eps.forEach((ep) => {
      const card = document.createElement("button");
      card.type = "button";
      const isCur = state.currentEpisode && state.currentEpisode.season === ep.season && state.currentEpisode.episode === ep.episode;
      card.className = `episode-card ${isCur ? "active" : ""}`;

      if (ep.thumbnail) {
        const img = document.createElement("img");
        img.className = "episode-thumb";
        img.src = ep.thumbnail;
        img.alt = ep.title;
        img.loading = "lazy";
        card.appendChild(img);
      }

      const metaDiv = document.createElement("div");
      metaDiv.className = "episode-meta";
      const t = document.createElement("div");
      t.className = "episode-title";
      const epKey = `${meta.url}:s${ep.season}e${ep.episode}`;
      const prog = progMap[epKey];
      const badge = prog && prog.duration > 0 ? " · Resume" : "";
      t.textContent = `S${pad2(ep.season)}E${pad2(ep.episode)} — ${ep.title}${badge}`;
      metaDiv.appendChild(t);
      if (ep.overview) {
        const d = document.createElement("div");
        d.className = "episode-desc";
        d.textContent = ep.overview;
        metaDiv.appendChild(d);
      }
      card.appendChild(metaDiv);

      const playTag = document.createElement("span");
      playTag.className = "btn btn-primary btn-sm";
      playTag.textContent = "Play";
      card.appendChild(playTag);

      card.onclick = () => onPickEp(ep);
      epList.appendChild(card);
    });
  }

  function renderPlayerEpisodesDrawer(season) {
    if (!state.seriesMeta) return;
    state.selectedSeason = season;
    renderSeasonEpisodePicker(
      $("playerSeasonSelect"),
      $("playerEpisodeList"),
      state.seriesMeta,
      season,
      (sn) => renderPlayerEpisodesDrawer(sn),
      (ep) => {
        if (!popUiLayer("player_episodes")) $("playerEpisodesPanel").hidden = true;
        playSeriesEpisode(state.seriesMeta, ep.season, ep.episode);
      }
    );
  }

  async function playSeriesEpisode(meta, season, episode) {
    cancelNextEpCountdown();
    const epObj = (meta.episodes || []).find((e) => e.season === season && e.episode === episode) || {
      season,
      episode,
      title: `Episode ${episode}`
    };
    state.seriesMeta = meta;
    state.selectedSeason = season;
    state.currentEpisode = epObj;

    const reqId = ++state.playRequestId;
    const epItem = {
      id: `${meta.url}:s${season}e${episode}`,
      url: meta.url,
      siteId: meta.siteId || "cinemeta",
      title: `${meta.title} · S${pad2(season)}E${pad2(episode)} — ${epObj.title}`,
      mediaType: "series"
    };
    state.selectedItem = epItem;
    state.currentStreamObj = null;
    state.activeStreams = [];
    state.mediaDuration = 0;
    state.seekOffset = 0;

    const video = $("videoEl");
    video.pause();
    video.removeAttribute("src");
    video.load();
    $("detailModal").hidden = true;
    $("playerEpisodesPanel").hidden = true;
    $("playerSettingsPanel").hidden = true;
    $("playerTitle").textContent = epItem.title;
    $("playerSub").textContent = `Finding lightest working 1080p link for S${pad2(season)}E${pad2(episode)}…`;
    $("streamSelect").innerHTML = "";
    $("audioTrackRow").hidden = true;
    $("playerExtLinks").innerHTML = "";
    $("timeLabel").textContent = "00:00 / --:--";
    $("seekBar").value = "0";
    if ($("playerModal").hidden) {
      $("playerModal").hidden = false;
      document.body.classList.add("player-open");
      pushLayer("player");
    }
    updateSeriesPlayerControls();
    showHud();
    showBadge(`Loading S${pad2(season)}E${pad2(episode)}…`);
    startStreamTimer(`Finding S${pad2(season)}E${pad2(episode)}…`, "Searching servers for 1080p", "resolve");

    try {
      const qs = new URLSearchParams({
        url: meta.url,
        site: meta.siteId || "cinemeta",
        only1080: state.qualityMode === "all" ? "0" : "1",
        season: String(season),
        episode: String(episode)
      });
      if (IS_IOS_SAFARI) qs.set("preferLight", "1");
      const fast = await apiJson(`/api/play-best?${qs.toString()}`);
      if (reqId !== state.playRequestId || $("playerModal").hidden) return;
      const working = (fast.streams && fast.streams.length) ? fast.streams : (fast.stream ? [fast.stream] : []);
      if (!working.length) {
        stopStreamTimer();
        $("playerSub").textContent = fast.error || `No working 1080p link found for S${pad2(season)}E${pad2(episode)}`;
        showBadge(fast.error || "No 1080p link — try another episode");
        return;
      }
      if (state.defaultPlayer === "vlc") {
        stopStreamTimer();
        const ok = await launchVlc(working[0], epItem.title);
        $("playerSub").textContent = `${working[0].source} · S${pad2(season)}E${pad2(episode)} · Opened in VLC`;
        showBadge(ok ? "Opened in VLC!" : "Use Open in VLC button");
        scheduleNextEpPrewarm(meta, epObj);
        return;
      }
      openPlayer(epItem, working, 0);
      updateSeriesPlayerControls();
      scheduleNextEpPrewarm(meta, epObj);
    } catch (e) {
      stopStreamTimer();
      if (reqId !== state.playRequestId || $("playerModal").hidden) return;
      $("playerSub").textContent = `Error: ${e.message}`;
      showBadge("Could not resolve episode");
    }
  }

  async function autoPlayBest1080(item) {
    if (isSeriesItem(item)) {
      openDetail(item);
      return;
    }
    state.currentEpisode = null;
    state.seriesMeta = null;
    // Local catalog item: play best stream instantly
    if (Array.isArray(item.streams) && item.streams.length > 0 && !item.url?.startsWith("cm://")) {
      const streams = getPlayableCatalogStreams(item);
      if (!streams.length) {
        openDetail(item);
        return;
      }
      if (state.defaultPlayer === "vlc") {
        await launchVlc(streams[0], item.title);
      } else {
        openPlayer(item, streams, 0);
      }
      return;
    }

    if (!state.apiReady || !item.url) {
      openDetail(item);
      return;
    }

    const reqId = ++state.playRequestId;
    state.selectedItem = item;
    state.currentStreamObj = null;
    state.activeStreams = [];
    state.mediaDuration = 0;
    state.seekOffset = 0;
    const video = $("videoEl");
    video.pause();
    video.removeAttribute("src");
    video.load();
    $("playerTitle").textContent = item.title;
    $("playerSub").textContent = "Finding best working 1080p link…";
    $("streamSelect").innerHTML = "";
    $("audioTrackRow").hidden = true;
    $("playerExtLinks").innerHTML = "";
    $("playerSettingsPanel").hidden = true;
    $("timeLabel").textContent = "00:00 / --:--";
    $("seekBar").value = "0";
    $("playerModal").hidden = false;
    document.body.classList.add("player-open");
    pushLayer("player");
    showHud();
    showBadge("Searching servers for 1080p…");
    startStreamTimer("Finding best stream…", "Searching servers for 1080p", "resolve");

    try {
      // Single fast race endpoint: returns the FIRST verified working 1080p stream immediately
      // instead of waiting for all 7 sites + all 10 mirrors.
      const strict1080 = isSouthItem(item) || state.catalogTab === "south";
      const only1080Flag = strict1080 || state.qualityMode !== "all" ? "1" : "0";
      const fast = await apiJson(
        `/api/play-best?url=${encodeURIComponent(item.url)}&site=${encodeURIComponent(item.siteId || "")}&only1080=${only1080Flag}&strict1080=${strict1080 ? "1" : "0"}${IS_IOS_SAFARI ? "&preferLight=1" : ""}`
      );
      if (reqId !== state.playRequestId || $("playerModal").hidden) return;

      const working = (fast.streams && fast.streams.length) ? fast.streams : (fast.stream ? [fast.stream] : []);
      if (!working.length) {
        stopStreamTimer();
        closePlayer();
        openDetail(item);
        return;
      }

      if (fast.title) item = { ...item, title: fast.title };
      setStreamProgress(45, `Stream found · ${fast.stream?.host || fast.stream?.source || ""} · opening player`, "Link found — starting stream…");
      if (state.defaultPlayer === "vlc") {
        stopStreamTimer();
        const ok = await launchVlc(working[0], item.title, working.length > 1 ? working : null);
        $("playerSub").textContent = `${working[0].source} · 1080p · Opened in VLC (${fast.elapsedMs || 0}ms)`;
        showBadge(ok ? "Opened in VLC!" : "Use Open in VLC button");
        setTimeout(() => {
          if (reqId === state.playRequestId) closePlayer();
        }, 1600);
        return;
      }
      openPlayer(item, working, 0);
    } catch (e) {
      stopStreamTimer();
      if (reqId !== state.playRequestId || $("playerModal").hidden) return;
      closePlayer();
      openDetail(item);
    }
  }

  async function openDetail(item) {
    state.selectedItem = item;
    state.detailShowAllRaw = false;
    $("detailPoster").src = item.poster || item.backdrop || "";
    $("detailMeta").textContent = [item.year, (item.genres || []).join(" / "), (item.languages || []).join(" · "), item.source]
      .filter(Boolean)
      .join("  •  ");
    $("detailTitle").textContent = item.title;
    $("detailDesc").textContent = item.description || "";
    const statusBox = $("detailServerStatuses");
    statusBox.hidden = true;
    statusBox.innerHTML = "";
    const seriesBox = $("detailSeriesBox");
    seriesBox.hidden = true;
    const list = $("detailStreams");
    list.innerHTML = "";
    $("detailModal").hidden = false;
    pushLayer("detail");

    if (Array.isArray(item.streams) && item.streams.length > 0 && !item.url?.startsWith("cm://")) {
      const streams = getPlayableCatalogStreams(item);
      if (!streams.length) {
        list.innerHTML = '<p class="modal-note">No matching streams for this quality filter.</p>';
        return;
      }
      renderStreamCards(list, item, streams);
      return;
    }

    if (!state.apiReady || !item.url) {
      list.innerHTML = '<p class="modal-note">Local API server not running. Run start.bat or python server.py.</p>';
      return;
    }

    if (isSeriesItem(item) && item.url.startsWith("cm://")) {
      list.innerHTML = '<p class="loading-note">Loading seasons &amp; episodes…</p>';
      try {
        const data = await apiJson(`/api/detail?url=${encodeURIComponent(item.url)}&site=cinemeta&metaOnly=1`);
        if (data.poster) $("detailPoster").src = data.poster;
        if (data.title) $("detailTitle").textContent = data.title;
        if (data.synopsis) $("detailDesc").textContent = data.synopsis;
        const seasons = data.seasons || [];
        const episodes = data.episodes || [];
        if (seasons.length && episodes.length) {
          const meta = {
            url: item.url,
            title: data.title || item.title,
            poster: data.poster || item.poster,
            seasons,
            episodes
          };
          state.seriesMeta = meta;
          state.selectedSeason = seasons[0];
          list.innerHTML = "";
          seriesBox.hidden = false;
          const renderDetailSeason = (sn) => {
            state.selectedSeason = sn;
            renderSeasonEpisodePicker(
              $("detailSeasonSelect"),
              $("detailEpisodeList"),
              meta,
              sn,
              renderDetailSeason,
              (ep) => playSeriesEpisode(meta, ep.season, ep.episode)
            );
          };
          renderDetailSeason(seasons[0]);
          return;
        }
      } catch (e) {
        list.innerHTML = `<p class="modal-note">Could not load episodes: ${e.message}</p>`;
        return;
      }
    }

    list.innerHTML = `<p class="loading-note">${item.url.startsWith("cm://") ? "Searching all 7 servers for 1080p streams…" : "Loading server links…"}</p>`;
    try {
      const data = await apiJson(
        `/api/detail?url=${encodeURIComponent(item.url)}&site=${encodeURIComponent(item.siteId || "")}`
      );
      if (data.poster) $("detailPoster").src = data.poster;
      if (data.title) $("detailTitle").textContent = data.title;
      if (data.synopsis) $("detailDesc").textContent = data.synopsis;
      if (data.year || (data.genres && data.genres.length)) {
        $("detailMeta").textContent = [data.year, (data.genres || []).join(" / "), data.siteName || "Discover"]
          .filter(Boolean)
          .join("  •  ");
      }

      if (Array.isArray(data.seasons) && data.seasons.length && Array.isArray(data.episodes) && data.episodes.length) {
        const meta = {
          url: item.url,
          siteId: data.siteId || item.siteId || "cinemeta",
          title: data.title || item.title,
          poster: data.poster || item.poster,
          seasons: data.seasons,
          episodes: data.episodes
        };
        state.seriesMeta = meta;
        state.currentEpisode = null;
        state.selectedSeason = data.seasons[0];
        list.innerHTML = "";
        seriesBox.hidden = false;
        const renderDetailSeason = (sn) => {
          state.selectedSeason = sn;
          renderSeasonEpisodePicker(
            $("detailSeasonSelect"),
            $("detailEpisodeList"),
            meta,
            sn,
            renderDetailSeason,
            (ep) => playSeriesEpisode(meta, ep.season, ep.episode)
          );
        };
        renderDetailSeason(data.seasons[0]);
        return;
      }

      if (Array.isArray(data.serverStatuses) && data.serverStatuses.length) {
        statusBox.hidden = false;
        statusBox.innerHTML = "";
        data.serverStatuses.forEach((st) => {
          const pill = document.createElement("span");
          pill.className = `status-pill ${st.count > 0 ? "ok" : (st.error ? "err" : "")}`;
          pill.textContent = st.error ? `${st.siteName}: err` : `${st.siteName}: ${st.count}`;
          statusBox.appendChild(pill);
        });
      }

      const allServers = data.servers || [];
      if (!allServers.length) {
        list.innerHTML = '<p class="modal-note">No mirrors found on configured servers for this title.</p>';
        return;
      }

      // App-style verified links list: scan ALL qualities (4K, 1080p, 720p, 480p) across all servers,
      // except South Movies tab which remains strictly 1080p verified only.
      const strictSouth1080 = isSouthItem(item) || state.catalogTab === "south";
      const scanOnly1080 = strictSouth1080;
      list.innerHTML = `<p class="loading-note">Scanning all servers for verified working ${scanOnly1080 ? "1080p " : "4K / 1080p / 720p "}links…</p>`;
      const batchRes = await apiJson("/api/resolve-batch", {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({
          servers: allServers,
          only1080: scanOnly1080,
          maxCheck: 14,
          preferLight: IS_IOS_SAFARI,
          title: data.title || item.title || "",
          year: data.year || item.year || "",
          isSeries: isSeriesItem(item)
        })
      });
      const working = batchRes.streams || [];
      list.innerHTML = "";

      const note = document.createElement("div");
      note.className = "modal-note";
      note.style.marginBottom = "8px";
      const skipTxt = batchRes.skippedChallenge ? ` · skipped ${batchRes.skippedChallenge} Turnstile link(s)` : "";
      note.textContent = working.length
        ? `Found ${working.length} verified working link(s) across servers (checked ${batchRes.checkedCount} mirror(s)${skipTxt}). Tap any link to play:`
        : `No verified working links found (checked ${batchRes.checkedCount} mirror(s)${skipTxt}).`;
      list.appendChild(note);

      if (working.length) {
        const qOf = (s) => {
          const hay = `${s.quality || ""} ${s.fileName || ""} ${s.serverName || ""}`;
          if (/\b(2160p|4k|uhd)\b/i.test(hay)) return "4K";
          if (/\b1080p\b/i.test(hay)) return "1080p";
          if (/\b720p\b/i.test(hay)) return "720p";
          if (/\b480p\b/i.test(hay)) return "480p";
          return "Other";
        };
        const filterRow = document.createElement("div");
        filterRow.className = "chip-bar";
        filterRow.style.marginBottom = "10px";
        const cardsWrap = document.createElement("div");
        cardsWrap.className = "stream-list";
        cardsWrap.style.marginTop = "0";
        const vlcPlBtn = document.createElement("button");
        vlcPlBtn.type = "button";
        vlcPlBtn.className = "btn btn-vlc btn-sm";
        vlcPlBtn.style.marginBottom = "10px";

        const filters = ["All", "4K", "1080p", "720p", "480p"].filter(
          (f) => f === "All" || working.some((s) => qOf(s) === f)
        );
        let activeF = "All";
        const paintFiltered = () => {
          const shown = activeF === "All" ? working : working.filter((s) => qOf(s) === activeF);
          filterRow.querySelectorAll(".chip").forEach((c) => c.classList.toggle("active", c.dataset.qf === activeF));
          vlcPlBtn.hidden = shown.length < 2;
          vlcPlBtn.textContent = `Open All ${shown.length} Links in VLC (Playlist)`;
          vlcPlBtn.onclick = () => launchVlc(shown[0], data.title || item.title, shown);
          renderStreamCards(cardsWrap, item, shown);
        };
        if (filters.length > 1) {
          filters.forEach((f) => {
            const cnt = f === "All" ? working.length : working.filter((s) => qOf(s) === f).length;
            const chip = document.createElement("button");
            chip.type = "button";
            chip.className = `chip${f === activeF ? " active" : ""}`;
            chip.dataset.qf = f;
            chip.textContent = `${f} (${cnt})`;
            chip.onclick = () => {
              activeF = f;
              paintFiltered();
            };
            filterRow.appendChild(chip);
          });
          list.appendChild(filterRow);
        }
        list.appendChild(vlcPlBtn);
        list.appendChild(cardsWrap);
        paintFiltered();
      }

      if (!strictSouth1080) {
        const showRawBtn = document.createElement("button");
        showRawBtn.className = "btn btn-ghost btn-sm";
        showRawBtn.style.marginTop = "12px";
        showRawBtn.textContent = "Show unchecked mirrors manually";
        showRawBtn.onclick = () => {
          list.innerHTML = "";
          renderRawMirrors(list, item, allServers);
        };
        list.appendChild(showRawBtn);
      }
    } catch (e) {
      list.innerHTML = `<p class="modal-note">Could not load details: ${e.message}</p>`;
    }
  }

  function formatTime(sec) {
    if (!Number.isFinite(sec) || sec < 0) return "00:00";
    const s = Math.floor(sec);
    const h = Math.floor(s / 3600);
    const m = Math.floor((s % 3600) / 60);
    const rem = s % 60;
    const pad = (n) => String(n).padStart(2, "0");
    return h > 0 ? `${h}:${pad(m)}:${pad(rem)}` : `${pad(m)}:${pad(rem)}`;
  }

  function showHud() {
    const hud = $("playerHud");
    hud.classList.remove("hidden-hud");
    clearTimeout(state.hudTimer);
    state.hudTimer = setTimeout(() => {
      if (!$("videoEl").paused && $("playerSettingsPanel").hidden) {
        hud.classList.add("hidden-hud");
      }
    }, 3500);
  }

  function showBadge(text) {
    const el = $("seekBadge");
    el.textContent = text;
    el.hidden = false;
    clearTimeout(state.badgeTimer);
    state.badgeTimer = setTimeout(() => { el.hidden = true; }, 1600);
  }

  // 0-100% loading overlay while resolving / buffering / starting a stream.
  // phase "resolve": ramps toward 35% while API searches; phase "start": events push to 100%.
  function _renderStartProgress() {
    const pct = Math.max(0, Math.min(100, Math.round(state.startPct || 0)));
    $("startTimer").textContent = `${pct}%`;
    const fill = $("startBarFill");
    if (fill) fill.style.width = `${pct}%`;
    const el = $("startElapsed");
    if (el) {
      const sec = state.startTimerT0 ? (performance.now() - state.startTimerT0) / 1000 : 0;
      el.textContent = `${sec.toFixed(1)}s`;
    }
    return pct;
  }

  function startStreamTimer(label, sub, phase = "start", reset = true) {
    const overlay = $("startOverlay");
    if (!overlay) return;
    const continuing = !reset && state.startTimer !== null && !overlay.hidden;
    if (!continuing) {
      clearInterval(state.startTimer);
      state.startTimerT0 = performance.now();
      state.startPct = 0;
    }
    state.startPhase = phase || "start";
    if (continuing && state.startPhase !== "resolve") {
      state.startPct = Math.max(state.startPct || 0, 45);
    }
    $("seekBadge").hidden = true;
    clearTimeout(state.badgeTimer);
    $("startLabel").textContent = label || "Starting stream…";
    $("startSub").textContent = sub || "";
    _renderStartProgress();
    overlay.hidden = false;
    if (!continuing) {
      state.startTimer = setInterval(() => {
        if (state.startPhase === "resolve") {
          // Asymptotic toward 40% while servers are searched
          state.startPct += (40 - state.startPct) * 0.05;
        } else {
          // Buffer phase ramp toward 90% if video events are slow
          state.startPct += (90 - state.startPct) * 0.02;
        }
        _renderStartProgress();
      }, 100);
    }
  }

  function setStreamProgress(pct, sub, label) {
    if (state.startTimer === null && $("startOverlay")?.hidden) return;
    state.startPct = Math.max(state.startPct || 0, pct);
    if (sub !== undefined) $("startSub").textContent = sub;
    if (label !== undefined) $("startLabel").textContent = label;
    if (state.startPct >= 40) state.startPhase = "start";
    _renderStartProgress();
  }

  function finishStreamTimer() {
    if (!$("startOverlay") || $("startOverlay").hidden) return 0;
    state.startPct = 100;
    _renderStartProgress();
    const elapsed = state.startTimerT0 ? (performance.now() - state.startTimerT0) / 1000 : 0;
    clearInterval(state.startTimer);
    state.startTimer = null;
    setTimeout(() => {
      if (state.startTimer === null) $("startOverlay").hidden = true;
    }, 350);
    return elapsed;
  }

  function stopStreamTimer() {
    const overlay = $("startOverlay");
    clearInterval(state.startTimer);
    state.startTimer = null;
    if (overlay) overlay.hidden = true;
    return state.startTimerT0 ? (performance.now() - state.startTimerT0) / 1000 : 0;
  }

  function attachSource(url) {
    const video = $("videoEl");
    if (state.hls) {
      state.hls.destroy();
      state.hls = null;
    }
    const isHls = /\.m3u8(\?|$)/i.test(url);
    const nativeHls = Boolean(video.canPlayType && video.canPlayType("application/vnd.apple.mpegurl"));
    if (isHls && IS_IOS_SAFARI && nativeHls) {
      // iOS Safari plays HLS natively via AVPlayer with far fewer stalls than MSE
      video.src = url;
      video.load();
    } else if (isHls && window.Hls && window.Hls.isSupported()) {
      const hls = new window.Hls({ maxBufferLength: 30 });
      hls.loadSource(url);
      hls.attachMedia(video);
      state.hls = hls;
    } else {
      video.src = url;
      video.load();
    }
  }

  function isRemuxStream(url) {
    return url.includes("/api/stream?");
  }

  function currentPlaybackTime() {
    const video = $("videoEl");
    return state.seekOffset + (video.currentTime || 0);
  }

  function totalPlaybackDuration() {
    const video = $("videoEl");
    if (state.mediaDuration > 0) return state.mediaDuration;
    return Number.isFinite(video.duration) && video.duration > 0 ? video.duration : 0;
  }

  function startStreamAt(startSec) {
    const stream = state.currentStreamObj;
    if (!stream) return;
    const clamped = Math.max(0, startSec);
    const playUrl = buildPlayableUrl(stream, state.playbackMode, state.audioIdx, clamped);
    state.seekOffset = isRemuxStream(playUrl) ? clamped : 0;
    const video = $("videoEl");
    $("playerSub").textContent = [
      stream.source || stream.host,
      stream.quality || stream.type,
      state.playbackMode === "transcode" ? "H.264" : (state.playbackMode === "remux" ? "Web Remux" : state.playbackMode)
    ].filter(Boolean).join(" · ");
    const modeLabel = state.playbackMode === "transcode" ? "H.264 Transcode" : (state.playbackMode === "remux" ? "Web Remux" : state.playbackMode);
    const keepRunning = state.startTimer !== null && !$("startOverlay")?.hidden;
    startStreamTimer("Starting stream…", `${stream.host || stream.source || ""} · ${stream.quality || stream.type || ""} · ${modeLabel}`, "start", !keepRunning);
    attachSource(playUrl);
    if (!isRemuxStream(playUrl) && clamped > 1) {
      video.onloadedmetadata = () => {
        if (clamped < video.duration - 5) video.currentTime = clamped;
      };
    } else {
      video.onloadedmetadata = null;
    }
    video.play().catch(() => {});
  }

  async function loadStreamInfo(stream) {
    const row = $("audioTrackRow");
    const sel = $("audioSelect");
    row.hidden = true;
    state.audioTracks = [];
    state.mediaDuration = 0;
    if (!state.apiReady || !stream.proxyUrl) return;
    try {
      const info = await apiJson(
        `/api/stream-info?url=${encodeURIComponent(stream.url)}&referer=${encodeURIComponent(stream.referer || "")}`
      );
      if (state.currentStreamObj !== stream) return;
      if (info.durationSec > 0) state.mediaDuration = info.durationSec;
      const tracks = info.audioTracks || [];
      state.audioTracks = tracks;
      if (tracks.length > 1) {
        sel.innerHTML = "";
        tracks.forEach((t) => {
          const opt = document.createElement("option");
          opt.value = String(t.index);
          opt.textContent = t.label;
          opt.selected = t.index === state.audioIdx;
          sel.appendChild(opt);
        });
        row.hidden = false;
      }
      if (info.videoCodec) {
        $("playerSub").textContent += ` · ${info.videoCodec.toUpperCase()}`;
      }
    } catch {}
  }

  function openPlayer(item, streams, streamIdx, mode = (IS_IOS_SAFARI ? "remux" : "direct")) {
    const list = streams && streams.length ? streams : getPlayableCatalogStreams(item);
    const stream = list[streamIdx] || list[0];
    if (!stream) {
      openDetail(item);
      return;
    }
    state.selectedItem = item;
    state.activeStreams = list;
    state.selectedStreamIdx = list.indexOf(stream);
    state.currentStreamObj = stream;
    state.playbackMode = mode;
    state._triedProxyFallback = false;
    state._triedRemuxFallback = false;
    state._triedTranscodeFallback = false;
    state.audioIdx = 0;
    state.seekOffset = 0;
    state.mediaDuration = 0;

    $("playerTitle").textContent = item.title;
    $("playbackModeSelect").value = mode;
    $("playerSettingsPanel").hidden = true;

    const sel = $("streamSelect");
    sel.innerHTML = "";
    list.forEach((s, idx) => {
      const opt = document.createElement("option");
      opt.value = String(idx);
      opt.textContent = [s.source || s.host, s.quality || s.type, s.sizeLabel].filter(Boolean).join(" · ");
      opt.selected = idx === state.selectedStreamIdx;
      sel.appendChild(opt);
    });
    state.all1080LoadedFor = "";
    renderSettings1080List();
    renderExternalButtons($("playerExtLinks"), stream.url, stream.proxyUrl);

    const saved = loadProgress()[item.id || item.url];
    const startAt = saved && saved.currentTime > 10 ? saved.currentTime : 0;
    $("playerModal").hidden = false;
    document.body.classList.add("player-open");
    pushLayer("player");
    updateSeriesPlayerControls();
    showHud();
    startStreamAt(startAt);
    // Delay metadata probe slightly so it doesn't compete with /api/stream startup on 512 MB containers
    setTimeout(() => {
      if (state.currentStreamObj === stream && !$("playerModal").hidden) {
        loadStreamInfo(stream);
      }
    }, 2200);
  }

  function exitAnyFullscreen(videoEl) {
    try {
      if (document.fullscreenElement) {
        document.exitFullscreen?.().catch(() => {});
      } else if (document.webkitFullscreenElement) {
        document.webkitExitFullscreen?.();
      }
    } catch {}
    try {
      if (videoEl && videoEl.webkitDisplayingFullscreen) {
        videoEl.webkitExitFullscreen?.();
      }
    } catch {}
    try {
      if (screen.orientation && screen.orientation.unlock) {
        screen.orientation.unlock();
      }
    } catch {}
  }

  function syncStreamSelectOptions() {
    const sel = $("streamSelect");
    if (!sel) return;
    sel.innerHTML = "";
    state.activeStreams.forEach((s, idx) => {
      const opt = document.createElement("option");
      opt.value = String(idx);
      opt.textContent = [s.source || s.host, s.quality || s.type, s.sizeLabel].filter(Boolean).join(" · ");
      opt.selected = idx === state.selectedStreamIdx;
      sel.appendChild(opt);
    });
  }

  function renderSettings1080List() {
    const listEl = $("all1080List");
    const stEl = $("all1080Status");
    const plBtn = $("openVlcPlaylistBtn");
    if (!listEl || !stEl) return;
    listEl.innerHTML = "";
    const streams = state.activeStreams || [];
    if (plBtn) {
      plBtn.hidden = streams.length < 2;
      plBtn.textContent = `Open All ${streams.length} in VLC (Playlist)`;
      plBtn.onclick = () => launchVlc(streams[state.selectedStreamIdx] || streams[0], state.selectedItem?.title || "TimoStream", streams);
    }
    if (!streams.length) {
      stEl.textContent = state.all1080Loading ? "Scanning all servers for working 1080p links…" : "No verified 1080p links loaded yet.";
      return;
    }
    const sources = new Set(streams.map((s) => s.source || s.host).filter(Boolean));
    if (!state.all1080Loading) {
      stEl.textContent = `${streams.length} working link${streams.length === 1 ? "" : "s"} from ${sources.size} server${sources.size === 1 ? "" : "s"}${IS_IOS_SAFARI ? " (lightest GB first)" : ""}.`;
    }
    streams.forEach((s, idx) => {
      const row = document.createElement("div");
      row.className = `settings-link-item ${idx === state.selectedStreamIdx ? "active" : ""}`;
      const title = document.createElement("div");
      title.className = "settings-link-title";
      title.textContent = `${idx === state.selectedStreamIdx ? "✓ " : ""}${s.source || s.host || "Server"} · ${s.quality || "1080p"}${s.sizeLabel ? " · " + s.sizeLabel : ""}`;
      const meta = document.createElement("div");
      meta.className = "settings-link-meta";
      meta.textContent = [s.fileName || s.serverName, s.codecHint ? s.codecHint.toUpperCase() : "", s.latencyMs > 0 ? `${s.latencyMs}ms` : ""].filter(Boolean).join(" · ");
      const acts = document.createElement("div");
      acts.className = "settings-link-actions";
      const playBtn = document.createElement("button");
      playBtn.type = "button";
      playBtn.className = "btn btn-primary btn-sm";
      playBtn.textContent = idx === state.selectedStreamIdx ? "Playing" : "Play";
      playBtn.onclick = () => {
        const cur = currentPlaybackTime();
        state.selectedStreamIdx = idx;
        state.currentStreamObj = s;
        state._triedProxyFallback = false;
        state._triedRemuxFallback = false;
        state._triedTranscodeFallback = false;
        syncStreamSelectOptions();
        renderSettings1080List();
        renderExternalButtons($("playerExtLinks"), s.url, s.proxyUrl);
        startStreamAt(cur);
        loadStreamInfo(s);
        showBadge(`Switched: ${s.source || s.host} (${s.sizeLabel || s.quality || "1080p"})`);
      };
      const vlcLink = document.createElement("a");
      vlcLink.className = "btn btn-vlc btn-sm";
      vlcLink.href = vlcDeepLink(s.url);
      vlcLink.textContent = "VLC";
      vlcLink.onclick = (ev) => {
        ev.preventDefault();
        launchVlc(s, state.selectedItem?.title || "Video");
      };
      acts.append(playBtn, vlcLink);
      row.append(title, meta, acts);
      listEl.appendChild(row);
    });
  }

  async function loadAll1080LinksForCurrent(force = false) {
    const item = state.selectedItem;
    if (!state.apiReady || !item || !item.url || state.all1080Loading) return;
    if (Array.isArray(item.streams) && item.streams.length && !item.url.startsWith("cm://")) return;
    const key = `${item.url}|${state.currentEpisode ? `${state.currentEpisode.season}x${state.currentEpisode.episode}` : "movie"}`;
    if (!force && state.all1080LoadedFor === key) return;

    state.all1080Loading = true;
    const stEl = $("all1080Status");
    const btn = $("loadAll1080Btn");
    const t0 = performance.now();
    const tick = setInterval(() => {
      if (stEl && state.all1080Loading) {
        const sec = ((performance.now() - t0) / 1000).toFixed(1);
        stEl.textContent = `Scanning servers for verified 1080p links… (${sec}s)`;
      }
    }, 500);
    if (stEl) stEl.textContent = "Scanning servers for verified 1080p links…";
    if (btn) { btn.disabled = true; btn.textContent = "Scanning…"; }
    const ac = new AbortController();
    const abortTimer = setTimeout(() => { try { ac.abort(); } catch {} }, 26000);
    try {
      const det = await apiJson(`/api/detail?url=${encodeURIComponent(item.url)}&site=${encodeURIComponent(item.siteId || "")}`, { signal: ac.signal });
      const allServers = det.servers || [];
      if (!allServers.length) {
        if (stEl) stEl.textContent = "No additional mirrors found across servers.";
        state.all1080LoadedFor = key;
        return;
      }
      const batchBody = {
        servers: allServers,
        only1080: true,
        maxCheck: 10,
        preferLight: IS_IOS_SAFARI,
        title: det.title || item.title || "",
        year: det.year || item.year || "",
        isSeries: Boolean(state.currentEpisode || isSeriesItem(item))
      };
      if (state.currentEpisode) {
        batchBody.season = state.currentEpisode.season;
        batchBody.episode = state.currentEpisode.episode;
      }
      const batchRes = await apiJson("/api/resolve-batch", {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        signal: ac.signal,
        body: JSON.stringify(batchBody)
      });
      if (state.selectedItem !== item) return;
      const found = batchRes.streams || [];
      const curUrl = state.currentStreamObj?.url || "";
      const merged = [];
      const seen = new Set();
      if (state.currentStreamObj && curUrl) {
        merged.push(state.currentStreamObj);
        seen.add(curUrl);
      }
      for (const s of found) {
        if (!s || !s.url || seen.has(s.url)) continue;
        seen.add(s.url);
        merged.push(s);
      }
      // Keep current stream selected, while keeping all working 1080p links sorted cleanly
      state.activeStreams = merged;
      state.selectedStreamIdx = curUrl ? Math.max(0, merged.findIndex((x) => x.url === curUrl)) : 0;
      state.all1080LoadedFor = key;
      syncStreamSelectOptions();
      renderSettings1080List();
      const elapsed = ((performance.now() - t0) / 1000).toFixed(1);
      if (stEl) {
        stEl.textContent = `Showing ${merged.length} verified working 1080p link${merged.length === 1 ? "" : "s"} in ${elapsed}s (checked ${batchRes.checkedCount || 0} mirror${batchRes.checkedCount === 1 ? "" : "s"}).`;
      }
    } catch (e) {
      if (stEl) {
        stEl.textContent = e && e.name === "AbortError"
          ? "Scan timed out (26s) — try Refresh."
          : `Scan error: ${e.message || "failed"}`;
      }
    } finally {
      clearInterval(tick);
      clearTimeout(abortTimer);
      state.all1080Loading = false;
      if (btn) { btn.disabled = false; btn.textContent = "Refresh"; }
    }
  }

  function _closePlayerInternal() {
    state.playRequestId++;
    cancelNextEpCountdown();
    clearTimeout(state.nextEpPrewarmTimer);
    const video = $("videoEl");
    if (state.selectedItem) {
      saveProgress(state.selectedItem.id || state.selectedItem.url, currentPlaybackTime(), totalPlaybackDuration());
    }
    stopStreamTimer();
    exitAnyFullscreen(video);
    video.pause();
    video.removeAttribute("src");
    video.load();
    if (state.hls) {
      state.hls.destroy();
      state.hls = null;
    }
    state.currentStreamObj = null;
    $("playerSettingsPanel").hidden = true;
    $("playerEpisodesPanel").hidden = true;
    $("playerModal").hidden = true;
    document.body.classList.remove("player-open");
    const restoreY = state.savedScrollY;
    render();
    requestAnimationFrame(() => {
      window.dispatchEvent(new Event("resize"));
      if (restoreY > 0) window.scrollTo(0, restoreY);
    });
  }

  function closePlayer() {
    if (popUiLayer("player")) return;
    _closePlayerInternal();
  }

  function seekBy(delta) {
    const dur = totalPlaybackDuration();
    const target = Math.max(0, dur > 0 ? Math.min(dur - 2, currentPlaybackTime() + delta) : currentPlaybackTime() + delta);
    const video = $("videoEl");
    if (isRemuxStream(video.currentSrc || video.src || "")) {
      startStreamAt(target);
    } else if (Number.isFinite(video.duration)) {
      video.currentTime = target;
    }
    showBadge(`${delta > 0 ? "+" : ""}${delta}s · ${formatTime(target)}`);
    showHud();
  }

  function openCatalogManager() {
    $("catalogEditor").value = JSON.stringify({ items: state.catalog }, null, 2);
    $("catalogStatus").textContent = "";
    $("catalogModal").hidden = false;
    pushLayer("catalog");
  }

  function shortPingError(ping) {
    if (!ping) return "";
    if (ping.challenge) return "challenge";
    const raw = String(ping.error || "").trim();
    if (!raw) return ping.statusCode ? `HTTP ${ping.statusCode}` : "unreachable";
    if (raw === "challenge_required") return "challenge";
    const low = raw.toLowerCase();
    if (low.includes("timeout") || low.includes("timed out")) return "timeout";
    if (low.includes("dns") || low.includes("getaddrinfo") || low.includes("resolve")) return "DNS error";
    if (low.includes("ssl") || low.includes("certificate")) return "SSL error";
    if (raw.length > 28) return `${raw.slice(0, 27)}…`;
    return raw;
  }

  function makeStatusPill(variant, text) {
    const pill = document.createElement("span");
    pill.className = `status-pill ${variant}`;
    const dot = document.createElement("span");
    dot.className = "status-dot";
    dot.setAttribute("aria-hidden", "true");
    pill.append(dot, document.createTextNode(text));
    return pill;
  }

  function updateServersNavIndicator() {
    const btn = $("openServersBtn");
    const dot = $("serversNavDot");
    const badge = $("serversNavBadge");
    if (!btn || !dot || !badge) return;
    if (!state.apiReady || !state.isAdmin || !state.sites.length) {
      dot.hidden = true;
      badge.hidden = true;
      btn.title = "Servers";
      btn.setAttribute("aria-label", "Manage Servers");
      return;
    }
    const total = state.sites.length;
    const pinged = state.sites.filter((s) => Boolean(state.sitePings[s.id]));
    const activeCount = pinged.filter((s) => state.sitePings[s.id].ok).length;
    const inactiveSites = pinged.filter((s) => !state.sitePings[s.id].ok);
    const anyChecking = state.sitePingsLoading || Object.values(state.sitePingingIds).some(Boolean);

    if (anyChecking && !pinged.length) {
      dot.className = "nav-status-dot checking";
      dot.hidden = false;
      badge.hidden = true;
      btn.title = "Checking servers…";
      btn.setAttribute("aria-label", "Servers (checking status)");
      return;
    }
    if (!pinged.length) {
      dot.hidden = true;
      badge.hidden = true;
      return;
    }
    if (inactiveSites.length > 0) {
      dot.hidden = true;
      badge.className = "nav-status-badge";
      badge.textContent = String(inactiveSites.length);
      badge.hidden = false;
      const downNames = inactiveSites.map((s) => s.name).join(", ");
      btn.title = `${inactiveSites.length} Not Active: ${downNames}`;
      btn.setAttribute("aria-label", `Servers: ${inactiveSites.length} not active (${downNames})`);
    } else {
      badge.hidden = true;
      dot.className = anyChecking ? "nav-status-dot checking" : "nav-status-dot ok";
      dot.hidden = false;
      btn.title = `All ${activeCount}/${total} servers Active`;
      btn.setAttribute("aria-label", `Servers: ${activeCount} of ${total} active`);
    }
  }

  function renderServerConfigModal() {
    updateServersNavIndicator();
    const lanNote = $("lanUrlsNote");
    if (!state.apiReady) {
      lanNote.textContent = "Local Python server is offline. Run D:\\Tattu\\TimoStreamWeb\\start.bat.";
    } else if (state.lanUrls.length) {
      lanNote.textContent = "Open on phone (same Wi-Fi): ";
      state.lanUrls.forEach((u, idx) => {
        if (idx > 0) lanNote.appendChild(document.createTextNode("  ·  "));
        const code = document.createElement("code");
        code.textContent = u;
        lanNote.appendChild(code);
      });
    } else {
      lanNote.textContent = "Local server online.";
    }

    const summary = $("serversSummaryBar");
    if (summary) {
      summary.innerHTML = "";
      if (state.apiReady && state.sites.length) {
        const pinged = state.sites.filter((s) => Boolean(state.sitePings[s.id]));
        const activeCount = pinged.filter((s) => state.sitePings[s.id].ok).length;
        const inactiveCount = pinged.filter((s) => !state.sitePings[s.id].ok).length;
        if (state.sitePingsLoading && !pinged.length) {
          summary.appendChild(makeStatusPill("pending", "Checking all servers…"));
        } else if (pinged.length) {
          summary.appendChild(makeStatusPill("ok", `Active: ${activeCount}`));
          summary.appendChild(makeStatusPill(inactiveCount > 0 ? "err" : "ok", `Not Active: ${inactiveCount}`));
          if (inactiveCount > 0) {
            const note = document.createElement("span");
            note.className = "servers-summary-note";
            note.textContent = "Update the URL for any Not Active server below.";
            summary.appendChild(note);
          }
        } else {
          summary.appendChild(makeStatusPill("pending", "Not checked yet"));
        }
      }
    }

    const box = $("serverConfigList");
    box.innerHTML = "";
    for (const s of state.sites) {
      const ping = state.sitePings[s.id];
      const checking = Boolean(state.sitePingingIds[s.id]) || (state.sitePingsLoading && !ping);
      const isInactive = Boolean(!checking && ping && !ping.ok);

      const row = document.createElement("div");
      row.className = `server-config-row${isInactive ? " is-inactive" : ""}`;
      const head = document.createElement("div");
      head.className = "server-config-head";
      const title = document.createElement("strong");
      title.textContent = `${s.name} (${s.searchType}/${s.pageFormat})`;

      let pill;
      if (checking) {
        pill = makeStatusPill("pending", "Checking…");
      } else if (ping) {
        if (ping.ok) {
          pill = makeStatusPill("ok", `Active · ${ping.latencyMs}ms`);
        } else {
          const reason = shortPingError(ping);
          pill = makeStatusPill("err", reason ? `Not Active · ${reason}` : "Not Active");
        }
      } else {
        pill = makeStatusPill("", s.overridden ? "Custom URL" : "Checking…");
      }
      head.append(title, pill);

      const form = document.createElement("div");
      form.className = "server-domain-form";
      const inp = document.createElement("input");
      inp.type = "url";
      inp.value = s.baseUrl;
      inp.placeholder = "https://domain.example";
      const saveBtn = document.createElement("button");
      saveBtn.className = "btn btn-ghost btn-sm";
      saveBtn.textContent = "Save Domain";
      saveBtn.onclick = async () => {
        const nextUrl = inp.value.trim();
        saveBtn.disabled = true;
        saveBtn.textContent = "Saving…";
        try {
          await apiJson("/api/sites/override", {
            method: "POST",
            headers: { "Content-Type": "application/json", ...adminHeaders() },
            body: JSON.stringify({ id: s.id, baseUrl: nextUrl })
          });
          state.sites = (await apiJson("/api/sites", { headers: adminHeaders() })).sites || state.sites;
          $("serversStatus").textContent = `Saved ${s.name} URL. Checking status…`;
          renderSourceBar();
          await pingSingleServer(s.id, s.name);
        } catch (e) {
          $("serversStatus").textContent = `Error: ${e.message}`;
        } finally {
          saveBtn.disabled = false;
          saveBtn.textContent = "Save Domain";
        }
      };
      form.append(inp, saveBtn);
      row.append(head);
      if (isInactive) {
        const hint = document.createElement("div");
        hint.className = "server-inactive-hint";
        hint.textContent = "This server is not active right now. Change the URL below and click Save Domain to re-check.";
        row.appendChild(hint);
      }
      row.appendChild(form);
      box.appendChild(row);
    }
  }

  async function pingSingleServer(siteId, siteName = "") {
    if (!state.apiReady || !state.isAdmin || !siteId) return;
    state.sitePingingIds[siteId] = true;
    renderServerConfigModal();
    try {
      const data = await apiJson(`/api/sites/ping?id=${encodeURIComponent(siteId)}`, { headers: adminHeaders() });
      const res = (data.results || [])[0];
      if (res) {
        state.sitePings[res.id] = res;
        state.sitePingsAt = Date.now();
        const label = res.name || siteName || siteId;
        $("serversStatus").textContent = res.ok
          ? `${label} is Active (${res.latencyMs}ms).`
          : `${label} is Not Active (${shortPingError(res)}).`;
      }
    } catch (e) {
      $("serversStatus").textContent = `Check failed: ${e.message}`;
    } finally {
      delete state.sitePingingIds[siteId];
      renderServerConfigModal();
    }
  }

  async function pingAllServers(opts = {}) {
    if (!state.apiReady || !state.isAdmin || state.sitePingsLoading) return;
    const silent = Boolean(opts && opts.silent);
    state.sitePingsLoading = true;
    const btn = $("pingServersBtn");
    if (btn) {
      btn.disabled = true;
      btn.textContent = "Checking…";
    }
    if (!silent && $("serversStatus")) {
      $("serversStatus").textContent = `Checking all ${state.sites.length || 7} configured servers…`;
    }
    updateServersNavIndicator();
    if ($("serversModal") && !$("serversModal").hidden) {
      renderServerConfigModal();
    }
    try {
      const data = await apiJson("/api/sites/ping", { headers: adminHeaders() });
      const results = data.results || [];
      for (const r of results) state.sitePings[r.id] = r;
      state.sitePingsAt = Date.now();
      const activeCount = results.filter((r) => r.ok).length;
      const inactiveCount = results.length - activeCount;
      if ($("serversStatus") && (!silent || !$("serversModal").hidden)) {
        $("serversStatus").textContent = inactiveCount > 0
          ? `${activeCount}/${results.length} Active · ${inactiveCount} Not Active.`
          : `All ${activeCount}/${results.length} servers are Active.`;
      }
    } catch (e) {
      if (!silent && $("serversStatus")) {
        $("serversStatus").textContent = `Check failed: ${e.message}`;
      }
    } finally {
      state.sitePingsLoading = false;
      if (btn) {
        btn.disabled = false;
        btn.textContent = "Ping All Servers";
      }
      updateServersNavIndicator();
      if ($("serversModal") && !$("serversModal").hidden) {
        renderServerConfigModal();
      }
    }
  }

  function hideSuggestions() {
    const box = $("searchSuggestBox");
    if (box) box.hidden = true;
    state.suggestActiveIdx = -1;
  }

  function escapeHtml(str) {
    return String(str || "")
      .replace(/&/g, "&amp;")
      .replace(/</g, "&lt;")
      .replace(/>/g, "&gt;")
      .replace(/"/g, "&quot;");
  }

  function highlightMatch(title, q) {
    const safeTitle = escapeHtml(title);
    const tq = (q || "").trim();
    if (!tq) return safeTitle;
    const esc = tq.replace(/[.*+?^${}()|[\]\\]/g, "\\$&");
    try {
      return safeTitle.replace(new RegExp(`(${esc})`, "i"), "<mark>$1</mark>");
    } catch {
      return safeTitle;
    }
  }

  function localInstantSuggest(q) {
    const qn = q.toLowerCase().replace(/[^a-z0-9\s]/g, " ").replace(/\s+/g, " ").trim();
    if (qn.length < 2) return [];
    const seen = new Set();
    const pool = [];
    for (const row of state.discoverRows || []) {
      for (const it of row.items || []) {
        if (!it || !it.id || seen.has(it.id)) continue;
        seen.add(it.id);
        pool.push(it);
      }
    }
    for (const it of state.hitWallItems || []) {
      if (!it || !it.id || seen.has(it.id)) continue;
      seen.add(it.id);
      pool.push(it);
    }
    const wantSeries = state.catalogTab === "series";
    const wantMovie = state.catalogTab === "movie" || state.catalogTab === "south";
    if (state.catalogTab === "south") {
      pool.length = 0;
      for (const it of state.southMoviesItems || []) {
        if (it && it.id) pool.push(it);
      }
    }
    const qt = qn.split(" ");
    const scored = [];
    for (const it of pool) {
      if (wantSeries && !isSeriesItem(it)) continue;
      if (wantMovie && isSeriesItem(it)) continue;
      const tn = (it.title || "").toLowerCase().replace(/[^a-z0-9\s]/g, " ").replace(/\s+/g, " ").trim();
      if (!tn) continue;
      let sc = 0;
      if (tn === qn) sc = 1000;
      else if (tn.startsWith(qn)) sc = 850;
      else if (qt.length === 1 && tn.split(" ").some((w) => w.startsWith(qn))) sc = 720;
      else if (qt.every((tok) => tn.includes(tok))) sc = 600;
      if (sc > 0) {
        sc += (parseFloat(it.rating || "0") || 0) * 10;
        scored.push([sc, it]);
      }
    }
    scored.sort((a, b) => b[0] - a[0]);
    return scored.slice(0, 8).map((x) => x[1]);
  }

  function renderSuggestions(items, q) {
    const box = $("searchSuggestBox");
    if (!box) return;
    state.suggestItems = items || [];
    state.suggestActiveIdx = -1;
    if (!state.suggestItems.length || !(q || "").trim()) {
      box.hidden = true;
      box.innerHTML = "";
      return;
    }
    box.innerHTML = "";
    state.suggestItems.forEach((it, idx) => {
      const btn = document.createElement("button");
      btn.type = "button";
      btn.className = "suggest-item";
      btn.setAttribute("role", "option");
      if (it.poster) {
        const img = document.createElement("img");
        img.className = "suggest-thumb";
        img.src = it.poster;
        img.alt = "";
        img.loading = "lazy";
        btn.appendChild(img);
      }
      const meta = document.createElement("div");
      meta.className = "suggest-meta";
      const t = document.createElement("div");
      t.className = "suggest-title";
      t.innerHTML = highlightMatch(it.title, q);
      const sub = document.createElement("div");
      sub.className = "suggest-sub";
      const isSer = isSeriesItem(it);
      const pill = document.createElement("span");
      pill.className = `suggest-type ${isSer ? "series" : "movie"}`;
      pill.textContent = isSer ? "Series" : "Movie";
      sub.appendChild(pill);
      const extra = [it.year, it.rating ? `★ ${it.rating}` : ""].filter(Boolean).join(" · ");
      if (extra) {
        const sp = document.createElement("span");
        sp.textContent = extra;
        sub.appendChild(sp);
      }
      meta.append(t, sub);
      btn.appendChild(meta);
      btn.onmousedown = (e) => {
        e.preventDefault();
        hideSuggestions();
        if (state.autoPlayClick) autoPlayBest1080(it);
        else openDetail(it);
      };
      btn.onmouseenter = () => {
        state.suggestActiveIdx = idx;
        box.querySelectorAll(".suggest-item").forEach((el, i) => el.classList.toggle("active", i === idx));
      };
      box.appendChild(btn);
    });
    box.hidden = false;
  }

  async function fetchLiveSuggestions(q) {
    const trimmed = (q || "").trim();
    if (!state.apiReady || trimmed.length < 2 || state.catalogTab === "south") {
      if (trimmed.length < 2) hideSuggestions();
      return;
    }
    if (state.suggestAbort) {
      try { state.suggestAbort.abort(); } catch {}
    }
    const ac = new AbortController();
    state.suggestAbort = ac;
    const typeParam = state.source === "discover" ? state.catalogTab : "all";
    try {
      const res = await fetch(
        `/api/suggest?q=${encodeURIComponent(trimmed)}&type=${encodeURIComponent(typeParam)}`,
        { signal: ac.signal, cache: "no-store" }
      );
      if (!res.ok) return;
      const data = await res.json();
      if (state.search.trim() !== trimmed) return;
      if ($("searchInput") === document.activeElement) {
        renderSuggestions(data.items || [], trimmed);
      }
    } catch {}
  }

  function wireEvents() {
    $("brandHomeBtn").onclick = () => {
      state.view = "home";
      state.catalogTab = "all";
      state.search = "";
      $("searchInput").value = "";
      state.searchGroups = [];
      pushBrowseState(false);
      loadActiveSource();
    };
    document.querySelectorAll("#topCatTabs .cat-tab").forEach((btn) => {
      btn.onclick = () => {
        const cat = btn.dataset.cat || "all";
        state.catalogTab = cat;
        state.source = "discover";
        state.view = "home";
        if (cat === "south") {
          state.search = "";
          $("searchInput").value = "";
          state.searchGroups = [];
          loadSouthMovies(false);
        } else if (cat === "series" && state.hitWallType !== "series") {
          state.hitWallType = "series";
          loadMoreHits(true);
        } else if (cat === "movie" && state.hitWallType !== "movie") {
          state.hitWallType = "movie";
          loadMoreHits(true);
        }
        pushBrowseState(false);
        render();
        window.scrollTo(0, 0);
      };
    });
    document.querySelectorAll(".nav-btn[data-view]").forEach((btn) => {
      btn.onclick = () => {
        state.view = btn.dataset.view;
        if (state.view === "search") $("searchInput").focus();
        pushBrowseState(false);
        render();
      };
    });
    $("openCatalogBtn").onclick = openCatalogManager;
    $("openServersBtn").onclick = () => {
      if (!state.isAdmin) return;
      $("serversStatus").textContent = "";
      renderServerConfigModal();
      $("serversModal").hidden = false;
      pushLayer("servers");
      if (state.apiReady && (!state.sitePingsAt || Date.now() - state.sitePingsAt > 60000)) {
        pingAllServers({ silent: false });
      }
    };
    $("pingServersBtn").onclick = () => pingAllServers({ silent: false });
    $("hitTabMovies").onclick = () => {
      if (state.hitWallType === "movie") return;
      state.hitWallType = "movie";
      loadMoreHits(true);
    };
    $("hitTabSeries").onclick = () => {
      if (state.hitWallType === "series") return;
      state.hitWallType = "series";
      loadMoreHits(true);
    };
    $("loadMoreHitsBtn").onclick = () => loadMoreHits(false);
    if ("IntersectionObserver" in window && $("hitWallSentinel")) {
      const io = new IntersectionObserver((entries) => {
        if (entries.some((e) => e.isIntersecting) && state.source === "discover" && state.view === "home" && !state.search.trim() && state.catalogTab !== "south") {
          loadMoreHits(false);
        }
      }, { rootMargin: "320px" });
      io.observe($("hitWallSentinel"));
    }

    $("searchInput").oninput = (e) => {
      state.search = e.target.value;
      if (state.view === "recent") state.view = "home";
      pushBrowseState(true);
      if (state.apiReady && state.source !== "catalog") {
        // 0ms instant preview from local cached catalog rows!
        if (state.search.trim().length >= 2) {
          const instant = localInstantSuggest(state.search);
          if (instant.length) renderSuggestions(instant, state.search);
        } else {
          hideSuggestions();
        }
        // Fast 120ms fuzzy backend autocomplete (/api/suggest)
        clearTimeout(state.suggestTimer);
        state.suggestTimer = setTimeout(() => fetchLiveSuggestions(state.search), 120);
        // Full search grid update
        clearTimeout(state.searchTimer);
        state.searchTimer = setTimeout(() => runLiveSearch(state.search), 420);
      } else {
        hideSuggestions();
        render();
      }
    };
    $("searchInput").onkeydown = (e) => {
      const box = $("searchSuggestBox");
      const open = box && !box.hidden && state.suggestItems.length > 0;
      if (e.key === "ArrowDown" && open) {
        e.preventDefault();
        state.suggestActiveIdx = (state.suggestActiveIdx + 1) % state.suggestItems.length;
        box.querySelectorAll(".suggest-item").forEach((el, i) => el.classList.toggle("active", i === state.suggestActiveIdx));
      } else if (e.key === "ArrowUp" && open) {
        e.preventDefault();
        state.suggestActiveIdx = state.suggestActiveIdx <= 0 ? state.suggestItems.length - 1 : state.suggestActiveIdx - 1;
        box.querySelectorAll(".suggest-item").forEach((el, i) => el.classList.toggle("active", i === state.suggestActiveIdx));
      } else if (e.key === "Enter") {
        if (open && state.suggestActiveIdx >= 0) {
          e.preventDefault();
          const chosen = state.suggestItems[state.suggestActiveIdx];
          hideSuggestions();
          if (chosen) {
            if (state.autoPlayClick) autoPlayBest1080(chosen);
            else openDetail(chosen);
          }
        } else {
          hideSuggestions();
          clearTimeout(state.searchTimer);
          runLiveSearch(state.search);
        }
      } else if (e.key === "Escape") {
        hideSuggestions();
      }
    };
    $("searchInput").onblur = () => {
      setTimeout(hideSuggestions, 160);
    };
    $("searchInput").onfocus = () => {
      if (state.apiReady && state.source !== "catalog" && state.search.trim().length >= 2) {
        const instant = localInstantSuggest(state.search);
        if (instant.length) renderSuggestions(instant, state.search);
        fetchLiveSuggestions(state.search);
      }
    };
    $("resetFilterBtn").onclick = () => {
      state.search = "";
      state.langFilter = "all";
      state.genreFilter = "All";
      localStorage.setItem(STORAGE_FILTER, "all");
      $("searchInput").value = "";
      state.searchGroups = [];
      loadActiveSource();
    };
    document.querySelectorAll("[data-close]").forEach((btn) => {
      btn.onclick = () => {
        const id = btn.dataset.close;
        const map = { detailModal: "detail", serversModal: "servers", catalogModal: "catalog" };
        if (map[id] && popUiLayer(map[id])) return;
        $(id).hidden = true;
      };
    });

    const video = $("videoEl");
    $("playerModal").addEventListener("mousemove", showHud);
    $("playerModal").addEventListener("click", (e) => {
      if (e.target === video) showHud();
    });
    $("closePlayerBtn").onclick = closePlayer;
    $("playPauseBtn").onclick = () => {
      if (video.paused) video.play().catch(() => {});
      else video.pause();
      showHud();
    };
    video.onplay = () => { $("playPauseBtn").textContent = "Pause"; showHud(); };
    video.addEventListener("loadedmetadata", () => {
      setStreamProgress(62, "Metadata loaded — buffering…", "Starting stream…");
    });
    video.addEventListener("loadeddata", () => {
      setStreamProgress(78, "First frames decoded — buffering…", "Starting stream…");
    });
    video.addEventListener("canplay", () => {
      setStreamProgress(93, "Ready — starting playback…", "Starting stream…");
    });
    video.onplaying = () => {
      const wasTiming = state.startTimer !== null || !$("startOverlay").hidden;
      setStreamProgress(100, "Playing", "Stream ready");
      const sec = finishStreamTimer();
      if (wasTiming && sec >= 0.05) {
        showBadge(`Stream started in ${sec.toFixed(1)}s`);
        $("playerSub").textContent = `${$("playerSub").textContent} · started in ${sec.toFixed(1)}s`;
      }
    };
    video.onpause = () => { $("playPauseBtn").textContent = "Play"; $("playerHud").classList.remove("hidden-hud"); };
    video.onerror = () => {
      if (!state.currentStreamObj) return;
      const s = state.currentStreamObj;
      // Step 1: If direct CDN failed (CORS/Referer/block), try Range-capable HTTP proxy (no ffmpeg)
      if ((state.playbackMode === "direct" || (state.playbackMode === "remux" && ($("videoEl").currentSrc || "").indexOf("/api/") === -1)) && !state._triedProxyFallback && s.proxyUrl) {
        state._triedProxyFallback = true;
        showBadge("Retrying via Range proxy…");
        state.playbackMode = "proxy";
        $("playbackModeSelect").value = "proxy";
        startStreamAt(currentPlaybackTime());
        return;
      }
      // Step 2: If direct/proxy container isn't playable, try live ffmpeg Web Remux (MP4)
      if ((state.playbackMode === "direct" || state.playbackMode === "proxy") && !state._triedRemuxFallback && s.streamUrl) {
        state._triedRemuxFallback = true;
        showBadge("Retrying in Web Remux (MP4)…");
        state.playbackMode = "remux";
        $("playbackModeSelect").value = "remux";
        startStreamAt(currentPlaybackTime());
        return;
      }
      // Step 3: Otherwise fall back to H.264 Main L4.1 + 48kHz AAC transcode
      if (state.playbackMode !== "transcode" && !state._triedTranscodeFallback && s.streamUrl) {
        state._triedTranscodeFallback = true;
        showBadge("Retrying in H.264 mode…");
        state.playbackMode = "transcode";
        $("playbackModeSelect").value = "transcode";
        startStreamAt(currentPlaybackTime());
      } else {
        stopStreamTimer();
        showBadge("Playback failed — try VLC / Infuse");
      }
    };
    video.ontimeupdate = () => {
      const dur = totalPlaybackDuration();
      const cur = currentPlaybackTime();
      if (dur > 0) {
        $("seekBar").value = String(Math.round((Math.min(cur, dur) / dur) * 1000));
        $("timeLabel").textContent = `${formatTime(cur)} / ${formatTime(dur)}`;
        if (state.selectedItem && Math.floor(cur) % 10 === 0) {
          saveProgress(state.selectedItem.id || state.selectedItem.url, cur, dur);
        }
      } else {
        $("timeLabel").textContent = `${formatTime(cur)} / --:--`;
      }
    };
    $("seekBar").onchange = (e) => {
      const dur = totalPlaybackDuration();
      if (dur <= 0) return;
      const target = (Number(e.target.value) / 1000) * dur;
      if (isRemuxStream(video.currentSrc || video.src || "")) {
        startStreamAt(target);
        showBadge(`Seek → ${formatTime(target)}`);
      } else if (Number.isFinite(video.duration)) {
        video.currentTime = target;
      }
    };
    $("rewBtn").onclick = () => seekBy(-10);
    $("fwdBtn").onclick = () => seekBy(10);
    $("fsBtn").onclick = () => {
      if (document.fullscreenElement || document.webkitFullscreenElement) {
        exitAnyFullscreen(video);
      } else if ($("playerModal").requestFullscreen) {
        $("playerModal").requestFullscreen().catch(() => { video.webkitEnterFullscreen?.(); });
      } else if ($("playerModal").webkitRequestFullscreen) {
        $("playerModal").webkitRequestFullscreen();
      } else if (video.webkitEnterFullscreen) {
        video.webkitEnterFullscreen();
      }
    };
    const syncFsBtn = () => {
      const active = Boolean(document.fullscreenElement || document.webkitFullscreenElement);
      $("fsBtn").textContent = active ? "Exit Fullscreen" : "Fullscreen";
      if (!active && $("playerModal").hidden) {
        window.dispatchEvent(new Event("resize"));
      }
    };
    document.addEventListener("fullscreenchange", syncFsBtn);
    document.addEventListener("webkitfullscreenchange", syncFsBtn);
    $("playerSettingsBtn").onclick = () => {
      const opening = $("playerSettingsPanel").hidden;
      if (opening) {
        if (!$("playerEpisodesPanel").hidden) {
          $("playerEpisodesPanel").hidden = true;
          if (state.layerStack[state.layerStack.length - 1] === "player_episodes") {
            state.layerStack[state.layerStack.length - 1] = "player_settings";
            $("playerSettingsPanel").hidden = false;
            showHud();
            return;
          }
        }
        $("playerSettingsPanel").hidden = false;
        pushLayer("player_settings");
        renderSettings1080List();
        loadAll1080LinksForCurrent(false);
      } else if (!popUiLayer("player_settings")) {
        $("playerSettingsPanel").hidden = true;
      }
      showHud();
    };
    if ($("loadAll1080Btn")) {
      $("loadAll1080Btn").onclick = () => loadAll1080LinksForCurrent(true);
    }
    $("closeSettingsBtn").onclick = () => {
      if (!popUiLayer("player_settings")) $("playerSettingsPanel").hidden = true;
      showHud();
    };
    $("playerEpisodesBtn").onclick = () => {
      const opening = $("playerEpisodesPanel").hidden;
      if (opening) {
        if (!$("playerSettingsPanel").hidden) {
          $("playerSettingsPanel").hidden = true;
          if (state.layerStack[state.layerStack.length - 1] === "player_settings") {
            state.layerStack[state.layerStack.length - 1] = "player_episodes";
            renderPlayerEpisodesDrawer(state.currentEpisode ? state.currentEpisode.season : state.selectedSeason);
            $("playerEpisodesPanel").hidden = false;
            showHud();
            return;
          }
        }
        renderPlayerEpisodesDrawer(state.currentEpisode ? state.currentEpisode.season : state.selectedSeason);
        $("playerEpisodesPanel").hidden = false;
        pushLayer("player_episodes");
      } else if (!popUiLayer("player_episodes")) {
        $("playerEpisodesPanel").hidden = true;
      }
      showHud();
    };
    $("closeEpisodesPanelBtn").onclick = () => {
      if (!popUiLayer("player_episodes")) $("playerEpisodesPanel").hidden = true;
      showHud();
    };
    $("nextEpPlayNowBtn").onclick = () => {
      const t = state.nextEpTarget;
      cancelNextEpCountdown();
      if (t && state.seriesMeta) playSeriesEpisode(state.seriesMeta, t.season, t.episode);
    };
    $("nextEpCancelBtn").onclick = cancelNextEpCountdown;
    video.onended = () => {
      if (state.currentEpisode && getNextEpisode(state.seriesMeta, state.currentEpisode)) {
        startNextEpCountdown();
      }
    };
    $("toggleMuteBtn").onclick = () => {
      video.muted = !video.muted;
      showBadge(video.muted ? "Muted" : "Unmuted");
    };
    $("speedSelect").onchange = (e) => {
      video.playbackRate = Number(e.target.value) || 1;
      showBadge(`Speed: ${video.playbackRate}x`);
    };
    $("playbackModeSelect").onchange = (e) => {
      state.playbackMode = e.target.value;
      startStreamAt(currentPlaybackTime());
      showBadge(`Mode: ${state.playbackMode}`);
    };
    $("audioSelect").onchange = (e) => {
      state.audioIdx = Number(e.target.value) || 0;
      startStreamAt(currentPlaybackTime());
      showBadge("Audio track switched");
    };
    $("streamSelect").onchange = (e) => {
      const idx = Number(e.target.value) || 0;
      const s = state.activeStreams[idx];
      if (!s) return;
      const cur = currentPlaybackTime();
      state.selectedStreamIdx = idx;
      state.currentStreamObj = s;
      state.audioIdx = 0;
      renderExternalButtons($("playerExtLinks"), s.url, s.proxyUrl);
      startStreamAt(cur);
      loadStreamInfo(s);
      showBadge(s.quality || s.source || "Switched");
    };

    $("saveCatalogBtn").onclick = async () => {
      try {
        const parsed = JSON.parse($("catalogEditor").value);
        state.catalog = validateCatalog(parsed);
        localStorage.setItem(STORAGE_CATALOG, JSON.stringify({ items: state.catalog }));
        if (state.apiReady) {
          await apiJson("/api/catalog", {
            method: "POST",
            headers: { "Content-Type": "application/json" },
            body: JSON.stringify({ items: state.catalog })
          }).catch(() => {});
        }
        $("catalogStatus").textContent = `Saved ${state.catalog.length} items.`;
        render();
      } catch (err) {
        $("catalogStatus").textContent = `Invalid JSON: ${err.message}`;
      }
    };
    $("downloadCatalogBtn").onclick = () => {
      const blob = new Blob([$("catalogEditor").value], { type: "application/json" });
      const a = document.createElement("a");
      a.href = URL.createObjectURL(blob);
      a.download = "catalog.json";
      a.click();
      URL.revokeObjectURL(a.href);
    };
    $("resetCatalogBtn").onclick = async () => {
      localStorage.removeItem(STORAGE_CATALOG);
      await initCatalog();
      $("catalogEditor").value = JSON.stringify({ items: state.catalog }, null, 2);
      $("catalogStatus").textContent = "Reset to default catalog.json.";
      render();
    };

    window.addEventListener("popstate", (e) => {
      state.handlingPop = true;
      try {
        // Consume an explicit UI-triggered popUiLayer() first so async history.back()
        // never races ahead and closes the underlying Player modal!
        if (state.pendingPopLayer) {
          const pl = state.pendingPopLayer;
          state.pendingPopLayer = null;
          if (state.layerStack[state.layerStack.length - 1] === pl) state.layerStack.pop();
          if (pl === "player_episodes") { $("playerEpisodesPanel").hidden = true; return; }
          if (pl === "player_settings") { $("playerSettingsPanel").hidden = true; return; }
          if (pl === "player") { _closePlayerInternal(); return; }
          if (pl === "detail") { $("detailModal").hidden = true; return; }
          if (pl === "servers") { $("serversModal").hidden = true; return; }
          if (pl === "catalog") { $("catalogModal").hidden = true; return; }
          return;
        }
        // Always step back exactly ONE open UI layer first
        if (!$("playerEpisodesPanel").hidden) {
          $("playerEpisodesPanel").hidden = true;
          if (state.layerStack[state.layerStack.length - 1] === "player_episodes") state.layerStack.pop();
          return;
        }
        if (!$("playerSettingsPanel").hidden) {
          $("playerSettingsPanel").hidden = true;
          if (state.layerStack[state.layerStack.length - 1] === "player_settings") state.layerStack.pop();
          return;
        }
        if (!$("playerModal").hidden) {
          if (state.layerStack[state.layerStack.length - 1] === "player") state.layerStack.pop();
          _closePlayerInternal();
          return;
        }
        if (!$("detailModal").hidden) {
          $("detailModal").hidden = true;
          if (state.layerStack[state.layerStack.length - 1] === "detail") state.layerStack.pop();
          return;
        }
        if (!$("serversModal").hidden) {
          $("serversModal").hidden = true;
          if (state.layerStack[state.layerStack.length - 1] === "servers") state.layerStack.pop();
          return;
        }
        if (!$("catalogModal").hidden) {
          $("catalogModal").hidden = true;
          if (state.layerStack[state.layerStack.length - 1] === "catalog") state.layerStack.pop();
          return;
        }
        // Otherwise restore the previous browse state (view / source / category / search / scroll)
        const st = e.state;
        if (st && st.tsType === "browse") {
          state.view = st.view || "home";
          state.source = st.source || "discover";
          state.catalogTab = st.catalogTab || "all";
          const wantWall = state.catalogTab === "series" ? "series" : "movie";
          const wallChanged = state.catalogTab !== "all" && state.catalogTab !== "south" && state.hitWallType !== wantWall;
          if (wallChanged) state.hitWallType = wantWall;
          if (state.catalogTab === "south" && !state.southMoviesItems.length) loadSouthMovies(false);
          state.siteListIdx = st.siteListIdx || 0;
          state.search = st.search || "";
          $("searchInput").value = state.search;
          if (state.search.trim() && state.apiReady && state.source !== "catalog") {
            runLiveSearch(state.search);
          } else {
            if (wallChanged) loadMoreHits(true);
            loadActiveSource();
          }
          if (st.scrollY > 0) requestAnimationFrame(() => window.scrollTo(0, st.scrollY));
        }
      } finally {
        state.handlingPop = false;
      }
    });

    document.addEventListener("keydown", (e) => {
      if (!$("playerModal").hidden) {
        if (e.key === "Escape") {
          if (!$("playerEpisodesPanel").hidden) {
            if (!popUiLayer("player_episodes")) $("playerEpisodesPanel").hidden = true;
          } else if (!$("playerSettingsPanel").hidden) {
            if (!popUiLayer("player_settings")) $("playerSettingsPanel").hidden = true;
          } else closePlayer();
        } else if (e.key === " ") {
          e.preventDefault();
          $("playPauseBtn").click();
        } else if (e.key === "ArrowLeft") seekBy(-10);
        else if (e.key === "ArrowRight") seekBy(10);
        else if (e.key.toLowerCase() === "f") $("fsBtn").click();
      } else if (e.key === "Escape") {
        if (!$("detailModal").hidden && !popUiLayer("detail")) $("detailModal").hidden = true;
        else if (!$("catalogModal").hidden && !popUiLayer("catalog")) $("catalogModal").hidden = true;
        else if (!$("serversModal").hidden && !popUiLayer("servers")) $("serversModal").hidden = true;
      }
    });
  }

  document.addEventListener("DOMContentLoaded", async () => {
    wireEvents();
    await initCatalog();
    await initBackend();
    // Anchor root history entry so mobile Back steps back one layer instead of closing the tab immediately
    try { history.replaceState({ tsType: "root" }, ""); } catch {}
    pushBrowseState(false);
    await loadActiveSource();
    // Auto-check configured servers in background for owner/admin only
    if (state.apiReady && state.isAdmin) {
      pingAllServers({ silent: true });
    }
  });
})();
