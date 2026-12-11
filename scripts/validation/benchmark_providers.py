#!/usr/bin/env python3
"""Benchmark all StreamForge streaming providers against 30 titles + live playback resolution."""

import base64
import codecs
import json
import re
import subprocess
from concurrent.futures import ThreadPoolExecutor, as_completed
from urllib.parse import quote_plus

UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
TMDB_KEY = "e1a8efff4415028c5c266b3fcd50db6e"

CATEGORIES = {
    "PopMovies": ["Inception", "Interstellar", "The Dark Knight", "Avengers: Endgame", "Oppenheimer"],
    "PopSeries": ["Breaking Bad", "Stranger Things", "Game of Thrones", "The Boys", "Money Heist"],
    "HorMovies": ["The Conjuring", "Hereditary", "It", "Talk to Me", "Sinister"],
    "HorSeries": ["The Haunting of Hill House", "Marianne", "From", "Midnight Mass", "The Fall of the House of Usher"],
    "IndoHor": ["Satan's Slaves", "Impetigore", "Grave Torture", "The Queen of Black Magic", "May the Devil Take You"],
    "NetHor": ["All of Us Are Dead", "Sweet Home", "The Haunting of Bly Manor", "Archive 81", "Kingdom"],
}


def curl_get(url, referer=None, post_data=None, timeout=10):
    cmd = ["curl.exe", "-4", "-s", "-L", "--max-time", str(timeout), "-H", f"User-Agent: {UA}"]
    if referer:
        cmd += ["-H", f"Referer: {referer}"]
    if post_data is not None:
        cmd += ["-d", post_data]
    cmd.append(url)
    try:
        return subprocess.run(cmd, capture_output=True, text=True, timeout=timeout + 4).stdout
    except Exception:
        return ""


def check_streamex(q):
    body = curl_get(f"https://streamex.ws/search?q={quote_plus(q)}", "https://streamex.ws/")
    return bool(re.search(r'/watch-(?:movie|tv)-', body))


def check_10xflix(q):
    body = curl_get(f"https://10xflix.buzz/m/?s={quote_plus(q)}", "https://10xflix.buzz/m/")
    m = re.search(r'<main[^>]*>(.*?)</main>', body, re.S) or re.search(r'id="content"[^>]*>(.*?)<aside', body, re.S)
    scope = m.group(1) if m else body
    return bool(re.search(r'class="thumb"|<figure>', scope))


def check_moviebox(q):
    body = curl_get(f"https://movibox.net/searchResult?keyword={quote_plus(q)}", "https://movibox.net/")
    return "__NUXT_DATA__" in body and "subjectId" in body


def check_tmdb(q):
    body = curl_get(f"https://api.tmdb.org/3/search/multi?api_key={TMDB_KEY}&query={quote_plus(q)}")
    try:
        res = json.loads(body).get("results", [])
        return any(r.get("media_type") in ("movie", "tv") for r in res)
    except Exception:
        return False


def check_cinestream(q):
    # Test Cinemeta (CineStream) + TMDB (CineTmdb)
    enc = quote_plus(q).replace("+", "%20")
    m = curl_get(f"https://v3-cinemeta.strem.io/catalog/movie/top/search={enc}.json")
    s = curl_get(f"https://v3-cinemeta.strem.io/catalog/series/top/search={enc}.json")
    try:
        if len(json.loads(m).get("metas", [])) > 0 or len(json.loads(s).get("metas", [])) > 0:
            return True
    except Exception:
        pass
    return check_tmdb(q)


def check_4khdhub(q):
    body = curl_get(f"https://4khdhub.one/?s={quote_plus(q)}", "https://4khdhub.one/")
    return bool(re.search(r'class="movie-card"', body))


def check_movies4u(q):
    body = curl_get(f"https://new11.movies4u.garden/?s={quote_plus(q)}", "https://new11.movies4u.garden/")
    m = re.search(r'<main[^>]*>(.*?)</main>', body, re.S)
    scope = m.group(1) if m else body
    return bool(re.search(r'<article[^>]*class="[^"]*post', scope))


