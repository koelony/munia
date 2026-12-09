---
id: cantonese
language: Cantonese (Hong Kong)
codes: zh-Hant-HK, yue
speech: Qwen3-ASR-1.7B-HK-Cantonese
polish: Huihui Qwen3.5 4B abliterated (uncensored)
tier: official
authors: sennett-lau
preset: cantonese-hong-kong
tested: 2026-09-27
notes: Whisper writes Cantonese as formal written Chinese; the HK fine-tune keeps it as spoken, with English words.
---

# Cantonese (Hong Kong)

For people who dictate in Hong Kong Cantonese, often mixed with English, and want it written the
way Hongkongers type messages: 我哋聽日開會，你記得send個email俾佢. Use Qwen3-ASR-1.7B-HK-Cantonese for speech
recognition, an uncensored Qwen3.5 4B for polish, and the Cantonese (Hong Kong) language
preset.

## Recommended setup

| Step | Model | Why |
|---|---|---|
| Speech recognition | [Qwen3-ASR-1.7B-HK-Cantonese](https://huggingface.co/koelony/Qwen3-ASR-1.7B-Cantonese-HK-GGUF) (Apache-2.0), Koelony's fine-tune of [Qwen3-ASR-1.7B](../speech/openai-compatible.md#qwen3-asr) | Writes what you said in Cantonese (我哋, 聽日, 咗, 緊, 咯), in Hong Kong characters, and keeps the English words you mix in. |
| AI polish | [Huihui-Qwen3.5-4B-abliterated](https://huggingface.co/huihui-ai/Huihui-Qwen3.5-4B-abliterated) (tested) | Given a Cantonese transcript, it only has to clean up: fillers, self-corrections, punctuation. Use an uncensored model: stock instruct models soften or drop Cantonese slang and swear words, so the text stops sounding native. |
| Language preset | [Cantonese (Hong Kong)](../../../presets/languages/cantonese-hong-kong/preset.md) | Tells polish how Hongkongers write, and lets Munia recognise that you spoke Cantonese. |

## Why

Speech recognition decides which words reach polish, and whisper, Munia's Built-in model,
rewrites Cantonese into formal written Chinese. For the sentence

> 我一直都keep住試緊廣東話，但出嚟嘅效果好似唔係咁好咯

whisper large-v3-turbo wrote "我一直都記住試廣東話，但出來的效果好像不是這樣". The Cantonese words,
the English word "keep" and part of the meaning ("唔係咁好", not so good) were gone before polish
saw the text, and no polish model or prompt can bring them back. Qwen3-ASR wrote the sentence as it
was said.

## Set it up

1. **Easiest: Built-in.** Munia runs Qwen3-ASR-1.7B-HK-Cantonese itself. Add Cantonese (Hong
   Kong) under **Your languages** (onboarding, or **Settings → General**); the Built-in card then
   has **Qwen3-ASR-1.7B-HK-Cantonese** chosen, or **Qwen3-ASR-0.6B-HK-Cantonese** (709 MB,
   about twice as fast) on a Mac with less than 16 GB of memory.
   Press **Set up** (or **Download**, 1.8 GB) and go on to step 3. Its suggested AI model is
   the stock Qwen 3.5 4B; for slang and swear words use the uncensored one of step 5.

   **Or run it yourself** on your Mac or on a computer with an NVIDIA GPU, with llama.cpp's
   `llama-server` (on Windows, the CUDA build from llama.cpp's releases; see
   [Qwen3-ASR](../speech/openai-compatible.md#qwen3-asr) for vLLM and other options):

   ```sh
   llama-server -hf koelony/Qwen3-ASR-1.7B-Cantonese-HK-GGUF:Q6_K --host 127.0.0.1 --port 8180 -c 4096 -np 1
   ```

   The first start downloads the model and its audio encoder (about 1.8 GB). To serve other
   computers, use `--host 0.0.0.0` and allow the port through that computer's firewall for your
   network only.

2. **Add your server in Munia** (skip this with Built-in): **Settings → Speech → Your server
   or API key**, address
   `http://127.0.0.1:8180/v1` (or that computer's address), model `qwen3-asr`, no API key, and
   leave **Spoken language** on **Auto-detect**. Press **Test**, then **Save**.

3. **The Cantonese preset:** add Cantonese (Hong Kong) to **Settings → General → Your
   languages** if it is not in your list. It gets the official **Cantonese (Hong Kong)** preset
   at once, built into Munia, and its row says so. With it Munia tells Cantonese from
   Mandarin, and applies the Cantonese notes and the Hong Kong characters (next step). This works
   with the built-in models and with your own servers alike, and the same preset is used when you
   translate into Cantonese. If the row shows another preset or your own text, press **Edit**,
   then **Change** to pick **Cantonese (Hong Kong)**.

4. **Characters:** Qwen3-ASR-1.7B-HK-Cantonese writes Hong Kong Traditional characters itself.
   With the stock Qwen3-ASR, which writes Simplified, Munia converts a dictation recognised as
   Cantonese (Hong Kong) to Hong Kong Traditional characters, with Cantonese 係 and 覆 where a
   plain conversion would write 系 or 復. Nothing to set.

5. **AI polish:** [Huihui-Qwen3.5-4B-abliterated](https://huggingface.co/huihui-ai/Huihui-Qwen3.5-4B-abliterated), an
   ["uncensored" variant](../models/ai-polish.md#uncensored-or-abliterated-models) of Qwen3.5 4B.
   Stock Qwen models refuse to repeat some Cantonese insults; this one keeps them. Huihui publishes
   the original weights; for llama.cpp use a GGUF such as
   [mradermacher's](https://huggingface.co/mradermacher/Huihui-Qwen3.5-4B-abliterated-GGUF)
   (Q4_K_M, about 3 GB of memory) with the [llama.cpp server](../ai-polish/openai-compatible.md#llamacpp-server):

   ```sh
   llama-server -m Huihui-Qwen3.5-4B-abliterated.Q4_K_M.gguf --host 127.0.0.1 --port 8181 \
     --jinja --reasoning off
   ```

   Qwen3.5 thinks by default, so keep `--reasoning off`. Ollama's own Qwen3.5 files do not load in
   llama.cpp, hence the separate GGUF. Avoid stock instruct models such as Qwen3 4B
   Instruct: they censor many everyday Cantonese words.

## Results

Measured with 11 Cantonese clips and 1 English clip made with the macOS Cantonese voice (Sinji):
ten everyday sentences with fillers, a self-correction, English words and a swear word, plus the
13-second sentence above. The error rate is the character error rate against the known text,
punctuation and spaces ignored, on the text as Munia writes it; times are medians of 3 runs
after a warm-up. Speed on other hardware: [Benchmarks](../benchmarks/README.md).

| Speech model | Error rate | Cantonese words kept | English words kept |
|---|---|---|---|
| whisper large-v3-turbo | 43.8% | 2 of 50 | 7 of 18 |
| Qwen3-ASR-1.7B, in Hong Kong characters | 2.4% | 49 of 50 | 18 of 18 |

| Hardware | Server | Short clip | 13-second clip |
|---|---|---|---|
| NVIDIA RTX 3080 Ti | llama.cpp `llama-server` (CUDA), Q8_0 | 0.10 s | 0.27 s |
| NVIDIA RTX 3080 Ti | vLLM | 0.14 s | 0.37 s |
| Apple M1 Pro | llama.cpp `llama-server`, Q8_0 | 0.45 s | 1.7 s |

With the Qwen3-ASR transcript, polish with the Cantonese preset kept the text 96% the same as what
was said, with no formal written Chinese left; with whisper's transcript, 62%.

The tables above were measured with the stock Qwen3-ASR-1.7B. Qwen3-ASR-1.7B-HK-Cantonese, which
replaced it in Munia 1.2.2, passed as many of Munia's 41 speech clips (34) with more
Cantonese clips right; it takes about 25% longer on a Mac
([report](../../benchmarks/reports/2026-11-10-hk-cantonese-asr/README.md)).
Qwen3-ASR-0.6B-HK-Cantonese, added for Macs with less memory, passed as many clips as the 1.7B
with one Cantonese clip fewer, in about half the time
([report](../../benchmarks/reports/2026-11-14-hk-cantonese-0.6b/README.md)).

## Known issues

- A self-correction said without a pause ("下個禮拜三唔係禮拜四") is sometimes resolved to the
  wrong day.
- The clips are synthetic. Real speech, with its speed and accents, will score lower for every
  model; tell us how it does with yours.
- Qwen3-ASR-1.7B needs about 3.4 GB of VRAM with llama.cpp (Q8_0), about 7 GB with vLLM. On a
  smaller GPU, use Qwen3-ASR-0.6B-HK-Cantonese
  (`koelony/Qwen3-ASR-0.6B-Cantonese-HK-GGUF:Q6_K`).
- Qwen3-ASR-1.7B-HK-Cantonese was trained on Cantonese and Cantonese–English speech. It sometimes
  writes Mandarin speech in Cantonese words (請喺呢度簽名 for 请在这里签名), and it usually leaves
  out the final 。, which polish adds back.
