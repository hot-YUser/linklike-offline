# Link! Like! Love Live! 真・最終離線全功能紀念版（v6.5.4）

本專案以唯讀歸檔（`lovelive_archive`）為唯一來源，建置免 Root、完全脫離官方伺服器的單一終極離線 Android APK（`arm64-v8a`、`リンクラ` `v6.5.4`），內建 **四語系系統翻譯（`ja` / `en` / `zh-CN` / `zh-TW`）**、**30 個語意資源包多連線高速下載（對應共用資產 Release `v6.5-assets`）**、首次啟動離線控制台導覽與多模式本機離線切換，並提供雙包名選擇。

## 套件版本選擇

兩組 APK 擁有完全相同的遊戲內容與離線功能，僅套件名稱與內嵌本機埠號不同，可依個人環境選裝或同機並存：

| 參數 | 輸出檔案 | 套件名（Package ID） | 內嵌本機埠 | 適用對象 |
| :--- | :--- | :--- | :--- | :--- |
| `--package main` | `out/linklike-v6.5.4-arm64.apk` | `com.oddno.lovelive` | `18492` | 直接以主包名安裝的使用者 |
| `--package offline` | `out/linklike-v6.5.4-offline-arm64.apk` | `com.oddno.lovelive.offline` | `18493` | 欲保留手機既有官方版本、獨立並存安裝的使用者 |

## 核心特色

* **四語系系統文字切換與社群翻譯架構**：單一 APK 內建 `日本語 / English / 简体中文 / 繁體中文`，依系統語系自動切換，亦可在離線控制台隨時切換並即時反映於遊戲畫面。APK 內含雙引擎（`UnityEngine.UI.Text` ＋ `TextMeshPro`）開源補字字型與 Fallback 設定，零豆腐塊且完全不更動既有 `30.52 GiB` `v6.5-assets`。歡迎查閱 [翻譯貢獻指南](TRANSLATING.md) 與 [名詞規範](locales/glossary.md) 提交 PR。
* **首次啟動引導＋多連線高速分塊下載器**：首次開啟若裝置尚無本機資源包，會主動彈出離線控制台導覽，提供「核心精選（7 包・5.63 GiB）」、「全部 30 包（30.52 GiB）」或「暫不下載先邊玩邊載」三種選擇。下載引擎採 **32 連線（最高可調 48）Work-Stealing 平行分塊（4 MiB 動態分塊＋慢連線自動熔斷重試＋512 KiB 緩衝直寫內部快閃記憶體＋背景獨立 SHA-256 校驗＋302 單飛轉址快取）**，同 `x.y` 版本共用 `v6.5-assets` 資產 Release，支援精準整批進度條、實時網速／剩餘時間估算與斷點續傳。
* **30 個模組化語意資源包與內建離線下載器**：依官方資產結構自然劃分為「核心與介面」、「卡片與 3D」、「音樂與語音」、「影片與演出」四大類共 30 包（每包 144 MiB ～ 1.94 GiB）。可於遊戲內離線控制台一鍵下載「核心精選」、單獨下載特定模組，或下載完整 30.52 GiB 離線包，全程支援斷點續傳、SHA-256 校驗與多鏡像自動備援。
* **單一融合紀念體驗**：保留官方最終版全套紀念內容（65 首 Home BGM 播放器、卡片鑑賞頁 MiniChara Spine、貼紙 `スクフェス` 分頁、製作名單與權利表記），同時完整還原營運時期全部互動機能（頂部 `Chapter RANK SS` 傳送門、`?` 快速手冊、首頁左上「初心者ミッション」、個人檔案雙頁 `フレンドカード設定` 助戰卡切換、成員粉絲等級 5 類細項與排行榜、完整 7 日登入獎勵流程）。
* **融合頂欄與五鍵底欄**：
  * 頂欄預設顯示時間／電量／`?` 快速手冊、`Chapter RANK SS` 與 `BGM Selector` 並排、精簡玩家名稱欄與右上角 `OFF-LINE` 圖標（隱藏原版 SIsCa 餘額）。
  * 底欄由左至右固定為「返回、Sticker、漢堡排選單（含原生 `=` ↔ `X` 展開動畫）、Member、Home」。
