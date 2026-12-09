# Speech evaluation

> The former product name is redacted from transcript examples. Metrics describe the original run.

Model `qwen3-asr-1.7b`, split `all`, 1 sample(s) per case, git `1d8cd58+dirty`, 2026-11-14T02:17:10.329Z.

Overall pass rate: **80%** over 41 cases.

| Language | Cases | Pass rate | Mean error |
|---|---|---|---|
| en | 15 | 87% | 2% |
| yue | 14 | 71% | 7% |
| zh-Hans | 12 | 83% | 3% |

## By tag

| Tag | en | yue | zh-Hans |
|---|---|---|---|
| clean | 100% (6) |  | 100% (6) |
| dialect |  | 90% (10) |  |
| dictionary | 71% (7) | 33% (6) | 50% (4) |
| mixed-language |  | 25% (4) | 60% (5) |
| names | 60% (5) | 25% (4) | 33% (3) |
| numbers | 100% (2) |  | 100% (1) |

## Failed checks (samples)

| Check | en | yue | zh-Hans |
|---|---|---|---|
| error |  | 2 |  |
| script |  |  | 11 |
| terms | 2 | 4 | 2 |

## Cases that failed at least once (8)

### `sp-en-009` 0% [names, dictionary]

- input: `audio/synthetic/sp-en-009.wav`
- expected: `Please ask Niamh to update [former name] before the Tauri release on Friday.`
- got: `Please ask Niamh to update [former name] before the Tori release on Friday`
- why: terms: Tauri

### `sp-en-014` 0% [names, dictionary]

- input: `audio/synthetic/sp-en-014.wav`
- expected: `Can you send the Vercel logs to Siobhan and Niamh?`
- got: `Can you send the Vercel logs to Shavon and Niamh`
- why: terms: Siobhan

### `sp-yue-009` 0% [names, mixed-language, dictionary]

- input: `audio/synthetic/sp-yue-009.wav`
- expected: `你幫我同Niamh講，[former name]下個禮拜出新版。`
- got: `你幫我同 Niamm 講 [former name] 下個禮拜出新版`
- why: terms: Niamh

### `sp-yue-010` 0% [names, dialect, dictionary]

- input: `audio/synthetic/sp-yue-010.wav`
- expected: `我哋聽日喺鰂魚涌同葉梓聰開會。`
- got: `我哋聽日喺鰂魚涌同葉子聰開會`
- why: terms: 葉梓聰

### `sp-yue-011` 0% [names, mixed-language, dictionary]

- input: `audio/synthetic/sp-yue-011.wav`
- expected: `啲log已經send咗去Grafana，你睇下Kubernetes有冇報錯。`
- got: `啲綠已經send咗去provider，你睇下Qubunet有冇報錯`
- why: error: 42% > 15%; terms: Grafana; terms: Kubernetes

### `sp-yue-012` 0% [mixed-language, dictionary]

- input: `audio/synthetic/sp-yue-012.wav`
- expected: `你寫低個名或者type個名落去都得。`
- got: `你寫低個名或者 tag 個名落去都得`
- why: error: 18% > 15%

### `sp-zh-009` 0% [names, mixed-language, dictionary]

- input: `audio/synthetic/sp-zh-009.wav`
- expected: `明天让Niamh把[former name]的新版本发出来。`
- got: `明天讓Niam把[former name]的新版本發出來`
- why: script: simplified wanted, got traditional; terms: Niamh

### `sp-zh-010` 0% [names, mixed-language, dictionary]

- input: `audio/synthetic/sp-zh-010.wav`
- expected: `我们把向量数据从Pinecone搬到了Qdrant。`
- got: `我們把向量數據從Pinecone搬到了Drone`
- why: script: simplified wanted, got traditional; terms: Qdrant