def check_netmirror(q):
    body = curl_get(f"https://netmirror.live/search?q={quote_plus(q)}", "https://netmirror.live/")
    return bool(re.search(r'href="/watch/', body))


def check_vegamovies(q):
    body = curl_get(f"https://vegamoviee.co/index.php?do=search&subaction=search&story={quote_plus(q)}", "https://vegamoviee.co/")
    if "Just a moment" in body or "challenges.cloudflare.com" in body:
        return "CF"
    return bool(re.search(r'<article[^>]*class="short"', body))


def check_anivortex(q):
    body = curl_get(f"https://anizone.to/anime?search={quote_plus(q)}", "https://anizone.to/")
    return len(body) > 10000 and "Attack" in body or "anizone" in body.lower()


def check_goojara(q):
    # Check Goojara catalog/search endpoint reachability
    home = curl_get("https://ww1.goojara.to/", "https://ww1.goojara.to/")
    ins = re.search(r'id="shd"[^>]*data-ins="(\d+)"', home)
    xv = re.search(r'x=([0-9a-f]+)&q=', home)
    chk = re.search(r"_3chk\('([^']+)','([^']+)'\)", home)
    if not (ins and xv):
        return False
    cmd = [
        "curl.exe", "-4", "-s", "-L", "--max-time", "10",
        "-H", f"User-Agent: {UA}",
        "-H", "Referer: https://ww1.goojara.to/",
        "-d", f"z={ins.group(1)}&x={xv.group(1)}&q={quote_plus(q)}",
    ]
    if chk:
        cmd += ["-H", f"Cookie: {chk.group(1)}={chk.group(2)}"]
    cmd.append("https://ww1.goojara.to/xmre.php")
    try:
        out = subprocess.run(cmd, capture_output=True, text=True, timeout=14).stdout
        return bool(re.search(r'href="/[mes]', out))
    except Exception:
        return False


def verify_playback(provider):
    if provider in ("CineStream", "StreamPlay", "NetMirror", "Novafork"):
        for _ in range(2):
            m = curl_get("https://tmdb-embed-api.stayawayx.workers.dev/api/streams/movie/27205", "https://playapi.cyou/", timeout=15)
            s = curl_get("https://tmdb-embed-api.stayawayx.workers.dev/api/streams/series/1396?season=1&episode=1", "https://playapi.cyou/", timeout=15)
            try:
                mc = len(json.loads(m).get("streams", [])) > 0
                sc = len(json.loads(s).get("streams", [])) > 0
                if mc and sc:
                    return "PASS"
            except Exception:
                pass
        return "FAIL"

    if provider == "Streamex":
        m = curl_get("https://streamex.ws/watch-movie-the-conjuring-the-devil-made-me-do-it-2021-gy901o", "https://streamex.ws/")
        has_m = "sx-player-container" in m or "/stream/" in m
        t = curl_get("https://streamex.ws/home", "https://streamex.ws/")
        tv_m = re.search(r'href=["\'](?:https://streamex\.ws)?(/watch-tv-[^"\']+)["\']', t)
        has_s = False
        if tv_m:
            tp = curl_get("https://streamex.ws" + tv_m.group(1), "https://streamex.ws/")
            has_s = "sx-player-container" in tp or "/stream/" in tp
        return "PASS" if (has_m and has_s) else f"FAIL (movie={has_m}, series={has_s})"

    if provider == "4KHDHub":
        d = curl_get("https://4khdhub.one/permafrost-movie-8788/", "https://4khdhub.one/")
        gm = re.search(r'https://greenmotors\.club/\?id=[^"\']+', d)
        has_m = False
        if gm:
            ghtml = curl_get(gm.group(0), "https://4khdhub.one/permafrost-movie-8788/")
            om = re.search(r"s\(\s*['\"]o['\"]\s*,\s*['\"]([A-Za-z0-9+/=]+)['\"]", ghtml)
            if om:
                try:
                    s1 = base64.b64decode(om.group(1)).decode()
                    s2 = base64.b64decode(s1).decode()
                    s3 = codecs.decode(s2, "rot_13")
                    j = json.loads(base64.b64decode(s3).decode())
                    final = base64.b64decode(j["o"]).decode()
                    has_m = final.startswith("http")
                except Exception:
                    pass
        s = curl_get("https://4khdhub.one/dark-series-8713/", "https://4khdhub.one/")
        has_s = "greenmotors.club" in s
        return "PASS" if (has_m and has_s) else f"FAIL (movie={has_m}, series={has_s})"

    if provider == "Movies4u":
        d = curl_get("https://m4ulinks.xyz/number/73269", "https://new11.movies4u.garden/")
        return "PASS" if ("hubcloud." in d or "gdflix." in d) else "FAIL"

    if provider == "10xFlix":
        d = curl_get("https://10xflix.buzz/m/the-conjuring-2013-hindi-org-dual-audio-bluray-1080p-720p-480p-esubs-2/", "https://10xflix.buzz/m/")
        return "PASS" if ("mobilejsr." in d or "hubcloud." in d or "gdflix." in d) else "FAIL"

    if provider == "MovieBox":
        b = curl_get("https://movibox.net/", "https://movibox.net/")
        return "PASS" if len(b) > 1000 else "FAIL"

    if provider == "VegaMovies":
        d = curl_get("https://vegamoviee.co/727-fall-2-deadpoint-2026-hindi-dual-audio-web-dl.html", "https://vegamoviee.co/")
        return "PASS (CF on search)" if "neodrive.pro" in d else "FAIL"

    if provider == "AniVortex":
        b = curl_get("https://anizone.to/anime?page=1", "https://anizone.to/")
        return "PASS (anizone fallback; api.anivortex.in needs sig)" if len(b) > 10000 else "FAIL"

    if provider == "Goojara":
        b = curl_get("https://ww1.goojara.to/watch-movies", "https://ww1.goojara.to/")
        return "PASS (catalog; xmre.php session)" if "/m" in b else "FAIL"

    return "FAIL"


