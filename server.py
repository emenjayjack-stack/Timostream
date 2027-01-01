#!/usr/bin/env python3
"""
TimoStream Web Local Server
Serves the iPhone/TV/Desktop PWA from D:\\Tattu\\TimoStreamWeb and exposes live
REST APIs backed by:
  - Cinemeta discovery catalog (v3-cinemeta.strem.io)
  - All configured sites from D:\\Tattu\\TimoStream\\app\\src\\main\\assets\\sites.json
    (with optional domain_overrides.json so rotating domains never need APK rebuilds)
  - Multi-wave direct-link resolution + HTTP Range streaming proxy

Uses only Python stdlib + requests. No CAPTCHA or anti-bot challenge bypassing.
"""

from __future__ import annotations

import base64
import codecs
import concurrent.futures
import difflib
import hashlib
import hmac
import html as html_mod
import ipaddress
import json
import mimetypes
import os
import re
import secrets
import shutil
import socket
import subprocess
import sys
import threading
import time
import urllib.parse
from dataclasses import dataclass, field
from html.parser import HTMLParser
from http.server import SimpleHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from typing import Any

import requests
from requests.adapters import HTTPAdapter

WEB_ROOT = Path(__file__).resolve().parent
DEFAULT_SITES_JSON = Path(r"D:\Tattu\TimoStream\app\src\main\assets\sites.json")
LOCAL_SITES_BUNDLED = WEB_ROOT / "sites.json"
LOCAL_SITES_OVERRIDE = WEB_ROOT / "sites_override.json"
DOMAIN_OVERRIDES_FILE = WEB_ROOT / "domain_overrides.json"
CATALOG_FILE = WEB_ROOT / "catalog.json"

CINEMETA_BASE = "https://v3-cinemeta.strem.io"
CINEMETA_SPECS = [
    ("Trending Movies", f"{CINEMETA_BASE}/catalog/movie/top.json", "movie"),
    ("Popular Series", f"{CINEMETA_BASE}/catalog/series/top.json", "series"),
    ("Latest Movies", f"{CINEMETA_BASE}/catalog/movie/top/genre=Action.json", "movie"),
    ("Latest Series", f"{CINEMETA_BASE}/catalog/series/top/genre=Drama.json", "series"),
    ("Sci-Fi Movies", f"{CINEMETA_BASE}/catalog/movie/top/genre=Sci-Fi.json", "movie"),
    ("Sci-Fi Series", f"{CINEMETA_BASE}/catalog/series/top/genre=Sci-Fi.json", "series"),
    ("Action Movies", f"{CINEMETA_BASE}/catalog/movie/top/genre=Action.json", "movie"),
    ("Action Series", f"{CINEMETA_BASE}/catalog/series/top/genre=Action.json", "series"),
    ("Thriller Movies", f"{CINEMETA_BASE}/catalog/movie/top/genre=Thriller.json", "movie"),
    ("Thriller Series", f"{CINEMETA_BASE}/catalog/series/top/genre=Thriller.json", "series"),
    ("Comedy Movies", f"{CINEMETA_BASE}/catalog/movie/top/genre=Comedy.json", "movie"),
    ("Horror Movies", f"{CINEMETA_BASE}/catalog/movie/top/genre=Horror.json", "movie"),
    ("Crime Movies", f"{CINEMETA_BASE}/catalog/movie/top/genre=Crime.json", "movie"),
    ("Crime Series", f"{CINEMETA_BASE}/catalog/series/top/genre=Crime.json", "series"),
]

# Keep Latest sorted newest-year-first using Cinemeta's real year catalog!
CINEMETA_LATEST_SPECS = [
    ("Latest Movies", f"{CINEMETA_BASE}/catalog/movie/year/genre=2026.json", "movie"),
    ("Latest Movies 2025", f"{CINEMETA_BASE}/catalog/movie/year/genre=2025.json", "movie"),
    ("Latest Series", f"{CINEMETA_BASE}/catalog/series/year/genre=2026.json", "series"),
    ("Latest Series 2025", f"{CINEMETA_BASE}/catalog/series/year/genre=2025.json", "series"),
]

DEFAULT_UA = (
    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 "
    "(KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36"
)

# ---------------------------------------------------------------------------
# Thread-safe TTL caches
# ---------------------------------------------------------------------------


class TTLCache:
    def __init__(self) -> None:
        self._data: dict[str, tuple[float, Any]] = {}
        self._lock = threading.Lock()

    def get(self, key: str) -> Any | None:
        with self._lock:
            entry = self._data.get(key)
            if not entry:
                return None
            exp, val = entry
            if time.time() > exp:
                self._data.pop(key, None)
                return None
            return val

    def set(self, key: str, val: Any, ttl_sec: int) -> None:
        with self._lock:
            if len(self._data) > 512:
                now = time.time()
                self._data = {k: v for k, v in self._data.items() if v[0] > now}
            self._data[key] = (time.time() + ttl_sec, val)


cache = TTLCache()
dead_hosts: dict[str, float] = {}
dead_hosts_lock = threading.Lock()
DEAD_HOST_TTL = 600.0
# In-memory index of all seen Cinemeta titles for instant prefix & typo-tolerant autocomplete
title_index: dict[str, dict[str, Any]] = {}
title_index_lock = threading.Lock()


def is_dead_host(host: str) -> bool:
    if not host:
        return False
    with dead_hosts_lock:
        ts = dead_hosts.get(host)
        if ts is None:
            return False
        if time.time() - ts > DEAD_HOST_TTL:
            dead_hosts.pop(host, None)
            return False
        return True


def mark_dead_host(host: str) -> None:
    if not host:
        return
    with dead_hosts_lock:
        dead_hosts[host] = time.time()


# ---------------------------------------------------------------------------
# Shared HTTP session helpers
# ---------------------------------------------------------------------------


def make_session(pool_size: int = 24) -> requests.Session:
    s = requests.Session()
    adapter = HTTPAdapter(pool_connections=pool_size, pool_maxsize=pool_size, max_retries=0)
    s.mount("http://", adapter)
    s.mount("https://", adapter)
    return s


http_pool = make_session(32)


def host_of(url: str) -> str:
    try:
        h = urllib.parse.urlparse(sanitize_url(url)).hostname or ""
        h = h.lower()
        return h[4:] if h.startswith("www.") else h
    except Exception:
        m = re.match(r"^https?://([^/:?#]+)", url.strip(), re.I)
        if not m:
            return ""
        h = m.group(1).lower()
        return h[4:] if h.startswith("www.") else h


def origin_of(url: str) -> str:
    try:
        p = urllib.parse.urlparse(url)
        if p.scheme and p.netloc:
            return f"{p.scheme}://{p.netloc}"
    except Exception:
        pass
    return ""


def sanitize_url(raw: str) -> str:
    t = (raw or "").strip()
    if not t:
        return ""
    return (
        t.replace(" ", "%20")
        .replace("[", "%5B")
        .replace("]", "%5D")
        .replace("{", "%7B")
        .replace("}", "%7D")
    )


def resolve_url(base: str, link: str) -> str:
    link = (link or "").strip()
    if not link:
        return ""
    if link.startswith("//"):
        return "https:" + link
    try:
        return urllib.parse.urljoin(base, link)
    except Exception:
        return link


def is_challenge_page(html_text: str, status_code: int = 200) -> bool:
    if status_code not in (403, 503):
        return False
    low = html_text[:6000].lower()
    return (
        "just a moment" in low
        or "cf-turnstile" in low
        or "attention required" in low
        or "checking your browser" in low
    )


def fetch_text(
    url: str,
    referer: str = "",
    ua: str = DEFAULT_UA,
    timeout: float = 12.0,
    max_bytes: int = 2 * 1024 * 1024,
    session: requests.Session | None = None,
    post_data: dict[str, str] | None = None,
) -> tuple[str, str, int]:
    """Returns (text, final_url, status_code)."""
    sess = session or http_pool
    headers = {
        "User-Agent": ua or DEFAULT_UA,
        "Accept": "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
        "Accept-Language": "en-US,en;q=0.9",
    }
    if referer:
        headers["Referer"] = referer
    if post_data is not None:
        resp = sess.post(url, data=post_data, headers=headers, timeout=timeout, stream=True, allow_redirects=True)
    else:
        resp = sess.get(url, headers=headers, timeout=timeout, stream=True, allow_redirects=True)
    try:
        chunks: list[bytes] = []
        total = 0
        for chunk in resp.iter_content(chunk_size=16384):
            if not chunk:
                continue
            chunks.append(chunk)
            total += len(chunk)
            if total >= max_bytes:
                break
        raw = b"".join(chunks)
        ct = (resp.headers.get("Content-Type") or "").lower()
        enc = resp.encoding if ("charset=" in ct and resp.encoding) else "utf-8"
        try:
            text = raw.decode(enc, errors="replace")
        except Exception:
            text = raw.decode("utf-8", errors="replace")
        return text, str(resp.url), resp.status_code
    finally:
        resp.close()


# ---------------------------------------------------------------------------
# Lightweight DOM & CSS Selector engine (stdlib html.parser)
# ---------------------------------------------------------------------------

VOID_TAGS = {
    "area", "base", "br", "col", "embed", "hr", "img", "input",
    "link", "meta", "param", "source", "track", "wbr",
}


@dataclass
class Node:
    tag: str
    attrs: dict[str, str] = field(default_factory=dict)
    children: list[Node | str] = field(default_factory=list)
    parent: Node | None = None

    def attr(self, key: str, default: str = "") -> str:
        return self.attrs.get(key.lower(), default)

    def classes(self) -> set[str]:
        c = self.attrs.get("class", "")
        return set(c.split()) if c else set()

    def text(self) -> str:
        parts: list[str] = []
        for ch in self.children:
            if isinstance(ch, str):
                parts.append(ch)
            else:
                parts.append(ch.text())
        return re.sub(r"\s+", " ", "".join(parts)).strip()

    def iter_elements(self):
        for ch in self.children:
            if isinstance(ch, Node):
                yield ch
                yield from ch.iter_elements()

    def parents(self):
        cur = self.parent
        while cur is not None:
            if cur.tag != "__root__":
                yield cur
            cur = cur.parent

    def select(self, selector: str) -> list[Node]:
        return css_select(self, selector)

    def select_first(self, selector: str) -> Node | None:
        res = css_select(self, selector)
        return res[0] if res else None


class _DOMBuilder(HTMLParser):
    def __init__(self) -> None:
        super().__init__(convert_charrefs=True)
        self.root = Node(tag="__root__")
        self.stack: list[Node] = [self.root]

    def handle_starttag(self, tag: str, attrs: list[tuple[str, str | None]]) -> None:
        t = tag.lower()
        attr_map = {k.lower(): (v if v is not None else "") for k, v in attrs}
        node = Node(tag=t, attrs=attr_map, parent=self.stack[-1])
        self.stack[-1].children.append(node)
        if t not in VOID_TAGS:
            self.stack.append(node)

    def handle_startendtag(self, tag: str, attrs: list[tuple[str, str | None]]) -> None:
        t = tag.lower()
        attr_map = {k.lower(): (v if v is not None else "") for k, v in attrs}
        node = Node(tag=t, attrs=attr_map, parent=self.stack[-1])
        self.stack[-1].children.append(node)

    def handle_endtag(self, tag: str) -> None:
        t = tag.lower()
        for i in range(len(self.stack) - 1, 0, -1):
            if self.stack[i].tag == t:
                del self.stack[i:]
                break

    def handle_data(self, data: str) -> None:
        if data:
            self.stack[-1].children.append(data)


def parse_dom(markup: str) -> Node:
    b = _DOMBuilder()
    try:
        b.feed(markup)
        b.close()
    except Exception:
        pass
    return b.root


_SIMPLE_ATTR_RX = re.compile(r"\[\s*([a-zA-Z0-9_-]+)(?:\s*(\*=|\^=|\$=|=)\s*(['\"]?)(.*?)\3)?\s*\]")
_HAS_RX = re.compile(r":has\(([^)]+)\)")
_CONTAINS_RX = re.compile(r":contains\((['\"]?)(.*?)\1\)")


def _split_top_level(s: str, sep: str) -> list[str]:
    out: list[str] = []
    depth = 0
    quote: str | None = None
    buf: list[str] = []
    for ch in s:
        if quote:
            buf.append(ch)
            if ch == quote:
                quote = None
        elif ch in ("'", '"'):
            quote = ch
            buf.append(ch)
        elif ch in "([":
            depth += 1
            buf.append(ch)
        elif ch in ")]":
            depth = max(0, depth - 1)
            buf.append(ch)
        elif ch == sep and depth == 0:
            part = "".join(buf).strip()
            if part:
                out.append(part)
            buf = []
        else:
            buf.append(ch)
    part = "".join(buf).strip()
    if part:
        out.append(part)
    return out


def _matches_simple(node: Node, sel: str) -> bool:
    if node.tag == "__root__":
        return False
    s = sel.strip()
    if not s:
        return False

    has_pats = _HAS_RX.findall(s)
    s = _HAS_RX.sub("", s)
    contains_pats = [m[1] for m in _CONTAINS_RX.findall(s)]
    s = _CONTAINS_RX.sub("", s)
    attr_pats = list(_SIMPLE_ATTR_RX.finditer(s))
    s = _SIMPLE_ATTR_RX.sub("", s)

    # Extract tag, #id, .class
    classes = re.findall(r"\.([a-zA-Z0-9_-]+)", s)
    ids = re.findall(r"#([a-zA-Z0-9_-]+)", s)
    tag_part = re.sub(r"[.#][a-zA-Z0-9_-]+", "", s).strip().lower()

    if tag_part and tag_part != "*" and node.tag != tag_part:
        return False
    if ids and node.attr("id") not in ids:
        return False
    if classes:
        ncls = node.classes()
        if not all(c in ncls for c in classes):
            return False
    for m in attr_pats:
        k = m.group(1).lower()
        op = m.group(2)
        val = m.group(4) or ""
        if k not in node.attrs:
            return False
        actual = node.attrs[k]
        if op == "=" and actual != val:
            return False
        if op == "*=" and val.lower() not in actual.lower():
            return False
        if op == "^=" and not actual.lower().startswith(val.lower()):
            return False
        if op == "$=" and not actual.lower().endswith(val.lower()):
            return False
    if contains_pats:
        ntxt = node.text().lower()
        if not all(p.lower() in ntxt for p in contains_pats):
            return False
    if has_pats:
        for inner in has_pats:
            if not css_select(node, inner):
                return False
    return True


def _tokenize_combinators(sel: str) -> list[str]:
    tokens: list[str] = []
    depth = 0
    quote: str | None = None
    buf: list[str] = []
    i = 0
    while i < len(sel):
        ch = sel[i]
        if quote:
            buf.append(ch)
            if ch == quote:
                quote = None
        elif ch in ("'", '"'):
            quote = ch
            buf.append(ch)
        elif ch in "([":
            depth += 1
            buf.append(ch)
        elif ch in ")]":
            depth = max(0, depth - 1)
            buf.append(ch)
        elif depth == 0 and ch in (">", "+"):
            t = "".join(buf).strip()
            if t:
                tokens.append(t)
            tokens.append(ch)
            buf = []
        elif depth == 0 and ch.isspace():
            t = "".join(buf).strip()
            if t:
                tokens.append(t)
                if tokens[-1] not in (">", "+", " "):
                    tokens.append(" ")
            buf = []
        else:
            buf.append(ch)
        i += 1
    t = "".join(buf).strip()
    if t:
        tokens.append(t)
    # Remove trailing combinator
    while tokens and tokens[-1] in (">", "+", " "):
        tokens.pop()
    # Collapse duplicate spaces around explicit combinators
    cleaned: list[str] = []
    for tok in tokens:
        if tok == " " and cleaned and cleaned[-1] in (">", "+", " "):
            continue
        if tok in (">", "+") and cleaned and cleaned[-1] == " ":
            cleaned.pop()
        cleaned.append(tok)
    return cleaned


def _prev_element_sibling(node: Node) -> Node | None:
    if not node.parent:
        return None
    prev: Node | None = None
    for ch in node.parent.children:
        if ch is node:
            return prev
        if isinstance(ch, Node):
            prev = ch
    return None


def css_select(root: Node, selector: str) -> list[Node]:
    selector = (selector or "").strip()
    if not selector:
        return []
    seen_ids: set[int] = set()
    results: list[Node] = []
    for group in _split_top_level(selector, ","):
        toks = _tokenize_combinators(group)
        if not toks:
            continue
        # Right-to-left match is simple and handles arbitrary descendant / > / + chains
        right_sel = toks[-1]
        for node in root.iter_elements():
            if id(node) in seen_ids:
                continue
            if not _matches_simple(node, right_sel):
                continue
            # Walk remaining tokens backward
            idx = len(toks) - 2
            cur = node
            ok = True
            while idx >= 0 and ok:
                comb = toks[idx]
                prev_sel = toks[idx - 1] if idx - 1 >= 0 else ""
                idx -= 2
                if comb == "+":
                    sib = _prev_element_sibling(cur)
                    if sib and _matches_simple(sib, prev_sel):
                        cur = sib
                    else:
                        ok = False
                elif comb == ">":
                    par = cur.parent
                    if par and par is not root and _matches_simple(par, prev_sel):
                        cur = par
                    else:
                        ok = False
                else:  # descendant
                    matched_anc = None
                    anc = cur.parent
                    while anc is not None and anc.tag != "__root__":
                        if _matches_simple(anc, prev_sel):
                            matched_anc = anc
                            break
                        anc = anc.parent
                    if matched_anc is not None:
                        cur = matched_anc
                    else:
                        ok = False
            if ok:
                seen_ids.add(id(node))
                results.append(node)
    return results


# ---------------------------------------------------------------------------
# Site configuration loader (mirrors SiteConfig.kt + domain overrides)
# ---------------------------------------------------------------------------


def load_domain_overrides() -> dict[str, str]:
    if not DOMAIN_OVERRIDES_FILE.exists():
        return {}
    try:
        data = json.loads(DOMAIN_OVERRIDES_FILE.read_text(encoding="utf-8-sig"))
        return data if isinstance(data, dict) else {}
    except Exception:
        return {}


def save_domain_override(site_id: str, new_base: str) -> dict[str, str]:
    cur = load_domain_overrides()
    clean = new_base.strip().rstrip("/")
    if not clean:
        cur.pop(site_id, None)
    else:
        if not clean.startswith("http"):
            clean = "https://" + clean
        cur[site_id] = clean
    DOMAIN_OVERRIDES_FILE.write_text(json.dumps(cur, indent=2), encoding="utf-8")
    return cur


def apply_base_override(site: dict[str, Any], new_base: str) -> dict[str, Any]:
    s = json.loads(json.dumps(site))
    old_base = (s.get("baseUrl") or "").rstrip("/")
    norm = new_base.strip().rstrip("/")
    if not norm.startswith("http"):
        norm = "https://" + norm
    if not old_base or norm == old_base:
        return s
    s["baseUrl"] = norm
    s["referer"] = norm + "/"
    search_tpl = s.get("searchUrlTemplate", "")
    if search_tpl.startswith(old_base):
        s["searchUrlTemplate"] = norm + search_tpl[len(old_base):]
    for lst in s.get("lists", []):
        u = lst.get("url", "")
        if u.startswith(old_base):
            lst["url"] = norm + u[len(old_base):]
    return s


def sites_source() -> Path | None:
    for p in (LOCAL_SITES_OVERRIDE, LOCAL_SITES_BUNDLED, DEFAULT_SITES_JSON):
        if p.exists():
            return p
    return None


def load_sites() -> list[dict[str, Any]]:
    src = sites_source()
    if src is None:
        return []
    raw = json.loads(src.read_text(encoding="utf-8-sig"))
    sites = raw.get("sites", []) if isinstance(raw, dict) else []
    overrides = load_domain_overrides()
    out: list[dict[str, Any]] = []
    for s in sites:
        sid = s.get("id") or host_of(s.get("baseUrl", "")) or "default"
        if sid in overrides:
            s = apply_base_override(s, overrides[sid])
        out.append(s)
    return out


def find_site(site_id: str | None) -> dict[str, Any] | None:
    if not site_id:
        return None
    for s in load_sites():
        if s.get("id") == site_id:
            return s
    return None


def infer_site_for_url(url: str) -> dict[str, Any] | None:
    h = host_of(url)
    for s in load_sites():
        sh = host_of(s.get("baseUrl", ""))
        if sh and (h == sh or h.endswith("." + sh) or sh.split(".")[0] in h):
            return s
    return None


# ---------------------------------------------------------------------------
# Metadata parsers (mirrors Models.kt)
# ---------------------------------------------------------------------------

QUALITY_RX = re.compile(r"\b(2160p|4K|UHD|1080p|720p|480p|360p)\b", re.I)
SIZE_RX = re.compile(r"(\d+(?:\.\d+)?)\s*(GB|MB)", re.I)
TAG_RX = re.compile(
    r"\b(HEVC|x265|x264|HDR10\+?|HDR|10bit|Dolby|Atmos|WEB-DL|BluRay|HQ|Rip|Dual\s*Audio|Hindi|English|Tamil|Telugu)\b",
    re.I,
)
YEAR_RX = re.compile(r"\b(19\d{2}|20\d{2})\b")
SEASON_RX = re.compile(r"\b(?:Season|S)\s*0*(\d{1,2})\b", re.I)


def parse_server_meta(raw: str) -> dict[str, Any]:
    q_m = QUALITY_RX.search(raw or "")
    q = None
    if q_m:
        v = q_m.group(1)
        q = "4K" if v.lower() in ("4k", "uhd", "2160p") else v.lower()
    size_gb = None
    size_label = None
    sm = SIZE_RX.search(raw or "")
    if sm:
        val = float(sm.group(1))
        unit = sm.group(2).upper()
        size_gb = val / 1024.0 if unit == "MB" else val
        if unit == "GB":
            size_label = f"{int(val)} GB" if val % 1.0 == 0.0 else f"{val:.1f} GB"
        else:
            size_label = f"{int(val)} MB"
    tags: list[str] = []
    seen: set[str] = set()
    for m in TAG_RX.finditer(raw or ""):
        tok = re.sub(r"\s+", " ", m.group(0))
        if tok.lower() not in seen:
            seen.add(tok.lower())
            tags.append(tok)
        if len(tags) >= 3:
            break
    return {"quality": q, "sizeGb": size_gb, "sizeLabel": size_label, "tags": tags}


def format_bytes(n: int) -> str:
    if n <= 0:
        return ""
    gb = n / (1024.0 * 1024.0 * 1024.0)
    if gb >= 1.0:
        return f"{gb:.2f} GB"
    mb = n / (1024.0 * 1024.0)
    return f"{mb:.0f} MB"


# ---------------------------------------------------------------------------
# Cinemeta client (mirrors Cinemeta.kt)
# ---------------------------------------------------------------------------

NON_LATIN_INDIC_RX = re.compile(r"[\u0900-\u0D7F]")
REGIONAL_TAG_RX = re.compile(
    r"\b(bollywood|tollywood|kollywood|mollywood|hindi|tamil|telugu|malayalam|kannada|punjabi|bhojpuri|marathi|gujarati|bengali|desi|south\s*indian)\b",
    re.I,
)


def _cm_is_clean(name: str, desc: str) -> bool:
    if not name.strip():
        return False
    if NON_LATIN_INDIC_RX.search(name):
        return False
    if REGIONAL_TAG_RX.search(name):
        return False
    if desc and REGIONAL_TAG_RX.search(desc):
        return False
    return True


def _cm_parse_metas(root: dict[str, Any], default_type: str = "movie", min_rating: float = 0.0) -> list[dict[str, Any]]:
    metas = root.get("metas") or []
    out: list[dict[str, Any]] = []
    seen: set[str] = set()
    for o in metas:
        imdb_id = (o.get("imdb_id") or o.get("id") or "").strip()
        if not imdb_id.startswith("tt"):
            continue
        typ = (o.get("type") or default_type).strip()
        name = (o.get("name") or "").strip()
        desc = o.get("description") or ""
        if not _cm_is_clean(name, desc):
            continue
        poster = o.get("poster") or o.get("background") or None
        if not poster:
            continue
        rating_raw = str(o.get("imdbRating") or "")
        rating = rating_raw if rating_raw and rating_raw not in ("0", "null", "None") else None
        if min_rating > 0:
            try:
                rv = float(rating) if rating else 0.0
            except Exception:
                rv = 0.0
            if rv < min_rating:
                continue
        url = f"cm://{typ}/{imdb_id}"
        if url in seen:
            continue
        seen.add(url)
        backdrop = o.get("background") or poster
        ym = YEAR_RX.search(str(o.get("releaseInfo") or ""))
        year = ym.group(1) if ym else None
        badge = f"★ {rating} · {year}" if (rating and year) else (f"★ {rating}" if rating else (year or "Discover"))
        genres = o.get("genres") or []
        out.append({
            "id": url,
            "title": name,
            "url": url,
            "poster": poster,
            "backdrop": backdrop,
            "year": year,
            "rating": rating,
            "genres": genres[:4] if isinstance(genres, list) else [],
            "description": desc,
            "source": badge,
            "siteId": "cinemeta",
            "mediaType": typ,
        })
    if out:
        with title_index_lock:
            for item in out:
                existing = title_index.get(item["id"])
                if existing and existing.get("rating") and not item.get("rating"):
                    merged = dict(existing)
                    for k, v in item.items():
                        if v and not merged.get(k):
                            merged[k] = v
                    title_index[item["id"]] = merged
                else:
                    title_index[item["id"]] = item
    return out