* **零紅點與全任務完成預設**：所有常駐、每日、每週、主線、限定、新手、音遊任務與禮物盒預設皆為已完成且已領取，搭配原生層紅點抑制 Hook，全介面預設不出現提示紅點。
* **完整全玩法與本機存檔**：
  * **活動紀錄（Story ADV）**：解鎖全 46 期、398 話 3D 劇情與語音。
  * **成員與圖鑑**：收錄全 549 個可遊玩卡片系列（涵蓋 R／SR／UR／mSR／mUR、9 張 LR、26 張 DR、17 張 BR、連動 UR 與成員頁多人合卡歸屬顯示）、18 位角色語音與演出動畫、236 首樂曲、5,265 種貼紙、95 種表情貼與 197 篇四格漫畫。
  * **音遊（スクールアイドルショウ）**：全 154 首譜面（617 張難度譜面）、10 組卡組與 22 位 NPC 助戰，並已根治 Home BGM 與音遊試聽／打歌的播放衝突。
  * **歷史轉蛋與學園偶像舞台**：預設開放全 215 期歷史卡池（期限延展至 9999 年永不過期），依開池時間由新到舊排列，自動依主資料時間軸與卡片屬性推導各期卡池內容與 UR 確定保底；支援 Standard／Dream／Daily／Grade／Music Learning 全關卡出擊與結算存檔。
* **全等級預設封頂與時鐘模式**：帳號 `Fan Lv. 9999`、各成員粉絲等級 `999`、全樂曲熟練度 `Lv. 50`、舞台階級 `LOVELIVE Tier 1000`、音遊 `LL100` 與全 549 張卡片預設直接封頂（可於控制台開關）；遊戲時鐘預設固定於關服紀念日（`2026/06/30 10:00`），並可免重啟切換為跟隨裝置即時時間或自訂日期時間。
* **內建原生離線控制台**：直接於遊戲內開啟（標題選單、漢堡排「メニュー」或頂欄 `OFF-LINE` 圖標，亦可透過 `http://127.0.0.1:<port>/ui` 存取），提供語意資源包下載／移除與鏡像管理、頂欄與時鐘即時切換、215 個歷史卡池篩選排序搜尋置頂、等級封頂開關、Home BGM 模式切換、玩家資料編輯與 SQLite 存檔（`.db`）匯出／還原。

## 資產讀取模式（自動優先切換）

| 優先順序 | 模式 | 適用情境 | 手機空間 |
| :--- | :--- | :--- | :--- |
| **1（本機快取）** | App 熱快取 `files/D/` | 凡遊玩／瀏覽過一次的資源自動永久留存 | 按遊玩範圍累積 |
| **2（本機分包）** | 語意資源包（或舊版 `assets_00..07.llpack`） | 透過控制台下載至 App 私有目錄（免權限），或手動放至 `/sdcard/Download/LinkLikeOffline/`（須開所有檔案存取權限） | 自選 0.14 ～ 30.5 GiB |
| **3（區網）** | 區網資產伺服器（`lan_asset_server.py`） | 居家 Wi-Fi 或 USB 連線，電腦零複製直接提供 | 僅按需熱快取 |
| **4（雲端預設）** | 遠端語意包 HTTP Range 邊玩邊載 | 安裝 APK 後開機即玩，自動從遠端鏡像抓取單檔片段並快取（支援多鏡像備援） | 僅按需熱快取 |

## 快速開始

### 一般玩家安裝