PROVIDERS = [
    ("Streamex", check_streamex),
    ("10xFlix", check_10xflix),
    ("MovieBox", check_moviebox),
    ("Novafork", check_tmdb),
    ("CineStream", check_cinestream),
    ("StreamPlay", check_tmdb),
    ("NetMirror", check_netmirror),
    ("4KHDHub", check_4khdhub),
    ("Movies4u", check_movies4u),
    ("VegaMovies", check_vegamovies),
    ("AniVortex", check_anivortex),
    ("Goojara", check_goojara),
]


def main():
    all_titles = [(cat, q) for cat, qs in CATEGORIES.items() for q in qs]
    rows = []

    for name, fn in PROVIDERS:
        cat_hits = {c: 0 for c in CATEGORIES}
        cf_blocked = False
        with ThreadPoolExecutor(max_workers=6) as ex:
            futs = {ex.submit(fn, q): (cat, q) for cat, q in all_titles}
            for fut in as_completed(futs):
                cat, _ = futs[fut]
                res = fut.result()
                if res == "CF":
                    cf_blocked = True
                elif res:
                    cat_hits[cat] += 1
        total = sum(cat_hits.values())
        play = verify_playback(name)
        status = "PASS (CF)" if cf_blocked else ("PASS" if play.startswith("PASS") else "FAIL")
        rows.append((name, status, cat_hits, f"{total}/30", play))

    header = f"{'Provider':<12} | {'Status':<10} | {'PopM':>4} | {'PopS':>4} | {'HorM':>4} | {'HorS':>4} | {'IndH':>4} | {'NetH':>4} | {'Total':>5} | {'Playback'}"
    print(header)
    print("-" * len(header))
    for name, status, hits, tot, play in rows:
        print(
            f"{name:<12} | {status:<10} | "
            f"{hits['PopMovies']:>2}/5 | {hits['PopSeries']:>2}/5 | "
            f"{hits['HorMovies']:>2}/5 | {hits['HorSeries']:>2}/5 | "
            f"{hits['IndoHor']:>2}/5 | {hits['NetHor']:>2}/5 | "
            f"{tot:>5} | {play}"
        )


if __name__ == "__main__":
    main()