def cm_fetch_json(url: str) -> dict[str, Any]:
    r = http_pool.get(url, headers={"User-Agent": "Mozilla/5.0", "Accept": "application/json"}, timeout=10)
    r.raise_for_status()
    return r.json()


def cm_discover() -> list[dict[str, Any]]:
    cached = cache.get("cm_discover_v2")
    if cached is not None:
        return cached

    def load_one(spec: tuple[str, str, str]) -> dict[str, Any]:
        title, url, typ = spec
        try:
            # Keep Discover wall focused on quality/hit titles (IMDb >= 6.5 with poster)
            items = _cm_parse_metas(cm_fetch_json(url), typ, min_rating=6.5)
            return {"title": title, "mediaType": typ, "items": items, "error": None}
        except Exception as e:
            return {"title": title, "mediaType": typ, "items": [], "error": str(e)}

    def load_latest(typ: str, label: str) -> dict[str, Any]:
        urls = [u for _, u, t in CINEMETA_LATEST_SPECS if t == typ]
        merged: list[dict[str, Any]] = []
        seen: set[str] = set()
        for u in urls:
            try:
                for it in _cm_parse_metas(cm_fetch_json(u), typ, min_rating=5.8):
                    if it["id"] not in seen:
                        seen.add(it["id"])
                        merged.append(it)
            except Exception:
                continue
        merged.sort(key=lambda x: (int(x.get("year") or 0), float(x.get("rating") or 0.0)), reverse=True)
        return {"title": label, "mediaType": typ, "isLatest": True, "items": merged[:40], "error": None}

    specs = [s for s in CINEMETA_SPECS if not s[0].startswith("Latest ")]
    with concurrent.futures.ThreadPoolExecutor(max_workers=8) as ex:
        rows = list(ex.map(load_one, specs))
        f_lm = ex.submit(load_latest, "movie", "Latest Movies")
        f_ls = ex.submit(load_latest, "series", "Latest Series")
        latest_m = f_lm.result()
        latest_s = f_ls.result()

    out = [rows[0], rows[1]]
    if latest_m["items"]:
        out.append(latest_m)
    if latest_s["items"]:
        out.append(latest_s)
    out.extend(rows[2:])
    cache.set("cm_discover_v2", out, 600)
    return out


def cm_discover_genre(media_type: str = "movie", genre: str = "Sci-Fi", page: int = 1) -> dict[str, Any]:
    """Fetches a dedicated catalog page for a specific genre + media type."""
    typ = "series" if media_type == "series" else "movie"
    g = (genre or "Sci-Fi").strip()
    pg = max(1, min(page, 20))
    ck = f"cm_genre:{typ}:{g.lower()}:{pg}"
    cached = cache.get(ck)
    if cached is not None:
        return cached
    skip = (pg - 1) * 50
    g_enc = urllib.parse.quote(g)
    url = (
        f"{CINEMETA_BASE}/catalog/{typ}/top/genre={g_enc}.json"
        if skip == 0
        else f"{CINEMETA_BASE}/catalog/{typ}/top/genre={g_enc}&skip={skip}.json"
    )
    min_r = 6.2 if typ == "series" else 6.0
    try:
        raw = cm_fetch_json(url)
        items = _cm_parse_metas(raw, typ, min_rating=min_r)
        res = {"type": typ, "genre": g, "page": pg, "items": items, "hasMore": len(raw.get("metas") or []) >= 20}
        cache.set(ck, res, 600)
        return res
    except Exception as e:
        return {"type": typ, "genre": g, "page": pg, "items": [], "hasMore": False, "error": str(e)}


def cm_discover_more(media_type: str = "movie", page: int = 2) -> dict[str, Any]:
    """Infinite-scroll endpoint returning only high-rated / hit movies or series."""
    typ = "series" if media_type == "series" else "movie"
    pg = max(1, min(page, 40))
    ck = f"cm_more:{typ}:{pg}"
    cached = cache.get(ck)
    if cached is not None:
        return cached
    skip = (pg - 1) * 50
    url = f"{CINEMETA_BASE}/catalog/{typ}/top.json" if skip == 0 else f"{CINEMETA_BASE}/catalog/{typ}/top/skip={skip}.json"
    min_r = 7.0 if typ == "series" else 6.8
    try:
        raw = cm_fetch_json(url)
        items = _cm_parse_metas(raw, typ, min_rating=min_r)
        has_more = len(raw.get("metas") or []) >= 20
        res = {"type": typ, "page": pg, "items": items, "hasMore": has_more, "minRating": min_r}
        cache.set(ck, res, 600)
        return res
    except Exception as e:
        return {"type": typ, "page": pg, "items": [], "hasMore": False, "error": str(e)}


def _norm_search_text(s: str) -> str:
    return re.sub(r"\s+", " ", re.sub(r"[^a-z0-9\s]", " ", (s or "").lower())).strip()


def _is_subsequence(needle: str, haystack: str) -> bool:
    if not needle or len(needle) > len(haystack):
        return False
    it = iter(haystack)
    return all(ch in it for ch in needle)


def _fuzzy_match_score(query: str, title: str, rating: str | None = None, pop_rank: int = 99) -> float:
    qn = _norm_search_text(query)
    tn = _norm_search_text(title)
    if not qn or not tn:
        return 0.0
    score = 0.0
    if tn == qn:
        score = 1000.0
    elif tn.startswith(qn):
        # Shorter exact-prefix hits ("Game of Thrones" vs "Game of Thrones: The Last Watch") win!
        score = 860.0 + min(len(qn) / max(len(tn), 1), 1.0) * 55.0
    else:
        q_toks = qn.split()
        t_toks = tn.split()
        if len(q_toks) == 1 and any(tw.startswith(qn) for tw in t_toks):
            score = 760.0
        elif len(q_toks) == 1 and len(qn) >= 3 and any(
            len(tw) >= len(qn) and tw[0] == qn[0] and _is_subsequence(qn, tw) and len(qn) / len(tw) >= 0.48
            for tw in t_toks
        ):
            # Clean dropped-vowel matching: "avngrs" -> "Avengers", "drk" -> "Dark", "strngr" -> "Stranger"
            score = 690.0
        elif q_toks and t_toks:
            matched = 0
            sim_sum = 0.0
            for qt in q_toks:
                best = 0.0
                for tw in t_toks:
                    if tw == qt:
                        best = 1.0
                        break
                    if tw.startswith(qt) and len(qt) >= 2:
                        best = max(best, 0.94)
                        continue
                    if len(qt) >= 3 and tw and tw[0] == qt[0] and _is_subsequence(qt, tw) and len(qt) / len(tw) >= 0.55:
                        best = max(best, 0.86)
                        continue
                    sim = difflib.SequenceMatcher(None, qt, tw).ratio()
                    if sim > best:
                        best = sim
                if best >= 0.68:
                    matched += 1
                    sim_sum += best
            if matched == len(q_toks):
                score = 620.0 + (sim_sum / len(q_toks)) * 180.0
                if q_toks[0][:3] and t_toks[0].startswith(q_toks[0][:3]):
                    score += 75.0
                elif len(t_toks) > 1 and t_toks[0] in ("the", "a", "an") and t_toks[1].startswith(q_toks[0][:3]):
                    score += 65.0
                # Penalize long "Making of / Behind the Curtain" companion docs below the main title
                if len(t_toks) > len(q_toks) + 3:
                    score -= 90.0
            elif matched >= 1 and len(q_toks) >= 2 and matched / len(q_toks) >= 0.6:
                score = 380.0 + (sim_sum / len(q_toks)) * 120.0
        if score == 0.0 and qn in tn:
            score = 520.0
        if score == 0.0:
            qc = qn.replace(" ", "")
            tc = tn.replace(" ", "")
            full_sim = max(
                difflib.SequenceMatcher(None, qn, tn).ratio(),
                difflib.SequenceMatcher(None, qc, tc).ratio(),
            )
            if len(qn) >= 3 and tc.startswith(qc[:4]) and full_sim >= 0.50:
                score = 460.0 + full_sim * 120.0
            elif full_sim >= 0.58:
                score = full_sim * 480.0
    if score <= 0.0:
        return 0.0
    try:
        rv = float(rating) if rating else 0.0
    except Exception:
        rv = 0.0
    # Combine real IMDb rating (when known) + Cinemeta's own popularity/search order!
    pop_bonus = max(0, 16 - pop_rank) * 9.0
    rating_bonus = min(max(rv, 0.0), 10.0) * 14.0
    return score + rating_bonus + pop_bonus


def cm_suggest(query: str, media_type: str = "all", limit: int = 10) -> list[dict[str, Any]]:
    raw_q = (query or "").strip()
    if len(raw_q) < 2:
        return []
    mtype = media_type if media_type in ("movie", "series") else "all"
    ck = f"cm_suggest:{mtype}:{raw_q.lower()}"
    cached = cache.get(ck)
    if cached is not None:
        return cached

    pool: dict[str, dict[str, Any]] = {}
    with title_index_lock:
        for iid, item in title_index.items():
            if mtype == "all" or item.get("mediaType") == mtype:
                pool[iid] = item

    # Query Cinemeta in parallel for fresh candidates (plus longest word fallback for multi-word typos!)
    search_terms = [raw_q]
    words = [w for w in _norm_search_text(raw_q).split() if len(w) >= 3]
    if len(words) >= 2:
        longest = max(words, key=len)
        if longest.lower() != raw_q.lower():
            search_terms.append(longest)

    types_to_query = ["movie", "series"] if mtype == "all" else [mtype]

    def fetch_pair(term: str, typ: str) -> list[dict[str, Any]]:
        try:
            q_enc = urllib.parse.quote(term)
            r = http_pool.get(
                f"{CINEMETA_BASE}/catalog/{typ}/top/search={q_enc}.json",
                headers={"User-Agent": "Mozilla/5.0", "Accept": "application/json"},
                timeout=4.0,
            )
            if r.status_code != 200:
                return []
            return _cm_parse_metas(r.json(), typ)[:16]
        except Exception:
            return []

    pop_ranks: dict[str, int] = {}
    with concurrent.futures.ThreadPoolExecutor(max_workers=4) as ex:
        futs = [ex.submit(fetch_pair, t, tp) for t in search_terms[:2] for tp in types_to_query]
        for fut in futs:
            try:
                for idx, it in enumerate(fut.result()):
                    iid = it["id"]
                    if iid not in pop_ranks or idx < pop_ranks[iid]:
                        pop_ranks[iid] = idx
                    existing = pool.get(iid)
                    if existing and existing.get("rating") and not it.get("rating"):
                        continue
                    pool[iid] = it
            except Exception:
                continue

    scored: list[tuple[float, dict[str, Any]]] = []
    for it in pool.values():
        sc = _fuzzy_match_score(raw_q, it.get("title", ""), it.get("rating"), pop_ranks.get(it["id"], 99))
        if sc >= 240.0:
            scored.append((sc, it))
    scored.sort(key=lambda x: x[0], reverse=True)

    # Dedupe by (normalized title, year) while keeping the highest-scored match
    out: list[dict[str, Any]] = []
    seen_tk: set[str] = set()
    for _, it in scored:
        tk = f"{_norm_search_text(it.get('title', ''))}|{it.get('year') or ''}"
        if tk in seen_tk:
            continue
        seen_tk.add(tk)
        out.append(it)
        if len(out) >= limit:
            break

    cache.set(ck, out, 180)
    return out


def cm_search(query: str) -> list[dict[str, Any]]:
    raw_q = query.strip()
    if not raw_q:
        return []
    ck = f"cm_search_v2:{raw_q.lower()}"
    cached = cache.get(ck)
    if cached is not None:
        return cached

    # Use fuzzy-ranked suggestions first so partial & typo queries return the right hit titles!
    out = cm_suggest(raw_q, media_type="all", limit=24)
    cache.set(ck, out, 300)
    return out


def cm_detail(cm_url: str) -> dict[str, Any]:
    ck = f"cm_detail_v2:{cm_url}"
    cached = cache.get(ck)
    if cached is not None:
        return cached
    parts = cm_url.removeprefix("cm://").split("/")
    typ = parts[0] if parts and parts[0] else "movie"
    imdb_id = parts[1] if len(parts) > 1 else ""
    root = cm_fetch_json(f"{CINEMETA_BASE}/meta/{typ}/{imdb_id}.json")
    m = root.get("meta") or {}
    title = (m.get("name") or imdb_id).strip()
    rel_raw = str(m.get("releaseInfo") or "").strip()
    ym = YEAR_RX.search(rel_raw)
    year = ym.group(1) if ym else None
    poster = m.get("poster") or m.get("background") or None
    backdrop = m.get("background") or poster
    desc = m.get("description") or ""
    rating_raw = str(m.get("imdbRating") or "")
    rating = rating_raw if rating_raw and rating_raw not in ("0", "null", "None") else None
    runtime = str(m.get("runtime") or "")
    if runtime in ("null", "None"):
        runtime = ""
    genres = [g for g in (m.get("genres") or [])[:4] if g]
    meta_parts = []
    if rating:
        meta_parts.append(f"IMDb ★ {rating}")
    if runtime:
        meta_parts.append(runtime)
    if genres:
        meta_parts.append(", ".join(genres))
    synopsis = "\n".join([p for p in ("  ·  ".join(meta_parts), desc) if p])
    seasons_list: list[int] = []
    episodes_list: list[dict[str, Any]] = []
    if typ == "series":
        raw_vids = m.get("videos") or []
        seen_se: set[tuple[int, int]] = set()
        s_set: set[int] = set()
        ep_years: list[int] = []
        for v in raw_vids:
            if not isinstance(v, dict):
                continue
            try:
                sn = int(v.get("season") or 0)
                en = int(v.get("episode") or 0)
            except Exception:
                continue
            if sn <= 0 or en <= 0 or (sn, en) in seen_se:
                continue
            seen_se.add((sn, en))
            s_set.add(sn)
            rel_d = str(v.get("released") or "")[:10]
            eym = YEAR_RX.search(rel_d)
            if eym:
                ep_years.append(int(eym.group(1)))
            episodes_list.append({
                "season": sn,
                "episode": en,
                "title": str(v.get("title") or v.get("name") or f"Episode {en}").strip(),
                "overview": str(v.get("overview") or v.get("description") or "").strip(),
                "thumbnail": v.get("thumbnail") or poster,
                "released": rel_d,
            })
        episodes_list.sort(key=lambda e: (e["season"], e["episode"]))
        seasons_list = sorted(s_set)
        # Preserve full series year range (e.g. "2022–2026" or "2022–") so newer seasons pass year checks
        rel_yrs = [int(y) for y in YEAR_RX.findall(rel_raw)]
        ongoing = bool(re.search(r"[-–—]\s*$", rel_raw)) or str(m.get("status") or "").lower() in ("continuing", "ongoing", "in production")
        all_yrs = sorted(set(rel_yrs + ep_years))
        if all_yrs:
            if ongoing:
                year = f"{all_yrs[0]}–"
            elif all_yrs[-1] > all_yrs[0]:
                year = f"{all_yrs[0]}–{all_yrs[-1]}"
            else:
                year = str(all_yrs[0])
    out = {
        "title": title,
        "year": year,
        "poster": poster,
        "backdrop": backdrop,
        "synopsis": synopsis,
        "genres": genres,
        "mediaType": typ,
        "imdbId": imdb_id,
        "seasons": seasons_list,
        "episodes": episodes_list,
    }
    cache.set(ck, out, 900)
    return out


# ---------------------------------------------------------------------------
# Site Scrapers (mirrors Scraper.kt)
# ---------------------------------------------------------------------------


def decode_js_string(raw: str) -> str:
    out: list[str] = []
    i = 0
    n = len(raw)
    while i < n:
        ch = raw[i]
        if ch == "\\" and i + 1 < n:
            nxt = raw[i + 1]
            if nxt == "u" and i + 5 < n:
                try:
                    out.append(chr(int(raw[i + 2 : i + 6], 16)))
                    i += 6
                    continue
                except Exception:
                    pass
            mapping = {"n": "\n", "r": "\r", "t": "\t", "\\": "\\", '"': '"', "'": "'", "/": "/"}
            out.append(mapping.get(nxt, nxt))
            i += 2
        else:
            out.append(ch)
            i += 1
    return "".join(out)


def upgrade_poster(url: str) -> str:
    if not url:
        return ""
    return re.sub(r"-\d{2,4}x\d{2,4}(?=\.(?:jpg|jpeg|png|webp))", "", url, flags=re.I)


def pick_image_url(base: str, img: Node, primary_attr: str) -> str | None:
    for a in (primary_attr, "data-src", "data-lazy-src", "data-original", "src"):
        v = img.attr(a).strip()
        if v and not v.startswith("data:"):
            return upgrade_poster(resolve_url(base, v))
    srcset = img.attr("srcset").strip()
    if srcset:
        first = srcset.split(",")[-1].strip().split()[0]
        if first and not first.startswith("data:"):
            return upgrade_poster(resolve_url(base, first))
    return None


def parse_sveltekit_list(markup: str, base: str, site: dict[str, Any]) -> list[dict[str, Any]]:
    script_blocks = re.findall(r"resolve\(\{id:\d+,data:(\{[\s\S]*?\})\s*,error:void 0\}\)", markup)
    block = next((b for b in script_blocks if "items:[" in b and "post_title:" in b), None)
    if not block:
        return []
    origin = origin_of(base) or (site.get("baseUrl") or "").rstrip("/")
    out: list[dict[str, Any]] = []
    seen: set[str] = set()
    obj_rx = re.compile(r'\{([^{}]*post_title:"(?:\\.|[^"\\])*"[^{}]*)\}')
    title_rx = re.compile(r'post_title:"((?:\\.|[^"\\])*)"')
    slug_rx = re.compile(r'slug:"((?:\\.|[^"\\])*)"')
    thumb_rx = re.compile(r'thumbnail_image:"((?:\\.|[^"\\])*)"')
    cats_rx = re.compile(r"categories:\[([^\]]*)\]")
    for m in obj_rx.finditer(block):
        obj = m.group(1)
        cm = cats_rx.search(obj)
        if cm and '"ads"' in cm.group(1).lower():
            continue
        sm = slug_rx.search(obj)
        raw_slug = decode_js_string(sm.group(1)).strip() if sm else ""
        if not raw_slug or raw_slug in ("pikahd", "moviesbaba"):
            continue
        tm = title_rx.search(obj)
        raw_title = decode_js_string(tm.group(1)).strip() if tm else ""
        title = re.sub(r"\s+", " ", html_mod.unescape(raw_title)).strip()
        if not title:
            continue
        href = raw_slug if raw_slug.startswith("http") else f"{origin}/{raw_slug.lstrip('/')}"
        if href in seen:
            continue
        seen.add(href)
        thm = thumb_rx.search(obj)
        raw_thumb = decode_js_string(thm.group(1)).strip() if thm else ""
        poster = upgrade_poster(resolve_url(origin, raw_thumb)) if raw_thumb else None
        out.append({
            "id": href,
            "title": title,
            "url": href,
            "poster": poster,
            "source": site.get("name"),
            "siteId": site.get("id"),
        })
    return out


def parse_typesense_search(json_text: str, base: str, site: dict[str, Any]) -> list[dict[str, Any]]:
    root = json.loads(json_text)
    hits = root.get("hits") or []
    out: list[dict[str, Any]] = []
    seen: set[str] = set()
    for h in hits:
        doc = (h or {}).get("document") or {}
        title = str(doc.get("post_title") or "").strip()
        raw_link = str(doc.get("permalink") or "").strip()
        if not raw_link:
            continue
        href = resolve_url(base, raw_link)
        if href in seen:
            continue
        seen.add(href)
        raw_poster = str(doc.get("post_thumbnail") or "").strip()
        poster = upgrade_poster(resolve_url(base, raw_poster)) if raw_poster else None
        out.append({
            "id": href,
            "title": title or "Untitled",
            "url": href,
            "poster": poster,
            "source": site.get("name"),
            "siteId": site.get("id"),
        })
    return out


def parse_site_list(markup: str, base: str, site: dict[str, Any]) -> list[dict[str, Any]]:
    if site.get("pageFormat", "").lower() == "sveltekit" or site.get("searchType", "").lower() == "sveltekit":
        sk = parse_sveltekit_list(markup, base, site)
        if sk:
            return sk
    doc = parse_dom(markup)
    out: list[dict[str, Any]] = []
    seen: set[str] = set()
    list_item = site.get("listItem", "article")
    list_title = site.get("listTitle", "h2")
    list_link = site.get("listLink", "a")
    list_link_attr = site.get("listLinkAttr", "href")
    list_poster = site.get("listPoster", "img")
    list_poster_attr = site.get("listPosterAttr", "src")
    for el in doc.select(list_item):
        link_el = el if list_link.lower() == "self" else (el.select_first(list_link) or el)
        href_raw = link_el.attr(list_link_attr).strip()
        href = resolve_url(base, href_raw) if href_raw else ""
        if not href or href in seen:
            continue
        seen.add(href)
        t_el = el.select_first(list_title)
        title = (t_el.text() if t_el else el.text()).strip() or "Untitled"
        img = el.select_first(list_poster)
        poster = pick_image_url(base, img, list_poster_attr) if img else None
        out.append({
            "id": href,
            "title": title,
            "url": href,
            "poster": poster,
            "source": site.get("name"),
            "siteId": site.get("id"),
        })
    return out


GENERIC_BUTTON_RX = re.compile(
    r"^(download|watch|click\s*here|link|server|stream|get\s*link|fast\s*server|direct|hd\s*cloud|hubcloud|hubdrive|v-?cloud|gdflix|filepress|instant|g-?drive|pixeldrain)(\s*\d+|\s*now|\s*link)?$",
    re.I,
)


def _extract_server_label(el: Node, configured_tag: str) -> str:
    tags = [t for t in [configured_tag, "h4", "h3", "h5", "h2"] if t]
    # First check parent containers for configured class/tag (e.g. .download-item .file-title)
    for par in list(el.parents())[:4]:
        for tag in tags:
            if "." in tag or par.tag == tag:
                hit = par.select_first(tag)
                if hit:
                    txt = hit.text().strip()
                    if txt and len(txt) <= 180:
                        return txt
            elif tag == "file-title":
                hit = par.select_first(".file-title")
                if hit:
                    txt = hit.text().strip()
                    if txt and len(txt) <= 180:
                        return txt
    # Walk previous siblings inside parent for heading
    for par in [el] + list(el.parents())[:3]:
        sib = _prev_element_sibling(par)
        steps = 0
        while sib is not None and steps < 6:
            if sib.tag in ("h2", "h3", "h4", "h5", "strong", "p"):
                txt = sib.text().strip()
                if txt and (QUALITY_RX.search(txt) or SIZE_RX.search(txt) or re.search(r"episode\s*\d+", txt, re.I)):
                    return txt[:180]
            sib = _prev_element_sibling(sib)
            steps += 1
    return ""


def _build_server_name(label: str, title_attr: str, link_text: str, idx: int) -> str:
    parts: list[str] = []
    if label:
        parts.append(label)
    if title_attr and not GENERIC_BUTTON_RX.match(title_attr) and title_attr.lower() not in label.lower():
        parts.append(title_attr)
    if link_text and not GENERIC_BUTTON_RX.match(link_text) and link_text.lower() not in " ".join(parts).lower():
        parts.append(link_text)
    name = " · ".join(parts).strip()
    return name or link_text or title_attr or f"Server {idx}"


def _is_root_only(url: str) -> bool:
    try:
        p = urllib.parse.urlparse(url)
        return (p.path in ("", "/")) and not p.query
    except Exception:
        return False


