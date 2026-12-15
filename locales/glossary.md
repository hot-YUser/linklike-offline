# 翻譯術語表與規範（Glossary & Style Guide）

本專案採用「**確認有官方譯名才翻，其餘保留原文**」準則，避免同好音譯／自創譯名造成理解落差。貢獻 PR 前請務必核對下表。

---

## 一、核心準則

1. **僅於 100% 確認具官方譯名時採用譯名**；無官方中文或英文定名之名詞、活動標題、卡片名稱、原創曲名、特定專有名詞**維持原文（日文或官方既有英文標題）**。
2. **佔位符守恆**：`{0}`、`{1}`、`{0:N0}`、`%s`、`%d` 之索引集合必須與原文完全一致；可依文法調整順序，不得刪除或增設未定義索引。
3. **TextMeshPro 標籤守恆**：`<color=...>...</color>`、`<b>...</b>`、`<size=...>...</size>`、`<sprite=...>` 必須成對閉合，切勿翻譯標籤屬性值。
4. **語氣規範**：
   - `ja`：原文基準，除 `console.json` 外皆由遊戲與主資料自動萃取，**貢獻者 PR 請勿手動修改 `locales/ja/*.json`**。
   - `en`：簡潔、道地的英文手遊 UI 風格，注意按鈕寬度（必要時選用精簡用字如 `Back`、`Details`、`Close`）。
   - `zh-CN`：規範簡體中文手遊介面用語。
   - `zh-TW`：規範繁體中文（台灣慣用）手遊介面用語；避免大陸用語（例如使用「影片」「訊息」「設定」「選擇」）。

---

## 二、確認具官方定位／保留原文之專詞對照

| 日文原文（Key / Source） | `en` | `zh-CN` | `zh-TW` | 說明 |
| --- | --- | --- | --- | --- |
| `リンクラ` | `Link-Like` / `リンクラ` | `リンクラ` | `リンクラ` | App 名稱（依官方規範或上下文使用） |
| `Link！Like！ラブライブ！` | `Link! Like! Love Live!` | `Link! Like! Love Live!` | `Link! Like! Love Live!` | 官方完整作品標題 |
| `蓮ノ空女学院スクールアイドルクラブ` | `Hasunosora Girls' High School Idol Club` | `莲之空女学院学园偶像俱乐部`／保留原文 | `蓮之空女學院學園偶像俱樂部`／保留原文 | 系統 UI 官方全稱可譯；歌詞／活動專名依語境 |
| `With×MEETS` | `With×MEETS` | `With×MEETS` | `With×MEETS` | 官方專有英文系統名，維持原文 |
| `Fes×LIVE` | `Fes×LIVE` | `Fes×LIVE` | `Fes×LIVE` | 官方專有英文系統名，維持原文 |
| `シスカ` / `SIsCa` | `SIsCa` | `SIsCa` | `SIsCa` | 官方表記為 `SIsCa`，維持英文表記 |
| `スクステ` / `スクールアイドルステージ` | `School Idol Stage` | `学园偶像舞台` / `スクールアイドルステージ` | `學園偶像舞台` / `スクールアイドルステージ` | 僅正式 UI 分類或說明翻寫；縮寫按鈕可適配長度 |
| `スクショウ` / `スクールアイドルショウ` | `School Idol Show` | `学园偶像秀` / `スクールアイドルショウ` | `學園偶像秀` / `スクールアイドルショウ` | 音遊模式名稱 |
| `スマイル` / `ピュア` / `クール` | `Smile` / `Pure` / `Cool` | `Smile` / `Pure` / `Cool`（或 甜美/清纯/冷艳） | `Smile` / `Pure` / `Cool`（或 甜美/清純/冷豔） | 系統屬性詞建議統一 |
| `スリーズブーケ` / `DOLLCHESTRA` / `みらくらぱーく！` / `Edel Note` | `Cerise Bouquet` / `DOLLCHESTRA` / `Mira-Cra Park!` / `Edel Note` | 保留原文（或既有團名） | 保留原文（或既有團名） | 官方小隊名稱（英文見於官方資料；中文無統一代理定名時保留原文） |

---

## 三、角色官方羅馬拼音對照（源自 `masterdata.sqlite` `Characters` 表）

`en/master_characters.json` 已由 `Characters.LatinAlphabetNameLast` / `LatinAlphabetNameFirst` 自動生成；`zh-TW` 與 `zh-CN` 依「確認無官方代理中文譯名之漢字人名保留原漢字，片假名／平假名無官方漢字定名亦保留原文」原則處理：

| ID | 原文（姓名） | 官方英文（`Characters` 表） | 備註 |
| --- | --- | --- | --- |
| 1011 | 大賀美 沙知 | Sachi Ogami | |
| 1021 | 乙宗 梢 | Kozue Otomune | |
| 1022 | 夕霧 綴理 | Tsuzuri Yugiri | |
| 1023 | 藤島 慈 | Megumi Fujishima | |
| 1031 | 日野下 花帆 | Kaho Hinoshita | |
| 1032 | 村野 さやか | Sayaka Murano | 名為平假名「さやか」 |
| 1033 | 大沢 瑠璃乃 | Rurino Osawa | |
| 1041 | 百生 吟子 | Ginko Momose | |
| 1042 | 徒町 小鈴 | Kosuzu Kachimachi | |
| 1043 | 安養寺 姫芽 | Hime Anyoji | |
| 1051 | 桂城 泉 | Izumi Katsuragi | |
| 1052 | セラス（柳田 リリエンフェルト） | Ceras Yanagida Lilienfeld | 片假名名維持原文 |
| 1054 | 錦上 マイカ | Maika Kinjo | 片假名名維持原文 |
| 1055 | 令沢 葵 | Aoi Reisawa | |
