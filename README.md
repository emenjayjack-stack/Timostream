# TimoStream Web

Web frontend + local Python backend for TimoStream — streams catalog, live site scrapers/extractors, and an iOS Safari-friendly player. Runs on Windows, reachable from iPhone/iPad on the same Wi-Fi.

## Features
- Responsive dark UI (desktop browser, iPhone Safari PWA, Android TV browser)
- Side nav rail (`Home`, `Search`, `Recent`, `Catalog`) + Hero banner
- Live scrapers for the configured sites (`sites.json`) + resolver/extractor chain (`/api/play-best`, `/api/resolve-batch`)
- Built-in HTML5 + `hls.js` player with auto-hiding HUD, `±10s` seek, playback speed, stream selector, fullscreen, `localStorage` resume history
- Server-side ffmpeg remux/transcode (`/api/stream`) so MKV/HEVC containers play in Safari; direct proxy (`/api/proxy`) with Range support
- VLC deep-link / desktop launch for streams Safari cannot decode natively
- In-browser **Catalog JSON Manager** (edit, save locally, or download `catalog.json`)

## Requirements
- Windows 10/11 with Python 3.10+ (tested on 3.12)
- Optional: VLC installed at `C:\Program Files\VideoLAN\VLC\vlc.exe` (for the Open-in-VLC button)
- Python packages (see `requirements.txt`):
  ```powershell
  cd D:\Tattu\TimoStreamWeb
  py -m pip install -r requirements.txt
  ```
  `imageio-ffmpeg` bundles an ffmpeg binary so a system ffmpeg on PATH is not required.

## Run Locally
```powershell
cd D:\Tattu\TimoStreamWeb
py server.py --port 3000
```
Or double-click `start.bat` (port 3000) / `allow-lan.bat` (adds Windows Firewall rule for TCP 3000 so phones on the LAN can connect).

Open `http://localhost:3000` on the PC, or `http://<LAN-IP>:3000` on the iPhone (same Wi-Fi). The server prints the LAN URLs at startup.

Bind options:
- `--host 127.0.0.1` — loopback only (desktop browser + local VLC launch)
- `--host 0.0.0.0` (default) — LAN clients can connect

State-changing POST endpoints (`/api/sites/override`, `/api/catalog`, `/api/resolve-batch`, `/api/open-vlc`) require a same-origin `Origin` header and `application/json` body; non-browser callers are allowed only from loopback.

## iPhone / iOS Safari Setup
1. Start the server on the PC (LAN mode), open the printed `http://<LAN-IP>:3000` URL in Safari.
2. Tap **Share → Add to Home Screen** — icons and standalone manifest are bundled (`icon-192.png`, `icon-512.png`, `apple-touch-icon.png`).
3. Playback on iOS: streams are ranked H.264/MP4 first; MKV/HEVC sources fall back to server remux (`/api/stream`) or transcode, and the VLC option opens a `vlc://` deep link / share URL.
4. For installable PWA features (service worker, install prompts on non-localhost), serve over HTTPS. On LAN, use a reverse proxy (Caddy/nginx) with a TLS cert, or package with Capacitor:
   ```
   npx cap init TimoStream com.ollie.timostream --web-dir=.
   ```
   and point `server.loadUrl` at your HTTPS LAN/reverse-proxy URL. A native iOS build still requires macOS/Xcode.

## Configuration Files
- `sites.json` — bundled site definitions (scraper selectors, base URLs). Falls back to `D:\Tattu\TimoStream\app\src\main\assets\sites.json` if absent.
- `sites_override.json` — optional local override (takes priority over `sites.json`) written by the app's site editor.
- `domain_overrides.json` — optional per-site base URL override (e.g. domain rotations).
- `catalog.json` — sample local catalog (Creative Commons / demo streams). Replace with your own authorized MP4/HLS URLs or edit in the in-app Catalog manager.

## Catalog Editing
Replace entries in `catalog.json` with your own authorized MP4/HLS streams, or use the **Catalog** button in the web app and click **Download catalog.json**. The bundled sample URLs point at live public test media (`media.w3.org`, `download.blender.org`, `test-streams.mux.dev`).

## Deploy / Packaged Notes
The backend is required for live scrapers, resolvers, and ffmpeg remux — static hosting (Cloudflare Pages only) serves just the UI + `catalog.json` playback, not live site features.