def parse_site_detail(markup: str, base: str, site: dict[str, Any]) -> dict[str, Any]:
    is_sk = site.get("pageFormat", "").lower() == "sveltekit"
    if is_sk:
        m = re.search(r'post_content:"((?:\\.|[^"\\])*)"', markup)
        doc = parse_dom(decode_js_string(m.group(1))) if m else parse_dom(markup)
    else:
        doc = parse_dom(markup)

    if is_sk:
        title = ""
        for st in doc.select("strong"):
            t = st.text()
            if "download " in t.lower():
                t = re.sub(r"^\s*download\s+", "", t, flags=re.I)
                t = re.sub(r"[,|].*$", "", t).strip()
                if t:
                    title = t
                    break
        if not title:
            t_el = doc.select_first(site.get("detailTitle", "h1")) or doc.select_first("h3")
            title = t_el.text().strip() if t_el else ""
    else:
        t_el = doc.select_first(site.get("detailTitle", "h1"))
        title = t_el.text().strip() if t_el else ""

    img = doc.select_first(site.get("detailPoster", "img"))
    if not img and is_sk:
        img = doc.select_first("img[src*='tmdb'], img[src]")
    poster = pick_image_url(base, img, site.get("detailPosterAttr", "src")) if img else None

    syn_el = doc.select_first(site.get("detailSynopsis", "p"))
    syn_attr = site.get("detailSynopsisAttr", "")
    synopsis = (syn_el.attr(syn_attr) if syn_attr else syn_el.text()).strip() if syn_el else ""

    excludes = [str(x).lower() for x in (site.get("detailServerExclude") or []) if x]
    seen_urls: set[str] = set()
    servers: list[dict[str, Any]] = []
    pending_hubdrives: list[tuple[Node | None, dict[str, Any]]] = []
    seen_dl_hubcloud: set[int] = set()

    for el in doc.select(site.get("detailServer", "a.server")):
        href_raw = el.attr(site.get("detailServerLinkAttr", "href")).strip()
        href = resolve_url(base, href_raw) if href_raw else ""
        if not href or href == base or _is_root_only(href) or href in seen_urls:
            continue
        link_text = el.text().strip()
        if any(ex in link_text.lower() for ex in excludes):
            continue
        seen_urls.add(href)
        label = _extract_server_label(el, site.get("detailServerLabel", ""))
        title_attr = el.attr(site.get("detailServerNameAttr", "title")).strip()
        name = _build_server_name(label, title_attr, link_text, len(servers) + 1)
        if is_sk and label:
            ep_m = re.search(r"\bEpisode\s*\d+\b", label, re.I)
            if ep_m and ep_m.group(0).lower() not in name.lower():
                name = f"{ep_m.group(0)} — {name}"
        meta = parse_server_meta(name)
        # Prefer explicit Season tag in the link label itself before falling back to post title
        season_m = SEASON_RX.search(name) or SEASON_RX.search(title)
        srv = {
            "name": name,
            "url": href,
            "source": site.get("name"),
            "siteId": site.get("id"),
            "host": host_of(href),
            "season": int(season_m.group(1)) if season_m else None,
            **meta,
        }
        dl_item = next((p for p in el.parents() if "download-item" in p.classes()), None)
        is_hc = "hubcloud" in name.lower() or "hubcloud" in href.lower()
        is_hd = "hubdrive" in name.lower() or "hubdrive" in href.lower()
        if dl_item is not None and is_hd:
            pending_hubdrives.append((dl_item, srv))
            continue
        if dl_item is not None and is_hc:
            seen_dl_hubcloud.add(id(dl_item))
        servers.append(srv)

    for dl_item, srv in pending_hubdrives:
        if dl_item is None or id(dl_item) not in seen_dl_hubcloud:
            servers.append(srv)

    ym = YEAR_RX.search(title)
    return {
        "title": title or "Untitled",
        "poster": poster,
        "synopsis": synopsis,
        "year": ym.group(1) if ym else None,
        "servers": servers,
        "siteId": site.get("id"),
        "siteName": site.get("name"),
    }


# ---------------------------------------------------------------------------
# NetMirror (net11.cc ecosystem) — rotating mobile-API gateway
# ---------------------------------------------------------------------------

NETMIRROR_GATEWAYS = [
    "https://net89.cc",
    "https://net52.cc",
    "https://net77.cc",
    "https://net11.cc",
]
NETMIRROR_OTTS = ("nf", "hs", "pv")
NETMIRROR_PROVIDERS = {"nf": "Netflix", "hs": "Hotstar", "pv": "Prime Video"}
_NETMIRROR_LOCK = threading.Lock()
_NETMIRROR_STATE: dict[str, Any] = {"host": "", "token": "", "ts": 0.0}


def netmirror_ref_parts(url: str) -> tuple[str, str] | None:
    m = re.match(r"^netmirror://([a-z0-9]+)/([A-Za-z0-9]+)", (url or "").strip())
    if not m:
        return None
    ott = m.group(1).lower()
    if ott not in NETMIRROR_OTTS:
        return None
    return ott, m.group(2)


def netmirror_pref(ott: str) -> str:
    return "" if ott == "nf" else f"{ott}/"


def netmirror_gateway(force: bool = False) -> tuple[str, str]:
    with _NETMIRROR_LOCK:
        st = _NETMIRROR_STATE
        if not force and st["host"] and st["token"] and time.time() - st["ts"] < 1500:
            return st["host"], st["token"]
    for host in NETMIRROR_GATEWAYS:
        try:
            r = http_pool.post(
                host + "/verify.php",
                data={"g-recaptcha-response": "abc123"},
                headers={
                    "User-Agent": DEFAULT_UA,
                    "Referer": host + "/",
                    "Origin": host,
                    "Accept": "*/*",
                },
                timeout=8,
                allow_redirects=False,
            )
            m = re.search(r"t_hash_t=([^;,\s]+)", r.headers.get("set-cookie", ""))
            if not m:
                continue
            token = m.group(1)
            with _NETMIRROR_LOCK:
                _NETMIRROR_STATE.update({"host": host, "token": token, "ts": time.time()})
            return host, token
        except Exception:
            continue
    return "https://net89.cc", ""


def netmirror_get_json(
    path: str,
    ott: str,
    params: dict[str, Any] | None = None,
    timeout: float = 12.0,
    _retry: bool = True,
) -> Any:
    host, token = netmirror_gateway()
    headers = {
        "User-Agent": DEFAULT_UA,
        "Referer": host + "/",
        "Origin": host,
        "Accept": "application/json, text/plain, */*",
        "Cookie": f"t_hash_t={token}; ott={ott}; hd=on",
    }
    r = http_pool.get(host + path, params=params, headers=headers, timeout=timeout)
    if _retry and (r.status_code in (301, 302, 403) or "cf-mitigated" in {k.lower() for k in r.headers}):
        with _NETMIRROR_LOCK:
            _NETMIRROR_STATE["token"] = ""
        host, token = netmirror_gateway(force=True)
        headers["Referer"] = host + "/"
        headers["Origin"] = host
        headers["Cookie"] = f"t_hash_t={token}; ott={ott}; hd=on"
        r = http_pool.get(host + path, params=params, headers=headers, timeout=timeout)
    if r.status_code >= 400:
        raise RuntimeError(f"NetMirror HTTP {r.status_code}")
    return r.json()


def netmirror_search_items(query: str, otts: list[str] | tuple[str, ...] | None = None) -> list[dict[str, Any]]:
    q = (query or "").strip()
    if not q:
        return []
    wanted = tuple(o for o in (otts or NETMIRROR_OTTS) if o in NETMIRROR_OTTS)
    if not wanted:
        wanted = ("hs", "nf", "pv")
    ck = f"netmirror:search:{q.lower()}:{','.join(wanted)}"
    cached = cache.get(ck)
    if cached is not None:
        return cached
    merged: list[dict[str, Any]] = []
    seen: set[tuple[str, str]] = set()
    for ott in wanted:
        try:
            data = netmirror_get_json(
                f"/mobile/{netmirror_pref(ott)}search.php",
                ott,
                {"s": q, "t": 1},
                timeout=10,
            )
        except Exception:
            continue
        for row in (data.get("searchResult") or [])[:12]:
            rid = str(row.get("id") or "").strip()
            title = str(row.get("t") or "").strip()
            if not rid or not title or (ott, rid) in seen:
                continue
            seen.add((ott, rid))
            ref = f"netmirror://{ott}/{rid}"
            provider = NETMIRROR_PROVIDERS.get(ott, ott)
            year = row.get("y")
            poster = f"https://imgcdn.kim/pv/1920/{rid}.jpg" if ott == "pv" else None
            merged.append({
                "id": ref,
                "title": title,
                "url": ref,
                "poster": poster,
                "year": str(year) if year else None,
                "source": f"NetMirror · {provider}",
                "siteId": "netmirror",
                "provider": ott,
            })
    cache.set(ck, merged, 180)
    return merged


def netmirror_post(ott: str, media_id: str) -> dict[str, Any]:
    ck = f"netmirror:post:{ott}:{media_id}"
    cached = cache.get(ck)
    if cached is not None:
        return cached
    pref = netmirror_pref(ott)
    d = netmirror_get_json(f"/mobile/{pref}post.php", ott, {"id": media_id, "t": 1}, timeout=12)
    if not isinstance(d, dict):
        d = {}
    # Some mirrors answer on the global path only; hs/pv need prefixed path.
    if not d.get("title") and pref:
        try:
            alt = netmirror_get_json("/mobile/post.php", ott, {"id": media_id, "t": 1}, timeout=10)
            if isinstance(alt, dict) and alt.get("title"):
                d = alt
        except Exception:
            pass
    cache.set(ck, d, 300)
    return d


def netmirror_playlist(ott: str, media_id: str) -> dict[str, Any]:
    ck = f"netmirror:playlist:{ott}:{media_id}"
    cached = cache.get(ck)
    if cached is not None:
        return cached
    pref = netmirror_pref(ott)
    data = netmirror_get_json(f"/mobile/{pref}playlist.php", ott, {"id": media_id}, timeout=12)
    entry = data[0] if isinstance(data, list) and data else (data if isinstance(data, dict) else {})
    host, _ = netmirror_gateway()
    sources: list[dict[str, Any]] = []
    for s in entry.get("sources") or []:
        f = str(s.get("file") or "").strip()
        if not f:
            continue
        if f.startswith("http"):
            u = f
        elif f.startswith("//"):
            u = "https:" + f
        else:
            u = host + (f if f.startswith("/") else "/" + f)
        label = str(s.get("label") or "Auto").strip()
        qlow = u.lower()
        if "q=1080p" in qlow or label.lower() == "full hd":
            quality = "1080p"
        elif "q=720p" in qlow or label.lower() == "mid hd":
            quality = "720p"
        elif "q=480p" in qlow or label.lower() == "low hd":
            quality = "480p"
        else:
            quality = "auto"
        sources.append({"label": label, "url": u, "quality": quality})
    out = {
        "image2": str(entry.get("image2") or "").strip(),
        "sources": sources,
        "tracks": entry.get("tracks") or [],
        "host": host,
    }
    cache.set(ck, out, 120)
    return out


def netmirror_make_stream(ott: str, media_id: str, host: str, src: dict[str, Any]) -> dict[str, Any]:
    provider = NETMIRROR_PROVIDERS.get(ott, ott)
    master_url = str(src.get("url") or "")
    path_name = urllib.parse.urlparse(master_url).path.rstrip("/").split("/")[-1] or f"{media_id}.m3u8"
    return {
        "name": f"NetMirror · {provider} · {src.get('label') or 'Auto'}",
        "url": master_url,
        "source": f"NetMirror · {provider}",
        "siteId": "netmirror",
        "host": host_of(master_url) or host_of(host),
        "referer": host.rstrip("/") + "/",
        "quality": src.get("quality") or "auto",
        "type": "hls",
        "isVerifiedVideo": True,
        "fileName": path_name,
        "contentLengthBytes": 0,
        "latencyMs": 0,
        "tags": ["NetMirror", provider],
    }


def netmirror_find_episode(ott: str, show_id: str, season: int, episode: int) -> str:
    ck = f"netmirror:epmap:{ott}:{show_id}:{season}:{episode}"
    cached = cache.get(ck)
    if cached is not None:
        return str(cached)
    post = netmirror_post(ott, show_id)
    pref = netmirror_pref(ott)
    season_id = ""
    for sr in post.get("season") or []:
        try:
            sn = int(str(sr.get("s") or "").strip())
        except Exception:
            continue
        if sn == season:
            season_id = str(sr.get("id") or "").strip()
            break
    if not season_id:
        return ""
    try:
        data = netmirror_get_json(
            f"/mobile/{pref}episodes.php",
            ott,
            {"s": season_id, "t": 1, "page": 1},
            timeout=10,
        )
    except Exception:
        return ""
    for ep in data.get("episodes") or []:
        raw = str(ep.get("ep") or "")
        m = re.search(r"\d+", raw)
        if not m:
            continue
        if int(m.group(0)) == episode and str(ep.get("id") or "").strip():
            found = str(ep.get("id")).strip()
            cache.set(ck, found, 300)
            return found
    return ""


def netmirror_detail(url: str) -> dict[str, Any]:
    parts = netmirror_ref_parts(url)
    if not parts:
        return {"error": "Invalid NetMirror reference"}
    ott, media_id = parts
    ck = f"netmirror:detail:{ott}:{media_id}"
    cached = cache.get(ck)
    if cached is not None:
        return cached
    provider = NETMIRROR_PROVIDERS.get(ott, ott)
    post = netmirror_post(ott, media_id)
    pref = netmirror_pref(ott)
    is_series = str(post.get("type") or "").lower() == "t" or bool(post.get("season"))
    genres = [g.strip() for g in str(post.get("genre") or "").split(",") if g.strip()]
    languages: list[str] = []
    for item in post.get("lang") or []:
        if isinstance(item, dict) and item.get("l"):
            languages.append(str(item.get("l")))
    seasons: list[int] = []
    episodes: list[dict[str, Any]] = []
    poster = f"https://imgcdn.kim/pv/1920/{media_id}.jpg" if ott == "pv" else None
    servers: list[dict[str, Any]] = []

    if is_series:
        season_rows = list(post.get("season") or [])[:40]

        def fetch_season(sr: dict[str, Any]) -> tuple[dict[str, Any], list[dict[str, Any]]]:
            sid = str(sr.get("id") or "").strip()
            if not sid:
                return sr, []
            try:
                data = netmirror_get_json(
                    f"/mobile/{pref}episodes.php",
                    ott,
                    {"s": sid, "t": 1, "page": 1},
                    timeout=10,
                )
                return sr, list(data.get("episodes") or [])
            except Exception:
                return sr, []

        if season_rows:
            with concurrent.futures.ThreadPoolExecutor(max_workers=min(4, len(season_rows))) as ex:
                fetched = list(ex.map(fetch_season, season_rows))
        else:
            fetched = []
        for sr, eps in fetched:
            try:
                sn = int(str(sr.get("s") or "").strip())
            except Exception:
                sn = 1
            if sn not in seasons:
                seasons.append(sn)
            for ep in eps:
                raw_ep = str(ep.get("ep") or "")
                em = re.search(r"\d+", raw_ep)
                if not em:
                    continue
                episodes.append({
                    "id": str(ep.get("id") or ""),
                    "season": sn,
                    "episode": int(em.group(0)),
                    "title": str(ep.get("t") or f"Episode {em.group(0)}"),
                    "overview": "",
                    "thumbnail": "",
                })
        seasons.sort()
        episodes.sort(key=lambda e: (e["season"], e["episode"]))
    else:
        try:
            pl = netmirror_playlist(ott, media_id)
        except Exception:
            pl = {"image2": "", "sources": [], "host": netmirror_gateway()[0]}
        if pl.get("image2"):
            poster = pl["image2"]
        sources = pl.get("sources") or []
        if sources:
            auto = next((s for s in sources if str(s.get("label") or "").lower() == "auto"), sources[0])
            servers.append(netmirror_make_stream(ott, media_id, str(pl.get("host") or ""), auto))

    out = {
        "title": str(post.get("title") or "").strip() or "Untitled",
        "poster": poster,
        "synopsis": str(post.get("desc") or "").strip(),
        "year": str(post.get("year") or "").strip() or None,
        "genres": genres,
        "languages": languages,
        "siteId": "netmirror",
        "siteName": f"NetMirror · {provider}",
        "mediaType": "series" if is_series else "movie",
        "seasons": seasons,
        "episodes": episodes,
        "servers": servers,
    }
    cache.set(ck, out, 300)
    return out


def netmirror_play_best(
    url: str,
    only_1080: bool = True,
    season: int | None = None,
    episode: int | None = None,
) -> dict[str, Any]:
    t0 = time.time()
    parts = netmirror_ref_parts(url)
    if not parts:
        return {"title": "", "stream": None, "streams": [], "elapsedMs": 0}
    ott, media_id = parts
    ck = f"netmirror:play:{ott}:{media_id}:{season or 0}:{episode or 0}"
    cached = cache.get(ck)
    if cached is not None and cached.get("stream"):
        return cached
    try:
        post = netmirror_post(ott, media_id)
    except Exception as e:
        return {"title": "", "stream": None, "streams": [], "error": str(e), "elapsedMs": int((time.time() - t0) * 1000)}
    title = str(post.get("title") or "").strip()
    is_series = str(post.get("type") or "").lower() == "t" or bool(post.get("season"))
    target_id = media_id
    if is_series:
        if not (season and episode):
            return {
                "title": title,
                "stream": None,
                "streams": [],
                "series": True,
                "elapsedMs": int((time.time() - t0) * 1000),
            }
        target_id = netmirror_find_episode(ott, media_id, int(season), int(episode))
        if not target_id:
            return {"title": title, "stream": None, "streams": [], "error": "Episode not found", "elapsedMs": int((time.time() - t0) * 1000)}
    try:
        pl = netmirror_playlist(ott, target_id)
    except Exception as e:
        return {"title": title, "stream": None, "streams": [], "error": str(e), "elapsedMs": int((time.time() - t0) * 1000)}
    sources = pl.get("sources") or []
    if not sources:
        return {"title": title, "stream": None, "streams": [], "error": "No sources", "elapsedMs": int((time.time() - t0) * 1000)}
    auto = next((s for s in sources if str(s.get("label") or "").lower() == "auto"), sources[0])
    stream = netmirror_make_stream(ott, target_id, str(pl.get("host") or ""), auto)
    # Fail closed on NetMirror's rate-limit placeholder playlists (generic 220884 file).
    try:
        m = http_pool.get(
            stream["url"],
            headers={"User-Agent": DEFAULT_UA, "Referer": stream["referer"]},
            timeout=8,
        )
        mtxt = m.text[:8192] if m.status_code < 400 else ""
        if m.status_code >= 400 or "files/220884/" in mtxt or "https:///" in mtxt:
            return {
                "title": title,
                "stream": None,
                "streams": [],
                "error": "NetMirror rate-limited (wait a few minutes and retry)",
                "elapsedMs": int((time.time() - t0) * 1000),
            }
    except Exception:
        return {"title": title, "stream": None, "streams": [], "error": "NetMirror stream check failed", "elapsedMs": int((time.time() - t0) * 1000)}
    stream["serverName"] = stream.get("name") or "NetMirror"
    if season and episode:
        stream["season"] = int(season)
        stream["episode"] = int(episode)
    res = {
        "title": title,
        "stream": stream,
        "streams": [stream],
        "elapsedMs": int((time.time() - t0) * 1000),
    }
    cache.set(ck, res, 90)
    return res


def netmirror_rows(site: dict[str, Any], list_idx: int = 0) -> dict[str, Any]:
    raw_otts = site.get("netmirrorOtts") or ([site.get("netmirrorOtt")] if site.get("netmirrorOtt") else None)
    otts = tuple(str(o).lower() for o in (raw_otts or ["nf"]) if str(o).lower() in NETMIRROR_OTTS) or ("nf",)
    ck = f"netmirror:rows:{','.join(otts)}"
    cached = cache.get(ck)
    if cached is not None:
        return cached
    lists = site.get("lists") or [{"title": "Top Searches"}]
    items: list[dict[str, Any]] = []
    seen: set[str] = set()
    err = None
    for ott in otts:
        try:
            data = netmirror_get_json(
                f"/mobile/{netmirror_pref(ott)}search.php",
                ott,
                {"t": 1},
                timeout=10,
            )
            provider = NETMIRROR_PROVIDERS.get(ott, ott)
            for row in (data.get("searchResult") or [])[:24]:
                rid = str(row.get("id") or "").strip()
                title = str(row.get("t") or "").strip()
                if not rid or not title or rid in seen:
                    continue
                seen.add(rid)
                ref = f"netmirror://{ott}/{rid}"
                poster = f"https://imgcdn.kim/pv/1920/{rid}.jpg" if ott == "pv" else None
                items.append({
                    "id": ref,
                    "title": title,
                    "url": ref,
                    "poster": poster,
                    "source": f"NetMirror · {provider}",
                    "siteId": "netmirror",
                    "provider": ott,
                })
        except Exception as e:
            err = str(e)
            continue
    if items:
        err = None
    res = {
        "siteId": site.get("id", "netmirror"),
        "siteName": site.get("name", "NetMirror"),
        "title": lists[0].get("title", "Top Searches"),
        "listIndex": 0,
        "lists": [l.get("title", "List") for l in lists],
        "items": items,
        "error": err,
    }
    cache.set(ck, res, 180)
    return res


def search_site(site: dict[str, Any], query: str) -> dict[str, Any]:
    sid = site.get("id", "")
    sname = site.get("name", sid)
    tpl = site.get("searchUrlTemplate", "")
    if str(site.get("searchType") or "").lower() == "netmirror":
        try:
            ott_filter = site.get("netmirrorOtts") or ([site.get("netmirrorOtt")] if site.get("netmirrorOtt") else None)
            items = netmirror_search_items(query, ott_filter)
            return {"siteId": sid, "siteName": sname, "items": items[:24], "error": None}
        except Exception as e:
            return {"siteId": sid, "siteName": sname, "items": [], "error": str(e)}
    if not tpl or not query.strip():
        return {"siteId": sid, "siteName": sname, "items": [], "error": None}
    q_enc = urllib.parse.quote_plus(query.strip())
    url = tpl.replace("{query}", q_enc)
    ck = f"site_search:{sid}:{query.strip().lower()}"
    cached = cache.get(ck)
    if cached is not None:
        return cached
    try:
        try:
            text, final_url, status = fetch_text(
                url,
                referer=site.get("referer") or (site.get("baseUrl", "") + "/"),
                ua=site.get("userAgent") or DEFAULT_UA,
                timeout=10.0,
            )
        except Exception as first_err:
            if "timed out" not in str(first_err).lower():
                raise
            # Slow hosts (e.g. Movies4u) often answer on a second attempt.
            text, final_url, status = fetch_text(
                url,
                referer=site.get("referer") or (site.get("baseUrl", "") + "/"),
                ua=site.get("userAgent") or DEFAULT_UA,
                timeout=18.0,
            )
        if is_challenge_page(text, status):
            res = {"siteId": sid, "siteName": sname, "items": [], "error": "challenge_required"}
            cache.set(ck, res, 60)
            return res
        if status >= 400:
            res = {"siteId": sid, "siteName": sname, "items": [], "error": f"HTTP {status}"}
            cache.set(ck, res, 60)
            return res
        if site.get("searchType", "").lower() == "typesense":
            # Typesense permalinks are relative to the site itself, not the search API host.
            items = parse_typesense_search(text, site.get("baseUrl") or final_url, site)
        else:
            items = parse_site_list(text, final_url, site)
        res = {"siteId": sid, "siteName": sname, "items": items[:24], "error": None}
        cache.set(ck, res, 240)
        return res
    except Exception as e:
        res = {"siteId": sid, "siteName": sname, "items": [], "error": str(e)}
        cache.set(ck, res, 60)
        return res


