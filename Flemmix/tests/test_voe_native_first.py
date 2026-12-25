"""Structural regression assertions for the fallback order (no Android SDK needed)."""
from pathlib import Path

src = (Path(__file__).resolve().parents[1] / 'src/main/kotlin/com/flemmix/cloudstream/FlemmixProvider.kt').read_text()
a = src.index('loadExtractor(\n')
b = src.index('FlemmixNative.select(family, origin, extractorApis.toList())')
c = src.index('if (emitted) return true', b)
assert a < b < c, 'normal CloudStream dispatch must precede forced native route and HTTP fallback'
assert src.rfind('if (!emitted) {', a, b) > a, 'force VOE only if first attempt emitted no video'
assert 'withTimeoutOrNull(nativeBudgetMs)' in src
assert '15_000L else 8_000L' in src
assert 'val rotatingVoeCandidate = family == "voe"' in src
print('PASS: native dispatcher -> no-link conditional -> native VOE -> HTTP fallback')
