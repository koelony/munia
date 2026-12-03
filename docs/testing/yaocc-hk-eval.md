# Hong Kong script conversion evaluation

Run `python3 scripts/yaocc-hk/evaluate.py` from a checkout with Python 3.11+, Cargo, network access and baseline commits `77943c7a` (old) and `a6a9e484` (yaocc-only). The runner builds the actual source from that commit and the current working tree against Munia’s locked dependency versions. Corpus downloads and the driver build are temporary. The report includes no corpus transcripts.

## Curated results

Original synthetic cases under Munia’s MIT licence. These are targeted checks, not a representative accuracy sample. Improved means only new matches the expected text, regressed means only old matches, both-wrong means neither matches (even if outputs agree), and same means both match. The main comparison uses the hybrid. The full table also gives the yaocc-only output.

| Category | Cases | Improved | Regressed | Both-wrong | Same |
|---|---:|---:|---:|---:|---:|
| ambiguity | 163 | 26 | 0 | 4 | 133 |
| variants | 30 | 5 | 0 | 0 | 25 |
| colloquial | 25 | 3 | 0 | 0 | 22 |
| places | 28 | 1 | 0 | 0 | 27 |
| reply | 31 | 16 | 0 | 0 | 15 |
| mixed | 23 | 3 | 0 | 1 | 19 |
| boundary | 20 | 2 | 0 | 0 | 18 |
| taiwan | 8 | 0 | 0 | 0 | 8 |
| simplified | 8 | 0 | 0 | 0 | 8 |
| All | 336 | 56 | 0 | 5 | 275 |

## House style

| Context | Output for converted Simplified input |
|---|---|
| HK glyphs | 裏、衞、為、啟、峰、搵、麵、弦 |
| Rail and other lines | 線 generally, 綫 in MTR line names |
| Verbs | 着衫、瞓着、着緊、儘量、儘管、摺衫、摺凳 |
| Compounds | 酒罈、竹籤、台北、月台、覆診、噁心、復甦、重複、標誌 |

Existing Traditional spellings are preserved when the detector identifies them; mixed text can convert isolated Simplified characters. Shared bare characters have no reliable input-script label. The existing Cantonese reply and copula corrections still apply. If any converter changes the code-point length the full OpenCC output wins.

## Regressions

None.

## Remaining curated mismatches

- ambiguity-067 · OpenCC leaves 自制 unchanged. 製 is expected for homemade food; 自制 can also mean self-control.
- ambiguity-106 · OpenCC retains 卷 and 席. The fixture expects the action 捲 and a woven mat 蓆.
- ambiguity-126 · OpenCC uses 凶惡. The fixture’s expected spelling is 兇惡.
- ambiguity-143 · The neural choice for 荡 yields 盪 in this verb. The fixture expects 蕩.
- mixed-long · The repeated 20,480-code-point input completes. After the first question yaocc chooses 衝 instead of 沖.

## Held-out round-trip results

Gold → ferrous OpenCC T2s → each complete HK pipeline. Each source is scored separately. We keep distinct stripped entries containing at least one Han character and preserve the source orthography. HKCanCor units are speaker turns (sent_tag), joining token surfaces without spaces and excluding speaker metadata. Character accuracy is 1 − Unicode code-point Levenshtein edits / gold code points. Punctuation counts. Sentence exact-match requires every code point to match. Rankings show gold → output, including insertions or deletions.

| Source | Pipeline | Exact / units | Exact % | Edits / characters | Character accuracy | Most frequent differences |
|---|---|---:|---:|---:|---:|---|
| Common Voice yue sentence collector | old | 4,427 / 4,722 | 93.75% | 309 / 48,878 | 99.368% | 晒→曬 (51), 群→羣 (39), 隻→只 (22), 說→説 (20), 搵→揾 (15), 爲→為 (14), 戶→户 (13), 沖→衝 (7), 啟→啓 (7), 准→準 (6) |
| Common Voice yue sentence collector | yaocc-only | 4,561 / 4,722 | 96.59% | 171 / 48,878 | 99.650% | 揾→搵 (64), 爲→為 (14), 坐→座 (10), 糊→餬 (6), 裏→裡 (5), 衆→眾 (5), 係→系 (5), 曬→晒 (4), 儘→盡 (4), 吓→嚇 (3) |
| Common Voice yue sentence collector | hybrid | 4,561 / 4,722 | 96.59% | 169 / 48,878 | 99.654% | 揾→搵 (64), 爲→為 (14), 係→系 (10), 衆→眾 (5), 曬→晒 (4), 吓→嚇 (3), 裡→裏 (3), 台→臺 (3), 衛→衞 (3), 啓→啟 (3) |
| HKCanCor | old | 4,081 / 4,538 | 89.93% | 541 / 102,033 | 99.470% | 晒→曬 (135), 嘩→譁 (123), 吓→嚇 (60), 隻→只 (59), 鐘→鍾 (14), 溫→温 (14), 咸→鹹 (8), 証→證 (8), 回→迴 (7), 稅→税 (6) |
| HKCanCor | yaocc-only | 4,281 / 4,538 | 94.34% | 309 / 102,033 | 99.697% | 揾→搵 (121), 吓→嚇 (60), 裏→裡 (47), 坐→座 (28), 嘩→譁 (10), 鐘→鍾 (5), 喂→餵 (5), 艷→豔 (4), 証→證 (3), 曬→晒 (3) |
| HKCanCor | hybrid | 4,332 / 4,538 | 95.46% | 244 / 102,033 | 99.761% | 揾→搵 (121), 吓→嚇 (54), 嘩→譁 (10), 鐘→鍾 (5), 喂→餵 (5), 艷→豔 (4), 衛→衞 (3), 盡→儘 (3), 証→證 (3), 曬→晒 (3) |

