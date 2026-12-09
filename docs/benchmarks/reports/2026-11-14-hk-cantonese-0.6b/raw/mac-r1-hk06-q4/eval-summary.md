# Speech evaluation

> The former product name is redacted from transcript examples. Metrics describe the original run.

Model `qwen3-asr-1.7b`, split `all`, 1 sample(s) per case, git `1d8cd58+dirty`, 2026-11-14T02:16:39.197Z.

Overall pass rate: **80%** over 41 cases.

| Language | Cases | Pass rate | Mean error |
|---|---|---|---|
| en | 15 | 80% | 4% |
| yue | 14 | 79% | 6% |
| zh-Hans | 12 | 83% | 3% |

## By tag

| Tag | en | yue | zh-Hans |
|---|---|---|---|
| clean | 100% (6) |  | 100% (6) |
| dialect |  | 90% (10) |  |
| dictionary | 57% (7) | 50% (6) | 50% (4) |
| mixed-language |  | 50% (4) | 60% (5) |
| names | 40% (5) | 25% (4) | 33% (3) |
| numbers | 100% (2) |  | 100% (1) |

## Failed checks (samples)

| Check | en | yue | zh-Hans |
|---|---|---|---|
| error | 1 | 1 |  |
| script |  |  | 11 |
| terms | 4 | 4 | 2 |

## Cases that failed at least once (8)

### `sp-en-009` 0% [names, dictionary]

- input: `audio/synthetic/sp-en-009.wav`
- expected: `Please ask Niamh to update [former name] before the Tauri release on Friday.`
- got: `Please ask Niamh to update [former name] before the Tori release on Friday`
- why: terms: Tauri

### `sp-en-010` 0% [names, dictionary]

- input: `audio/synthetic/sp-en-010.wav`
- expected: `Saoirse moved the vectors from Pinecone to Qdrant last week.`
- got: `Sears removed the vectors from Pinecone to Trend last week`
- why: error: 30% > 15%; terms: Saoirse; terms: Qdrant

### `sp-en-014` 0% [names, dictionary]

- input: `audio/synthetic/sp-en-014.wav`
- expected: `Can you send the Vercel logs to Siobhan and Niamh?`
- got: `Can you send the Vercel logs to Shavon and Niamh`
- why: terms: Siobhan

### `sp-yue-009` 0% [names, mixed-language, dictionary]

- input: `audio/synthetic/sp-yue-009.wav`
- expected: `你幫我同Niamh講，[former name]下個禮拜出新版。`
- got: `你幫我同Niam講[former name]下個禮拜出新版`
- why: terms: Niamh

### `sp-yue-010` 0% [names, dialect, dictionary]

- input: `audio/synthetic/sp-yue-010.wav`
- expected: `我哋聽日喺鰂魚涌同葉梓聰開會。`
- got: `我哋聽日喺鰂魚涌同葉子聰開會`
- why: terms: 葉梓聰

### `sp-yue-011` 0% [names, mixed-language, dictionary]

- input: `audio/synthetic/sp-yue-011.wav`
- expected: `啲log已經send咗去Grafana，你睇下Kubernetes有冇報錯。`
- got: `啲綠已經send咗去brenner，你睇下Qubunite有冇報錯`
- why: error: 39% > 15%; terms: Grafana; terms: Kubernetes

### `sp-zh-009` 0% [names, mixed-language, dictionary]

- input: `audio/synthetic/sp-zh-009.wav`
- expected: `明天让Niamh把[former name]的新版本发出来。`
- got: `明天讓Niam把[former name]的新版本發出來`
- why: script: simplified wanted, got traditional; terms: Niamh

### `sp-zh-010` 0% [names, mixed-language, dictionary]

- input: `audio/synthetic/sp-zh-010.wav`
- expected: `我们把向量数据从Pinecone搬到了Qdrant。`
- got: `我們把向量數據從Pinecone搬到了Drunt`
- why: script: simplified wanted, got traditional; terms: Qdrant