1. 前往 [Releases](https://github.com/hot-YUser/linklike-offline/releases/latest) 下載任一 APK（`linklike-v6.5.4-arm64.apk` 或獨立並存版 `linklike-v6.5.4-offline-arm64.apk`）。
2. 安裝至 `arm64-v8a` Android 裝置並直接開啟，首次進入會主動彈出離線控制台，可立即以多連線高速下載核心精選／完整離線包，或關閉後直接邊玩邊載。
3. 若想完整斷網離線，開啟遊戲內「離線控制台 → 語意資源包與離線下載」，依需求下載「核心精選」、指定分類或全部 30 包即可。

### 從原始歸檔自行建置

需要 Python 3.9+（含 `sqlcipher3`、`UnityPy`、`fonttools`）、Java 11+、Android SDK（`android.jar`、`d8.jar`、`zipalign`、`apksigner.jar`）、Android NDK r27+（編譯 `libv65hook.so`）與 `apktool.jar`。

```bash
# 1. 建置雙包名 APK（內嵌語意索引與 SHA-256 清單）
# （選填：LINKLIKE_KEYSTORE / LINKLIKE_KS_PASS / LINKLIKE_KEY_PASS 指定簽章金鑰）
python3 tools/build_apk.py \
  --package all \
  --archive /path/to/lovelive_archive

# 2. 產出 30 個語意 .llpack 資源包與 pack_manifest.json
python3 tools/pack_assets.py \
  --archive /path/to/lovelive_archive \
  pack \
  --out-dir /path/to/LinkLikeAssets

# 3. 自動化回歸驗證
python3 tools/verify_release.py \
  --archive /path/to/lovelive_archive \
  --package all \
  --verify-assets
```

## 目錄結構

* `locales/`：四語系（`ja` / `en` / `zh-CN` / `zh-TW`）模組化 JSON 翻譯庫與術語規範（[TRANSLATING.md](TRANSLATING.md)）。
* `native_hook/`：零外部相依的 AArch64 原生 Inline Hook 與即時翻譯查表模組（`arm64_hook.h`、`il2cpp_v600_addrs.h`、`v65_hook.cpp`、`v65_i18n.{h,cpp}`），以 `-static-libstdc++` 靜態連結編譯為 `libv65hook.so`。
* `android_server/`：內嵌 Java 本機 HTTP/1.1 伺服器、四語系管理（`I18nManager.java`）、遠端 HTTP Range 路由（`AssetRouteHandler.java`）、斷點續傳分包下載器（`PackDownloadManager.java`）、JNI 橋接（`NativeBridge.java`）與原生 WebView 控制台（`OfflineConsoleActivity.java`）。
* `tools/build_apk.py`：統一雙包名建置與內嵌語意索引、翻譯庫與補字字型封裝腳本。
* `tools/pack_assets.py` / `tools/pack_manifest.json`：30 個語意資源包打包工具與公開校驗清單。
* `tools/lan_asset_server.py`：區網零複製即時串流伺服器。
* `tools/i18n_extract.py` / `tools/i18n_check.py` / `tools/i18n_pack.py`：翻譯基準萃取、CI 格式／標籤／佔位符校驗與執行期索引編譯腳本。
* `tools/patch_unity_data.py`：修補 `data.unity3d` 的 26 處隱藏 UI 節點、3 處底欄五鍵排序與雙引擎開源 CJK 字型補齊（含 Round-Trip 校驗）。
* `tools/gen_init_data.py`：生成公開零個資 SQLCipher 資料庫與含 54,507 筆 `AssetSizes` 的唯讀 `masterdata_ro.sqlite`。
* `tools/patch_metadata.py`：改寫 `global-metadata.dat` 連線端點指向本機對應埠。
* `tools/verify_release.py`：自動化回歸檢驗腳本（涵蓋 SQL／549 卡、API 契約、Zero-PII、靜態 `libv65hook.so` ELF 與 JNI 符號、內嵌語意索引與 `< 2 GiB` 分包校驗、`AssetSizes`、Unity 五鍵排序、簽章與 54,508 筆資產完整性）。