def fetch_site_rows(site: dict[str, Any], list_idx: int = 0) -> dict[str, Any]:
    if str(site.get("searchType") or "").lower() == "netmirror":
        return netmirror_rows(site, list_idx)
    lists = site.get("lists") or []
    if not lists:
        return {"siteId": site["id"], "title": site["name"], "lists": [], "items": [], "error": "No lists configured"}
    idx = max(0, min(list_idx, len(lists) - 1))
    lst = lists[idx]
    url = lst["url"]
    ck = f"site_row:{site['id']}:{url}"
    cached = cache.get(ck)
    if cached is not None:
        return cached
    try:
        text, final_url, status = fetch_text(
            url,
            referer=site.get("referer") or (site.get("baseUrl", "") + "/"),
            ua=site.get("userAgent") or DEFAULT_UA,
            timeout=12.0,
        )
        if is_challenge_page(text, status):
            res = {
                "siteId": site["id"],
                "siteName": site["name"],
                "title": lst["title"],
                "listIndex": idx,
                "lists": [l["title"] for l in lists],
                "items": [],
                "error": "Site returned a browser verification challenge (not bypassed).",
            }
            cache.set(ck, res, 60)
            return res
        if status >= 400:
            raise RuntimeError(f"HTTP {status}")
        items = parse_site_list(text, final_url, site)
        res = {
            "siteId": site["id"],
            "siteName": site["name"],
            "title": lst["title"],
            "listIndex": idx,
            "lists": [l["title"] for l in lists],
            "items": items,
            "error": None,
        }
        cache.set(ck, res, 180)
        return res
    except Exception as e:
        res = {
            "siteId": site["id"],
            "siteName": site["name"],
            "title": lst["title"],
            "listIndex": idx,
            "lists": [l["title"] for l in lists],
            "items": [],
            "error": str(e),
        }
        cache.set(ck, res, 45)
        return res


SOUTH_SERIES_EXCLUDE_RX = re.compile(
    r"\b(?:season\s*\d+|s\d{1,2}(?:\s*e\d{1,2})?|web\s*-?\s*series|tv\s*-?\s*show|tv\s*-?\s*series|complete\s*series|all\s*episodes|episode\s*\d+|ep\s*\d+|mini\s*-?\s*series)\b",
    re.I,
)
_SOUTH_NOISE_RX = re.compile(
    r"\b(?:full\s*movie|in\s*hindi|hindi\s*dubbed|dual\s*audio|multi\s*audio|uncut|org|clean\s*audio|web-?dl|hdrip|bluray|ds4k|4k|uhd|2160p|1080p|720p|480p|360p|hq-?hdtc|hdtc|hdts|south\s*(?:indian|hindi)?\s*movie|dd5\.1|hevc|x264|x265|esub|tamil|telugu|malayalam|kannada|english|line)\b",
    re.I,
)


def _is_south_movie_only(title: str) -> bool:
    t = (title or "").strip()
    if not t:
        return False
    if SOUTH_SERIES_EXCLUDE_RX.search(t) or SEASON_RX.search(t):
        return False
    # Drop titles that explicitly list only sub-1080p quality (unless truncated before 1080p)
    truncated = t.rstrip().endswith(("[", "|", "-", "…", "(", "—"))
    if not truncated and re.search(r"\b(?:480p|720p|360p)\b", t, re.I) and not re.search(r"\b1080p\b", t, re.I):
        return False
    return True


def _south_dedup_key(title: str) -> str:
    ym = YEAR_RX.search(title or "")
    yr = ym.group(1) if ym else ""
    base = re.split(r"[\(\[|]", title or "", maxsplit=1)[0]
    base = _SOUTH_NOISE_RX.sub(" ", base)
    base = re.sub(r"\b(?:19\d{2}|20\d{2})\b", " ", base)
    base = re.sub(r"[^a-z0-9]+", " ", base.lower()).strip()
    return f"{base}|{yr}" if base else (title or "").lower().strip()


def fetch_south_movies(sub: str = "all", force: bool = False) -> dict[str, Any]:
    """Aggregate South Indian movies ONLY (excluding web series) across configured direct-link sites."""
    sub_norm = (sub or "all").strip().lower()
    if sub_norm not in ("all", "south", "tamil", "telugu"):
        sub_norm = "all"
    ck = f"south_movies:{sub_norm}"
    if not force:
        cached = cache.get(ck)
        if cached is not None:
            return cached

    if sub_norm == "tamil":
        pat = re.compile(r"\btamil\b", re.I)
    elif sub_norm == "telugu":
        pat = re.compile(r"\btelugu\b", re.I)
    else:
        pat = re.compile(r"^south\b", re.I)

    targets: list[tuple[dict[str, Any], int, str]] = []
    for s in load_sites():
        for i, lst in enumerate(s.get("lists") or []):
            lt = str(lst.get("title") or "")
            if pat.search(lt):
                targets.append((s, i, lt))

    if not targets:
        return {"items": [], "sources": [], "sub": sub_norm, "error": "No South movie lists configured in sites.json"}

    def _load_target(t: tuple[dict[str, Any], int, str]) -> tuple[dict[str, Any], str, dict[str, Any]]:
        s, idx, lt = t
        return s, lt, fetch_site_rows(s, idx)

    raw_items: list[dict[str, Any]] = []
    sources: list[dict[str, Any]] = []
    with concurrent.futures.ThreadPoolExecutor(max_workers=min(8, len(targets))) as ex:
        results = list(ex.map(_load_target, targets))

    for s, lt, row in results:
        kept = 0
        for it in row.get("items") or []:
            title = str(it.get("title") or "").strip()
            if not _is_south_movie_only(title):
                continue
            ym = YEAR_RX.search(title)
            yr = ym.group(1) if ym else ""
            has_1080 = bool(re.search(r"\b1080p\b", title, re.I))
            item_copy = dict(it)
            item_copy["mediaType"] = "movie"
            item_copy["isSouth"] = True
            item_copy["strict1080"] = True
            item_copy["has1080Tag"] = has_1080
            item_copy["year"] = yr or item_copy.get("year")
            item_copy["source"] = f"{s.get('name')} · {'1080p' if has_1080 else 'South'}"
            item_copy["languages"] = [lt]
            raw_items.append(item_copy)
            kept += 1
        sources.append({
            "siteId": s["id"],
            "siteName": s.get("name") or s["id"],
            "listTitle": lt,
            "count": kept,
            "error": row.get("error"),
        })

    # Deduplicate by normalized movie title + year, preferring entries with poster and explicit 1080p tag
    dedup_map: dict[str, dict[str, Any]] = {}
    order_keys: list[str] = []
    for it in raw_items:
        dk = _south_dedup_key(it.get("title") or "")
        prev = dedup_map.get(dk)
        if prev is None:
            dedup_map[dk] = it
            order_keys.append(dk)
            continue
        prev_score = (1 if prev.get("has1080Tag") else 0) + (1 if prev.get("poster") else 0)
        cur_score = (1 if it.get("has1080Tag") else 0) + (1 if it.get("poster") else 0)
        if cur_score > prev_score:
            dedup_map[dk] = it

    items = [dedup_map[k] for k in order_keys]
    # Keep newest/1080p-tagged movies at the top
    items.sort(key=lambda x: (1 if x.get("has1080Tag") else 0, int(x.get("year") or 0)), reverse=True)
    res = {"items": items, "sources": sources, "sub": sub_norm, "count": len(items), "strict1080": True}
    cache.set(ck, res, 180)
    return res


# ---------------------------------------------------------------------------
# Cross-server fan-out matching for Discover (cm://) titles
# ---------------------------------------------------------------------------

STOP_WORDS = {"the", "a", "an", "of", "and", "in", "on", "to", "for", "with", "download", "movie", "full", "hd", "web", "dl"}


def _title_tokens(s: str) -> set[str]:
    cleaned = re.sub(r"[^a-z0-9\s]", " ", (s or "").lower())
    return {tok for tok in cleaned.split() if (len(tok) >= 2 or tok.isdigit()) and tok not in STOP_WORDS}


_TITLE_HEAD_CUT_RX = re.compile(
    r"(?:\s*[\(\[\{\|]|\b(?:19\d{2}|20\d{2}|web[\s._-]?dl|web[\s._-]?rip|bluray|blu[\s._-]?ray|hdrip|brrip|dvdrip|hdtc|hdts|camrip|4k|uhd|2160p|1080p|720p|480p|360p|hindi|tamil|telugu|malayalam|kannada|english|urdu|japanese|korean|dual[\s._-]?audio|multi[\s._-]?audio|season[\s._-]*\d+|s\d{1,2}(?:e\d{1,2})?|ep(?:isode)?[\s._-]*\d+|dd5\.1|ddp5\.1|hevc|x264|x265|10bit|esubs?|org|uncut|remastered|remux|hdr10?|ds4k|complete|batch|www\.\S+)\b)",
    re.I,
)

_SERIES_HEAD_NOISE = {
    "season", "seasons", "complete", "series", "web", "tv", "show", "all",
    "episode", "episodes", "ep", "eps", "pack", "combined", "full", "vol",
    "volume", "part", "pt", "nf", "amzn", "netflix", "prime", "hotstar",
    "jiocinema", "sony", "zee5", "hd", "download", "dubbed", "subbed",
}

_SEQUEL_NUM_TOKENS = {
    "1", "2", "3", "4", "5", "6", "7", "8", "9", "0",
    "one", "two", "three", "four", "five", "ii", "iii", "iv", "vi",
}


def _extract_title_head(raw: str) -> str:
    s = re.sub(r"[._]+", " ", (raw or "").strip())
    s = re.sub(r"[\-–—:]+", " ", s)
    m = _TITLE_HEAD_CUT_RX.search(s)
    if m and m.start() > 0:
        s = s[: m.start()]
    elif m and m.start() == 0:
        # Handle numeric-only titles like "2012.2009.1080p.mkv" or "1917.2019.1080p.mkv"
        m2 = _TITLE_HEAD_CUT_RX.search(s, m.end())
        if m2 and m2.start() > 0:
            s = s[: m2.start()]
    return re.sub(r"\s+", " ", s).strip()


def _parse_year_bounds(target_year: str | None) -> tuple[int | None, int | None, bool]:
    raw = str(target_year or "").strip()
    if not raw:
        return None, None, False
    yrs = [int(y) for y in YEAR_RX.findall(raw)]
    if not yrs:
        return None, None, False
    ongoing = bool(re.search(r"[-–—]\s*$", raw))
    if len(yrs) >= 2:
        return yrs[0], yrs[-1], ongoing
    return yrs[0], (None if ongoing else yrs[0]), ongoing


def _match_score(entry_title: str, target_title: str, target_year: str | None, is_series: bool = False) -> int:
    et_raw = (entry_title or "").strip()
    if not et_raw:
        return 0
    # Reject TV series / seasons when looking for a movie
    if not is_series and (SEASON_RX.search(et_raw) or re.search(r"\b(?:web[\s._-]?series|tv[\s._-]?show|complete\s+season|all\s+episodes)\b", et_raw, re.I)):
        return 0

    tt = _title_tokens(target_title)
    if not tt:
        return 0
    et = _title_tokens(et_raw)
    overlap = len(et & tt)
    if overlap == 0:
        return 0
    ratio = overlap / len(tt)
    if ratio < 0.7:
        return 0

    # Strict title-head check for BOTH movies and series so:
    # - "Devil in Dune (2021)" never matches "Dune (2021)"
    # - "Black Clover: Sword of the Wizard King" / "Dark Matter" / "The Dark Knight" never match "Black Clover" / "Dark"
    # - "Spider-Man: Brand New (2026)" never matches "Spider-Man: Brand New Day (2026)"
    # - "Dhurandhar (2025)" never matches "Dhurandhar 2 (2026)"
    head_tokens = _title_tokens(_extract_title_head(et_raw))
    if is_series and head_tokens:
        head_tokens = {tok for tok in head_tokens if not (tok in _SERIES_HEAD_NOISE and tok not in tt)}
    extra = head_tokens - tt
    if head_tokens:
        missing = tt - head_tokens
        # Never drop a sequel digit/roman numeral that is part of the target title
        if any(tok in _SEQUEL_NUM_TOKENS for tok in missing):
            return 0
        # For <= 5-token titles, require all core target tokens to be present in the title head
        if len(tt) <= 5 and missing:
            return 0
        if len(tt) > 5 and (len(tt - missing) / len(tt)) < 0.8:
            return 0
        # Allow "Part One" / "Part 1" alias only for movies when target has no part/number
        allowed_part_one = {"part", "one", "1", "pt", "i"}
        target_has_num = any(tok in _SEQUEL_NUM_TOKENS or tok == "part" for tok in tt)
        is_part_one_alias = (not is_series) and (not target_has_num) and extra and extra.issubset(allowed_part_one) and ("one" in extra or "1" in extra or "i" in extra)
        if extra and not is_part_one_alias:
            return 0

    # Strict year check: supports single year for movies and year ranges ("2017–2020", "2019–") for series
    y_start, y_end, ongoing = _parse_year_bounds(target_year)
    all_entry_yrs = [int(y) for y in YEAR_RX.findall(et_raw)]
    if y_start is not None:
        if any(
            (y >= y_start - 1 and (ongoing or (y_end is not None and y <= y_end + 1)))
            if is_series
            else (abs(y - y_start) <= 1)
            for y in all_entry_yrs
        ):
            year_bonus = 40 if (y_start in all_entry_yrs) else -10
        elif all_entry_yrs:
            return 0
        else:
            year_bonus = 0
    else:
        year_bonus = 0

    exact_bonus = 40 if head_tokens == tt else 0
    return int(ratio * 100) + exact_bonus + year_bonus


_SEASON_RANGE_RX = re.compile(
    r"\b(?:Seasons?|S)\s*0*(\d{1,2})\s*(?:[-–—]|to|&)\s*(?:Seasons?|S)?\s*0*(\d{1,2})\b",
    re.I,
)


def _title_covers_season(text: str, target_season: int) -> tuple[bool, bool]:
    """Returns (explicitly_matches, explicitly_wrong) handling multi-season packs like 'Season 1 - 2'."""
    raw = text or ""
    rng = _SEASON_RANGE_RX.search(raw)
    if rng:
        s1, s2 = int(rng.group(1)), int(rng.group(2))
        lo, hi = (s1, s2) if s1 <= s2 else (s2, s1)
        if lo <= target_season <= hi:
            return True, False
        return False, True
    nums = [int(x) for x in SEASON_RX.findall(raw)]
    if not nums:
        return False, False
    if target_season in nums:
        return True, False
    return False, True


def fanout_servers_for_title(title: str, year: str | None, is_series: bool = False) -> tuple[list[dict[str, Any]], list[dict[str, Any]]]:
    """Returns (servers, site_statuses)."""
    sites = load_sites()

    def query_one(site: dict[str, Any]) -> tuple[list[dict[str, Any]], dict[str, Any]]:
        sid = site["id"]
        sname = site["name"]
        # For WordPress/HTML sites, searching "From 2022" can return unrelated 2022 posts with 0 title matches.
        # Fall back to bare title whenever no result scores >= 70 (not just when items is empty).
        y_first = (YEAR_RX.findall(str(year or "")) or [""])[0]
        queries = [title] if is_series else ([f"{title} {y_first}".strip(), title] if y_first else [title])
        seen_q: set[str] = set()
        scored: list[tuple[int, dict[str, Any]]] = []
        last_err = None
        for q in queries:
            if not q or q.lower() in seen_q:
                continue
            seen_q.add(q.lower())
            sr = search_site(site, q)
            if sr["error"]:
                last_err = sr["error"]
                continue
            cur_scored = []
            for it in sr["items"]:
                sc = _match_score(it["title"], title, year, is_series=is_series)
                if sc >= 70:
                    cur_scored.append((sc, it))
            if cur_scored:
                scored.extend(cur_scored)
                break
        if not scored and last_err:
            return [], {"siteId": sid, "siteName": sname, "count": 0, "error": last_err}
        # Deduplicate matched pages by URL, keeping highest score
        by_url: dict[str, tuple[int, dict[str, Any]]] = {}
        for sc, it in scored:
            u = it.get("url") or ""
            if u and (u not in by_url or sc > by_url[u][0]):
                by_url[u] = (sc, it)
        scored_dedup = sorted(by_url.values(), key=lambda x: x[0], reverse=True)
        matched_pages = [it for _, it in scored_dedup[:(4 if is_series else 2)]]
        collected: list[dict[str, Any]] = []
        if str(site.get("searchType") or "").lower() == "netmirror":
            for page in matched_pages[:1]:
                try:
                    det = netmirror_detail(page["url"])
                    for srv in det.get("servers") or []:
                        srv["postTitle"] = page["title"]
                        collected.append(srv)
                except Exception:
                    continue
            return collected, {"siteId": sid, "siteName": sname, "count": len(collected), "error": None}
        for page in matched_pages:
            try:
                markup, final_url, status = fetch_text(
                    page["url"],
                    referer=site.get("referer") or (site.get("baseUrl", "") + "/"),
                    ua=site.get("userAgent") or DEFAULT_UA,
                    timeout=10.0,
                )
                if status >= 400 or is_challenge_page(markup, status):
                    continue
                det = parse_site_detail(markup, final_url, site)
                for srv in det["servers"]:
                    srv["postTitle"] = page["title"]
                    collected.append(srv)
            except Exception:
                continue
        return collected, {"siteId": sid, "siteName": sname, "count": len(collected), "error": None}

    servers: list[dict[str, Any]] = []
    statuses: list[dict[str, Any]] = []
    with concurrent.futures.ThreadPoolExecutor(max_workers=len(sites) or 1) as ex:
        for srvs, st in ex.map(query_one, sites):
            servers.extend(srvs)
            statuses.append(st)

    # Sort best quality first (4K / 1080p / 720p), then smaller fast files
    q_rank = {"4K": 4, "1080p": 3, "720p": 2, "480p": 1, "360p": 0}
    servers.sort(key=lambda s: (q_rank.get(s.get("quality") or "", -1), -(s.get("sizeGb") or 99)), reverse=True)
    return servers, statuses


# ---------------------------------------------------------------------------
# Modular Direct-Link Extractors (mirrors Extractors.kt — no CAPTCHA/CF bypass)
# ---------------------------------------------------------------------------

JUNK_SUBSTRS = (
    "/cdn-cgi/", "/login", "/signup", "/register", "/privacy", "/terms", "/dmca",
    "/about", "/contact", "t.me/", "telegram.", "facebook.com", "twitter.com",
    "instagram.com", "youtube.com", "doubleclick.", "googlesyndication.",
    "adsterra", "popads", "propellerads", "monetag", "negn6f",
    "tinyurl.com/yjrvvdxu", "lh3.googleusercontent.com", "exoclick", "winexch",
    "/drive/admin", "/tg/go", "mailto:",
)
JUNK_EXTS = (".jpg", ".jpeg", ".png", ".webp", ".gif", ".svg", ".css", ".js", ".ico")
VIDEO_EXTS = (".m3u8", ".mp4", ".mkv", ".webm", ".m4v", ".mpd")
LOCKER_HOSTS = (
    "1fichier.", "megaup.", "multiup.", "send.now", "updown.", "uploadhub.",
    "uploadflix.", "frdl.io", "vikingfile.", "streamtape.", "voe.sx", "gofile.",
)


def is_junk(url: str) -> bool:
    low = (url or "").lower()
    clean = low.split("?", 1)[0]
    return any(x in low for x in JUNK_SUBSTRS) or clean.endswith(JUNK_EXTS)


def is_direct_video(url: str) -> bool:
    clean = (url or "").split("?", 1)[0].lower()
    h = host_of(url)
    return (
        clean.endswith(VIDEO_EXTS)
        or "r2.cloudflarestorage.com" in h
        or h.endswith(".r2.dev")
    )


DIRECT_CDN_SUFFIXES = (".workers.dev", ".pages.dev", ".r2.dev")


def is_direct_candidate(url: str) -> bool:
    """True for URLs worth probing directly (video extensions or CDN workers)."""
    clean = (url or "").split("?", 1)[0].lower()
    h = host_of(url)
    return (
        is_direct_video(url)
        or any(h == s[1:] or h.endswith(s) for s in DIRECT_CDN_SUFFIXES)
        or bool(re.search(r"\.(?:mkv|mp4|webm|m4v)\.zip$", clean))
    )


def _browser_format_rank(item: dict[str, Any]) -> int:
    """0 = native MP4/HLS (non-HEVC), 1 = H.264/x264, 2 = unknown, 3 = HEVC/x265/AV1."""
    url_no_q = str(item.get("url") or "").split("?", 1)[0].lower()
    fn = str(item.get("fileName") or "").lower()
    ct = str(item.get("contentType") or "").lower()
    typ = str(item.get("type") or "").upper()
    hint = str(item.get("codecHint") or "").lower()
    is_hevc = hint in ("hevc", "av1") or bool(re.search(r"\b(?:x265|hevc|h\.?265|av1)\b", fn))
    is_h264 = hint == "h264" or bool(re.search(r"\b(?:x264|h\.?264|avc)\b", fn))
    is_hls_or_mp4 = (
        typ in ("MP4", "HLS")
        or "mp4" in ct
        or "mpegurl" in ct
        or url_no_q.endswith((".mp4", ".m3u8"))
        or fn.endswith((".mp4", ".m3u8"))
    )
    if is_hls_or_mp4 and not is_hevc:
        return 0
    if is_h264 and not is_hevc:
        return 1
    if is_hevc:
        return 3
    return 2


def _cand_format_rank(srv: dict[str, Any]) -> int:
    """Pre-resolve mirror preference: 0 = MP4/HLS, 1 = x264/H.264, 2 = unknown, 3 = x265/HEVC/10bit."""
    txt = f"{srv.get('name') or ''} {srv.get('url') or ''} {srv.get('label') or ''}".lower()
    is_hevc = bool(re.search(r"\b(?:x265|hevc|h\.?265|av1|10[\s._-]?bit|truehd|atmos)\b", txt))
    if re.search(r"\.(?:mp4|m3u8)\b|\bmp4\b|\bhls\b", txt) and not is_hevc:
        return 0
    if re.search(r"\b(?:x264|h\.?264|avc)\b", txt) and not is_hevc:
        return 1
    if is_hevc:
        return 3
    return 2


def _codec_rank(item: dict[str, Any]) -> int:
    """0 = native MP4/HLS, 1 = H.264, 2 = unknown, 3 = HEVC/AV1."""
    return _browser_format_rank(item)


def _decode_atob_chain(raw: str) -> list[str]:
    """Decodes atob('...') and nested atob(atob('...')) payloads that land on a URL."""
    out: list[str] = []
    cur = raw
    for _ in range(3):
        try:
            dec = _b64_decode_str(cur)
        except Exception:
            break
        dec = (dec or "").strip()
        if dec.startswith("http"):
            out.append(dec)
            break
        if re.fullmatch(r"[A-Za-z0-9+/=]{16,}", dec):
            cur = dec
            continue
        break
    return out


def pixeldrain_direct(url: str) -> str | None:
    m = re.search(r"pixeldrain\.([a-z]+)/(?:u|l|api/file)/([A-Za-z0-9_-]+)", url, re.I)
    if not m:
        return None
    tld = (m.group(1) or "dev").lower()
    fid = m.group(2)
    if fid.lower() == "negn6f":
        return None
    if "/l/" in url.lower():
        try:
            txt, _, st = fetch_text(f"https://pixeldrain.{tld}/api/list/{fid}", f"https://pixeldrain.{tld}/", timeout=8)
            if st < 400:
                fm = re.search(r'"id"\s*:\s*"([A-Za-z0-9_-]+)"', txt)
                if fm:
                    return f"https://pixeldrain.{tld}/api/file/{fm.group(1)}?download"
        except Exception:
            return None
        return None
    return f"https://pixeldrain.{tld}/api/file/{fid}?download"


def _rot13(s: str) -> str:
    return codecs.encode(s, "rot_13")


def _b64_decode_str(s: str) -> str:
    padded = s.strip() + "=" * (-len(s.strip()) % 4)
    return base64.b64decode(padded).decode("utf-8", errors="ignore")


def _extract_greenmotors(url: str, referer: str) -> tuple[list[tuple[str, str]], list[tuple[str, str]]]:
    txt, _, st = fetch_text(url, referer, timeout=10)
    if st >= 400:
        return [], []
    m = re.search(r"""s\(\s*['"]o['"]\s*,\s*['"]([^'"]+)['"]""", txt)
    if not m:
        return [], []
    try:
        b1 = _b64_decode_str(m.group(1))
        b2 = _b64_decode_str(b1)
        b3 = _b64_decode_str(_rot13(b2))
        om = re.search(r'"o"\s*:\s*"([^"]+)"', b3)
        if not om:
            return [], []
        target = _b64_decode_str(om.group(1)).strip()
        if not target.startswith("http"):
            return [], []
        if is_direct_video(target) or "pixeldrain" in host_of(target):
            return [(target, url)], []
        return [], [(target, url)]
    except Exception:
        return [], []


