# TVStreamer — Android TV movie streamer

A complete Android TV app that browses a movie site, resolves its player
links, and plays the stream natively (ExoPlayer) with a WebView fallback for
JS-only players.

## What it does

1. **Browse** — reads the rows defined in `app/src/main/assets/site.json`,
   scrapes each listing page (Jsoup + CSS selectors) and shows posters/titles
   as focusable TV cards.
2. **Search** — uses `searchUrlTemplate` from the same config.
3. **Detail** — scrapes title, poster, synopsis and the server buttons from
   the movie page.
4. **Resolve** — fetches the chosen server page, follows its `<iframe>`s, and
   extracts `.m3u8` / `.mp4` URLs with the configured regex list.
5. **Play** — ExoPlayer (HLS + DASH + progressive) with the site's `Referer`
   and desktop UA. If nothing extractable is found, a WebView runs the site's
   own JS player and hands the first intercepted media URL to ExoPlayer.

## Site config — movies4u.fast

`app/src/main/assets/site.json` is preconfigured for `https://movies4u.fast`:

- **Lists** — Latest plus Bollywood, Hollywood, South Indian, Dual Audio, Web
  Series, TV Show categories.
- **Cards** — `article.entry-card`, title/link `h2.entry-title a`, poster `img`.
- **Detail** — `h1`, `og:image`, meta description; server buttons are
  `a[href*='mdrive']`, labelled by the `h4` above each one (480p / 720p /
  1080p / HEVC / HQ).
- **Resolve chain** — post → `mdrive.sbs` → `hubcloud` / `gdflix` →
  `gamerxyt` → direct `.mkv` / R2 / fastserver link. The crawler follows
  links/iframes only on hosts in `followHosts`, up to `maxCrawlDepth` (4) and
  `maxFollowPerPage` (8) per page, and collects every URL matching
  `streamRegex`.
- **Playback** — the first direct link that ExoPlayer accepts plays; if it
  fails, the next candidate is tried automatically.

If the site moves to a new domain, edit `baseUrl`, `referer`, the `lists`
URLs and `searchUrlTemplate`. If its markup changes, update the selectors
using the browser devtools ("Copy selector"). Every key has a working
default.

`streamRegex` covers `.m3u8`, `.mp4`, `.mkv`, R2 cloudflarestorage, R2 dev,
fastserver, speed-dl and fastcdn-dl. Add a pattern if a new mirror appears.

## Build

Requirements: JDK 17, Android SDK with platform 34 and build-tools 34.0.0.

```bash
# from the project root, with Gradle 8.6+ available
gradle assembleDebug

# or open the folder in Android Studio and press Run
```

APK lands in `app/build/outputs/apk/debug/app-debug.apk`.

## Install on the TV

```bash
adb connect <tv-ip>:5555        # enable ADB / network debugging on the TV first
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

Or push and install over USB:

```bash
adb push app/build/outputs/apk/debug/app-debug.apk /data/local/tmp/tv.apk
adb shell pm install -r /data/local/tmp/tv.apk
```

## Controls

- D-pad: move focus between rows and cards
- Center / Enter: open a movie
- Back: up one level
- Player: D-pad center shows the ExoPlayer controller (seek, play/pause)

## Notes

- `usesCleartextTraffic` is on so plain-HTTP mirrors work.
- The WebView fallback runs the site's player with a desktop user agent; it
  catches both direct `.m3u8`/`.mp4` requests and MSE players that fetch a
  playlist.
- If a site uses DRM (Widevine license URL) the extractor will not help, and
  ExoPlayer needs the license server — not wired in.
- Hardening: no telemetry, no third-party analytics, no network calls except
  the configured site and media hosts.
