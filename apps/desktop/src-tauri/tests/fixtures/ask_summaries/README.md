# Article summary fixtures

JSON answers from a local SearXNG (commit `34c1913`, captured 2026-12-27) for the tests in
`src/web_search/summaries.rs`. Some results, and result fields Munia does not read, are left out;
the rest is as captured.

| File | Search | What it shows |
|---|---|---|
| `hong_kong_en.json` | "Hong Kong", `language=en` | Yahoo's snippet of the same article quotes another part of it. |
| `hong_kong_zh_hant.json` | "香港", `language=zh-TW` | The results link to the same article at `/zh-tw/` and `/zh-cn/`. |
| `eiffel_tower_en.json` | "Eiffel Tower", `language=en` | The article is also a result, but below the five Ask keeps. |
| `world_cup_en.json` | "2026 FIFA World Cup", `language=en` | Only the Wikipedia engine was asked; a summary over 400 characters. |

The texts in `infoboxes`, and the snippets of `wikipedia.org` results, are from Wikipedia under
[CC BY-SA 4.0](https://creativecommons.org/licenses/by-sa/4.0/); each entry links to its article.