def _extract_fastdl(url: str, referer: str) -> tuple[list[tuple[str, str]], list[tuple[str, str]]]:
    sess = make_session(4)
    txt, final_url, st = fetch_text(url, referer, timeout=10, session=sess)
    if st >= 400:
        return [], []
    gm = re.search(r"""https://video-downloads\.googleusercontent\.com/[^\s"'<>]+""", txt)
    if gm:
        return [(gm.group(0).replace("&amp;", "&"), final_url)], []
    doc = parse_dom(txt)

    # New fast-dl.in flow: #r2-panel[data-api="/dl/view.php?..."] -> POST &event=visit, GET &event=list
    api_el = doc.select_first("#r2-panel[data-api], [data-api*='view.php']")
    raw_api = html_mod.unescape(api_el.attr("data-api").strip()) if api_el else ""
    if raw_api:
        api_url = resolve_url(final_url, raw_api)
        origin = origin_of(api_url)
        try:
            sess.post(
                f"{api_url}&event=visit",
                headers={
                    "User-Agent": DEFAULT_UA,
                    "Referer": final_url,
                    "Origin": origin,
                },
                timeout=8,
            )
        except Exception:
            pass
        for attempt in range(3):
            if attempt > 0:
                time.sleep(2.0)
            try:
                jtxt, _, jst = fetch_text(f"{api_url}&event=list", final_url, timeout=8, session=sess)
                if jst >= 400 or not jtxt:
                    continue
                data = json.loads(jtxt)
                html_frag = str(data.get("html") or "")
                if not html_frag.strip():
                    continue
                fdoc = parse_dom(html_frag)
                direct: list[tuple[str, str]] = []
                nxt: list[tuple[str, str]] = []
                for a in fdoc.select("a[href]"):
                    href = sanitize_url(resolve_url(final_url, a.attr("href").strip()))
                    if not href.startswith("http") or is_junk(href):
                        continue
                    if is_direct_video(href) or "pixeldrain" in host_of(href):
                        direct.append((href, final_url))
                    else:
                        nxt.append((href, final_url))
                if direct or nxt:
                    return direct, nxt
            except Exception:
                continue

    # Legacy fast-dl flow: #r2-panel[data-endpoint="/dl/dl.php?..."] -> GET &prepare=1
    ep_el = doc.select_first("#r2-panel[data-endpoint], [data-endpoint*='dl.php']")
    raw_ep = ep_el.attr("data-endpoint").replace("&amp;", "&").strip() if ep_el else ""
    if not raw_ep:
        btn = doc.select_first("a#download-button[href], a.download[href*='dl.php']")
        raw_ep = btn.attr("href").strip() if btn else ""
    endpoint = resolve_url(final_url, raw_ep) if raw_ep else ""
    if not endpoint.startswith("http"):
        return [], []
    sep = "&" if "?" in endpoint else "?"
    api_url = f"{endpoint}{sep}prepare=1&hash={secrets.token_hex(12)}&cfs={secrets.token_hex(8)}"
    jtxt, _, jst = fetch_text(api_url, final_url, timeout=10, session=sess)
    if jst >= 400:
        return [], []
    root = json.loads(jtxt)
    if not root.get("ok"):
        return [], []
    target = sanitize_url(str(root.get("url") or ""))
    if not target.startswith("http") or is_junk(target):
        return [], []
    if is_direct_video(target) or "pixeldrain" in host_of(target):
        return [(target, final_url)], []
    return [], [(target, final_url)]


def _extract_kmhd(url: str, referer: str) -> tuple[list[tuple[str, str]], list[tuple[str, str]]]:
    sess = make_session(4)
    origin = origin_of(url) or "https://links.kmhd.me"
    first_html, _, _ = fetch_text(url, referer, timeout=10, session=sess)
    if "upload_links:{" in first_html:
        unlocked = first_html
    else:
        rm = re.search(r'\?/unlock&(?:amp;)?redirect=([^"\'&\s]+)', first_html)
        if rm:
            raw_red = rm.group(1)
        else:
            path = urllib.parse.urlparse(url).path or "/file/"
            raw_red = base64.b64encode(path.encode("utf-8")).decode("ascii")
        locked_url = f"{origin}/locked?redirect={raw_red}"
        unlock_url = f"{origin}/locked?/unlock&redirect={raw_red}"
        try:
            sess.post(
                unlock_url,
                data="",
                headers={
                    "User-Agent": DEFAULT_UA,
                    "Referer": locked_url,
                    "Origin": origin,
                    "Content-Type": "application/x-www-form-urlencoded",
                    "x-sveltekit-action": "true",
                },
                timeout=10,
                allow_redirects=False,
            )
        except Exception:
            pass
        unlocked, _, _ = fetch_text(url, unlock_url, timeout=10, session=sess)
    um = re.search(r"upload_links:\{([^}]+)\}", unlocked)
    if not um:
        return [], []
    bases: dict[str, str] = {}
    for bm in re.finditer(r'([a-z_]+):\{[^{}]*link:"((?:\\.|[^"\\])*)"', unlocked):
        bases[bm.group(1)] = bm.group(2).replace("\\/", "/")
    ids: dict[str, str] = {}
    for pm in re.finditer(r'([a-z_]+):"((?:\\.|[^"\\])*)"', um.group(1)):
        val = pm.group(2).strip()
        if val and val.lower() not in ("none", "error"):
            ids[pm.group(1)] = val
    nxt: list[tuple[str, str]] = []
    for key, fallback in (("gdflix_res", "https://gd.kmhd.me/file/"), ("hubdrive_res", "https://hubcloud.ist/drive/")):
        fid = ids.get(key)
        if not fid:
            continue
        prefix = bases.get(key) or fallback
        # hubcloud.ist is retired/timed out; same drive IDs resolve on hubcloud.mov.
        if key == "hubdrive_res":
            prefix = prefix.replace("hubcloud.ist", "hubcloud.mov")
        target = fid if fid.startswith("http") else (prefix + fid)
        nxt.append((target, url))
    return [], nxt


def _extract_mobilejsr(url: str, referer: str) -> tuple[list[tuple[str, str]], list[tuple[str, str]]]:
    sess = make_session(4)
    html_txt, final_url, st = fetch_text(url, referer, timeout=10, session=sess)
    if st >= 400 or is_challenge_page(html_txt, st):
        return [], []
    cm = re.search(r'''name=["']_csrf["'][^>]*value=["']([^"']+)["']''', html_txt)
    if cm:
        html_txt, final_url, _ = fetch_text(final_url, final_url, timeout=10, session=sess, post_data={"_csrf": cm.group(1)})
    doc = parse_dom(html_txt)
    self_h = host_of(final_url)
    direct: list[tuple[str, str]] = []
    nxt: list[tuple[str, str]] = []
    seen: set[str] = set()
    for a in doc.select("a[href]"):
        href = resolve_url(final_url, a.attr("href"))
        if not href.startswith("http") or is_junk(href) or href in seen:
            continue
        h = host_of(href)
        if h == self_h or any(h == ig or h.endswith("." + ig) for ig in ("is.gd", "tinyurl.com", "bit.ly")):
            continue
        if any(lh in h for lh in LOCKER_HOSTS):
            continue
        seen.add(href)
        if is_direct_video(href):
            direct.append((sanitize_url(href), final_url))
        else:
            nxt.append((href, final_url))
    return direct, nxt


def _extract_generic_mirror(url: str, referer: str, is_vcloud: bool = False) -> tuple[list[tuple[str, str]], list[tuple[str, str]]]:
    txt, final_url, st = fetch_text(url, referer, timeout=10)
    if st >= 400 or is_challenge_page(txt, st):
        return [], []
    unesc = txt.replace("\\/", "/").replace("&amp;", "&")
    doc = parse_dom(txt)
    direct: dict[str, str] = {}
    nxt: dict[str, str] = {}

    def classify(raw: str) -> None:
        clean = sanitize_url(raw.strip().rstrip("\"' )]},;"))
        if not clean.startswith("http") or not host_of(clean) or is_junk(clean):
            return
        if is_direct_candidate(clean):
            direct.setdefault(clean, final_url)
        elif "pixeldrain" in host_of(clean):
            pd = pixeldrain_direct(clean)
            if pd:
                direct.setdefault(pd, final_url)
        else:
            nxt.setdefault(clean, final_url)

    for rx in (
        r"""(?:var|let|const)\s+(?:url|link|dl|download|download_url|file_url|video_url|stream|src|reurl)\s*=\s*['"](https?://[^'"]+)['"]""",
        r"""(?:window\.location(?:\.href)?|location\.replace|window\.open)\s*[=(]\s*['"](https?://[^'"]+)['"]""",
    ):
        for m in re.finditer(rx, unesc, re.I):
            classify(m.group(1))

    if is_vcloud:
        for m in re.finditer(r"""(?:var|let|const)\s+[A-Za-z_$][\w$]*\s*=\s*['"](https?://[^'"]+)['"]""", unesc, re.I):
            cand = m.group(1)
            ch = host_of(cand)
            if any(k in ch for k in ("pixeldrain", "hubcloud", "hubcdn", "hubdrive", "gamerxyt", "vcloud", "v-cloud", "gdflix", "fast-dl", "fastserver", "workers.dev", "r2.dev")) or is_direct_candidate(cand):
                classify(cand)
        meta_ref = doc.select_first("meta[http-equiv=refresh]")
        if meta_ref:
            mm = re.search(r"""url\s*=\s*['"]?([^'">\s]+)""", meta_ref.attr("content"), re.I)
            if mm:
                classify(resolve_url(final_url, mm.group(1)))

    for m in re.finditer(r"""atob\(\s*(?:atob\(\s*)?['"]([A-Za-z0-9+/=]{16,})['"]\s*\)""", txt):
        for dec in _decode_atob_chain(m.group(1)):
            classify(dec)

    # TBOX / JSON-driven hub pages: {"name": "...", "link": "https://...", "links": [...]}
    for jm in re.finditer(r'"(?:link|url)"\s*:\s*"(https?://[^"]+)"', unesc):
        classify(jm.group(1))
    for lm in re.finditer(r'"links"\s*:\s*\[([^\]]+)\]', unesc):
        for um in re.finditer(r'"(https?://[^"]+)"', lm.group(1)):
            classify(um.group(1))

    for m in re.finditer(r"""https?://pixeldrain\.[a-z]+/(?:u|l|api/file)/[A-Za-z0-9_-]+""", unesc, re.I):
        classify(m.group(0))

    cur_h = host_of(final_url)
    action_rx = re.compile(r"(instant|fsl|10\s*gbps|cloud\s*dl|pixel\s*drain|direct|download|generate|server|resumable|r2|zipdisk|watch|hubcloud|v-?cloud|gdflix|filepress)", re.I)
    for a in doc.select("a[href]"):
        href = resolve_url(final_url, a.attr("href"))
        if not href.startswith("http") or is_junk(href):
            continue
        h = host_of(href)
        if h == cur_h and ("hubdrive" in cur_h or "hblinks" in cur_h):
            continue
        if _is_root_only(href):
            continue
        low_href = href.lower()
        if any(x in low_href for x in ("?s=", "/category/", "/tag/", "/page/")):
            continue
        t = a.text().strip()
        cls = " ".join(a.classes()).lower()
        if (
            is_direct_candidate(href)
            or "pixeldrain" in h
            or action_rx.search(t)
            or "btn" in cls
            or any(k in h for k in ("workers.dev", "pages.dev", "fast-dl", "fastdl", "fastserver", "hubcloud", "hubdrive", "hubcdn", "vcloud", "v-cloud", "gamerxyt", "gdflix", "filepress", "fpgo", "gdtot", "nexdrive"))
        ):
            classify(href)

    if is_vcloud:
        for el in doc.select("[data-url], [data-href]"):
            raw = el.attr("data-url") or el.attr("data-href")
            if raw.startswith("http"):
                classify(raw)

    return list(direct.items()), list(nxt.items())


def run_extractor(url: str, referer: str) -> tuple[list[tuple[str, str]], list[tuple[str, str]]]:
    h = host_of(url)
    if is_direct_candidate(url):
        return [(sanitize_url(url), referer)], []
    if "pixeldrain" in h:
        pd = pixeldrain_direct(url)
        return ([(pd, f"https://{h}/")], []) if pd else ([], [])
    # Link-protector pages (linkszilla etc.) wrap plain anchors to hubcloud/gdflix.
    if "linkszilla" in h:
        return _extract_generic_mirror(url, referer, is_vcloud=False)
    # GDFlix / Filepress hosts (including gd.kmhd.me) before the KMHD unlocker.
    if any(k in h for k in ("gdflix", "filepress", "filebee", "fpgo", "gdtot", "nexdrive", "mdrive", "hblinks", "moviesdrives")) or (h.startswith("gd.") and "kmhd" in h) or h.startswith("graph."):
        return _extract_generic_mirror(url, referer, is_vcloud=False)
    if ("kmhd.me" in h and h.startswith("links.")) and "/file/" in url:
        return _extract_kmhd(url, referer)
    if "mobilejsr" in h:
        return _extract_mobilejsr(url, referer)
    if "fast-dl." in h or "fastdl." in h:
        return _extract_fastdl(url, referer)
    if "greenmotors" in h or ("?id=" in url and "gadgets" in h):
        return _extract_greenmotors(url, referer)
    if any(k in h for k in ("vcloud", "v-cloud", "hubcloud", "hubdrive", "hubcdn", "gamerxyt", "carnewz", "cryptoinsights", "vdrive", "v-drive")):
        return _extract_generic_mirror(url, referer, is_vcloud=True)
    return [], []


def _can_follow(url: str) -> bool:
    h = host_of(url)
    if not h or is_junk(url):
        return False
    if any(lh in h for lh in LOCKER_HOSTS):
        return False
    return any(
        k in h
        for k in (
            "kmhd.me", "katdrive", "mobilejsr", "mdrive", "hblinks", "moviesdrives",
            "graph.", "greenmotors", "hubcloud", "hubdrive", "hubcdn", "gamerxyt",
            "vcloud", "v-cloud", "vdrive", "v-drive", "gdflix", "filepress", "fpgo",
            "gdtot", "nexdrive", "fast-dl", "fastdl", "fastserver", "fastcdn-dl",
            "speed-dl", "linkszilla", "workers.dev", "pages.dev", "r2.dev", "r2.cloudflarestorage.com",
            "pixeldrain",
        )
    )


def _extract_filename(content_disp: str | None, final_url: str) -> str | None:
    if content_disp:
        m = re.search(r"""filename\*?=(?:UTF-8'')?["']?([^"';]+)""", content_disp, re.I)
        if m:
            return urllib.parse.unquote(m.group(1)).strip()
    path = urllib.parse.urlparse(final_url).path
    base = path.rsplit("/", 1)[-1]
    if base and "." in base and len(base) > 4:
        return urllib.parse.unquote(base)
    return None


def probe_candidate(raw_url: str, referer: str) -> dict[str, Any]:
    url = sanitize_url(raw_url)
    t0 = time.time()
    headers = {"User-Agent": DEFAULT_UA, "Range": "bytes=0-1023"}
    if referer:
        headers["Referer"] = referer
    try:
        r = http_pool.get(url, headers=headers, timeout=8, stream=True, allow_redirects=True)
        try:
            latency_ms = int((time.time() - t0) * 1000)
            ct = (r.headers.get("Content-Type") or "").lower()
            cd = r.headers.get("Content-Disposition")
            cr = r.headers.get("Content-Range") or ""
            cl = r.headers.get("Content-Length") or ""
            total_bytes = -1
            if "/" in cr:
                try:
                    total_bytes = int(cr.rsplit("/", 1)[-1].strip())
                except Exception:
                    pass
            elif cl.isdigit() and r.status_code == 200:
                total_bytes = int(cl)
            first = next(r.iter_content(chunk_size=1024), b"")
            final_url = str(r.url)
            low_u = final_url.split("?", 1)[0].lower()
            is_html = "text/html" in ct or first.lstrip()[:15].lower().startswith((b"<!doctype", b"<html"))
            # Reject disguised archives (e.g. ZIP/RAR/7z/Gzip files renamed to .mkv)
            is_archive = first.startswith((b"PK\x03\x04", b"PK\x05\x06", b"Rar!\x1a\x07", b"7z\xbc\xaf'\x1c", b"\x1f\x8b\x08"))
            is_hls = "mpegurl" in ct or low_u.endswith(".m3u8") or first.lstrip().startswith(b"#EXTM3U")
            is_valid_video_magic = (
                is_hls
                or first.startswith(b"\x1a\x45\xdf\xa3")  # Matroska / WebM EBML
                or (len(first) >= 8 and first[4:8] == b"ftyp")  # MP4 / MOV / M4V
                or first.startswith(b"FLV")
                or first.startswith(b"RIFF")
                or (len(first) > 188 and first[0] == 0x47 and first[188] == 0x47)  # MPEG-TS
            )
            is_vid = (
                not is_archive
                and not is_html
                and (
                    is_valid_video_magic
                    or is_hls
                    or ct.startswith("video/")
                    or ("octet-stream" in ct and low_u.endswith(VIDEO_EXTS))
                )
            )
            seekable = r.status_code == 206 or (r.headers.get("Accept-Ranges", "").lower() == "bytes")
            fname = _extract_filename(cd, final_url)
            score = 0
            if is_vid and r.status_code in (200, 206):
                score += 100
            if is_hls:
                score += 35
            elif low_u.endswith(".mp4"):
                score += 30
            elif low_u.endswith(".mkv"):
                score += 10
            if seekable:
                score += 15
            if "r2.dev" in final_url or "r2.cloudflarestorage.com" in final_url:
                score += 20
            if latency_ms < 800:
                score += 15
            elif latency_ms < 1800:
                score += 5
            if total_bytes > 0 and total_bytes < 5 * 1024 * 1024 and not is_hls:
                score -= 90
                is_vid = False
            # Google Drive proxies on *.workers.dev sometimes serve a cached bytes=0-1023 chunk
            # while real reads return HTTP 403 "download quota exceeded". Verify a 1 MB offset!
            h_final = host_of(final_url)
            if is_vid and not is_html and r.status_code in (200, 206) and "workers.dev" in h_final and total_bytes > 2 * 1024 * 1024:
                try:
                    qc = http_pool.get(
                        final_url,
                        headers={**headers, "Range": "bytes=1048576-1052671"},
                        timeout=5,
                        stream=True,
                        allow_redirects=True,
                    )
                    try:
                        if qc.status_code not in (200, 206):
                            is_vid = False
                            score -= 150
                    finally:
                        qc.close()
                except Exception:
                    is_vid = False
                    score -= 100
            proxy_qs = urllib.parse.urlencode({"url": final_url, "referer": referer})
            stream_qs = urllib.parse.urlencode({"url": final_url, "referer": referer})
            hint_src = f"{fname or ''} {final_url}".lower()
            if re.search(r"x265|hevc|h\.?265|av1", hint_src):
                codec_hint = "hevc"
            elif re.search(r"x264|h\.?264|avc", hint_src):
                codec_hint = "h264"
            else:
                codec_hint = ""
            return {
                "url": final_url,
                "referer": referer,
                "host": host_of(final_url),
                "statusCode": r.status_code,
                "latencyMs": latency_ms,
                "contentType": ct.split(";")[0] if ct else "",
                "contentLengthBytes": total_bytes,
                "sizeLabel": format_bytes(total_bytes),
                "isHls": is_hls,
                "isHtml": is_html,
                "isVerifiedVideo": bool(is_vid and not is_html and r.status_code in (200, 206)),
                "seekable": seekable,
                "fileName": fname,
                "codecHint": codec_hint,
                "type": "HLS" if is_hls else ("MP4" if low_u.endswith(".mp4") else ("MKV" if low_u.endswith(".mkv") else "VIDEO")),
                "score": score,
                "proxyUrl": f"/api/proxy?{proxy_qs}",
                "streamUrl": f"/api/stream?{stream_qs}",
            }
        finally:
            r.close()
    except Exception as e:
        return {
            "url": url,
            "referer": referer,
            "host": host_of(url),
            "statusCode": 0,
            "latencyMs": int((time.time() - t0) * 1000),
            "contentType": "",
            "contentLengthBytes": -1,
            "sizeLabel": "",
            "isHls": False,
            "isHtml": False,
            "isVerifiedVideo": False,
            "seekable": False,
            "fileName": None,
            "codecHint": "",
            "type": "UNKNOWN",
            "score": -100,
            "error": str(e),
        }


def resolve_streams(start_url: str, referer: str = "", max_depth: int = 5) -> dict[str, Any]:
    ck = f"resolve:{start_url}"
    cached = cache.get(ck)
    if cached is not None:
        return cached

    visited: set[str] = set()
    queue: list[tuple[str, str]] = [(start_url, referer or (origin_of(start_url) + "/"))]
    direct_map: dict[str, str] = {}
    failed_hosts: list[str] = []

    for _depth in range(max_depth):
        batch: list[tuple[str, str]] = []
        for u, ref in queue:
            u = sanitize_url(u)
            if not u or u in visited or is_junk(u):
                continue
            h = host_of(u)
            if is_dead_host(h):
                if h not in failed_hosts:
                    failed_hosts.append(h)
                continue
            visited.add(u)
            batch.append((u, ref))
            if len(batch) >= 12:
                break
        if not batch:
            break

        next_q: list[tuple[str, str]] = []

        def work(pair: tuple[str, str]) -> tuple[list[tuple[str, str]], list[tuple[str, str]], str | None]:
            u, ref = pair
            try:
                d, n = run_extractor(u, ref)
                return d, n, None
            except Exception as e:
                h = host_of(u)
                msg = str(e).lower()
                if any(k in msg for k in ("timed out", "max retries", "name or service", "connection refused")):
                    mark_dead_host(h)
                return [], [], f"{h}: {e}"

        with concurrent.futures.ThreadPoolExecutor(max_workers=min(8, len(batch))) as ex:
            for d_list, n_list, err in ex.map(work, batch):
                if err:
                    failed_hosts.append(err)
                for du, dr in d_list:
                    direct_map.setdefault(du, dr)
                for nu, nr in n_list:
                    if nu not in visited and _can_follow(nu):
                        next_q.append((nu, nr))

        queue = next_q
        if len(direct_map) >= 6:
            break

    candidates: list[dict[str, Any]] = []
    if direct_map:
        with concurrent.futures.ThreadPoolExecutor(max_workers=min(8, len(direct_map))) as ex:
            candidates = list(ex.map(lambda kv: probe_candidate(kv[0], kv[1]), list(direct_map.items())[:12]))
    verified = [c for c in candidates if c["isVerifiedVideo"]]
    # iOS Safari plays H.264/MP4 most reliably; prefer it over HEVC/MKV when scores are close.
    verified.sort(key=lambda c: (_codec_rank(c), -int(c.get("score", 0))))
    # Include unverified direct candidates only if nothing verified came back
    ranked = verified if verified else sorted(candidates, key=lambda c: c["score"], reverse=True)
    res = {
        "streams": ranked,
        "verifiedCount": len(verified),
        "failedHosts": failed_hosts[:10],
    }
    cache.set(ck, res, 300 if verified else 45)
    return res


def _find_ffmpeg() -> str | None:
    try:
        import imageio_ffmpeg
        p = imageio_ffmpeg.get_ffmpeg_exe()
        if p and Path(p).exists():
            return p
    except Exception:
        pass
    return shutil.which("ffmpeg")


def _find_vlc() -> str | None:
    for p in (
        r"C:\Program Files\VideoLAN\VLC\vlc.exe",
        r"C:\Program Files (x86)\VideoLAN\VLC\vlc.exe",
    ):
        if Path(p).exists():
            return p
    return shutil.which("vlc")


VLC_BIN = _find_vlc()
FFMPEG_BIN = _find_ffmpeg()

SKIP_CHALLENGE_HOSTS = ("vgmlinks.",)
_active_ffmpeg_lock = threading.Lock()
_active_ffmpeg_procs: set[subprocess.Popen] = set()
_vlc_playlists_lock = threading.Lock()
_vlc_playlists: dict[str, tuple[float, str]] = {}


def _build_m3u_playlist(title: str, streams: list[dict[str, Any]]) -> str:
    """Builds a clean #EXTM3U playlist so users can switch 1080p server links right inside VLC."""
    def _clean(s: Any) -> str:
        return re.sub(r"[\r\n]+", " ", str(s or "")).strip()

    safe_title = _clean(title) or "TimoStream"
    lines = ["#EXTM3U"]
    for idx, st in enumerate(streams[:24]):
        u = sanitize_url(str(st.get("url") or ""))
        if not u or not u.startswith(("http://", "https://")):
            continue
        src = _clean(st.get("source") or st.get("host") or f"Server {idx + 1}")
        qual = _clean(st.get("quality") or "1080p")
        sz = _clean(st.get("sizeLabel") or "")
        codec = _clean(st.get("codecHint") or "").upper()
        parts = [p for p in (src, qual, sz, codec) if p]
        label = f"{safe_title} — {' · '.join(parts)}" if parts else f"{safe_title} — Link {idx + 1}"
        lines.append(f"#EXTINF:-1,{label}")
        ref = _clean(st.get("referer") or "")
        if ref and ref.startswith(("http://", "https://")) and "r2." not in host_of(u):
            lines.append(f"#EXTVLCOPT:http-referrer={ref}")
        lines.append(u)
    return "\n".join(lines) + "\n"


