# 翻譯貢獻指南 / Translation Guide / 翻訳コントリビュートガイド

感謝協助改善《Link! Like! Love Live! 終極離線紀念版》的四語系系統翻譯（`ja` 日文原文、`en` 英文、`zh-CN` 簡體中文、`zh-TW` 繁體中文）。  
本儲存庫支援**免編譯 APK 即時熱預覽**與 **GitHub Actions 自動檢核 PR**，讓譯者能輕鬆認領個別模組並提交 Pull Request。

---

## 一、目錄結構與分工

所有翻譯檔位於 [`locales/`](locales/)，分為四個語系資料夾，每個語系包含相同的 JSON 模組：

| 檔案 | 內容說明 | 首版狀態／社群認領建議 |
| --- | --- | --- |
| `console.json` | 離線控制台 Web 介面與原生頂欄文字 | 已全數完成 |
| `ui_system.json` | 遊戲內靜態 UI 按鈕、標籤、選單與設定項 | 首版已完成核心，歡迎潤飾與補齊細節 |
| `ui_patterns.json` | 遊戲內動態彈窗、系統提示與含 `{0}` 參數樣板 | 首版已完成核心，歡迎潤飾與補齊細節 |
| `master_characters.json` | 角色名稱與官方介紹文字 | 英文姓名採官方羅馬拼音，歡迎補齊介紹與三語潤飾 |
| `master_core.json` | 系統佔位提示、教學步驟與分類小表 | 開放社群補全其餘活動與專詞條目 |
| `master_missions.json` | 一般任務與活動任務文字 | 開放社群認領 |
| `master_items.json` | 道具、服裝名稱與說明 | 開放社群認領 |
| `master_gacha_stages.json` | 卡池標題、舞台與關卡條件 | 開放社群認領 |
| `master_skills_cards.json` | 卡片技能與隊長技能（約 14,000 條） | 開放社群分批認領 |
| `master_skills_rhythm.json` | 音遊模式技能文字（約 5,700 條） | 開放社群認領 |
| `master_stickers.json` | 貼紙標題與說明（約 10,800 條） | 開放社群認領 |
| `master_presents_misc.json` | 禮物盒訊息與其餘補充資料 | 開放社群認領 |

> **未翻譯保護機制**：任何留空（`""`）的條目在執行期會自動回退顯示日文原文（`ja`），不會顯示亂碼或空白。

---

## 二、名詞規範與必填檢查

提交翻譯前，請先閱讀 [locales/glossary.md](locales/glossary.md)：

1. **專有名詞嚴守官方準則**：僅在 100% 確認具官方譯名時採用官方翻譯；無官方定名之曲名、卡名、活動名或系統專詞維持原文。
2. **保留佔位符**：原文含有 `{0}`、`{1}`、`{0:N0}`、`%s`、`%d` 時，譯文必須包含完全相同的索引集合。
3. **成對閉合 TextMeshPro 標籤**：如 `<color=#FD5B91>...</color>`、`<b>...</b>`、`<size=120%>...</size>`、`<sprite=0>`，切勿遺漏結尾標籤或翻譯標籤屬性。
4. **切勿更動 `locales/ja/*.json`**：除了 `console.json` 外，`locales/ja/` 皆為自動萃取之唯讀基準鍵名；一般貢獻 PR 若改動 `locales/ja/*.json` 將無法通過 CI 檢查。

---

## 三、免編譯 APK 實機即時預覽

修改任一 JSON 檔案後，無須設定 Android NDK 或重新打包 APK，直接透過以下步驟即可在手機實機看見效果：

1. 將修改後的檔案放到手機共用目錄對應路徑，例如：
   `/sdcard/Download/LinkLikeOffline/locales/zh-TW/ui_system.json`
2. 打開遊戲內的「離線控制台」（標題畫面選單、漢堡排選單或頂欄 `OFF-LINE` 圖標）。
3. 確認右上角語系切到對應語言，展開「顯示語系與社群翻譯熱預覽」卡片，點擊 **「重載外部熱翻譯」**。
4. 點擊「← 返回遊戲」，新文字立即套用。
5. （可選）若發現畫面仍有日文未收錄字串，可於同一張卡片開啟 **「採集未命中翻譯字串」**，遊玩後點擊 **「匯出未翻譯字串」** 取得補漏清單。

---

## 四、本地檢核與發送 PR

```bash
python3 tools/i18n_check.py --strict --summary
```

確認輸出顯示 `OK` 且無任何錯誤後，即可 Fork 本專案、建立分支、推送變更並開啟 Pull Request。GitHub Actions 會自動執行相同的檢查並在 PR 摘要列出各分檔完成度。

---

## English Quick Start

1. Reference strings live under `locales/ja/` (read-only). Target files are under `locales/en/`, `locales/zh-CN/`, and `locales/zh-TW/`.
2. Leave `""` for anything you want to keep in Japanese fallback. Strictly preserve `{0}` / `{1}` placeholders and TextMeshPro tags (`<color=...>...</color>`).
3. Follow `locales/glossary.md`: use official names only when verified 100%; otherwise keep original Japanese/official text.
4. Hot-preview on device without rebuilding the APK by copying any JSON file to `/sdcard/Download/LinkLikeOffline/locales/<lang>/<file>.json` and tapping **Reload External Locales** inside the Offline Console.
5. Validate before opening a PR: `python3 tools/i18n_check.py --strict --summary`.

## 日本語ガイド（コントリビューター向け）

1. `locales/ja/*.json` は自動抽出された基準キーのため編集しないでください（翻訳対象は `en` / `zh-CN` / `zh-TW`）。
2. 未翻訳（`""`）の項目は自動的に日本語原文へフォールバックします。`{0}` などのプレースホルダーや `<color=...>...</color>` タグは必ず保持してください。
3. 実機プレビューは `/sdcard/Download/LinkLikeOffline/locales/<lang>/<file>.json` に配置し、オフラインコンソールの「外部翻訳を再読み込み」を押すだけで即時反映されます。
4. PR 前に `python3 tools/i18n_check.py --strict --summary` でエラーがないことを確認してください。