[Common Voice sentence text, pinned export](https://raw.githubusercontent.com/common-voice/common-voice/2876b61c530a15ed99d327bb4de38d6e55171033/server/data/yue/sentence-collector.txt) · [CC0 contribution policy](https://common-voice.github.io/common-voice-docs/en/contribute/guidelines/sentences/). Upstream used Common Voice 21 yue for training and evaluation. Overlap is possible; this is a sentence collection, not a held-out speech split.

[HKCanCor data, pinned archive](https://raw.githubusercontent.com/fcbond/hkcancor/39aeadf920e0b5ca93d0ad7792c59e740e7bdd65/data/hkcancor-utf8.zip) · [Luke and Wong, corpus and attribution](https://github.com/fcbond/hkcancor/tree/39aeadf920e0b5ca93d0ad7792c59e740e7bdd65) · [CC BY 4.0](https://creativecommons.org/licenses/by/4.0/). Upstream names Common Voice and raptor_yue as evaluation sources. HKCanCor provides a separate conversational source; independence from all model training text is unverified.

## Source-character selection

Shuffle sorted distinct gold strings with seed 20261203. Assign shared entries to the same half in both corpora, then split each corpus’s remaining entries to obtain floor(N/2) tune rows. The other half supplies the metrics above. Count aligned positions where only one raw converter equals gold. Positive pooled net wins qualify a character. Ties stay with OpenCC. Per-source counts are yaocc wins / OpenCC wins.

| Character | Common Voice tune | HKCanCor tune |
|---|---:|---:|
| 个 | 1 / 0 | 2 / 0 |
| 仆 | 0 / 0 | 1 / 0 |
| 余 | 0 / 0 | 1 / 0 |
| 借 | 0 / 0 | 1 / 0 |
| 克 | 0 / 0 | 1 / 0 |
| 冲 | 6 / 0 | 8 / 0 |
| 准 | 2 / 1 | 2 / 0 |
| 几 | 0 / 0 | 1 / 0 |
| 出 | 2 / 0 | 1 / 0 |
| 卫 | 2 / 0 | 1 / 0 |
| 厘 | 1 / 0 | 0 / 0 |
| 发 | 0 / 0 | 1 / 0 |
| 只 | 26 / 1 | 78 / 0 |
| 台 | 0 / 2 | 6 / 1 |
| 叹 | 1 / 0 | 0 / 0 |
| 吃 | 1 / 0 | 0 / 0 |
| 合 | 1 / 0 | 3 / 0 |
| 启 | 5 / 0 | 1 / 0 |
| 周 | 0 / 1 | 2 / 0 |
| 咸 | 0 / 0 | 3 / 0 |
| 哄 | 0 / 0 | 1 / 0 |
| 哗 | 7 / 0 | 112 / 0 |
| 喂 | 0 / 0 | 8 / 2 |
| 回 | 2 / 0 | 5 / 0 |
| 娴 | 0 / 0 | 1 / 0 |
| 尽 | 3 / 1 | 5 / 0 |
| 局 | 0 / 0 | 1 / 0 |
| 岩 | 1 / 0 | 0 / 0 |
| 峰 | 2 / 0 | 3 / 0 |
| 巨 | 0 / 0 | 1 / 0 |
| 布 | 1 / 0 | 0 / 0 |
| 干 | 0 / 0 | 1 / 0 |
| 床 | 3 / 1 | 1 / 0 |
| 恒 | 0 / 1 | 3 / 0 |
| 悦 | 0 / 0 | 2 / 0 |
| 户 | 18 / 1 | 5 / 0 |
| 扎 | 0 / 0 | 1 / 0 |
| 折 | 0 / 0 | 8 / 0 |
| 挨 | 1 / 0 | 2 / 0 |
| 斗 | 0 / 0 | 2 / 0 |
| 晒 | 58 / 5 | 111 / 0 |
| 杯 | 0 / 0 | 1 / 0 |
| 松 | 0 / 0 | 2 / 0 |
| 注 | 2 / 0 | 0 / 0 |
| 温 | 1 / 1 | 12 / 0 |
| 游 | 1 / 0 | 3 / 0 |
| 税 | 1 / 0 | 7 / 0 |
| 签 | 0 / 0 | 2 / 0 |
| 系 | 1208 / 1 | 4373 / 0 |
| 群 | 60 / 2 | 2 / 1 |
| 脱 | 2 / 0 | 2 / 0 |
| 致 | 1 / 0 | 0 / 0 |
| 范 | 1 / 0 | 0 / 0 |
| 荡 | 0 / 0 | 1 / 0 |
| 蒙 | 1 / 0 | 0 / 0 |
| 表 | 2 / 0 | 1 / 0 |
| 证 | 0 / 0 | 2 / 0 |
| 说 | 15 / 2 | 9 / 0 |
| 谷 | 3 / 0 | 0 / 0 |
| 赞 | 1 / 0 | 0 / 0 |
| 郁 | 0 / 1 | 9 / 0 |
| 酸 | 1 / 0 | 0 / 0 |
| 钟 | 4 / 0 | 24 / 0 |
| 链 | 1 / 0 | 2 / 0 |
| 阅 | 6 / 0 | 0 / 0 |
| 面 | 3 / 1 | 0 / 1 |

涌 has no deciding tune positions. 复 favours OpenCC (0 yaocc wins, 2 OpenCC wins), as does 坐 (0, 42). Place-name, reply and house-style rules handle their specific contexts. A small net win can reflect a single example; the independent check is the corpus-level held-out score.

## Full curated comparison

| Case | Input | Old | Yaocc-only | Hybrid | Expected | Verdict |
|---|---|---|---|---|---|---|
| ambiguity-001 | "我系新手" | "我係新手" | "我係新手" | "我係新手" | "我係新手" | same |
| ambiguity-002 | "系咪真㗎" | "係咪真㗎" | "係咪真㗎" | "係咪真㗎" | "係咪真㗎" | same |
| ambiguity-003 | "系唔系呢度" | "係唔係呢度" | "係唔係呢度" | "係唔係呢度" | "係唔係呢度" | same |
| ambiguity-004 | "呢个系统好慢" | "呢個系統好慢" | "呢個系統好慢" | "呢個系統好慢" | "呢個系統好慢" | same |
| ambiguity-005 | "联络维系得好" | "聯絡維繫得好" | "聯絡維係得好" | "聯絡維繫得好" | "聯絡維繫得好" | same |
| ambiguity-006 | "关系好好" | "關係好好" | "關係好好" | "關係好好" | "關係好好" | same |
| ambiguity-007 | "系列出新版" | "系列出新版" | "系列出新版" | "系列出新版" | "系列出新版" | same |
| ambiguity-008 | "经常联系佢" | "經常聯繫佢" | "經常聯係佢" | "經常聯繫佢" | "經常聯繫佢" | same |
| ambiguity-009 | "干唔干净" | "幹唔乾淨" | "乾唔乾淨" | "乾唔乾淨" | "乾唔乾淨" | improved |
| ambiguity-010 | "呢件衫干咗" | "呢件衫幹咗" | "呢件衫乾咗" | "呢件衫乾咗" | "呢件衫乾咗" | improved |
| ambiguity-011 | "抹干先收埋" | "抹乾先收埋" | "抹乾先收埋" | "抹乾先收埋" | "抹乾先收埋" | same |
| ambiguity-012 | "佢好有干劲" | "佢好有幹勁" | "佢好有幹勁" | "佢好有幹勁" | "佢好有幹勁" | same |
| ambiguity-013 | "拣干部𠮶日" | "揀幹部嗰日" | "揀幹部嗰日" | "揀幹部嗰日" | "揀幹部嗰日" | same |
| ambiguity-014 | "树干好粗" | "樹幹好粗" | "樹幹好粗" | "樹幹好粗" | "樹幹好粗" | same |
| ambiguity-015 | "发票喺度" | "發票喺度" | "發票喺度" | "發票喺度" | "發票喺度" | same |
| ambiguity-016 | "发生咩事" | "發生咩事" | "發生咩事" | "發生咩事" | "發生咩事" | same |
| ambiguity-017 | "发咗封信" | "發咗封信" | "發咗封信" | "發咗封信" | "發咗封信" | same |
| ambiguity-018 | "剪短头发啦" | "剪短頭髮啦" | "剪短頭髮啦" | "剪短頭髮啦" | "剪短頭髮啦" | same |
| ambiguity-019 | "染发剂用晒" | "染髮劑用曬" | "染髮劑用曬" | "染髮劑用晒" | "染髮劑用晒" | improved |
| ambiguity-020 | "一条头发都冇" | "一條頭髮都冇" | "一條頭髮都冇" | "一條頭髮都冇" | "一條頭髮都冇" | same |
| ambiguity-021 | "食面先啦" | "食麪先啦" | "食麵先啦" | "食麵先啦" | "食麵先啦" | improved |
| ambiguity-022 | "汤面好辣" | "湯麪好辣" | "湯麵好辣" | "湯麵好辣" | "湯麵好辣" | improved |
| ambiguity-023 | "面色好差" | "面色好差" | "面色好差" | "面色好差" | "面色好差" | same |
| ambiguity-024 | "洗面先瞓" | "洗面先瞓" | "洗面先瞓" | "洗面先瞓" | "洗面先瞓" | same |
| ambiguity-025 | "面粉唔够" | "麪粉唔夠" | "麵粉唔夠" | "麵粉唔夠" | "麵粉唔夠" | improved |
| ambiguity-026 | "佢当面同我讲" | "佢當面同我講" | "佢當面同我講" | "佢當面同我講" | "佢當面同我講" | same |
| ambiguity-027 | "牛仔裤好松" | "牛仔褲好松" | "牛仔褲好鬆" | "牛仔褲好鬆" | "牛仔褲好鬆" | improved |
| ambiguity-028 | "放松啲啦" | "放鬆啲啦" | "放鬆啲啦" | "放鬆啲啦" | "放鬆啲啦" | same |
| ambiguity-029 | "松鼠走咗" | "松鼠走咗" | "松鼠走咗" | "松鼠走咗" | "松鼠走咗" | same |
| ambiguity-030 | "松树生得高" | "松樹生得高" | "松樹生得高" | "松樹生得高" | "松樹生得高" | same |
| ambiguity-031 | "松手啦" | "鬆手啦" | "鬆手啦" | "鬆手啦" | "鬆手啦" | same |
| ambiguity-032 | "松一口气" | "鬆一口氣" | "鬆一口氣" | "鬆一口氣" | "鬆一口氣" | same |
| ambiguity-033 | "冲唔冲凉" | "衝唔沖涼" | "沖唔沖涼" | "沖唔沖涼" | "沖唔沖涼" | improved |
| ambiguity-034 | "冲杯茶先" | "衝杯茶先" | "沖杯茶先" | "沖杯茶先" | "沖杯茶先" | improved |
| ambiguity-035 | "咪冲出马路" | "咪衝出馬路" | "咪衝出馬路" | "咪衝出馬路" | "咪衝出馬路" | same |
| ambiguity-036 | "有冲突就停" | "有衝突就停" | "有衝突就停" | "有衝突就停" | "有衝突就停" | same |
| ambiguity-037 | "冲水制坏咗" | "沖水制壞咗" | "沖水制壞咗" | "沖水制壞咗" | "沖水制壞咗" | same |
| ambiguity-038 | "佢好冲动" | "佢好衝動" | "佢好衝動" | "佢好衝動" | "佢好衝動" | same |
| ambiguity-039 | "好钟意呀" | "好鍾意呀" | "好鍾意呀" | "好鍾意呀" | "好鍾意呀" | same |
| ambiguity-040 | "我最钟意食粥" | "我最鍾意食粥" | "我最鍾意食粥" | "我最鍾意食粥" | "我最鍾意食粥" | same |
| ambiguity-041 | "两个钟先到" | "兩個鍾先到" | "兩個鐘先到" | "兩個鐘先到" | "兩個鐘先到" | improved |
| ambiguity-042 | "闹钟冇响" | "鬧鐘冇響" | "鬧鐘冇響" | "鬧鐘冇響" | "鬧鐘冇響" | same |
| ambiguity-043 | "睇吓个时钟" | "睇嚇個時鐘" | "睇嚇個時鐘" | "睇吓個時鐘" | "睇吓個時鐘" | improved |
| ambiguity-044 | "钟声好大" | "鐘聲好大" | "鐘聲好大" | "鐘聲好大" | "鐘聲好大" | same |
| ambiguity-045 | "台风就到" | "颱風就到" | "颱風就到" | "颱風就到" | "颱風就到" | same |
| ambiguity-046 | "有风先收台布" | "有風先收枱布" | "有風先收檯布" | "有風先收檯布" | "有風先收檯布" | improved |
| ambiguity-047 | "去台北玩" | "去台北玩" | "去臺北玩" | "去台北玩" | "去台北玩" | same |
| ambiguity-048 | "搭台唱戏" | "搭台唱戲" | "搭臺唱戲" | "搭臺唱戲" | "搭臺唱戲" | improved |
| ambiguity-049 | "台面好多嘢" | "枱面好多嘢" | "檯面好多嘢" | "檯面好多嘢" | "檯面好多嘢" | improved |
| ambiguity-050 | "台底有粒波" | "台底有粒波" | "台底有粒波" | "檯底有粒波" | "檯底有粒波" | improved |
| ambiguity-051 | "上月台等车" | "上月台等車" | "上月台等車" | "上月台等車" | "上月台等車" | same |
| ambiguity-052 | "袋里有糖" | "袋裏有糖" | "袋裡有糖" | "袋裏有糖" | "袋裏有糖" | same |
| ambiguity-053 | "屋里好焗" | "屋裏好焗" | "屋裡好焗" | "屋裏好焗" | "屋裏好焗" | same |
| ambiguity-054 | "行三公里" | "行三公里" | "行三公里" | "行三公里" | "行三公里" | same |
| ambiguity-055 | "邻里好热心" | "鄰里好熱心" | "鄰里好熱心" | "鄰里好熱心" | "鄰里好熱心" | same |
| ambiguity-056 | "一只雀飞过" | "一隻雀飛過" | "一隻雀飛過" | "一隻雀飛過" | "一隻雀飛過" | same |
| ambiguity-057 | "只系问吓" | "只係問嚇" | "只係問嚇" | "只係問吓" | "只係問吓" | improved |
| ambiguity-058 | "买两只蛋" | "買兩隻蛋" | "買兩隻蛋" | "買兩隻蛋" | "買兩隻蛋" | same |
| ambiguity-059 | "只限今日" | "只限今日" | "只限今日" | "只限今日" | "只限今日" | same |
| ambiguity-060 | "右手𠮶只手套唔见咗" | "右手嗰隻手套唔見咗" | "右手嗰隻手套唔見咗" | "右手嗰隻手套唔見咗" | "右手嗰隻手套唔見咗" | same |
| ambiguity-061 | "后日放假" | "後日放假" | "後日放假" | "後日放假" | "後日放假" | same |
| ambiguity-062 | "皇后出场" | "皇后出場" | "皇后出場" | "皇后出場" | "皇后出場" | same |
| ambiguity-063 | "后门锁咗" | "後門鎖咗" | "後門鎖咗" | "後門鎖咗" | "後門鎖咗" | same |
| ambiguity-064 | "太后返宫" | "太后返宮" | "太后返宮" | "太后返宮" | "太后返宮" | same |
| ambiguity-065 | "制造过程好慢" | "製造過程好慢" | "製造過程好慢" | "製造過程好慢" | "製造過程好慢" | same |
| ambiguity-066 | "制度要改" | "制度要改" | "制度要改" | "制度要改" | "制度要改" | same |
| ambiguity-067 | "自制曲奇好香" | "自制曲奇好香" | "自製曲奇好香" | "自制曲奇好香" | "自製曲奇好香" | both-wrong |
| ambiguity-068 | "管制时间过咗" | "管制時間過咗" | "管制時間過咗" | "管制時間過咗" | "管制時間過咗" | same |
| ambiguity-069 | "制作费几多" | "製作費幾多" | "製作費幾多" | "製作費幾多" | "製作費幾多" | same |
| ambiguity-070 | "唔准入去" | "唔准入去" | "唔准入去" | "唔准入去" | "唔准入去" | same |
| ambiguity-071 | "准时到啦" | "準時到啦" | "準時到啦" | "準時到啦" | "準時到啦" | same |
| ambiguity-072 | "对准个窿" | "對準個窿" | "對準個窿" | "對準個窿" | "對準個窿" | same |
| ambiguity-073 | "批准咗未" | "批准咗未" | "批准咗未" | "批准咗未" | "批准咗未" | same |
| ambiguity-074 | "唔多准确" | "唔多準確" | "唔多準確" | "唔多準確" | "唔多準確" | same |
| ambiguity-075 | "天上好多云" | "天上好多雲" | "天上好多雲" | "天上好多雲" | "天上好多雲" | same |
| ambiguity-076 | "白云遮住个山" | "白雲遮住個山" | "白雲遮住個山" | "白雲遮住個山" | "白雲遮住個山" | same |
| ambiguity-077 | "古人有云" | "古人有云" | "古人有雲" | "古人有云" | "古人有云" | same |
| ambiguity-078 | "云端冇位" | "雲端冇位" | "雲端冇位" | "雲端冇位" | "雲端冇位" | same |
| ambiguity-079 | "唔好斗气" | "唔好鬥氣" | "唔好鬥氣" | "唔好鬥氣" | "唔好鬥氣" | same |
| ambiguity-080 | "一齐奋斗" | "一齊奮鬥" | "一齊奮鬥" | "一齊奮鬥" | "一齊奮鬥" | same |
| ambiguity-081 | "漏斗喺边" | "漏斗喺邊" | "漏斗喺邊" | "漏斗喺邊" | "漏斗喺邊" | same |
| ambiguity-082 | "斗快执好" | "鬥快執好" | "鬥快執好" | "鬥快執好" | "鬥快執好" | same |
| ambiguity-083 | "北斗七星好光" | "北斗七星好光" | "北斗七星好光" | "北斗七星好光" | "北斗七星好光" | same |
| ambiguity-084 | "睇吓日历" | "睇嚇日曆" | "睇嚇日曆" | "睇吓日曆" | "睇吓日曆" | improved |
| ambiguity-085 | "历史堂好正" | "歷史堂好正" | "歷史堂好正" | "歷史堂好正" | "歷史堂好正" | same |
| ambiguity-086 | "农历新年见" | "農曆新年見" | "農曆新年見" | "農曆新年見" | "農曆新年見" | same |
| ambiguity-087 | "经历咁多嘢" | "經歷咁多嘢" | "經歷咁多嘢" | "經歷咁多嘢" | "經歷咁多嘢" | same |
| ambiguity-088 | "写低履历" | "寫低履歷" | "寫低履歷" | "寫低履歷" | "寫低履歷" | same |
| ambiguity-089 | "尽力就得" | "盡力就得" | "盡力就得" | "盡力就得" | "盡力就得" | same |
| ambiguity-090 | "用尽啲水" | "用盡啲水" | "用盡啲水" | "用盡啲水" | "用盡啲水" | same |
| ambiguity-091 | "尽管试啦" | "儘管試啦" | "儘管試啦" | "儘管試啦" | "儘管試啦" | same |
| ambiguity-092 | "尽量早啲" | "儘量早啲" | "盡量早啲" | "儘量早啲" | "儘量早啲" | same |
| ambiguity-093 | "尽头有盏灯" | "盡頭有盞燈" | "盡頭有盞燈" | "盡頭有盞燈" | "盡頭有盞燈" | same |
| ambiguity-094 | "仲有余额" | "仲有餘額" | "仲有餘額" | "仲有餘額" | "仲有餘額" | same |
| ambiguity-095 | "剩余时间唔多" | "剩餘時間唔多" | "剩餘時間唔多" | "剩餘時間唔多" | "剩餘時間唔多" | same |
| ambiguity-096 | "课余去打波" | "課餘去打波" | "課餘去打波" | "課餘去打波" | "課餘去打波" | same |
| ambiguity-097 | "余下𠮶半留住" | "餘下嗰半留住" | "餘下嗰半留住" | "餘下嗰半留住" | "餘下嗰半留住" | same |
| ambiguity-098 | "宿舍冇冷气" | "宿舍冇冷氣" | "宿舍冇冷氣" | "宿舍冇冷氣" | "宿舍冇冷氣" | same |
| ambiguity-099 | "唔舍得掉" | "唔捨得掉" | "唔捨得掉" | "唔捨得掉" | "唔捨得掉" | same |
| ambiguity-100 | "舍弃旧习惯" | "捨棄舊習慣" | "捨棄舊習慣" | "捨棄舊習慣" | "捨棄舊習慣" | same |
| ambiguity-101 | "校舍翻新咗" | "校舍翻新咗" | "校舍翻新咗" | "校舍翻新咗" | "校舍翻新咗" | same |
| ambiguity-102 | "卷起幅画" | "捲起幅畫" | "捲起幅畫" | "捲起幅畫" | "捲起幅畫" | same |
| ambiguity-103 | "试卷交咗未" | "試卷交咗未" | "試卷交咗未" | "試卷交咗未" | "試卷交咗未" | same |
| ambiguity-104 | "呢卷菲林用晒" | "呢卷菲林用曬" | "呢卷菲林用晒" | "呢卷菲林用晒" | "呢卷菲林用晒" | improved |
| ambiguity-105 | "龙卷风好大" | "龍捲風好大" | "龍捲風好大" | "龍捲風好大" | "龍捲風好大" | same |
| ambiguity-106 | "卷埋张席" | "卷埋張席" | "捲埋張蓆" | "卷埋張席" | "捲埋張蓆" | both-wrong |
| ambiguity-107 | "折衫先啦" | "折衫先啦" | "摺衫先啦" | "摺衫先啦" | "摺衫先啦" | improved |
| ambiguity-108 | "拎张折凳" | "拎張折凳" | "拎張折凳" | "拎張摺凳" | "拎張摺凳" | improved |
| ambiguity-109 | "有冇打折" | "有冇打折" | "有冇打折" | "有冇打折" | "有冇打折" | same |
| ambiguity-110 | "骨折要休息" | "骨折要休息" | "骨折要休息" | "骨折要休息" | "骨折要休息" | same |
| ambiguity-111 | "做晒功课" | "做曬功課" | "做晒功課" | "做晒功課" | "做晒功課" | improved |
| ambiguity-112 | "食晒啲𩠌" | "食曬啲餸" | "食晒啲餸" | "食晒啲餸" | "食晒啲餸" | improved |
| ambiguity-113 | "晒衫要夹实" | "曬衫要夾實" | "曬衫要夾實" | "曬衫要夾實" | "曬衫要夾實" | same |
| ambiguity-114 | "晒太阳好热" | "曬太陽好熱" | "曬太陽好熱" | "曬太陽好熱" | "曬太陽好熱" | same |
| ambiguity-115 | "唔该晒你" | "唔該曬你" | "唔該晒你" | "唔該晒你" | "唔該晒你" | improved |
| ambiguity-116 | "人潮涌入闸口" | "人潮湧入閘口" | "人潮湧入閘口" | "人潮湧入閘口" | "人潮湧入閘口" | same |
| ambiguity-117 | "泉水涌出嚟" | "泉水湧出嚟" | "泉水湧出嚟" | "泉水湧出嚟" | "泉水湧出嚟" | same |
| ambiguity-118 | "情绪涌上心头" | "情緒湧上心頭" | "情緒湧上心頭" | "情緒湧上心頭" | "情緒湧上心頭" | same |
| ambiguity-119 | "苏打水冇气" | "蘇打水冇氣" | "蘇打水冇氣" | "蘇打水冇氣" | "蘇打水冇氣" | same |
| ambiguity-120 | "佢啱啱苏醒" | "佢啱啱甦醒" | "佢啱啱甦醒" | "佢啱啱甦醒" | "佢啱啱甦醒" | same |
| ambiguity-121 | "紫苏叶好香" | "紫蘇葉好香" | "紫蘇葉好香" | "紫蘇葉好香" | "紫蘇葉好香" | same |
| ambiguity-122 | "经济复苏" | "經濟復甦" | "經濟復甦" | "經濟復甦" | "經濟復甦" | same |
| ambiguity-123 | "唔好咁恶" | "唔好咁惡" | "唔好咁惡" | "唔好咁惡" | "唔好咁惡" | same |
| ambiguity-124 | "好恶心啊" | "好惡心啊" | "好噁心啊" | "好噁心啊" | "好噁心啊" | improved |
| ambiguity-125 | "恶劣天气" | "惡劣天氣" | "惡劣天氣" | "惡劣天氣" | "惡劣天氣" | same |
| ambiguity-126 | "个样好凶恶" | "個樣好凶惡" | "個樣好兇惡" | "個樣好凶惡" | "個樣好兇惡" | both-wrong |
| ambiguity-127 | "呼吁大家排队" | "呼籲大家排隊" | "呼籲大家排隊" | "呼籲大家排隊" | "呼籲大家排隊" | same |
| ambiguity-128 | "长吁短叹" | "長吁短嘆" | "長吁短嘆" | "長吁短嘆" | "長吁短嘆" | same |
| ambiguity-129 | "千祈唔好再征费" | "千祈唔好再徵費" | "千祈唔好再徵費" | "千祈唔好再徵費" | "千祈唔好再徵費" | same |
| ambiguity-130 | "出征之前" | "出征之前" | "出征之前" | "出征之前" | "出征之前" | same |
| ambiguity-131 | "征求意见" | "徵求意見" | "徵求意見" | "徵求意見" | "徵求意見" | same |
| ambiguity-132 | "呢个系特征" | "呢個係特徵" | "呢個係特徵" | "呢個係特徵" | "呢個係特徵" | same |
| ambiguity-133 | "示范多次" | "示範多次" | "示範多次" | "示範多次" | "示範多次" | same |
| ambiguity-134 | "范围好大" | "範圍好大" | "範圍好大" | "範圍好大" | "範圍好大" | same |
| ambiguity-135 | "模范生好忙" | "模範生好忙" | "模範生好忙" | "模範生好忙" | "模範生好忙" | same |
| ambiguity-136 | "规范写法" | "規範寫法" | "規範寫法" | "規範寫法" | "規範寫法" | same |
| ambiguity-137 | "帮我签收" | "幫我簽收" | "幫我簽收" | "幫我簽收" | "幫我簽收" | same |
| ambiguity-138 | "支竹签断咗" | "支竹籤斷咗" | "支竹簽斷咗" | "支竹籤斷咗" | "支竹籤斷咗" | same |
| ambiguity-139 | "去庙度求签" | "去廟度求籤" | "去廟度求籤" | "去廟度求籤" | "去廟度求籤" | same |
| ambiguity-140 | "抽签决定" | "抽籤決定" | "抽籤決定" | "抽籤決定" | "抽籤決定" | same |
| ambiguity-141 | "合约签好喇" | "合約簽好喇" | "合約籤好喇" | "合約簽好喇" | "合約簽好喇" | same |
| ambiguity-142 | "秋天天气好" | "秋天天氣好" | "秋天天氣好" | "秋天天氣好" | "秋天天氣好" | same |
| ambiguity-143 | "去公园荡秋千" | "去公園盪鞦韆" | "去公園盪鞦韆" | "去公園盪鞦韆" | "去公園蕩鞦韆" | both-wrong |
| ambiguity-144 | "中秋食月饼" | "中秋食月餅" | "中秋食月餅" | "中秋食月餅" | "中秋食月餅" | same |
| ambiguity-145 | "呢件手工好精致" | "呢件手工好精緻" | "呢件手工好精緻" | "呢件手工好精緻" | "呢件手工好精緻" | same |
| ambiguity-146 | "意见一致" | "意見一致" | "意見一致" | "意見一致" | "意見一致" | same |
| ambiguity-147 | "细致啲睇" | "細緻啲睇" | "細緻啲睇" | "細緻啲睇" | "細緻啲睇" | same |
| ambiguity-148 | "迟到导致扣分" | "遲到導致扣分" | "遲到導致扣分" | "遲到導致扣分" | "遲到導致扣分" | same |
| ambiguity-149 | "花坛有蝴蝶" | "花壇有蝴蝶" | "花壇有蝴蝶" | "花壇有蝴蝶" | "花壇有蝴蝶" | same |
| ambiguity-150 | "一坛酒几重" | "一罈酒幾重" | "一壇酒幾重" | "一罈酒幾重" | "一罈酒幾重" | same |
| ambiguity-151 | "设坛做法事" | "設壇做法事" | "設壇做法事" | "設壇做法事" | "設壇做法事" | same |
| ambiguity-152 | "打开酒坛" | "打開酒罈" | "打開酒壇" | "打開酒罈" | "打開酒罈" | same |
| ambiguity-153 | "条琴弦断咗" | "條琴絃斷咗" | "條琴弦斷咗" | "條琴弦斷咗" | "條琴弦斷咗" | improved |
| ambiguity-154 | "拉弦乐器" | "拉絃樂器" | "拉弦樂器" | "拉弦樂器" | "拉弦樂器" | improved |
| ambiguity-155 | "弓弦要拉紧" | "弓弦要拉緊" | "弓弦要拉緊" | "弓弦要拉緊" | "弓弦要拉緊" | same |
| ambiguity-156 | "买本杂志" | "買本雜誌" | "買本雜誌" | "買本雜誌" | "買本雜誌" | same |
| ambiguity-157 | "立志学琴" | "立志學琴" | "立志學琴" | "立志學琴" | "立志學琴" | same |
| ambiguity-158 | "交通标志" | "交通標誌" | "交通標誌" | "交通標誌" | "交通標誌" | same |
| ambiguity-159 | "有志气呀" | "有志氣呀" | "有志氣呀" | "有志氣呀" | "有志氣呀" | same |
| ambiguity-160 | "着衫先啦" | "着衫先啦" | "着衫先啦" | "着衫先啦" | "着衫先啦" | same |
| ambiguity-161 | "瞓着咗" | "瞓着咗" | "瞓着咗" | "瞓着咗" | "瞓着咗" | same |
| ambiguity-162 | "本书嘅著作权" | "本書嘅著作權" | "本書嘅著作權" | "本書嘅著作權" | "本書嘅著作權" | same |
| ambiguity-163 | "好着紧" | "好着緊" | "好着緊" | "好着緊" | "好着緊" | same |
| variants-001 | "里头黑掹掹" | "裏頭黑掹掹" | "裡頭黑掹掹" | "裏頭黑掹掹" | "裏頭黑掹掹" | same |
| variants-002 | "箱里面有纸" | "箱裏面有紙" | "箱裡面有紙" | "箱裏面有紙" | "箱裏面有紙" | same |
| variants-003 | "条线好幼" | "條線好幼" | "條線好幼" | "條線好幼" | "條線好幼" | same |
| variants-004 | "搭东铁线过海" | "搭東鐵線過海" | "搭東鐵線過海" | "搭東鐵綫過海" | "搭東鐵綫過海" | improved |
| variants-005 | "卫生用品" | "衞生用品" | "衛生用品" | "衞生用品" | "衞生用品" | same |
| variants-006 | "卫生署出通告" | "衞生署出通告" | "衛生署出通告" | "衞生署出通告" | "衞生署出通告" | same |
| variants-007 | "启动部机" | "啓動部機" | "啟動部機" | "啟動部機" | "啟動部機" | improved |
| variants-008 | "重新启用" | "重新啓用" | "重新啟用" | "重新啟用" | "重新啟用" | improved |
| variants-009 | "为咗大家" | "為咗大家" | "為咗大家" | "為咗大家" | "為咗大家" | same |
| variants-010 | "以为佢走咗" | "以為佢走咗" | "以為佢走咗" | "以為佢走咗" | "以為佢走咗" | same |
| variants-011 | "山峰好尖" | "山峯好尖" | "山峰好尖" | "山峰好尖" | "山峰好尖" | improved |
| variants-012 | "高峰期好迫" | "高峯期好迫" | "高峰期好迫" | "高峰期好迫" | "高峰期好迫" | improved |
| variants-013 | "屋裏有燈" | "屋裏有燈" | "屋裏有燈" | "屋裏有燈" | "屋裏有燈" | same |
| variants-014 | "屋裡有燈" | "屋裡有燈" | "屋裡有燈" | "屋裡有燈" | "屋裡有燈" | same |
| variants-015 | "東鐵綫通車" | "東鐵綫通車" | "東鐵綫通車" | "東鐵綫通車" | "東鐵綫通車" | same |
| variants-016 | "條線斷咗" | "條線斷咗" | "條線斷咗" | "條線斷咗" | "條線斷咗" | same |
| variants-017 | "衞生署開會" | "衞生署開會" | "衞生署開會" | "衞生署開會" | "衞生署開會" | same |
| variants-018 | "衛生用品齊備" | "衛生用品齊備" | "衛生用品齊備" | "衛生用品齊備" | "衛生用品齊備" | same |
| variants-019 | "啓動之後等一陣" | "啓動之後等一陣" | "啓動之後等一陣" | "啓動之後等一陣" | "啓動之後等一陣" | same |
| variants-020 | "啟動之後等一陣" | "啟動之後等一陣" | "啟動之後等一陣" | "啟動之後等一陣" | "啟動之後等一陣" | same |
| variants-021 | "著鞋出門" | "著鞋出門" | "著鞋出門" | "著鞋出門" | "著鞋出門" | same |
| variants-022 | "着鞋出門" | "着鞋出門" | "着鞋出門" | "着鞋出門" | "着鞋出門" | same |
| variants-023 | "爲咗呢場戲" | "爲咗呢場戲" | "爲咗呢場戲" | "爲咗呢場戲" | "爲咗呢場戲" | same |
| variants-024 | "為咗呢場戲" | "為咗呢場戲" | "為咗呢場戲" | "為咗呢場戲" | "為咗呢場戲" | same |
| variants-025 | "山峯隱約可見" | "山峯隱約可見" | "山峯隱約可見" | "山峯隱約可見" | "山峯隱約可見" | same |
| variants-026 | "山峰隱約可見" | "山峰隱約可見" | "山峰隱約可見" | "山峰隱約可見" | "山峰隱約可見" | same |
| colloquial-001 | "我攰到瞓着" | "我攰到瞓着" | "我攰到瞓着" | "我攰到瞓着" | "我攰到瞓着" | same |
| colloquial-002 | "佢嬲咗好耐" | "佢嬲咗好耐" | "佢嬲咗好耐" | "佢嬲咗好耐" | "佢嬲咗好耐" | same |
| colloquial-003 | "呢啲嘢唔貴" | "呢啲嘢唔貴" | "呢啲嘢唔貴" | "呢啲嘢唔貴" | "呢啲嘢唔貴" | same |
| colloquial-004 | "佢哋喺樓下" | "佢哋喺樓下" | "佢哋喺樓下" | "佢哋喺樓下" | "佢哋喺樓下" | same |
| colloquial-005 | "唔好噉做" | "唔好噉做" | "唔好噉做" | "唔好噉做" | "唔好噉做" | same |
| colloquial-006 | "咁都得呀" | "咁都得呀" | "咁都得呀" | "咁都得呀" | "咁都得呀" | same |
| colloquial-007 | "嚟多碗呀" | "嚟多碗呀" | "嚟多碗呀" | "嚟多碗呀" | "嚟多碗呀" | same |
| colloquial-008 | "冇嘢食喇" | "冇嘢食喇" | "冇嘢食喇" | "冇嘢食喇" | "冇嘢食喇" | same |
| colloquial-009 | "啲钱收埋先" | "啲錢收埋先" | "啲錢收埋先" | "啲錢收埋先" | "啲錢收埋先" | same |
| colloquial-010 | "唔该借借" | "唔該藉藉" | "唔該借借" | "唔該借借" | "唔該借借" | improved |
| colloquial-011 | "唔该找數" | "唔該找數" | "唔該找數" | "唔該找數" | "唔該找數" | same |
| colloquial-012 | "系咪好攰" | "係咪好攰" | "係咪好攰" | "係咪好攰" | "係咪好攰" | same |
| colloquial-013 | "係唔係你㗎" | "係唔係你㗎" | "係唔係你㗎" | "係唔係你㗎" | "係唔係你㗎" | same |
| colloquial-014 | "我喺度等咗好耐" | "我喺度等咗好耐" | "我喺度等咗好耐" | "我喺度等咗好耐" | "我喺度等咗好耐" | same |
| colloquial-015 | "佢哋嘅袋喺度" | "佢哋嘅袋喺度" | "佢哋嘅袋喺度" | "佢哋嘅袋喺度" | "佢哋嘅袋喺度" | same |
| colloquial-016 | "去揾工" | "去揾工" | "去搵工" | "去搵工" | "去搵工" | improved |
| colloquial-017 | "搵到鎖匙未" | "搵到鎖匙未" | "搵到鎖匙未" | "搵到鎖匙未" | "搵到鎖匙未" | same |
| colloquial-018 | "冇人应門" | "冇人應門" | "冇人應門" | "冇人應門" | "冇人應門" | same |
| colloquial-019 | "佢好嬲呀" | "佢好嬲呀" | "佢好嬲呀" | "佢好嬲呀" | "佢好嬲呀" | same |
| colloquial-020 | "唔该俾張飛" | "唔该俾張飛" | "唔该俾張飛" | "唔該俾張飛" | "唔該俾張飛" | improved |
| colloquial-021 | "佢话噉先啱" | "佢話噉先啱" | "佢話噉先啱" | "佢話噉先啱" | "佢話噉先啱" | same |
| colloquial-022 | "咁样好啲" | "咁樣好啲" | "咁樣好啲" | "咁樣好啲" | "咁樣好啲" | same |
| colloquial-023 | "嚟唔嚟得切" | "嚟唔嚟得切" | "嚟唔嚟得切" | "嚟唔嚟得切" | "嚟唔嚟得切" | same |
| colloquial-024 | "唔使咁紧张" | "唔使咁緊張" | "唔使咁緊張" | "唔使咁緊張" | "唔使咁緊張" | same |
| colloquial-025 | "好攰都要开工" | "好攰都要開工" | "好攰都要開工" | "好攰都要開工" | "好攰都要開工" | same |
| places-001 | "鰂魚涌" | "鰂魚涌" | "鰂魚涌" | "鰂魚涌" | "鰂魚涌" | same |
| places-002 | "葵涌" | "葵涌" | "葵涌" | "葵涌" | "葵涌" | same |
| places-003 | "將軍澳" | "將軍澳" | "將軍澳" | "將軍澳" | "將軍澳" | same |
| places-004 | "荃灣" | "荃灣" | "荃灣" | "荃灣" | "荃灣" | same |
| places-005 | "屯門" | "屯門" | "屯門" | "屯門" | "屯門" | same |
| places-006 | "西營盤" | "西營盤" | "西營盤" | "西營盤" | "西營盤" | same |
| places-007 | "旺角" | "旺角" | "旺角" | "旺角" | "旺角" | same |
| places-008 | "尖沙咀" | "尖沙咀" | "尖沙咀" | "尖沙咀" | "尖沙咀" | same |
| places-009 | "鯉魚門" | "鯉魚門" | "鯉魚門" | "鯉魚門" | "鯉魚門" | same |
| places-010 | "余文樂" | "余文樂" | "余文樂" | "余文樂" | "余文樂" | same |
| places-011 | "港鐵" | "港鐵" | "港鐵" | "港鐵" | "港鐵" | same |
| places-012 | "八達通" | "八達通" | "八達通" | "八達通" | "八達通" | same |
| places-013 | "國泰航空" | "國泰航空" | "國泰航空" | "國泰航空" | "國泰航空" | same |
| places-014 | "香港電車" | "香港電車" | "香港電車" | "香港電車" | "香港電車" | same |
| places-015 | "鰂魚涌同葉子涌" | "鰂魚涌同葉子涌" | "鰂魚涌同葉子涌" | "鰂魚涌同葉子涌" | "鰂魚涌同葉子涌" | same |
| places-016 | "葵涌貨櫃碼頭" | "葵涌貨櫃碼頭" | "葵涌貨櫃碼頭" | "葵涌貨櫃碼頭" | "葵涌貨櫃碼頭" | same |
| places-017 | "将军澳落車" | "將軍澳落車" | "將軍澳落車" | "將軍澳落車" | "將軍澳落車" | same |
| places-018 | "荃湾有巴士" | "荃灣有巴士" | "荃灣有巴士" | "荃灣有巴士" | "荃灣有巴士" | same |
| places-019 | "去屯门搭船" | "去屯門搭船" | "去屯門搭船" | "去屯門搭船" | "去屯門搭船" | same |
| places-020 | "西营盘有斜路" | "西營盤有斜路" | "西營盤有斜路" | "西營盤有斜路" | "西營盤有斜路" | same |
| places-021 | "尖沙咀东站" | "尖沙咀東站" | "尖沙咀東站" | "尖沙咀東站" | "尖沙咀東站" | same |
| places-022 | "鲤鱼门食海鮮" | "鯉魚門食海鮮" | "鯉魚門食海鮮" | "鯉魚門食海鮮" | "鯉魚門食海鮮" | same |
| places-023 | "鲗鱼涌行山" | "鰂魚涌行山" | "鰂魚涌行山" | "鰂魚涌行山" | "鰂魚涌行山" | same |
| places-024 | "马头涌道" | "馬頭湧道" | "馬頭涌道" | "馬頭涌道" | "馬頭涌道" | improved |
| places-025 | "余文乐套戲" | "余文樂套戲" | "余文樂套戲" | "余文樂套戲" | "余文樂套戲" | same |
| places-026 | "八达通冇錢" | "八達通冇錢" | "八達通冇錢" | "八達通冇錢" | "八達通冇錢" | same |
| places-027 | "坐国泰返香港" | "坐國泰返香港" | "座國泰返香港" | "坐國泰返香港" | "坐國泰返香港" | same |
| places-028 | "港铁尾班車" | "港鐵尾班車" | "港鐵尾班車" | "港鐵尾班車" | "港鐵尾班車" | same |
| reply-001 | "等陣再復你" | "等陣再覆你" | "等陣再覆你" | "等陣再覆你" | "等陣再覆你" | same |
| reply-002 | "复佢未" | "覆佢未" | "覆佢未" | "覆佢未" | "覆佢未" | same |
| reply-003 | "記得复返個email" | "記得复返個email" | "記得复返個email" | "記得覆返個email" | "記得覆返個email" | improved |
| reply-004 | "恢复返正常" | "恢覆返正常" | "恢復返正常" | "恢復返正常" | "恢復返正常" | improved |
| reply-005 | "佢康復返好快" | "佢康覆返好快" | "佢康復返好快" | "佢康復返好快" | "佢康復返好快" | improved |
| reply-006 | "我要報復你" | "我要報覆你" | "我要報復你" | "我要報復你" | "我要報復你" | improved |
| reply-007 | "修復返個檔案" | "修覆返個檔案" | "修復返個檔案" | "修復返個檔案" | "修復返個檔案" | improved |
| reply-008 | "光復返片土地" | "光覆返片土地" | "光復返片土地" | "光復返片土地" | "光復返片土地" | improved |
| reply-009 | "收復返座城" | "收覆返座城" | "收復返座城" | "收復返座城" | "收復返座城" | improved |
| reply-010 | "平復返個心情" | "平覆返個心情" | "平復返個心情" | "平復返個心情" | "平復返個心情" | improved |
| reply-011 | "復原之後試吓" | "復原之後試吓" | "復原之後試吓" | "復原之後試吓" | "復原之後試吓" | same |
| reply-012 | "復康中心幾點開" | "復康中心幾點開" | "復康中心幾點開" | "復康中心幾點開" | "復康中心幾點開" | same |
| reply-013 | "重複講多次" | "重複講多次" | "重複講多次" | "重複講多次" | "重複講多次" | same |
| reply-014 | "重復返個步驟" | "重覆返個步驟" | "重復返個步驟" | "重復返個步驟" | "重復返個步驟" | improved |
| reply-015 | "反覆睇清楚" | "反覆睇清楚" | "反覆睇清楚" | "反覆睇清楚" | "反覆睇清楚" | same |
| reply-016 | "答复咗未" | "答覆咗未" | "答覆咗未" | "答覆咗未" | "答覆咗未" | same |
| reply-017 | "等緊回复" | "等緊回覆" | "等緊回覆" | "等緊回覆" | "等緊回覆" | same |
| reply-018 | "覆盖範圍好大" | "覆盖範圍好大" | "覆盖範圍好大" | "覆蓋範圍好大" | "覆蓋範圍好大" | improved |
| reply-019 | "复我啦" | "覆我啦" | "覆我啦" | "覆我啦" | "覆我啦" | same |
| reply-020 | "你遲啲復返我" | "你遲啲覆返我" | "你遲啲覆返我" | "你遲啲覆返我" | "你遲啲覆返我" | same |
| reply-021 | "报复你做咩" | "報覆你做咩" | "報復你做咩" | "報復你做咩" | "報復你做咩" | improved |
| reply-022 | "要修复個系統" | "要修复個系統" | "要修复個系統" | "要修復個系統" | "要修復個系統" | improved |
| reply-023 | "情緒平复返好多" | "情緒平覆返好多" | "情緒平復返好多" | "情緒平復返好多" | "情緒平復返好多" | improved |
| reply-024 | "服務恢复返喇" | "服務恢覆返喇" | "服務恢復返喇" | "服務恢復返喇" | "服務恢復返喇" | improved |
| reply-025 | "复诊記得帶證件" | "复诊記得帶證件" | "复诊記得帶證件" | "覆診記得帶證件" | "覆診記得帶證件" | improved |
| reply-026 | "复制個檔案" | "複製個檔案" | "複製個檔案" | "複製個檔案" | "複製個檔案" | same |
| reply-027 | "個步驟好复杂" | "個步驟好複雜" | "個步驟好複雜" | "個步驟好複雜" | "個步驟好複雜" | same |
| reply-028 | "重复一次" | "重複一次" | "重複一次" | "重複一次" | "重複一次" | same |
| reply-029 | "反复練習" | "反复練習" | "反复練習" | "反覆練習" | "反覆練習" | improved |
| reply-030 | "呢個回覆好清楚" | "呢個回覆好清楚" | "呢個回覆好清楚" | "呢個回覆好清楚" | "呢個回覆好清楚" | same |
| reply-031 | "覆蓋返個盒" | "覆蓋返個盒" | "覆蓋返個盒" | "覆蓋返個盒" | "覆蓋返個盒" | same |
| mixed-001 | "send 咗 email" | "send 咗 email" | "send 咗 email" | "send 咗 email" | "send 咗 email" | same |
| mixed-002 | "check 下 schedule" | "check 下 schedule" | "check 下 schedule" | "check 下 schedule" | "check 下 schedule" | same |
| mixed-003 | "发個 PDF 俾我" | "發個 PDF 俾我" | "發個 PDF 俾我" | "發個 PDF 俾我" | "發個 PDF 俾我" | same |
| mixed-004 | "$100 有找" | "$100 有找" | "$100 有找" | "$100 有找" | "$100 有找" | same |
| mixed-005 | "3點半 call 我" | "3點半 call 我" | "3點半 call 我" | "3點半 call 我" | "3點半 call 我" | same |
| mixed-006 | "3点半開會" | "3点半開會" | "3点半開會" | "3點半開會" | "3點半開會" | improved |
| mixed-007 | "收 $100 现金" | "收 $100 現金" | "收 $100 現金" | "收 $100 現金" | "收 $100 現金" | same |
| mixed-008 | "https://example.org/q?a=1&b=2" | "https://example.org/q?a=1&b=2" | "https://example.org/q?a=1&b=2" | "https://example.org/q?a=1&b=2" | "https://example.org/q?a=1&b=2" | same |
| mixed-009 | "網址係 https://example.org/path?q=3" | "網址係 https://example.org/path?q=3" | "網址係 https://example.org/path?q=3" | "網址係 https://example.org/path?q=3" | "網址係 https://example.org/path?q=3" | same |
| mixed-010 | "“钟意”‘食面’" | "“鍾意”‘食麪’" | "“鍾意”‘食面’" | "“鍾意”‘食麵’" | "“鍾意”‘食麵’" | improved |
| mixed-011 | "「唔该」。" | "「唔該」。" | "「唔該」。" | "「唔該」。" | "「唔該」。" | same |
| mixed-012 | "hello, 你好！" | "hello, 你好！" | "hello, 你好！" | "hello, 你好！" | "hello, 你好！" | same |
| mixed-013 | "check (A/B)，再覆我。" | "check (A/B)，再覆我。" | "check (A/B)，再覆我。" | "check (A/B)，再覆我。" | "check (A/B)，再覆我。" | same |
| mixed-014 | "发咗👍🏻" | "發咗👍🏻" | "發咗👍🏻" | "發咗👍🏻" | "發咗👍🏻" | same |
| mixed-015 | "🙂唔该晒" | "🙂唔該曬" | "🙂唔該晒" | "🙂唔該晒" | "🙂唔該晒" | improved |
| mixed-016 | "version 2.0 冇问题" | "version 2.0 冇問題" | "version 2.0 冇問題" | "version 2.0 冇問題" | "version 2.0 冇問題" | same |
| mixed-017 | "send 咗 email\n等阵再复你" | "send 咗 email\n等陣再覆你" | "send 咗 email\n等陣再覆你" | "send 咗 email\n等陣再覆你" | "send 咗 email\n等陣再覆你" | same |
| mixed-018 | "第一行\n\n第二行" | "第一行\n\n第二行" | "第一行\n\n第二行" | "第一行\n\n第二行" | "第一行\n\n第二行" | same |
| mixed-019 | "a\tb 123" | "a\tb 123" | "a\tb 123" | "a\tb 123" | "a\tb 123" | same |
| mixed-020 | "\t  \n" | "\t  \n" | "\t  \n" | "\t  \n" | "\t  \n" | same |
| mixed-021 | "" | "" | "" | "" | "" | same |
| mixed-022 | " " | " " | " " | " " | " " | same |
| boundary-001 | "佢系我嘅朋友" | "佢係我嘅朋友" | "佢係我嘅朋友" | "佢係我嘅朋友" | "佢係我嘅朋友" | same |
| boundary-002 | "你系邊位" | "你係邊位" | "你係邊位" | "你係邊位" | "你係邊位" | same |
| boundary-003 | "呢個系我嘅袋" | "呢個係我嘅袋" | "呢個係我嘅袋" | "呢個係我嘅袋" | "呢個係我嘅袋" | same |
| boundary-004 | "呢個系統系新嘅" | "呢個系統係新嘅" | "呢個系統係新嘅" | "呢個系統係新嘅" | "呢個系統係新嘅" | same |
| boundary-005 | "佢嘅聯繫方式冇變" | "佢嘅聯繫方式冇變" | "佢嘅聯繫方式冇變" | "佢嘅聯繫方式冇變" | "佢嘅聯繫方式冇變" | same |
| boundary-006 | "鰂魚涌站見" | "鰂魚涌站見" | "鰂魚涌站見" | "鰂魚涌站見" | "鰂魚涌站見" | same |
| boundary-007 | "我哋去馬頭涌" | "我哋去馬頭涌" | "我哋去馬頭涌" | "我哋去馬頭涌" | "我哋去馬頭涌" | same |
| boundary-008 | "聽日系咪去西營盤" | "聽日係咪去西營盤" | "聽日係咪去西營盤" | "聽日係咪去西營盤" | "聽日係咪去西營盤" | same |
| boundary-009 | "车門" | "車門" | "車門" | "車門" | "車門" | same |
| boundary-010 | "車门" | "車門" | "車門" | "車門" | "車門" | same |
| boundary-011 | "車門开" | "車門开" | "車門开" | "車門開" | "車門開" | improved |
| boundary-012 | "车门開" | "車門開" | "車門開" | "車門開" | "車門開" | same |
| boundary-013 | "門开門" | "門开門" | "門开門" | "門開門" | "門開門" | improved |
| boundary-014 | "门開门" | "門開門" | "門開門" | "門開門" | "門開門" | same |
| boundary-015 | "開门" | "開門" | "開門" | "開門" | "開門" | same |
| boundary-016 | "廣東話好好聽" | "廣東話好好聽" | "廣東話好好聽" | "廣東話好好聽" | "廣東話好好聽" | same |
| boundary-017 | "已經做晒功課喇" | "已經做晒功課喇" | "已經做晒功課喇" | "已經做晒功課喇" | "已經做晒功課喇" | same |
| boundary-018 | "機場快綫照常服務" | "機場快綫照常服務" | "機場快綫照常服務" | "機場快綫照常服務" | "機場快綫照常服務" | same |
| boundary-019 | "佢喺屋企系咁笑" | "佢喺屋企係咁笑" | "佢喺屋企係咁笑" | "佢喺屋企係咁笑" | "佢喺屋企係咁笑" | same |
| boundary-020 | "广东话真係好聽" | "廣東話真係好聽" | "廣東話真係好聽" | "廣東話真係好聽" | "廣東話真係好聽" | same |
| taiwan-001 | "我们去开会" | "我們去開會" | "我們去開會" | "我們去開會" | "我們去開會" | same |
| taiwan-002 | "这个系统" | "這個系統" | "這個系統" | "這個系統" | "這個系統" | same |
| taiwan-003 | "时间未定" | "時間未定" | "時間未定" | "時間未定" | "時間未定" | same |
| taiwan-004 | "头发好短" | "頭髮好短" | "頭髮好短" | "頭髮好短" | "頭髮好短" | same |
| taiwan-005 | "银行几点开" | "銀行幾點開" | "銀行幾點開" | "銀行幾點開" | "銀行幾點開" | same |
| taiwan-006 | "我們明天出發" | "我們明天出發" | "我們明天出發" | "我們明天出發" | "我們明天出發" | same |
| taiwan-007 | "Hello “A”" | "Hello “A”" | "Hello “A”" | "Hello “A”" | "Hello “A”" | same |
| taiwan-008 | "123" | "123" | "123" | "123" | "123" | same |
| simplified-001 | "我們去開會" | "我们去开会" | "我们去开会" | "我们去开会" | "我们去开会" | same |
| simplified-002 | "這個系統" | "这个系统" | "这个系统" | "这个系统" | "这个系统" | same |
| simplified-003 | "時間未定" | "时间未定" | "时间未定" | "时间未定" | "时间未定" | same |
| simplified-004 | "頭髮好短" | "头发好短" | "头发好短" | "头发好短" | "头发好短" | same |
| simplified-005 | "銀行幾點開" | "银行几点开" | "银行几点开" | "银行几点开" | "银行几点开" | same |
| simplified-006 | "廣東話好好聽" | "广东话好好听" | "广东话好好听" | "广东话好好听" | "广东话好好听" | same |
| simplified-007 | "Hello ‘B’" | "Hello ‘B’" | "Hello ‘B’" | "Hello ‘B’" | "Hello ‘B’" | same |
| simplified-008 | "456" | "456" | "456" | "456" | "456" | same |
| mixed-long | "冲唔冲凉？" × 4096 | "衝唔沖涼？" × 4096 | "沖唔沖涼？" + "衝唔沖涼？" × 4095 | "沖唔沖涼？" + "衝唔沖涼？" × 4095 | "沖唔沖涼？" × 4096 | both-wrong |
| variants-027 | "絃樂團今晚演出" | "絃樂團今晚演出" | "絃樂團今晚演出" | "絃樂團今晚演出" | "絃樂團今晚演出" | same |
| variants-028 | "弦樂團今晚演出" | "弦樂團今晚演出" | "弦樂團今晚演出" | "弦樂團今晚演出" | "弦樂團今晚演出" | same |
| variants-029 | "街口有個鞦韆" | "街口有個鞦韆" | "街口有個鞦韆" | "街口有個鞦韆" | "街口有個鞦韆" | same |
| variants-030 | "佢買咗一罈酒" | "佢買咗一罈酒" | "佢買咗一罈酒" | "佢買咗一罈酒" | "佢買咗一罈酒" | same |