def _store_vlc_playlist(title: str, streams: list[dict[str, Any]]) -> str:
    import secrets
    now = time.time()
    pid = secrets.token_hex(8)
    m3u_text = _build_m3u_playlist(title, streams)
    with _vlc_playlists_lock:
        expired = [k for k, (exp, _) in _vlc_playlists.items() if exp < now]
        for k in expired:
            _vlc_playlists.pop(k, None)
        while len(_vlc_playlists) >= 80:
            oldest = min(_vlc_playlists.items(), key=lambda kv: kv[1][0])[0]
            _vlc_playlists.pop(oldest, None)
        _vlc_playlists[pid] = (now + 1800, m3u_text)
    return pid


def _parse_ffmpeg_duration(text: str) -> float:
    m = re.search(r"Duration:\s*(\d+):(\d+):(\d+(?:\.\d+)?)", text)
    if not m:
        return 0.0
    return int(m.group(1)) * 3600 + int(m.group(2)) * 60 + float(m.group(3))


def probe_media_info(url: str, referer: str = "") -> dict[str, Any]:
    """Quickly inspects video codec, resolution, duration, and audio tracks using ffmpeg."""
    ck = f"media_info:{url}"
    cached = cache.get(ck)
    if cached is not None:
        return cached
    if not FFMPEG_BIN or not _is_safe_proxy_target(url):
        return {"durationSec": 0.0, "videoCodec": "", "width": 0, "height": 0, "audioTracks": [], "error": "ffmpeg unavailable"}
    hdr = f"User-Agent: {DEFAULT_UA}\r\n"
    if referer:
        hdr += f"Referer: {referer}\r\n"
    try:
        proc = subprocess.run(
            [FFMPEG_BIN, "-hide_banner", "-rw_timeout", "10000000", "-headers", hdr, "-i", sanitize_url(url), "-t", "0"],
            capture_output=True,
            text=True,
            encoding="utf-8",
            errors="replace",
            timeout=15,
        )
        stderr = proc.stderr or ""
    except Exception as e:
        return {"durationSec": 0.0, "videoCodec": "", "width": 0, "height": 0, "audioTracks": [], "error": str(e)}

    duration = _parse_ffmpeg_duration(stderr)
    vcodec = ""
    width = 0
    height = 0
    vm = re.search(r"Stream\s+#\d+:\d+[^\n]*?:\s*Video:\s*([a-zA-Z0-9_]+)([^\n]*)", stderr)
    if vm:
        vcodec = vm.group(1).lower()
        rm = re.search(r"\b(\d{3,4})x(\d{3,4})\b", vm.group(2))
        if rm:
            width, height = int(rm.group(1)), int(rm.group(2))

    audio_tracks: list[dict[str, Any]] = []
    a_idx = 0
    for am in re.finditer(r"Stream\s+#\d+:\d+(?:\(([a-zA-Z0-9_-]+)\))?[^\n]*?:\s*Audio:\s*([a-zA-Z0-9_]+)([^\n]*)", stderr):
        lang = (am.group(1) or "").lower()
        acodec = am.group(2).lower()
        lang_map = {"hin": "Hindi", "eng": "English", "tam": "Tamil", "tel": "Telugu", "mal": "Malayalam", "kan": "Kannada", "jpn": "Japanese", "kor": "Korean", "und": "Default"}
        nice_lang = lang_map.get(lang, lang.upper() if lang else f"Track {a_idx + 1}")
        audio_tracks.append({
            "index": a_idx,
            "lang": lang or "und",
            "codec": acodec,
            "label": f"{nice_lang} ({acodec})",
        })
        a_idx += 1

    info = {
        "durationSec": duration,
        "videoCodec": vcodec,
        "width": width,
        "height": height,
        "audioTracks": audio_tracks,
        "error": None if (vcodec or audio_tracks) else "Could not inspect media headers",
    }
    if not info["error"]:
        cache.set(ck, info, 600)
    return info


def _build_stream_url(final_url: str, referer: str, audio: int = 0, start: float = 0.0, mode: str = "auto") -> str:
    params = {"url": final_url, "referer": referer}
    if audio:
        params["audio"] = str(audio)
    if start > 0:
        params["start"] = f"{start:.2f}"
    if mode and mode != "auto":
        params["mode"] = mode
    return f"/api/stream?{urllib.parse.urlencode(params)}"


_EP_HEAD_RX = re.compile(r"(?:episodes?\s*[:\-]?\s*0*(\d{1,3})|\bep\s*[:\-]?\s*0*(\d{1,3})|\bE0*(\d{1,3})\b)", re.I)
_EP_FILE_RX = re.compile(r"(?:S0*(\d{1,2})\s*[\._\- ]?\s*E0*(\d{1,3})\b|\b(?:episode|ep)\s*[\._\- ]?\s*0*(\d{1,3})\b)", re.I)


def extract_episode_links_from_page(markup: str, base_url: str, target_ep: int) -> list[str]:
    """Walks an mdrive/season listing page in document order and returns ONLY links for target_ep."""
    doc = parse_dom(markup)
    cur_ep: int | None = None
    matched_urls: list[str] = []
    seen: set[str] = set()
    for el in doc.iter_elements():
        if el.tag in ("h2", "h3", "h4", "h5", "h6", "strong"):
            txt = el.text()
            if len(txt) <= 80:
                em = _EP_HEAD_RX.search(txt)
                if em:
                    num = int(em.group(1) or em.group(2) or em.group(3))
                    if 1 <= num <= 300:
                        cur_ep = num
                        continue
        if el.tag == "a" and cur_ep == target_ep:
            href = resolve_url(base_url, el.attr("href"))
            if href.startswith("http") and not is_junk(href) and _can_follow(href) and not _is_root_only(href):
                if href not in seen:
                    seen.add(href)
                    matched_urls.append(href)
    return matched_urls


def find_best_working_stream(
    url: str,
    site_id: str = "",
    only_1080: bool = True,
    season: int | None = None,
    episode: int | None = None,
    strict_1080: bool = False,
    prefer_light: bool = False,
) -> dict[str, Any]:
    """
    Fast race-to-first-verified stream resolver.
    Supports movies AND exact series season/episode matching (skipping batch zips).
    Cached 10 minutes per (url, season, episode, only_1080, strict_1080, prefer_light).
    """
    ck = f"play_best_v5:{url}:{1 if only_1080 else 0}:{1 if strict_1080 else 0}:{1 if prefer_light else 0}:s{season or 0}e{episode or 0}"
    cached = cache.get(ck)
    if cached is not None:
        return cached

    t0 = time.time()
    is_ep_query = (season is not None and season > 0 and episode is not None and episode > 0)

    def _matches_season(text: str) -> bool:
        if not is_ep_query:
            return True
        low = (text or "").lower()
        # Never grab full-season batch/zip archives for single-episode playback
        if any(z in low for z in ("batch", "zip", "complete zip", ".zip")):
            return False
        _, wrong = _title_covers_season(text or "", season)
        return not wrong

    def _matches_episode_file(fname: str) -> bool:
        if not is_ep_query or not fname:
            return True
        m = _EP_FILE_RX.search(fname)
        if not m:
            return True
        if m.group(1) and m.group(2):
            return int(m.group(1)) == season and int(m.group(2)) == episode
        if m.group(3):
            return int(m.group(3)) == episode
        return True

    def is_fast_1080(srv: dict[str, Any]) -> bool:
        u = str(srv.get("url") or "")
        if any(bad in host_of(u) for bad in SKIP_CHALLENGE_HOSTS):
            return False
        name = str(srv.get("name") or "")
        if is_ep_query and not _matches_season(name):
            return False
        if not only_1080:
            return True
        q = str(srv.get("quality") or "")
        return q.lower() == "1080p" or bool(re.search(r"\b1080p\b", name, re.I))

    def try_resolve_srv(srv: dict[str, Any]) -> dict[str, Any] | None:
        u = str(srv.get("url") or "")
        sid = str(srv.get("siteId") or site_id or "")
        site = find_site(sid) or infer_site_for_url(u)
        ref = (site.get("referer") if site else "") or (origin_of(u) + "/")

        # If this is a series episode query pointing to an mdrive/season listing page,
        # extract ONLY the mirror links under the requested episode heading!
        target_urls = [u]
        if is_ep_query and any(k in host_of(u) for k in ("mdrive", "hblinks", "moviesdrives", "nexdrive", "greenmotors")):
            try:
                page_html, final_u, pst = fetch_text(u, ref, timeout=9.0)
                if pst < 400 and not is_challenge_page(page_html, pst):
                    ep_links = extract_episode_links_from_page(page_html, final_u, episode)
                    if ep_links:
                        def _ep_host_rank(link_u: str) -> int:
                            lh = host_of(link_u)
                            if any(k in lh for k in ("vcloud", "hubcloud", "gdflix", "filebee", "pixeldrain")):
                                return 0
                            if "mdrive." in lh and "/file/" in link_u:
                                return 2
                            return 1
                        ep_links.sort(key=_ep_host_rank)
                        target_urls = ep_links[:4]
                        ref = final_u
            except Exception:
                pass

        for tu in target_urls:
            try:
                r = resolve_streams(tu, ref, max_depth=4)
            except Exception:
                continue
            for st in r.get("streams") or []:
                if not st.get("isVerifiedVideo"):
                    continue
                fn = (st.get("fileName") or "").lower()
                if is_ep_query and not _matches_episode_file(fn):
                    continue
                if title and st.get("fileName"):
                    # Verify resolved filename actually matches the requested movie OR series (blocks "Devil in Dune", "Black Clover: Sword of the Wizard King" movie for series, etc.)
                    raw_fn = str(st.get("fileName") or "")
                    if _match_score(raw_fn, title, year, is_series=is_target_series) == 0:
                        continue
                if is_ep_query and st.get("fileName"):
                    raw_fn = str(st.get("fileName") or "")
                    has_ep_marker = bool(
                        _EP_FILE_RX.search(raw_fn)
                        or SEASON_RX.search(raw_fn)
                        or re.search(r"\b(?:ep(?:isode)?|e)\s*0*\d+\b", raw_fn, re.I)
                    )
                    if not has_ep_marker:
                        continue
                if only_1080 and not (
                    "1080p" in fn
                    or "1080p" in str(srv.get("name") or "").lower()
                    or str(srv.get("quality") or "").lower() == "1080p"
                ):
                    continue
                if only_1080 and re.search(r"\b(2160p|4k|uhd|480p|720p)\b", fn, re.I) and "1080p" not in fn:
                    continue
                out = dict(st)
                out["serverName"] = srv.get("name") or srv.get("source") or "Stream"
                out["source"] = srv.get("source") or ""
                out["siteId"] = sid
                out["quality"] = "1080p" if ("1080p" in fn or str(srv.get("quality") or "").lower() == "1080p") else (srv.get("quality") or "")
                out["tags"] = srv.get("tags") or []
                if is_ep_query:
                    out["season"] = season
                    out["episode"] = episode
                return out
        return None

    title = ""
    year = None
    is_target_series = is_ep_query
    found: list[dict[str, Any]] = []

    if url.startswith("cm://"):
        meta = cm_detail(url)
        title = meta["title"]
        year = meta.get("year")
        is_target_series = is_ep_query or meta.get("mediaType") == "series"
        sites = load_sites()
        order = {"netmirror": 0, "movies4u": 1, "moviesdrive": 2, "4khdhub": 3, "extramovies": 4, "hdhub4u": 5, "katmoviehd": 6, "vegamovies": 7, "mkvhub": 8} if is_ep_query else {"netmirror": 0, "moviesdrive": 1, "4khdhub": 2, "movies4u": 3, "extramovies": 4, "hdhub4u": 5, "katmoviehd": 6, "vegamovies": 7, "mkvhub": 8}
        sites.sort(key=lambda s: order.get(s["id"], 10))

        def race_site(site: dict[str, Any]) -> dict[str, Any] | None:
            y_first = (YEAR_RX.findall(str(year or "")) or [""])[0]
            # WordPress search treats "From Season 1" as OR (returning unrelated shows!).
            # Always fall back to bare title whenever no result scores >= 70 for the target title & season.
            queries = (
                [title, f"{title} Season {season}"]
                if is_ep_query
                else ([f"{title} {y_first}".strip(), title] if y_first else [title])
            )
            scored: list[tuple[int, dict[str, Any]]] = []
            seen_urls: set[str] = set()
            seen_q: set[str] = set()
            for q in queries:
                if not q or q.lower() in seen_q:
                    continue
                seen_q.add(q.lower())
                sr = search_site(site, q)
                if sr["error"] or not sr["items"]:
                    continue
                for it in sr["items"]:
                    iu = it.get("url") or ""
                    if not iu or iu in seen_urls:
                        continue
                    sc = _match_score(it["title"], title, year, is_series=is_target_series)
                    if sc < 70:
                        continue
                    if is_ep_query:
                        matched_s, wrong_s = _title_covers_season(it["title"], season)
                        if wrong_s:
                            continue
                        if matched_s:
                            sc += 50
                    seen_urls.add(iu)
                    scored.append((sc, it))
                if scored:
                    break
            if not scored:
                return None
            scored.sort(key=lambda x: x[0], reverse=True)
            if str(site.get("searchType") or "").lower() == "netmirror":
                for _, page in scored[:2]:
                    try:
                        res = netmirror_play_best(
                            page["url"],
                            only_1080=only_1080,
                            season=season if is_ep_query else None,
                            episode=episode if is_ep_query else None,
                        )
                        for st in res.get("streams") or []:
                            st["postTitle"] = page["title"]
                            return st
                    except Exception:
                        continue
                return None
            for _, page in scored[:2]:
                try:
                    markup, final_url, status = fetch_text(
                        page["url"],
                        referer=site.get("referer") or (site.get("baseUrl", "") + "/"),
                        ua=site.get("userAgent") or DEFAULT_UA,
                        timeout=8.0,
                    )
                    if status >= 400 or is_challenge_page(markup, status):
                        continue
                    det = parse_site_detail(markup, final_url, site)
                    cands = [s for s in det["servers"] if is_fast_1080(s)]
                    # Prefer exact season label (including multi-season packs) + browser-native MP4/H.264 + lightest size
                    def _cand_size_key(s: dict[str, Any]) -> tuple[int, int, int, float, int]:
                        nm = s.get("name", "")
                        matched_s, wrong_s = _title_covers_season(nm, season) if is_ep_query else (False, False)
                        season_miss = 0 if (not is_ep_query or matched_s) else (2 if wrong_s else 1)
                        ep_hit = 0 if (is_ep_query and re.search(rf"\b(?:episode|ep|e)\s*0*{episode}\b", nm, re.I)) else 1
                        gb = s.get("sizeGb")
                        if prefer_light:
                            # iOS: strictly smallest valid 1080p GB first (>= 0.35 GB)
                            valid_gb = 0.0 if (isinstance(gb, (int, float)) and gb >= 0.35) else 1.0
                            size_val = float(gb) if isinstance(gb, (int, float)) and gb > 0 else 99.0
                            return (season_miss, ep_hit, 0, valid_gb, int(size_val * 100))
                        fmt_rank = _cand_format_rank(s)
                        has_good_size = isinstance(gb, (int, float)) and 0.3 <= gb <= 3.5
                        size_val = float(gb) if isinstance(gb, (int, float)) and gb > 0 else 99.0
                        return (season_miss, ep_hit, fmt_rank, 0.0 if has_good_size else 1.0, int(size_val * 100))
                    cands.sort(key=_cand_size_key)
                    for srv in cands[:6]:
                        hit = try_resolve_srv(srv)
                        if hit:
                            return hit
                except Exception:
                    continue
            return None

        ex = concurrent.futures.ThreadPoolExecutor(max_workers=len(sites) or 1)
        futs = [ex.submit(race_site, s) for s in sites]
        try:
            deadline = None
            for fut in concurrent.futures.as_completed(futs, timeout=22):
                try:
                    hit = fut.result()
                except Exception:
                    hit = None
                if hit:
                    found.append(hit)
                    hit_gb = (int(hit.get("contentLengthBytes") or 0)) / (1024.0 ** 3)
                    is_r2 = "r2." in (hit.get("host") or "")
                    if prefer_light:
                        # iOS: stop right away only for a super-light playable 1080p link (<= 1.8 GB);
                        # otherwise wait briefly so a smaller playable 1080p link can beat a larger one.
                        if 0.35 <= hit_gb <= 1.8:
                            break
                        wait_more = 2.5 if hit_gb <= 3.0 else 4.0
                    elif is_r2 and _browser_format_rank(hit) <= 1 and 0.4 <= hit_gb <= 3.5:
                        # PC/browser: instant return only for a browser-native (MP4/HLS or H.264) light/mid R2 link
                        break
                    elif _browser_format_rank(hit) >= 3:
                        # HEVC/x265 hit: wait briefly so an MP4/H.264 link from another server can beat it
                        wait_more = 3.5
                    elif not is_r2:
                        wait_more = 1.5
                    else:
                        wait_more = 0.6 if (0.4 <= hit_gb <= 4.5) else 2.5
                    new_dl = time.time() + wait_more
                    if deadline is None or new_dl < deadline:
                        deadline = new_dl
                if deadline is not None and time.time() >= deadline:
                    break
        except concurrent.futures.TimeoutError:
            pass
        finally:
            ex.shutdown(wait=False, cancel_futures=True)
    else:
        site = find_site(site_id) or infer_site_for_url(url)
        if site:
            txt, final_url, status = fetch_text(
                url,
                referer=site.get("referer") or (site.get("baseUrl", "") + "/"),
                ua=site.get("userAgent") or DEFAULT_UA,
                timeout=9.0,
            )
            if status < 400 and not is_challenge_page(txt, status):
                det = parse_site_detail(txt, final_url, site)
                title = det["title"]
                cands = [s for s in det["servers"] if is_fast_1080(s)]
                cands.sort(key=lambda s: (
                    0 if isinstance(s.get("sizeGb"), (int, float)) and 0.5 <= s["sizeGb"] <= 3.5 else 1,
                    float(s["sizeGb"]) if isinstance(s.get("sizeGb"), (int, float)) and s["sizeGb"] > 0 else 99.0,
                ))
                cands = cands[:6]
                ex = concurrent.futures.ThreadPoolExecutor(max_workers=min(6, len(cands) or 1))
                futs = [ex.submit(try_resolve_srv, s) for s in cands]
                try:
                    for fut in concurrent.futures.as_completed(futs, timeout=15):
                        hit = fut.result()
                        if hit:
                            found.append(hit)
                            break
                except concurrent.futures.TimeoutError:
                    pass
                finally:
                    ex.shutdown(wait=False, cancel_futures=True)

    def _lightest_key(c: dict[str, Any]) -> tuple[int, int, float, int, int]:
        sb = int(c.get("contentLengthBytes") or -1)
        gb = (sb / (1024.0 ** 3)) if sb > 0 else 99.0
        not_r2 = 0 if ("r2." in (c.get("host") or "")) else 1
        if prefer_light:
            # iOS: smallest playable 1080p file size first (ignore codec penalty since VLC plays all)
            invalid = 0 if gb >= 0.35 else 1
            return (invalid, 0, gb, not_r2, int(c.get("latencyMs", 9999)))
        # PC: unchanged H.264-first ranking
        bucket = 0 if 0.4 <= gb <= 3.2 else (1 if gb <= 5.0 else 2)
        return (_codec_rank(c), bucket, gb, not_r2, int(c.get("latencyMs", 9999)))

    found.sort(key=_lightest_key)

    # Graceful fallback: if 1080p-only came up empty (dead mirrors, quota, zip-only),
    # try the remaining qualities UNLESS strict_1080=True (e.g. South Movies 1080p-only tab).
    if not found and only_1080 and not strict_1080:
        try:
            alt = find_best_working_stream(url, site_id=site_id, only_1080=False, season=season, episode=episode, strict_1080=False, prefer_light=prefer_light)
            if alt.get("stream"):
                found = alt.get("streams") or []
                if not title:
                    title = alt.get("title") or ""
        except Exception:
            pass

    res = {
        "title": title,
        "stream": found[0] if found else None,
        "streams": found,
        "elapsedMs": int((time.time() - t0) * 1000),
    }
    if found:
        cache.set(ck, res, 600)
    return res


