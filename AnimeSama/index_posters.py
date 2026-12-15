"""Generate preview art from unambiguous TMDB backdrop filenames. No title queries."""
import json
import os
import re
import time
from pathlib import Path
from urllib.request import Request, urlopen

OUTPUT = Path(__file__).parent / "src/main/kotlin/com/animesama/cloudstream/AnimeSamaPosters.kt"
IMAGE = re.compile(r"/([A-Za-z0-9_-]+\.(?:jpg|png|webp))")

def index(records):
    pairs = {}
    for kind, row in records:
        back = IMAGE.fullmatch(row.get("backdrop_path") or "")
        poster = IMAGE.fullmatch(row.get("poster_path") or "")
        if not back or not isinstance(row.get("id"), int):
            continue
        key = kind + "/" + back[1]
        pairs.setdefault(key, set()).add((row["id"], poster[1] if poster else None))
    result = {}
    for key, values in pairs.items():
        if len(values) == 1:
            _, poster = next(iter(values))
            if poster and poster != key.split("/")[1]:
                result[key] = poster
    return result

def records(token):
    for kind in ("tv", "movie"):
        for page in range(1, 41):
            url = (f"https://api.themoviedb.org/3/discover/{kind}?language=fr-FR"
                   f"&with_genres=16&with_original_language=ja&sort_by=popularity.desc&include_adult=false&page={page}")
            req = Request(url, headers={"Authorization": "Bearer " + token})
            try:
                with urlopen(req, timeout=6) as response:
                    data = json.load(response)
            except (OSError, ValueError):
                print("::warning::TMDB unavailable. Keeping available banners for unmatched images.")
                return
            for row in data.get("results", []):
                yield kind, row
            if page >= data.get("total_pages", 0):
                break
            time.sleep(0.15)

def render(pairs):
    # Small chunks keep Kotlin/JVM string constants below the class file limit.
    lines = [f"{k}={v}" for k, v in sorted(pairs.items())]
    blocks = [r'\n'.join(lines[i:i+200]) for i in range(0, len(lines), 200)]
    literals = "".join('            "' + chunk + '",\n' for chunk in blocks)
    return """package com.animesama.cloudstream

internal object AnimeSamaPosters {
    val byBackdrop: Map<String, String> by lazy {
        val chunks = listOf<String>(
""" + literals + """        )
        chunks.flatMap { it.lines() }.associate { it.substringBefore('=') to it.substringAfter('=') }
    }
}
"""

if __name__ == "__main__":
    token = os.environ.get("TMDB_READ_TOKEN", "").strip()
    if token:
        pairs = index(records(token))
        if pairs:
            OUTPUT.write_text(render(pairs), encoding="utf-8")
        print(f"TMDB preview mappings: {len(pairs)}")
