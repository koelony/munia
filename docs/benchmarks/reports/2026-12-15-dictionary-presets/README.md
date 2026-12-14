# Preset words during polish

All three dictionaries contain 180 words in total, 156 distinct. Sending all 156 on
every request raised the short English cache-miss median from 8.04 to 9.93 seconds.
Keep Personal and enabled custom terms in order. For the remaining bundled words, include
a spelling only when the input contains it after NFKC and lowercase normalization.
Local recognition still gets the ordered list within its 40-word and 400-character caps.

| Input to polish | Passed samples | Extra catalogue terms | Median ms | Short warm s | Long warm s | Short cold s |
| --- | ---: | ---: | ---: | ---: | ---: | ---: |
| Off | 26/36 | 0 | 378 | 0.30 | 4.51 | 8.04 |
| All spellings | 24/36 | 0 | 402 | 0.32 | 4.56 | 9.93 |
| Enabled, matched spellings | 26/36 | 0 | 366 | 0.28 | 4.04 | 7.58 |

Measured on Apple Silicon with the catalogued Qwen3-4B-Instruct-2507 Q4_K_M file
(SHA-256 `3605803b982cb64aead44f6c1b2ae36e3acdb41d8e46c8a94c6533bc4c67e597`),
llama-server with one slot, 8192 context, seed 314. Used the debug eval_run driver
and the repository scorePolish scorer on English and Cantonese dev cases 001–004,
011 and 012, three samples each. Set MUNIA_EVAL_LANGUAGES to en,zh-Hant-HK.
Leave MUNIA_EVAL_DICTIONARY_PRESETS unset or set it to all or matched.
Count an extra term if a case-insensitive catalogue spelling appears only in the answer.

For the three rightmost columns, ran scripts/benchmark.mjs polish with the same dictionary
block appended to its system prompt at request time. The two benchmark transcripts
match no terms. Each warm median has five timed requests after warm-up. Each cold median
has three requests with different prompt prefixes. Run order was off, all, matched.
The small differences between off and matched on identical prompts illustrate timing noise.
This checks unwanted insertions on a small sample. It cannot establish quality across
all models, confirm speech accuracy or recover a name missing from the transcript.