def resolve_batch_working(
    servers: list[dict[str, Any]],
    only_1080: bool = True,
    max_check: int = 10,
    prefer_light: bool = False,
    target_title: str = "",
    target_year: str | None = None,
    is_series: bool = False,
    season: int | None = None,
    episode: int | None = None,
    deadline_sec: float = 14.0,
) -> dict[str, Any]:
    """Resolves candidate mirrors in parallel (with a hard deadline & episode filtering) and returns ONLY verified working streams."""
    is_ep_query = bool(season is not None and season > 0 and episode is not None and episode > 0)
    candidates: list[dict[str, Any]] = []
    skipped_challenge = 0
    for srv in servers:
        u = str(srv.get("url") or "").strip()
        if not u:
            continue
        h = host_of(u)
        if any(bad in h for bad in SKIP_CHALLENGE_HOSTS):
            skipped_challenge += 1
            continue
        name = str(srv.get("name") or "")
        post_title = str(srv.get("postTitle") or "")
        q = str(srv.get("quality") or "")
        is_1080 = q.lower() == "1080p" or bool(re.search(r"\b1080p\b", name, re.I))
        if only_1080 and not is_1080:
            continue
        if is_ep_query:
            low_np = f"{name} {post_title}".lower()
            if any(z in low_np for z in ("batch", "zip", "complete zip", ".zip")):
                continue
            _, wrong_s = _title_covers_season(f"{post_title} {name}", int(season))
            if wrong_s:
                continue
        candidates.append(srv)

    # Prefer exact season match (for series), browser-native MP4/HLS & H.264, then lightest playable 1080p file sizes (0.5 - 3.5 GB)
    def prio(s: dict[str, Any]) -> tuple[int, int, int, float, int]:
        h = host_of(str(s.get("url") or ""))
        size_gb = s.get("sizeGb")
        gb_val = float(size_gb) if isinstance(size_gb, (int, float)) and size_gb > 0 else 99.0
        host_pen = 0 if ("greenmotors" in h or "mdrive" in h or "graph." in h or "hubcloud" in h or "fast-dl" in h or "vcloud" in h) else 1
        season_pen = 0
        if is_ep_query:
            nm = f"{s.get('postTitle') or ''} {s.get('name') or ''}"
            matched_s, _ = _title_covers_season(nm, int(season))
            ep_hit = 0 if re.search(rf"\b(?:episode|ep|e)\s*0*{int(episode)}\b", nm, re.I) else 1
            season_pen = (0 if matched_s else 2) + ep_hit
        if prefer_light:
            invalid = 0 if gb_val >= 0.35 else 1
            return (season_pen, invalid, 0, gb_val, host_pen)
        fmt_rank = _cand_format_rank(s)
        size_bucket = 0 if 0.5 <= gb_val <= 3.5 else (1 if gb_val <= 5.5 else 2)
        return (season_pen, fmt_rank, size_bucket, gb_val, host_pen)

    candidates.sort(key=prio)
    batch = candidates[:max_check]

    ck_sig = hashlib.sha1(
        json.dumps(
            {
                "u": [str(s.get("url") or "") for s in batch],
                "o": only_1080,
                "l": prefer_light,
                "t": target_title,
                "y": target_year or "",
                "sr": is_series,
                "s": season or 0,
                "e": episode or 0,
            },
            sort_keys=True,
        ).encode("utf-8")
    ).hexdigest()
    ck = f"resolve_batch_v2:{ck_sig}"
    cached = cache.get(ck)
    if cached is not None:
        return cached

    def _matches_ep_file(fname: str) -> bool:
        if not is_ep_query or not fname:
            return True
        m = _EP_FILE_RX.search(fname)
        if not m:
            return False
        if m.group(1) and m.group(2):
            return int(m.group(1)) == int(season) and int(m.group(2)) == int(episode)
        if m.group(3):
            return int(m.group(3)) == int(episode)
        return True

    def resolve_one(srv: dict[str, Any]) -> list[dict[str, Any]]:
        u = str(srv.get("url") or "")
        sid = str(srv.get("siteId") or "")
        site = find_site(sid) or infer_site_for_url(u)
        ref = (site.get("referer") if site else "") or (origin_of(u) + "/")
        target_urls = [u]
        if is_ep_query and any(k in host_of(u) for k in ("mdrive", "hblinks", "moviesdrives", "nexdrive", "greenmotors")):
            try:
                page_html, final_u, pst = fetch_text(u, ref, timeout=7.0)
                if pst < 400 and not is_challenge_page(page_html, pst):
                    ep_links = extract_episode_links_from_page(page_html, final_u, int(episode))
                    if ep_links:
                        ep_links.sort(key=lambda lk: 0 if any(k in host_of(lk) for k in ("vcloud", "hubcloud", "gdflix", "filebee", "pixeldrain")) else (2 if "mdrive." in host_of(lk) and "/file/" in lk else 1))
                        target_urls = ep_links[:2]
                        ref = final_u
            except Exception:
                pass
        out: list[dict[str, Any]] = []
        for tu in target_urls:
            try:
                r = resolve_streams(tu, ref, max_depth=4)
            except Exception:
                continue
            for st in r.get("streams") or []:
                if not st.get("isVerifiedVideo"):
                    continue
                fname = (st.get("fileName") or "").lower()
                if is_ep_query and not _matches_ep_file(fname):
                    continue
                if only_1080 and not (
                    "1080p" in fname
                    or "1080p" in str(srv.get("name") or "").lower()
                    or str(srv.get("quality") or "").lower() == "1080p"
                ):
                    continue
                if only_1080 and re.search(r"\b(2160p|4k|uhd|480p|720p)\b", fname, re.I) and "1080p" not in fname:
                    continue
                if target_title and st.get("fileName"):
                    if _match_score(str(st.get("fileName") or ""), target_title, target_year, is_series=is_series) == 0:
                        continue
                enriched = dict(st)
                enriched["serverName"] = srv.get("name") or srv.get("source") or "Stream"
                enriched["source"] = srv.get("source") or ""
                enriched["siteId"] = sid
                enriched["quality"] = "1080p" if ("1080p" in fname or str(srv.get("quality") or "").lower() == "1080p") else (srv.get("quality") or "")
                enriched["tags"] = srv.get("tags") or []
                out.append(enriched)
            if out:
                break
        return out

    found: list[dict[str, Any]] = []
    if batch:
        ex = concurrent.futures.ThreadPoolExecutor(max_workers=min(6, len(batch)))
        futs = [ex.submit(resolve_one, srv) for srv in batch]
        try:
            for fut in concurrent.futures.as_completed(futs, timeout=max(4.0, float(deadline_sec))):
                try:
                    found.extend(fut.result() or [])
                except Exception:
                    pass
        except concurrent.futures.TimeoutError:
            pass
        finally:
            ex.shutdown(wait=False, cancel_futures=True)

    # Deduplicate by (host, sizeLabel, fileName)
    dedup: list[dict[str, Any]] = []
    seen_keys: set[tuple[str, str, str]] = set()
    seen_urls: set[str] = set()

    def auto_play_rank(c: dict[str, Any]) -> tuple[int, int, float, int, int]:
        sb = int(c.get("contentLengthBytes") or -1)
        gb = (sb / (1024.0 ** 3)) if sb > 0 else 99.0
        not_r2 = 0 if ("r2." in (c.get("host") or "")) else 1
        if prefer_light:
            invalid = 0 if gb >= 0.35 else 1
            return (invalid, 0, gb, not_r2, int(c.get("latencyMs", 9999)))
        bucket = 0 if 0.4 <= gb <= 3.2 else (1 if gb <= 5.0 else 2)
        return (_codec_rank(c), bucket, gb, not_r2, int(c.get("latencyMs", 9999)))

    found.sort(key=auto_play_rank)
    for item in found:
        u = item.get("url") or ""
        if u in seen_urls:
            continue
        k = (
            item.get("host") or "",
            item.get("sizeLabel") or "",
            re.sub(r"[^a-z0-9]", "", (item.get("fileName") or "").lower())[:40],
        )
        if k[2] and k in seen_keys:
            continue
        seen_urls.add(u)
        if k[2]:
            seen_keys.add(k)
        dedup.append(item)

    res_out = {
        "streams": dedup,
        "checkedCount": len(batch),
        "totalCandidates": len(candidates),
        "skippedChallenge": skipped_challenge,
    }
    if dedup:
        cache.set(ck, res_out, 300)
    return res_out


# ---------------------------------------------------------------------------
# Helpers
# ---------------------------------------------------------------------------


def get_lan_ips() -> list[str]:
    ips: list[str] = []
    try:
        hostname = socket.gethostname()
        for info in socket.getaddrinfo(hostname, None, socket.AF_INET):
            ip = info[4][0]
            if ip and not ip.startswith("127.") and ip not in ips:
                ips.append(ip)
    except Exception:
        pass
    try:
        s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        s.connect(("8.8.8.8", 80))
        ip = s.getsockname()[0]
        s.close()
        if ip and not ip.startswith("127.") and ip not in ips:
            ips.insert(0, ip)
    except Exception:
        pass
    return ips


def _is_safe_proxy_target(url: str) -> bool:
    """Blocks loopback / private LAN SSRF targets from /api/proxy."""
    try:
        p = urllib.parse.urlparse(url)
        if p.scheme not in ("http", "https") or not p.hostname:
            return False
        infos = socket.getaddrinfo(p.hostname, None)
        for info in infos:
            addr = ipaddress.ip_address(info[4][0])
            if addr.is_private or addr.is_loopback or addr.is_link_local or addr.is_reserved:
                return False
        return True
    except Exception:
        return False


# ---------------------------------------------------------------------------
# StreamBoost-style Adaptive Proxy (per-host learning, 512 KB chunks, 1x fallback)
# ---------------------------------------------------------------------------

ADAPTIVE_CHUNK_BYTES = 512 * 1024  # 512 KB bounded chunks (safe for 512 MB Render containers)
ADAPTIVE_INITIAL_THREADS = 2
ADAPTIVE_MAX_THREADS = 4
ADAPTIVE_CLEAN_TO_RAMP = 4
ADAPTIVE_COOLDOWN_SEC = 120.0
ADAPTIVE_CHUNK_TIMEOUT = 10.0
ADAPTIVE_MIN_PARALLEL_BYTES = 1024 * 1024  # Skip parallel overhead for <= 1 MB header/moov reads


@dataclass
class _AdaptiveHostProfile:
    current_threads: int = ADAPTIVE_INITIAL_THREADS
    clean_chunks: int = 0
    rate_limit_hits: int = 0
    cooldown_until: float = 0.0
    range_unsupported: bool = False
    last_code: int = 0


def _proxy_host_of(url: str) -> str:
    try:
        return (urllib.parse.urlparse(url).hostname or "unknown").lower()
    except Exception:
        return "unknown"


def _is_rate_limited_cdn_host(host: str) -> bool:
    return (
        "r2.cloudflarestorage.com" in host
        or host.endswith(".workers.dev")
        or host.endswith(".r2.dev")
        or "cloudflare" in host
        or "pixeldrain" in host
    )


