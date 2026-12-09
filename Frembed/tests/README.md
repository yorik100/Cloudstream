# Frembed v35 – Restore the Uqload native route

Base: Cloudstream-main(11).zip, Frembed version 34. This patch removes the
blanket Uqload exclusion and restores the dedicated HTTP-only MP4 resolver.
It preserves the submitted availability/catalogue model and existing saved
playback data. A cached `free=false` flag no longer prevents a fresh request
to the free-source API. VIP playback is not implemented or unlocked.

Uqload is identified from the server metadata and host, not discarded before
its redirect. Direct external URLs from identified Uqload entries can be
resolved without requiring an intermediate Frembed 302. Uqload encountered
in the nested probe follows the dedicated resolver. Generic unvalidated
Uqload links remain excluded so that the original promotional video cannot
be silently reintroduced through a fallback. No new browser or WebView.

The native resolver considers explicitly supplied MP4 media and reads a
bounded number of byte ranges to check ISO-BMFF duration. For this version's
playback data, the minimum duration is 45 seconds. This is a heuristic for
the reported ~30 s clip, not evidence that a longer stream is the correct film.
If the site only supplies a promotional clip or the media is refused or cannot
be validated, the source is omitted. No authorization parameters are invented.

## Isolated test command (23 checks)

```sh
kotlinc Frembed/src/main/kotlin/com/frembed/cloudstream/FrembedUqloadMediaPolicy.kt \
  Frembed/tests/UqloadPolicyTest.kt -include-runtime -d /tmp/frembed-uqload-test.jar
java -jar /tmp/frembed-uqload-test.jar
```

Synthetic inputs exercise routing and MP4 parsing. They are not an Android
integration test. The complete Android build and live Ghostbusters playback
have not been verified. The Kotlin JUnit tests for catalogue/availability are
preserved, with the old Uqload web-only classification test updated; they were
not run here. `FrembedUqload` logs include HTTP status or measured duration
without query values. This fixes a definite source-routing regression but does
not establish that Uqload currently provides a full film over native HTTP.
