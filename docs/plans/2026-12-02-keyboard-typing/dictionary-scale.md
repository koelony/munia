# Dictionary scale

Describe the synthetic workload and the performance of imported tables on Android.

[Plan index](index.md)

## Workload

The generator creates 120,000 single-character Jyutping rows, 80,000
two- through six-syllable phrases and 30,000 Cangjie rows. Each reading is
mapped to random assigned CJK code points. A built-in distribution includes
frequent onsets and readings to create collisions. No source dictionary is
used, and the output belongs in a scratch directory.

From `apps/android`, generate the indexes and load them in the test APK.
Use the serial of the dedicated `Munia_Kbd_API36` emulator. The first Gradle
run may need the standard Android test-runner dependencies.

```sh
python3 -B tools/generate_typing_benchmark.py --out /tmp/munia-typing-scale
ANDROID_SERIAL=emulator-5554 ./gradlew :app:connectedDebugAndroidTest \
  -PtypingBenchmarkAssets=/tmp/munia-typing-scale/test-assets
```

`TypingScale` in logcat reports phase timings, post-GC managed heap
deltas and p50/p95 wall time in the engine alone. The lookup sweep warms and
replays 64 traces for each target length and mode, timing every partial
keystroke. It also measures Cangjie and derived Quick. The heap reading
excludes native allocations and peak transient allocation. This synthetic
test measures performance and provides no estimate of candidate quality.

Save the default debug APK before running
`assembleDebug -PtypingBundleAssets=/tmp/munia-typing-scale/bundle`.
Compare the two files to measure the synthetic assets’ APK impact. The
default APK keeps the development seeds. The connected run keeps imported tables in the test APK
so the editor tests exercise the shipped seeds.

## Runtime structure

Jyutping indexes normalized syllables in flat integer buffers and searches
exact and initial-prefix intervals in two sorted views. Character fallback
reuses finite, per-syllable candidates. The associated-phrase index uses a
sorted table and computes only the matching suffixes. Associated suggestions
still use the development word list in the app. The larger synthetic phrase
index measures its scaling separately.

Imported assets load lazily, on a process-wide worker. Typing can use the
seed immediately. An initialized buffer stays on the table that produced
its candidates, and the next fresh buffer can pick up the cached import.
Dictionary status and reverse lookup also avoid parsing large assets on the
main thread. Invalid or unavailable imports fall back to the seed.

## Emulator results

Apple Silicon host with `Munia_Kbd_API36` (Android 16, arm64), generator seed
1205. Importer elapsed time includes TSV reading, merging and binary writing.

| Phase | Measured |
| --- | ---: |
| Jyutping import, 200,000 rows | 1,193 ms |
| Cangjie import, 30,000 rows | 159 ms |
| Binary assets | 5,756,461 bytes uncompressed |
| Debug APK with seed | 18,211,838 bytes |
| Debug APK with synthetic assets | 21,624,819 bytes, +3,412,981 bytes |
| Cold Jyutping asset read + engine build | 278 + 479 ms |
| Seed available / imported engine ready from first request | 7 / 942 ms |
| Cangjie read and build / derived Quick build | 48 / 50 ms |
| Associated index built from 80,000 synthetic phrases | 143 ms |
| Retained managed heap | 24.2 MiB total, including 20.2 MiB for Jyutping |

The first implementation took 3,329 ms for the Jyutping read and build and
exhausted the Android heap while adding the phrase index. The compact
implementation kept all structures in memory in this run. The complete
import still exceeds 300 ms, so it runs on the worker while the seed serves
input.

| Target syllables | Toneless p50/p95, ms | Explicit tones p50/p95, ms | Initials p50/p95, ms |
| ---: | ---: | ---: | ---: |
| 1 | 0.190 / 2.020 | 0.253 / 2.757 | 0.024 / 0.989 |
| 2 | 0.404 / 3.370 | 0.238 / 2.135 | 0.108 / 0.697 |
| 3 | 0.504 / 5.915 | 0.288 / 2.489 | 0.093 / 0.417 |
| 4 | 0.651 / 7.607 | 0.417 / 3.446 | 0.097 / 0.532 |
| 5 | 0.793 / 10.556 | 0.472 / 4.370 | 0.096 / 0.624 |
| 6 | 0.966 / 12.534 | 0.557 / 4.834 | 0.093 / 0.539 |

The highest measured p95 was 1.291 ms for Cangjie and 1.357 ms for Quick.