class AdaptiveProxyManager:
    """Per-host adaptive HTTP Range chunker with 429/503/403 cooldown and 1x fallback."""

    def __init__(self) -> None:
        self._lock = threading.Lock()
        self._profiles: dict[str, _AdaptiveHostProfile] = {}
        self._executor = concurrent.futures.ThreadPoolExecutor(
            max_workers=12, thread_name_prefix="timo-apx"
        )

    def _get(self, host: str) -> _AdaptiveHostProfile:
        with self._lock:
            prof = self._profiles.get(host)
            if prof is None:
                init = 1 if _is_rate_limited_cdn_host(host) else ADAPTIVE_INITIAL_THREADS
                prof = _AdaptiveHostProfile(current_threads=init)
                self._profiles[host] = prof
            return prof

    def mode_for(self, url: str) -> tuple[str, int]:
        host = _proxy_host_of(url)
        if _is_rate_limited_cdn_host(host):
            return ("1x-safe", 1)
        prof = self._get(host)
        now = time.time()
        if prof.range_unsupported:
            return ("1x-passthrough", 1)
        if prof.cooldown_until > now:
            return ("1x-cooldown", 1)
        t = max(1, min(ADAPTIVE_MAX_THREADS, prof.current_threads))
        return (f"{t}x/{ADAPTIVE_CHUNK_BYTES // 1024}KB", t)

    def record_clean(self, host: str) -> None:
        if _is_rate_limited_cdn_host(host):
            return
        with self._lock:
            prof = self._profiles.get(host)
            if not prof or prof.cooldown_until > time.time():
                return
            prof.clean_chunks += 1
            if prof.clean_chunks >= ADAPTIVE_CLEAN_TO_RAMP and prof.current_threads < ADAPTIVE_MAX_THREADS:
                prof.clean_chunks = 0
                prof.current_threads += 1

    def record_rate_limit(self, host: str, code: int) -> None:
        with self._lock:
            prof = self._profiles.setdefault(host, _AdaptiveHostProfile(current_threads=1))
            prof.last_code = code
            prof.rate_limit_hits += 1
            prof.clean_chunks = 0
            prof.current_threads = 1
            prof.cooldown_until = time.time() + ADAPTIVE_COOLDOWN_SEC

    def record_stall(self, host: str) -> None:
        with self._lock:
            prof = self._profiles.get(host)
            if not prof:
                return
            prof.clean_chunks = 0
            if prof.current_threads > 1:
                prof.current_threads = max(1, prof.current_threads // 2)

    def mark_range_unsupported(self, host: str) -> None:
        with self._lock:
            prof = self._profiles.setdefault(host, _AdaptiveHostProfile(current_threads=1))
            prof.range_unsupported = True
            prof.current_threads = 1

    def fetch_chunk(self, url: str, base_headers: dict[str, str], start: int, end: int) -> tuple[str, bytes | int]:
        """Returns ('ok', bytes) | ('fallback', code) | ('fatal', code)."""
        host = _proxy_host_of(url)
        expected = end - start + 1
        for attempt in range(2):
            hdr = dict(base_headers)
            hdr["Range"] = f"bytes={start}-{end}"
            resp = None
            try:
                resp = http_pool.get(
                    url,
                    headers=hdr,
                    stream=True,
                    timeout=(6, ADAPTIVE_CHUNK_TIMEOUT),
                    allow_redirects=True,
                )
                code = resp.status_code
                if code in (429, 503):
                    self.record_rate_limit(host, code)
                    return ("fallback", code)
                if code in (401, 403, 404, 410):
                    # Mid-stream 403 after byte > 0 triggers 1x cooldown instead of killing mirror
                    if code == 403 and start > 0:
                        self.record_rate_limit(host, code)
                        return ("fallback", code)
                    return ("fatal", code)
                if code not in (200, 206):
                    if attempt == 1:
                        return ("fallback", code)
                    continue
                if code == 200 and start > 0:
                    self.mark_range_unsupported(host)
                    return ("fallback", code)
                buf = bytearray()
                for part in resp.iter_content(chunk_size=65536):
                    if part:
                        buf.extend(part)
                if len(buf) >= expected or code == 200:
                    if len(buf) > expected and code == 200:
                        return ("ok", bytes(buf[:expected]))
                    return ("ok", bytes(buf))
                self.record_stall(host)
            except Exception:
                self.record_stall(host)
                if attempt == 1:
                    return ("fallback", 0)
            finally:
                if resp is not None:
                    try:
                        resp.close()
                    except Exception:
                        pass
        return ("fallback", 0)


adaptive_proxy = AdaptiveProxyManager()


def _parse_content_range(cr: str | None) -> tuple[int, int, int] | None:
    """Parse 'bytes start-end/total' -> (start, end, total)."""
    if not cr or not cr.lower().startswith("bytes "):
        return None
    try:
        span, total_s = cr[6:].strip().split("/", 1)
        s_s, e_s = span.split("-", 1)
        return (int(s_s.strip()), int(e_s.strip()), int(total_s.strip()))
    except Exception:
        return None


# ---------------------------------------------------------------------------
# HTTP Request Handler
# ---------------------------------------------------------------------------


class TimoStreamHandler(SimpleHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def __init__(self, *args, **kwargs):
        super().__init__(*args, directory=str(WEB_ROOT), **kwargs)

    def log_message(self, fmt: str, *args) -> None:
        sys.stdout.write(f"[{time.strftime('%H:%M:%S')}] {fmt % args}\n")
        sys.stdout.flush()

    def end_headers(self) -> None:
        p = urllib.parse.urlparse(getattr(self, "path", "") or "").path.lower()
        if p in ("", "/") or p.endswith((".html", ".js", ".css")):
            self.send_header("Cache-Control", "no-store, must-revalidate")
            self.send_header("Pragma", "no-cache")
            self.send_header("Expires", "0")
        super().end_headers()

    def _send_json(self, payload: Any, status: int = 200) -> None:
        body = json.dumps(payload, ensure_ascii=False).encode("utf-8")
        self.send_response(status)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(body)))
        self.send_header("Cache-Control", "no-store")
        self.send_header("Access-Control-Allow-Origin", "*")
        self.end_headers()
        self.wfile.write(body)

    def _read_json_body(self) -> Any:
        length = int(self.headers.get("Content-Length") or "0")
        if length <= 0 or length > 2 * 1024 * 1024:
            return None
        return json.loads(self.rfile.read(length).decode("utf-8"))

    def do_OPTIONS(self) -> None:
        self.send_response(204)
        self.send_header("Access-Control-Allow-Origin", "*")
        self.send_header("Access-Control-Allow-Methods", "GET, POST, OPTIONS")
        self.send_header("Access-Control-Allow-Headers", "Content-Type, Range, X-Admin-Key")
        self.end_headers()

    def _is_local_direct_client(self) -> bool:
        """True only for direct PC/home-LAN connections (never Render/reverse-proxy traffic)."""
        if os.environ.get("RENDER") or os.environ.get("RENDER_EXTERNAL_URL"):
            return False
        if self.headers.get("X-Forwarded-For") or self.headers.get("Forwarded") or self.headers.get("CF-Connecting-IP"):
            return False
        raw_ip = (self.client_address[0] if self.client_address else "").strip()
        if not raw_ip:
            return False
        try:
            ip = ipaddress.ip_address(raw_ip)
            return bool(ip.is_loopback or ip.is_private)
        except Exception:
            return raw_ip in ("127.0.0.1", "::1")

    def _is_admin_request(self) -> bool:
        """Owner-only access for Servers panel / domain overrides.
        - Local PC / home Wi-Fi (no proxy headers, not Render): allowed directly.
        - Deployed site (Render/public): requires ADMIN_KEY env var via X-Admin-Key header (or ?adminKey=).
        """
        if self._is_local_direct_client():
            return True
        configured_key = os.environ.get("ADMIN_KEY", "").strip()
        if not configured_key:
            return False
        supplied = (self.headers.get("X-Admin-Key") or "").strip()
        if not supplied:
            qs = urllib.parse.parse_qs(urllib.parse.urlparse(self.path).query)
            supplied = (qs.get("adminKey") or [""])[0].strip()
        return bool(supplied) and hmac.compare_digest(supplied, configured_key)

    def _is_same_origin_post(self) -> bool:
        """Blocks cross-site browser POSTs; non-browser callers allowed only from loopback."""
        origin = (self.headers.get("Origin") or "").strip()
        fwd_host = (self.headers.get("X-Forwarded-Host") or "").split(",", 1)[0].strip().lower()
        host = (self.headers.get("Host") or "").strip().lower()
        allowed_hosts = {h for h in (host, fwd_host) if h}
        if origin:
            try:
                oh = urllib.parse.urlparse(origin).netloc.lower()
            except Exception:
                oh = ""
            if origin == "null" or not oh or not allowed_hosts or oh not in allowed_hosts:
                return False
            return True
        client_ip = (self.client_address[0] if self.client_address else "")
        return client_ip in ("127.0.0.1", "::1")

    def do_POST(self) -> None:
        if not self._is_same_origin_post():
            return self._send_json({"error": "Cross-origin POST blocked"}, 403)
        ctype = (self.headers.get("Content-Type") or "").lower()
        if "application/json" not in ctype:
            return self._send_json({"error": "Content-Type must be application/json"}, 415)
        parsed = urllib.parse.urlparse(self.path)
        if parsed.path == "/api/sites/override":
            if not self._is_admin_request():
                return self._send_json({"error": "Admin access required"}, 403)
            try:
                body = self._read_json_body() or {}
                sid = str(body.get("id") or "").strip()
                base = str(body.get("baseUrl") or "").strip()
                if not sid:
                    return self._send_json({"error": "Missing site id"}, 400)
                overrides = save_domain_override(sid, base)
                return self._send_json({"ok": True, "overrides": overrides, "sites": load_sites()})
            except Exception as e:
                return self._send_json({"error": str(e)}, 400)

        if parsed.path == "/api/catalog":
            try:
                body = self._read_json_body()
                if not isinstance(body, dict) or not isinstance(body.get("items"), list):
                    return self._send_json({"error": "Catalog JSON must have an 'items' array"}, 400)
                CATALOG_FILE.write_text(json.dumps(body, indent=2, ensure_ascii=False), encoding="utf-8")
                return self._send_json({"ok": True, "count": len(body["items"])})
            except Exception as e:
                return self._send_json({"error": str(e)}, 400)

        if parsed.path == "/api/resolve-batch":
            try:
                body = self._read_json_body() or {}
                servers = body.get("servers") or []
                only_1080 = bool(body.get("only1080", True))
                prefer_light = bool(body.get("preferLight", False))
                target_title = str(body.get("title") or "").strip()
                target_year = str(body.get("year") or "").strip() or None
                is_series_req = bool(body.get("isSeries", False))
                raw_sn = body.get("season")
                raw_ep = body.get("episode")
                season_req = int(raw_sn) if raw_sn not in (None, "", 0, "0") else None
                ep_req = int(raw_ep) if raw_ep not in (None, "", 0, "0") else None
                max_check = max(1, min(14, int(body.get("maxCheck", 10))))
                nm_servers = [
                    s for s in servers
                    if str(s.get("siteId") or "") == "netmirror"
                    and str(s.get("url") or "").startswith(("http://", "https://"))
                ]
                other_servers = [s for s in servers if str(s.get("siteId") or "") != "netmirror"]
                if nm_servers:
                    nm_streams = []
                    for srv in nm_servers:
                        st = dict(srv)
                        st["isVerifiedVideo"] = True
                        nm_streams.append(st)
                    base = (
                        resolve_batch_working(
                            other_servers,
                            only_1080=only_1080,
                            max_check=max_check,
                            prefer_light=prefer_light,
                            target_title=target_title,
                            target_year=target_year,
                            is_series=is_series_req,
                            season=season_req,
                            episode=ep_req,
                        )
                        if other_servers
                        else {"streams": [], "checkedCount": 0, "totalCandidates": 0, "skippedChallenge": 0}
                    )
                    base["streams"] = nm_streams + list(base.get("streams") or [])
                    base["checkedCount"] = int(base.get("checkedCount") or 0) + len(nm_streams)
                    base["totalCandidates"] = int(base.get("totalCandidates") or 0) + len(nm_streams)
                    return self._send_json(base)
                return self._send_json(
                    resolve_batch_working(
                        servers,
                        only_1080=only_1080,
                        max_check=max_check,
                        prefer_light=prefer_light,
                        target_title=target_title,
                        target_year=target_year,
                        is_series=is_series_req,
                        season=season_req,
                        episode=ep_req,
                    )
                )
            except Exception as e:
                return self._send_json({"error": str(e)}, 400)

        if parsed.path == "/api/vlc-playlist":
            try:
                body = self._read_json_body() or {}
                title = str(body.get("title") or "TimoStream").strip()
                streams = body.get("streams") or []
                valid = [
                    s for s in streams
                    if isinstance(s, dict) and str(s.get("url") or "").startswith(("http://", "https://"))
                ]
                if not valid:
                    return self._send_json({"error": "No valid stream URLs provided"}, 400)
                pid = _store_vlc_playlist(title, valid)
                return self._send_json({"ok": True, "id": pid, "url": f"/api/playlist/{pid}.m3u", "count": len(valid)})
            except Exception as e:
                return self._send_json({"error": str(e)}, 400)

        if parsed.path == "/api/open-vlc":
            # Only allow loopback clients to launch local desktop VLC
            client_ip = (self.client_address[0] if self.client_address else "")
            if client_ip not in ("127.0.0.1", "::1"):
                return self._send_json({"error": "Local VLC launch is only allowed from this PC"}, 403)
            if not VLC_BIN:
                return self._send_json({"error": "VLC Media Player not found on this PC"}, 404)
            try:
                body = self._read_json_body() or {}
                url = sanitize_url(str(body.get("url") or ""))
                referer = str(body.get("referer") or "").strip()
                title = str(body.get("title") or "").strip()
                if not url or not url.startswith(("http://", "https://")):
                    return self._send_json({"error": "Invalid stream URL"}, 400)
                cmd = [VLC_BIN, url, "--no-video-title-show" if not title else f"--meta-title={title}"]
                if referer:
                    cmd.append(f"--http-referrer={referer}")
                subprocess.Popen(cmd, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL, close_fds=True)
                return self._send_json({"ok": True, "launched": VLC_BIN})
            except Exception as e:
                return self._send_json({"error": str(e)}, 500)

        self._send_json({"error": "Not found"}, 404)

    def do_GET(self) -> None:
        parsed = urllib.parse.urlparse(self.path)
        qs = urllib.parse.parse_qs(parsed.query)
        path = parsed.path

        if path == "/api/health":
            sites = load_sites()
            port = self.server.server_port
            is_admin = self._is_admin_request()
            ips = get_lan_ips() if is_admin else []
            return self._send_json({
                "ok": True,
                "isAdmin": is_admin,
                "adminKeyConfigured": bool(os.environ.get("ADMIN_KEY", "").strip()),
                "sitesCount": len(sites),
                "sitesSource": str(sites_source() or "") if is_admin else "",
                "port": port,
                "lanUrls": [f"http://{ip}:{port}" for ip in ips],
                "vlcAvailable": bool(VLC_BIN),
                "ffmpegAvailable": bool(FFMPEG_BIN),
            })

        if path == "/api/sites":
            is_admin = self._is_admin_request()
            overrides = load_domain_overrides() if is_admin else {}
            sites = [
                {
                    "id": s["id"],
                    "name": s["name"],
                    "baseUrl": s["baseUrl"] if is_admin else "",
                    "lists": [l["title"] for l in (s.get("lists") or [])],
                    "searchType": s.get("searchType", "html"),
                    "pageFormat": s.get("pageFormat", "html"),
                    "overridden": (s["id"] in overrides) if is_admin else False,
                }
                for s in load_sites()
            ]
            return self._send_json({"sites": sites})

        if path == "/api/sites/ping":
            if not self._is_admin_request():
                return self._send_json({"error": "Admin access required"}, 403)
            only_id = (qs.get("id") or [""])[0].strip().lower()
            all_sites = load_sites()
            sites = [s for s in all_sites if s["id"].lower() == only_id] if only_id else all_sites

            def _short_ping_err(exc: Exception) -> str:
                msg = str(exc or "").strip()
                low = msg.lower()
                if "timed out" in low or "timeout" in low:
                    return "timeout"
                if "name or service not known" in low or "getaddrinfo" in low or "failed to resolve" in low or "nxdomain" in low:
                    return "DNS error"
                if "ssl" in low or "certificate" in low:
                    return "SSL error"
                if "connection refused" in low or "max retries" in low or "connection aborted" in low or "connection reset" in low:
                    return "unreachable"
                return msg[:60] if msg else "unreachable"

            def ping_one(s: dict[str, Any]) -> dict[str, Any]:
                t0 = time.time()
                try:
                    txt, final_url, st = fetch_text(
                        s["baseUrl"],
                        referer=s.get("referer", ""),
                        ua=s.get("userAgent") or DEFAULT_UA,
                        timeout=10.0,
                        max_bytes=65536,
                    )
                    cf = is_challenge_page(txt, st)
                    is_ok = (200 <= st < 400) and not cf
                    err_msg = "challenge" if cf else (None if is_ok else f"HTTP {st}")
                    return {
                        "id": s["id"],
                        "name": s["name"],
                        "baseUrl": s["baseUrl"],
                        "finalUrl": final_url,
                        "statusCode": st,
                        "latencyMs": int((time.time() - t0) * 1000),
                        "ok": is_ok,
                        "active": is_ok,
                        "challenge": cf,
                        "error": err_msg,
                    }
                except Exception as e:
                    return {
                        "id": s["id"],
                        "name": s["name"],
                        "baseUrl": s["baseUrl"],
                        "statusCode": 0,
                        "latencyMs": int((time.time() - t0) * 1000),
                        "ok": False,
                        "active": False,
                        "challenge": False,
                        "error": _short_ping_err(e),
                    }

            with concurrent.futures.ThreadPoolExecutor(max_workers=len(sites) or 1) as ex:
                results = list(ex.map(ping_one, sites))
            return self._send_json({"results": results})

        if path == "/api/discover":
            return self._send_json({"rows": cm_discover()})

        if path == "/api/south-movies":
            sub = (qs.get("sub") or ["all"])[0].strip().lower()
            force = (qs.get("refresh") or ["0"])[0] == "1"
            return self._send_json(fetch_south_movies(sub=sub, force=force))

        if path == "/api/discover/more":
            mtype = (qs.get("type") or ["movie"])[0]
            try:
                pg = int((qs.get("page") or ["2"])[0] or "2")
            except Exception:
                pg = 2
            return self._send_json(cm_discover_more(mtype, pg))

        if path == "/api/discover/genre":
            mtype = (qs.get("type") or ["movie"])[0]
            genre = (qs.get("genre") or ["Sci-Fi"])[0]
            try:
                pg = int((qs.get("page") or ["1"])[0] or "1")
            except Exception:
                pg = 1
            return self._send_json(cm_discover_genre(mtype, genre, pg))

        if path == "/api/rows":
            site_id = (qs.get("site") or [""])[0]
            list_idx = int((qs.get("list") or ["0"])[0] or "0")
            site = find_site(site_id)
            if not site:
                return self._send_json({"error": f"Unknown site: {site_id}"}, 404)
            return self._send_json(fetch_site_rows(site, list_idx))

        if path == "/api/suggest":
            q = (qs.get("q") or [""])[0].strip()
            mtype = (qs.get("type") or ["all"])[0].strip()
            return self._send_json({"query": q, "items": cm_suggest(q, media_type=mtype, limit=10)})

        if path == "/api/search":
            q = (qs.get("q") or [""])[0].strip()
            site_id = (qs.get("site") or ["all"])[0].strip()
            if not q:
                return self._send_json({"query": q, "results": []})
            if site_id == "cinemeta":
                return self._send_json({"query": q, "groups": [{"siteId": "cinemeta", "siteName": "Discover", "items": cm_search(q), "error": None}]})
            if site_id == "all":
                sites = load_sites()
                with concurrent.futures.ThreadPoolExecutor(max_workers=len(sites) + 1) as ex:
                    cm_fut = ex.submit(cm_search, q)
                    site_futs = [ex.submit(search_site, s, q) for s in sites]
                    groups = [{"siteId": "cinemeta", "siteName": "Discover", "items": cm_fut.result(), "error": None}]
                    groups.extend(f.result() for f in site_futs)
                return self._send_json({"query": q, "groups": groups})
            site = find_site(site_id)
            if not site:
                return self._send_json({"error": f"Unknown site: {site_id}"}, 404)
            return self._send_json({"query": q, "groups": [search_site(site, q)]})

        if path == "/api/detail":
            url = (qs.get("url") or [""])[0].strip()
            site_id = (qs.get("site") or [""])[0].strip()
            skip_fanout = (qs.get("metaOnly") or ["0"])[0] == "1"
            if not url:
                return self._send_json({"error": "Missing url"}, 400)
            if url.startswith("netmirror://"):
                try:
                    det = netmirror_detail(url)
                    if det.get("error"):
                        return self._send_json(det, 502)
                    return self._send_json(det)
                except Exception as e:
                    return self._send_json({"error": str(e)}, 502)
            if url.startswith("cm://"):
                try:
                    meta = cm_detail(url)
                    if skip_fanout:
                        meta["servers"] = []
                        meta["serverStatuses"] = []
                        return self._send_json(meta)
                    servers, statuses = fanout_servers_for_title(meta["title"], meta.get("year"), is_series=(meta.get("mediaType") == "series"))
                    meta["servers"] = servers
                    meta["serverStatuses"] = statuses
                    return self._send_json(meta)
                except Exception as e:
                    return self._send_json({"error": str(e)}, 502)
            site = find_site(site_id) or infer_site_for_url(url)
            if not site:
                return self._send_json({"error": "No matching site config for URL"}, 404)
            try:
                txt, final_url, status = fetch_text(
                    url,
                    referer=site.get("referer") or (site.get("baseUrl", "") + "/"),
                    ua=site.get("userAgent") or DEFAULT_UA,
                    timeout=12.0,
                )
                if is_challenge_page(txt, status):
                    return self._send_json({"error": "challenge_required"}, 502)
                if status >= 400:
                    return self._send_json({"error": f"HTTP {status}"}, 502)
                det = parse_site_detail(txt, final_url, site)
                return self._send_json(det)
            except Exception as e:
                return self._send_json({"error": str(e)}, 502)

        if path == "/api/play-best":
            url = (qs.get("url") or [""])[0].strip()
            site_id = (qs.get("site") or [""])[0].strip()
            only_1080 = (qs.get("only1080") or ["1"])[0] != "0"
            strict_1080 = (qs.get("strict1080") or ["0"])[0] == "1"
            prefer_light = (qs.get("preferLight") or ["0"])[0] == "1"
            if strict_1080:
                only_1080 = True
            try:
                season_num = int((qs.get("season") or ["0"])[0] or "0") or None
                ep_num = int((qs.get("episode") or ["0"])[0] or "0") or None
            except Exception:
                season_num, ep_num = None, None
            if not url:
                return self._send_json({"error": "Missing url"}, 400)
            try:
                if url.startswith("netmirror://") or site_id == "netmirror":
                    return self._send_json(
                        netmirror_play_best(url, only_1080=only_1080, season=season_num, episode=ep_num)
                    )
                return self._send_json(find_best_working_stream(url, site_id, only_1080=only_1080, season=season_num, episode=ep_num, strict_1080=strict_1080, prefer_light=prefer_light))
            except Exception as e:
                return self._send_json({"error": str(e)}, 502)

        if path == "/api/resolve":
            url = (qs.get("url") or [""])[0].strip()
            site_id = (qs.get("site") or [""])[0].strip()
            if not url:
                return self._send_json({"error": "Missing url"}, 400)
            site = find_site(site_id) or infer_site_for_url(url)
            ref = (site.get("referer") if site else "") or (origin_of(url) + "/")
            return self._send_json(resolve_streams(url, ref))

        if path == "/api/stream-info":
            url = (qs.get("url") or [""])[0].strip()
            referer = (qs.get("referer") or [""])[0]
            if not url or not _is_safe_proxy_target(url):
                return self._send_json({"error": "Invalid URL"}, 400)
            return self._send_json(probe_media_info(url, referer))

        if path == "/api/stream":
            return self._handle_ffmpeg_stream(qs)

        if path.startswith("/api/playlist/") and path.endswith(".m3u"):
            pid = path[len("/api/playlist/"):-4].strip()
            with _vlc_playlists_lock:
                entry = _vlc_playlists.get(pid)
            if not entry or entry[0] < time.time():
                return self._send_json({"error": "Playlist expired or not found"}, 404)
            body = entry[1].encode("utf-8")
            self.send_response(200)
            self.send_header("Content-Type", "audio/x-mpegurl; charset=utf-8")
            self.send_header("Content-Disposition", 'inline; filename="timostream-1080p.m3u"')
            self.send_header("Content-Length", str(len(body)))
            self.send_header("Access-Control-Allow-Origin", "*")
            self.send_header("Cache-Control", "no-store")
            self.end_headers()
            self.wfile.write(body)
            return

        if path == "/api/proxy":
            return self._handle_proxy(qs)

        # Static files
        if path == "/favicon.ico":
            self.send_response(204)
            self.end_headers()
            return
        if path == "/manifest.webmanifest":
            self.extensions_map[".webmanifest"] = "application/manifest+json"
        return super().do_GET()

    def _handle_proxy(self, qs: dict[str, list[str]]) -> None:
        target = sanitize_url((qs.get("url") or [""])[0])
        referer = (qs.get("referer") or [""])[0]
        if not target or not _is_safe_proxy_target(target):
            return self._send_json({"error": "Invalid or disallowed proxy target"}, 400)
        host = _proxy_host_of(target)
        base_headers = {"User-Agent": DEFAULT_UA, "Accept-Encoding": "identity"}
        if referer:
            base_headers["Referer"] = referer
        headers = dict(base_headers)
        rng = self.headers.get("Range")
        if rng:
            headers["Range"] = rng
        mode_label, target_threads = adaptive_proxy.mode_for(target)
        try:
            upstream = http_pool.get(
                target,
                headers=headers,
                stream=True,
                timeout=(8, 25),
                allow_redirects=True,
            )
        except Exception as e:
            return self._send_json({"error": str(e)}, 502)

        if upstream.status_code in (429, 503):
            adaptive_proxy.record_rate_limit(host, upstream.status_code)

        cr = _parse_content_range(upstream.headers.get("Content-Range"))
        accept_ranges = (upstream.headers.get("Accept-Ranges") or "").lower()
        cl_raw = upstream.headers.get("Content-Length")
        cl_val = int(cl_raw) if (cl_raw and cl_raw.isdigit()) else 0
        if rng and upstream.status_code == 200:
            adaptive_proxy.mark_range_unsupported(host)
            mode_label, target_threads = ("1x-passthrough", 1)

        # Decide whether we can prefetch upcoming 512 KB chunks in parallel after the zero-wait first chunk.
        can_parallel = (
            target_threads > 1
            and upstream.status_code in (200, 206)
            and (upstream.status_code == 206 or "bytes" in accept_ranges)
        )
        if cr:
            stream_start, stream_end, _ = cr
        elif cl_val > 0:
            stream_start, stream_end = (0, cl_val - 1)
        else:
            stream_start, stream_end = (0, -1)
        span_len = (stream_end - stream_start + 1) if stream_end >= stream_start else 0
        use_parallel = can_parallel and span_len > ADAPTIVE_MIN_PARALLEL_BYTES

        try:
            self.send_response(upstream.status_code)
            ct = upstream.headers.get("Content-Type")
            if not ct or "octet-stream" in ct.lower():
                low_p = target.split("?", 1)[0].lower()
                if low_p.endswith(".mp4"):
                    ct = "video/mp4"
                elif low_p.endswith(".mkv"):
                    ct = "video/x-matroska"
                elif low_p.endswith(".m3u8"):
                    ct = "application/vnd.apple.mpegurl"
                elif low_p.endswith(".webm"):
                    ct = "video/webm"
                else:
                    ct = mimetypes.guess_type(low_p)[0] or ct or "application/octet-stream"
            self.send_header("Content-Type", ct)
            has_content_length = False
            for h in ("Content-Length", "Content-Range", "Accept-Ranges"):
                val = upstream.headers.get(h)
                if val:
                    if h == "Content-Length":
                        has_content_length = True
                    self.send_header(h, val)
            if not upstream.headers.get("Accept-Ranges"):
                self.send_header("Accept-Ranges", "bytes")
            self.send_header("Access-Control-Allow-Origin", "*")
            self.send_header("Cache-Control", "no-store")
            self.send_header("X-TimoStream-Proxy-Mode", mode_label if use_parallel else ("1x-direct" if target_threads <= 1 else "1x-small"))
            if not has_content_length:
                # Without Content-Length on HTTP/1.1, clients wait forever unless Connection: close signals EOF.
                self.send_header("Connection", "close")
                self.close_connection = True
            self.end_headers()

            if not use_parallel:
                # 1x direct streaming (64 KB reads) — minimal syscall overhead, zero buffering lag.
                for chunk in upstream.iter_content(chunk_size=65536):
                    if not chunk:
                        continue
                    self.wfile.write(chunk)
                self.wfile.flush()
                return

            # Zero-wait first chunk: stream the initial 512 KB straight from the already-open upstream
            # socket so Safari/Chrome/VLC gets the MKV/MP4 header immediately, while worker threads
            # prefetch the upcoming chunks in parallel!
            first_end = min(stream_start + ADAPTIVE_CHUNK_BYTES - 1, stream_end)
            first_target = first_end - stream_start + 1
            next_start = first_end + 1
            window: list[concurrent.futures.Future] = []

            def _submit_next() -> bool:
                nonlocal next_start
                if next_start > stream_end:
                    return False
                cs = next_start
                ce = min(cs + ADAPTIVE_CHUNK_BYTES - 1, stream_end)
                next_start = ce + 1
                window.append(
                    adaptive_proxy._executor.submit(
                        adaptive_proxy.fetch_chunk, target, base_headers, cs, ce
                    )
                )
                return True

            # Start prefetching immediately in parallel while streaming byte 0..first_end!
            for _ in range(target_threads):
                if not _submit_next():
                    break

            sent = 0
            try:
                for chunk in upstream.iter_content(chunk_size=65536):
                    if not chunk:
                        continue
                    remaining = first_target - sent
                    if remaining <= 0:
                        break
                    if len(chunk) > remaining:
                        self.wfile.write(chunk[:remaining])
                        sent += remaining
                        break
                    self.wfile.write(chunk)
                    sent += len(chunk)
                self.wfile.flush()
            finally:
                try:
                    upstream.close()
                except Exception:
                    pass
                upstream = None

            if sent < first_target:
                # Upstream closed early before first chunk finished; cancel prefetches and stop cleanly.
                for f in window:
                    f.cancel()
                return

            next_byte = first_end + 1
            fallback_1x = False
            while window:
                fut = window.pop(0)
                if not fallback_1x:
                    _submit_next()
                try:
                    status, payload = fut.result(timeout=ADAPTIVE_CHUNK_TIMEOUT + 4.0)
                except Exception:
                    adaptive_proxy.record_stall(host)
                    status, payload = ("fallback", 0)
                if status == "ok" and isinstance(payload, (bytes, bytearray)):
                    self.wfile.write(payload)
                    self.wfile.flush()
                    next_byte += len(payload)
                    adaptive_proxy.record_clean(host)
                elif status == "fallback":
                    fallback_1x = True
                    break
                else:
                    # Fatal non-retryable upstream error
                    for f in window:
                        f.cancel()
                    return

            # Cancel any remaining queued futures before seamless 1x fallback resume.
            for f in window:
                f.cancel()

            if fallback_1x and next_byte <= stream_end:
                fb_headers = dict(base_headers)
                fb_headers["Range"] = f"bytes={next_byte}-{stream_end}"
                fb_resp = None
                try:
                    fb_resp = http_pool.get(
                        target, headers=fb_headers, stream=True, timeout=(8, 25), allow_redirects=True
                    )
                    if fb_resp.status_code in (200, 206):
                        for chunk in fb_resp.iter_content(chunk_size=65536):
                            if not chunk:
                                continue
                            self.wfile.write(chunk)
                        self.wfile.flush()
                finally:
                    if fb_resp is not None:
                        try:
                            fb_resp.close()
                        except Exception:
                            pass
        except (BrokenPipeError, ConnectionResetError, ConnectionAbortedError):
            pass
        finally:
            if upstream is not None:
                try:
                    upstream.close()
                except Exception:
                    pass

    def _handle_ffmpeg_stream(self, qs: dict[str, list[str]]) -> None:
        if not FFMPEG_BIN:
            return self._send_json({"error": "ffmpeg not available on server"}, 500)
        target = sanitize_url((qs.get("url") or [""])[0])
        referer = (qs.get("referer") or [""])[0]
        mode = (qs.get("mode") or ["auto"])[0].lower()
        hevc_copy = (qs.get("hevcCopy") or ["0"])[0] == "1"
        try:
            audio_idx = max(0, int((qs.get("audio") or ["0"])[0] or "0"))
        except Exception:
            audio_idx = 0
        try:
            start_sec = max(0.0, float((qs.get("start") or ["0"])[0] or "0"))
        except Exception:
            start_sec = 0.0

        if not target or not _is_safe_proxy_target(target):
            return self._send_json({"error": "Invalid or disallowed stream target"}, 400)

        # Fast-path: skip probe round-trip when filename clearly indicates H.264 or HEVC (for iOS/Safari hvc1 copy)
        low_target = target.lower()
        looks_h264 = any(k in low_target for k in ("x264", "h264", "h.264", ".avc."))
        looks_hevc = any(k in low_target for k in ("x265", "hevc", "h265", "h.265", ".av1."))
        use_hvc1_tag = False
        if mode == "transcode":
            needs_transcode = True
            info = cache.get(f"media_info:{target}") or {}
        elif looks_h264 and not looks_hevc:
            needs_transcode = False
            info = cache.get(f"media_info:{target}") or {}
        elif hevc_copy and looks_hevc and ".av1." not in low_target:
            # iOS Safari & modern Apple devices hardware-decode HEVC natively when tagged hvc1
            needs_transcode = False
            use_hvc1_tag = True
            info = cache.get(f"media_info:{target}") or {}
        else:
            info = probe_media_info(target, referer)
            vcodec = (info.get("videoCodec") or "").lower()
            if hevc_copy and vcodec in ("hevc", "h265"):
                needs_transcode = False
                use_hvc1_tag = True
            else:
                needs_transcode = bool(vcodec and vcodec not in ("h264", "avc1"))

        def _build_ffmpeg_cmd(input_url: str, with_remote_headers: bool) -> list[str]:
            c = [FFMPEG_BIN, "-hide_banner", "-loglevel", "error"]
            if start_sec > 0.5:
                c += ["-ss", f"{start_sec:.2f}"]
            if with_remote_headers:
                hdr = "Accept: */*\r\nAccept-Language: en-US,en;q=0.9\r\n"
                if referer:
                    hdr += f"Referer: {referer}\r\n"
                c += [
                    "-rw_timeout", "15000000",
                    "-reconnect", "1",
                    "-reconnect_streamed", "1",
                    "-reconnect_delay_max", "3",
                    "-user_agent", DEFAULT_UA,
                    "-headers", hdr,
                ]
            c += [
                "-fflags", "nobuffer+genpts",
                "-probesize", "512k",
                "-analyzeduration", "500000",
                "-i", input_url,
                "-map", "0:v:0",
                "-map", f"0:a:{audio_idx}?",
            ]
            if needs_transcode:
                # Safe low-RAM/CPU transcode profile so 512 MB cloud containers never OOM-crash
                c += [
                    "-vf", "scale=-2:720",
                    "-c:v", "libx264",
                    "-preset", "ultrafast",
                    "-profile:v", "main",
                    "-level", "4.1",
                    "-crf", "26",
                    "-pix_fmt", "yuv420p",
                    "-threads", "1",
                    "-g", "48",
                    "-keyint_min", "48",
                    "-sc_threshold", "0",
                    "-max_muxing_queue_size", "256",
                ]
            elif use_hvc1_tag:
                c += ["-c:v", "copy", "-tag:v", "hvc1"]
            else:
                c += ["-c:v", "copy"]
            c += [
                "-c:a", "aac", "-ar", "48000", "-ac", "2", "-b:a", "128k",
                "-sn",
                "-movflags", "frag_keyframe+empty_moov+default_base_moof",
                "-frag_duration", "1000000",
                "-f", "mp4",
                "pipe:1",
            ]
            return c

        # Route *.workers.dev directly through local Python proxy when needed (workers.dev blocks ffmpeg TLS with 403!)
        port = self.server.server_port
        local_proxy = f"http://127.0.0.1:{port}/api/proxy?{urllib.parse.urlencode({'url': target, 'referer': referer})}"
        # Try the origin directly first (with browser headers); Python proxy is the fallback
        # for CDNs that reject ffmpeg's TLS fingerprint or rate-limit its range requests.
        base_attempts: list[tuple[str, bool]] = [(target, True), (local_proxy, False)]
        # CDN storage such as Cloudflare R2 intermittently answers 429 to ffmpeg (Python's
        # proxy usually passes), so alternate both paths with short backoff before giving up.
        attempts: list[tuple[str, bool]] = []
        for _ in range(4):
            attempts.extend(base_attempts)
        retry_started = time.time()
        retry_budget = 35.0

        proc: subprocess.Popen | None = None
        first = b""
        last_err = ""
        try:
            for attempt_idx, (input_url, use_hdrs) in enumerate(attempts):
                if attempt_idx > 0:
                    if time.time() - retry_started > retry_budget:
                        break
                    time.sleep(min(0.35 + 0.25 * attempt_idx, 1.2))
                cmd = _build_ffmpeg_cmd(input_url, use_hdrs)
                p = subprocess.Popen(
                    cmd,
                    stdout=subprocess.PIPE,
                    stderr=subprocess.PIPE,
                    bufsize=65536,
                )
                with _active_ffmpeg_lock:
                    _active_ffmpeg_procs.add(p)
                chunk0 = p.stdout.read1(16384) if (p.stdout and hasattr(p.stdout, "read1")) else (p.stdout.read(16384) if p.stdout else b"")
                if chunk0:
                    proc = p
                    first = chunk0
                    break
                # Clean up failed attempt before retrying on the other path
                with _active_ffmpeg_lock:
                    _active_ffmpeg_procs.discard(p)
                err_txt = b""
                try:
                    if p.poll() is None:
                        p.kill()
                    p.wait(timeout=1)
                    if p.stderr is not None:
                        err_txt = p.stderr.read(1500) or b""
                except Exception:
                    pass
                if err_txt:
                    last_err = err_txt.decode("utf-8", errors="replace").replace("\n", " | ")[-300:]

            if proc is None or not first:
                return self._send_json({"error": "ffmpeg produced no video output", "detail": last_err}, 502)

            self.send_response(200)
            self.send_header("Content-Type", "video/mp4")
            self.send_header("Access-Control-Allow-Origin", "*")
            self.send_header("Cache-Control", "no-store")
            self.send_header("Accept-Ranges", "none")
            self.send_header("Transfer-Encoding", "chunked")
            if info.get("durationSec"):
                self.send_header("X-Duration", f"{info['durationSec']:.2f}")
            self.send_header("X-Video-Mode", "transcode" if needs_transcode else ("copy-hvc1" if use_hvc1_tag else "copy"))
            self.end_headers()

            def send_chunk(data: bytes) -> None:
                self.wfile.write(f"{len(data):X}\r\n".encode("ascii"))
                self.wfile.write(data)
                self.wfile.write(b"\r\n")

            send_chunk(first)
            while proc.stdout:
                chunk = proc.stdout.read(65536)
                if not chunk:
                    break
                send_chunk(chunk)
            self.wfile.write(b"0\r\n\r\n")
            self.wfile.flush()
        except (BrokenPipeError, ConnectionResetError, ConnectionAbortedError, OSError):
            pass
        finally:
            if proc is not None:
                with _active_ffmpeg_lock:
                    _active_ffmpeg_procs.discard(proc)
                if proc.poll() is None:
                    try:
                        proc.terminate()
                        proc.wait(timeout=2)
                    except Exception:
                        try:
                            proc.kill()
                        except Exception:
                            pass


def main() -> None:
    port = int(os.environ.get("PORT", "3000"))
    host = os.environ.get("HOST", "0.0.0.0")
    args = sys.argv[1:]
    for i, a in enumerate(args):
        if a == "--port" and i + 1 < len(args):
            port = int(args[i + 1])
        elif a == "--host" and i + 1 < len(args):
            host = args[i + 1]
    server = ThreadingHTTPServer((host, port), TimoStreamHandler)
    ips = get_lan_ips() if host == "0.0.0.0" else []
    sites = load_sites()

    # Background warm-up of top movies & series index so prefix & typo search is instant from the first keystroke
    def _warm_index() -> None:
        try:
            cm_discover()
            for tp in ("movie", "series"):
                for pg in (1, 2, 3):
                    cm_discover_more(tp, pg)
        except Exception:
            pass

    threading.Thread(target=_warm_index, daemon=True).start()
    print(f"TimoStream Web Server running on http://localhost:{port} (bind {host})")
    if not sites:
        print("  WARNING: no sites.json found; live site scraping will be empty.")
    for ip in ips:
        print(f"  iPhone / Wi-Fi LAN: http://{ip}:{port}")
    print(f"  Loaded {len(sites)} server configs: {', '.join(s['name'] for s in sites)}")
    sys.stdout.flush()
    try:
        server.serve_forever()
    except KeyboardInterrupt:
        print("\nShutting down...")
        server.server_close()


if __name__ == "__main__":
    main()
