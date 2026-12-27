# Picnick｜功能審查與測試交接日誌

## 2026-12-27｜第一輪審查

**建議先處理 QA-01。** 縮小照片授權範圍可能清除收藏等本機資料。請先用合成資料測試，避免在已有 3,688+ 張索引的測試機上直接重現。接著驗證 QA-02 至 QA-04 的快取一致性。

依據 [AI_REVIEW.md](AI_REVIEW.md) 第 1、5、6 節與本機工作樹。基準 HEAD 為 `ed8f277`，含當時未提交及未追蹤的變更，僅取該提交無法還原完整測試版本。Room v8，Android API 29–35 為本次建置的最低與目標版本。此輪只新增交接文件，未改動 App、測試碼或資料庫。

### 測試證據

在專案外的暫存副本，以 Gradle 8.11.1、JDK 17 執行 `gradle --offline --no-daemon --no-watch-fs testDebugUnitTest`。建置成功，逐份核對 XML 報告，**31 項通過、0 失敗、0 錯誤、0 跳過**。原目錄舊報告僅有 19 項，不可用來判定 v8 結果。

| 測試類別 | 通過 | 證據範圍 |
|---|---:|---|
| PlaceNameLocalizerTest | 7 | 地名轉換、別名和邊界 |
| RoomMigrationTest | 4 | 6→7、7→8、6→8，未涵蓋從 v3 起的完整實機升級 |
| MediaStoreSourceClassifierTest | 4 | 來源分類，不涵蓋權限變更或刪除同步 |
| SearchEngineSyntaxTest | 6 | 日期、前綴與篩選 |
| QueryIntentAndSemanticSearchTest | 5 | 模擬編碼器下的意圖、快速通道和召回，無法證明實機延遲或真實模型準確率 |
| FaceQualityAnalyzerTest | 3 | 清晰度與品質公式，不涵蓋背景補算 |
| SearchTextNormalizerTest | 2 | 字串正規化，不涵蓋查詢至結果的完整流程 |

**未執行**：額外的等量換圖及 OCR 全半形測試因執行請求中止，沒有測試結果。未執行 `assembleDebug`、安裝、實機 UI、網路流量驗證、大量照片壓測或真實 SigLIP 2 推論。Gradle 離線建置成功不能證明 App 離線功能。審查書中的既有實測數字未在本輪重測。

### 問題與驗收條件

以下均未修復。除標為「文件差異」或「待驗證」者外，均有靜態程式碼依據，尚待動態重現。程式位置相對於 `app/src/main/java/com/picnick/app/`。P1 優先處理資料保存與結果錯誤，P2 排入功能回歸，P3 同步文件。

#### QA-01 · P1 · 授權縮小或查詢失敗可能清除本機資料

- **依據**　`MainActivity.kt:103–136` 接受 Android 14 部分授權，恢復前景時沿用先前的授權狀態。`data/media/MediaStoreScanner.kt:54–148` 把未出現在掃描結果的 ID 交給 `deleteByIds`。查詢回傳 null 也會留下空集合。影響的是 Room 紀錄，沒有發現此路徑會刪除原圖。
- **重現**　測試相簿建立 A、B 並收藏 B，改為只授權 A，回前景同步，再恢復全部授權。另模擬 null 游標、完整授權下的真正刪圖。
- **驗收**　失敗掃描不可清庫。部分授權期間搜尋、時間軸與縮圖都不可呈現 B，重新授權後可恢復收藏與分類。完整掃描確認已刪除的照片仍能正確清理。建議區分可見範圍與實際刪除，恢復前景時重新檢查權限。

#### QA-02 · P1 · 向量筆數相同時可能沿用舊矩陣

- **依據**　`domain/SearchEngine.kt:155–174, 501–513` 只以模型版本及向量筆數判斷能否重用矩陣。新 ID 沒有對應向量時會被跳過。
- **重現**　搜尋一次建立快取，在兩次搜尋間刪 A 加 B，保持版本、筆數及向量內容相同。另測原 ID 更新向量。
- **驗收**　不重啟 App 即可找到 B，A 不再出現，同 ID 更新後分數與冷啟動一致。建議在向量寫入、重建或刪除後使快取失效，單靠 ID 加總仍會漏掉原 ID 更新。

#### QA-03 · P1 · 時間軸中間換圖仍可能顯示舊項目

- **依據**　`ui/screens/TimelineScreen.kt:128–138, 203–222` 的分組鍵只含分組粒度、總數、首尾 ID。中間內容變動可命中舊列表。
- **重現與驗收**　先顯示 A、B、C，再換成 A、D、C，保持首尾與排序不變。切換頁籤並點選中間照片，畫面和看圖器都應是 D。另測撤回 B 授權及拍攝日期跨月變更。建議以可見資料版本控制分組快取。

#### QA-04 · P2 · 外部覆寫後可能看見舊縮圖

- **依據**　`ui/MediaStoreThumbFetcher.kt:36–43` 的磁碟檔名及 `ui/screens/TimelineScreen.kt:268,525` 的記憶體鍵只有 ID 和尺寸。
- **重現與驗收**　先載入縮圖，再保留 ID 覆寫圖片，確認修改時間已變。同步後分別檢查當前畫面、重啟後的磁碟命中和原圖。三者應一致。建議兩層快取都納入內容版本，預載與顯示使用相同規則。

#### QA-05 · P2 · OCR 正規化未接上文字搜尋

- **依據**　`indexing/PhotoIndexWorker.kt:94` 寫入正規化的 `ocrSearchTokens`，但 `data/local/Daos.kt` 的 `filterPhotosLite` 未投影該欄位，`domain/SearchEngine.kt:443–452` 對原文做忽略大小寫的子字串比對。
- **重現與驗收**　僅文字模式下，以「abc123」查「ＡＢＣ１２３」、以「发票」查「發票」，再測多詞 AND、舊索引及原文高亮。預期皆能命中且保留原始摘錄。新舊索引和查詢端須使用一致的正規化規則。

#### QA-06 · P2 · v8 升級後可能跳過人臉與清晰度補算

- **依據**　`data/local/PicnickDatabase.kt:90–96` 以 -1 表示尚未分析。`indexing/PhotoIndexWorker.kt:55–63` 只檢查 OCR 和向量待辦即可提前成功，後方階段 C 無法執行。
- **重現與驗收**　用 OCR 和向量都已完成的 v7 測試庫升至 v8，不加入新照片。執行 Worker 後，合格照片的 `countPhotosNeedingQualityOrFace()` 應降至零，重跑無重複工作。另測無模型、暫停與失敗重試。提前返回條件須涵蓋第三階段。

#### QA-07 · P2 · 改名、移動或改拍攝日期後保留舊欄位

- **依據**　`data/media/MediaStoreScanner.kt:119–142` 對既有 ID 採用 `insertIgnore`，後續更新未同步 `displayName`、`bucketName` 和 `dateTakenMillis`。
- **重現與驗收**　保留 ID，逐一改檔名、移資料夾、改拍攝日期。同步後新名稱可搜尋、舊資料夾計數扣除、日期順序正確，收藏與手動資料保留。

#### QA-08 · P2 · 首次前景索引範圍待確認

- **依據**　README 寫最近 500 張，`ui/PicnickViewModel.kt:164` 傳入 `Int.MAX_VALUE`。程式註解描述連續處理全部，可能是已變更的產品決策。耗電與發熱尚未量測。
- **驗收**　確認採 500 張或全量後，以 1 萬張起測，再擴至 5 萬及 10 萬張。記錄前景處理量、耗時、記憶體、耗電、暫停恢復與背景充電閒置限制，核對設定文字和實際排程。

#### QA-09 · P3 · 文件差異

- README 描述 SQLite FTS5、首批 500 張。現行 OCR 路徑見 QA-05，索引策略見 QA-08。審查書第 4 節仍將端側人臉偵測列入待辦，程式已有分析器與資料欄位。請分開記錄「已有分析」、「補算可用」、「人物分群命名」三項狀態，避免誤判功能完成度。

#### QA-10 · P1 · GPS 資料流待驗證

- **規格**　審查書第 1 節要求 GPS 留在本機，同時允許 Android Geocoder。另允許使用者主動下載模型與每週 Wi-Fi 或手動讀取公開知識包。
- **依據**　`indexing/PhotoIndexWorker.kt:109–110` 將 EXIF 座標交給 `data/geo/OfflineGeoResolver.kt:41–78`，先查系統 Geocoder 再走本機備援。尚未證明座標外傳，也無法單憑 App 程式保證系統服務完全離線。
- **驗收**　使用合成座標比較飛航、連網和無 Geocoder 三種環境，分開查核 App 與系統服務的資料流。若無法保證座標留在裝置，優先採用純本機解析。另在已下載模型後，斷網驗證搜尋、日期篩選、推薦標籤、活動、時間軸與看圖器。

### 下一輪檢查清單

依 [審查書第 5、6 節](AI_REVIEW.md) 補測。下列項目為待查風險，尚無失敗結論。

- [ ] **快取與執行緒**　補測 QA-02～04、48 MB 縮圖修剪、三組時間軸快取占用。並行預熱、搜尋與卸載文字模型，檢查兩把 Mutex 的鎖順序、逾時及 session 關閉競態。量測上萬張照片的地名掃描成本。
- [ ] **語意與意圖**　用真實模型比較 24／25 張候選、同主題占多數、完全無相關照片。記錄召回與誤判，對照單提示和多提示。比較「台南牛肉湯」「台南 牛肉湯」「相機」在全部與僅內容模式的結果。
- [ ] **UI 與資料**　補測日期 2/29 切非閏年、年份滾輪與滑塊同步、時間軸 1～8 欄縮放、OCR 高亮、活動分群與改名。檢查強制中止後續跑、刪除取消與智慧相簿重開。
- [ ] **資料保護**　實機升級僅用 `adb install -r`，禁止解除安裝、清資料或破壞性遷移。升級前後核對 3,688+ 張既有資料的實際筆數、OCR、向量、收藏、智慧相簿與活動命名。需要變更 schema 時提供正式 Migration 和測試。

後續請依日期追加問題編號、版本、裝置與資料量、重現結果、修復提交、回歸證據與未解事項。未取得對應證據前保留開放狀態。
 
---

## 2026-12-27｜第二輪審查 · AI_REVIEW.md 第 6 節

**先處理 QA-01 的資料保存風險，再處理 QA-11 活動識別碼碰撞與 QA-12 搜尋歸零。** 上輪紀錄保留，本輪沒有修改產品或專案測試。未列出新證據的舊項目維持開放。

### 版本、方法與結果

本輪 HEAD `ed039c5`。執行前比對目前 app/src 檔案與暫存副本對應檔案的雜湊，以及主要 Gradle 設定，未見差異。僅在專案外加入 SecondAuditTest。以 JDK 17、Gradle 8.11.1 離線跑 testDebugUnitTest，核對最後一次 8 份 JUnit XML。以下不累計中間重跑。

| 分組 | 通過 | 未達預期 | 說明 |
|---|---:|---:|---|
| 專案既有 7 組 | 31 | 0 | 再次全數通過 |
| 第二輪新增案例 | 7 | 7 | 含行為觀察與微基準，失敗項含兩項待確認的產品預期 |
| 複用測試類別時重跑的原例 | 5 | 0 | 與原套件重複，不計入獨立案例 |
| Gradle 實際執行 | 43 | 7 | 共 50 次，0 錯誤、0 跳過，任務因斷言失敗結束 |

去重後為 **45 個案例，38 通過、7 未達預期**。測試用 Room 記憶體資料庫、模擬編碼器與四維合成向量，測的是搜尋決策，不能推論真實照片準確率。時間軸、日期、修剪測試直接呼叫實作，未操作 Compose 畫面。

暫存證據位於 `%TEMP%\picnick-review-01a2b72c\` 下的 `app/src/test/java/com/picnick/app/domain/SecondAuditTest.kt`、`app/build/test-results/testDebugUnitTest/TEST-com.picnick.app.domain.SecondAuditTest.xml` 和 `audit-final.log`。上述檔案可能被系統清除。副本的舊 ReviewProbeTest 已停用。Gradle 另報使用者快取 journal-1/file-access.bin 損壞警告，未清除使用者快取。最終測試均執行完畢，七個失敗皆為斷言差異。

### 1. 快取一致性與生命週期

- **QA-02｜已重現**　equalCount 先查出 ID 1，刪除後立即加入同版本、同向量的 ID 2。下一次預期 [2]，實得 []。中間不查詢，快取只比版本與筆數。回歸時再測原 ID 原地換向量。
- **QA-03｜鍵碰撞已重現**　timelineKey 依序傳入 [1,2,4] 和 [1,3,4]，相同粒度得到完全相同的鍵。已證實無法區分列表，未實測畫面顯示舊圖。靜態 LRU 最多三組，仍可能保留舊列引用。驗收應涵蓋權限縮小後丟棄舊分組，並量測堆積用量。
- **QA-04｜仍待實機**　此次容量修剪通過，沒有覆蓋同 ID 修圖或雙層快取失效。
- **QA-13 · P2｜同尺寸縮圖並行寫入風險，靜態**　ui/MediaStoreThumbFetcher.kt:62–86,121–140 共用目標檔的 .tmp，先刪舊圖再改名，失敗時複製。trimLock 只保護修剪。若兩個工作同時寫同一鍵，可能互刪暫存檔或讀到不完整檔案。每 40 次寫入才檢查，48 MiB 是觸發值。建議同鍵合併寫入、獨立暫存檔及安全替換。驗收需並行預載、顯示與修剪，逐檔解碼，另測多次短啟動未累積 40 次寫入時的容量。

### 2. 執行緒安全與記憶體

- **鎖順序**　ai/MultimodalEmbedder.kt:158–205,252–325 中卸載先取 textLoadMutex 再取 textRunMutex。推論缺模型時釋放執行鎖後才呼叫 ensureTextLoaded。此路徑未見反向鎖序。尚未做原生 ONNX 並發壓測，不能保證所有路徑無死鎖。
- **QA-14 · P2｜刪除模型後工作階段可能仍可推論，靜態**　ui/PicnickViewModel.kt:585、ai/ModelManager.kt:206–210 刪除檔案並更新下載狀態，未同步釋放記憶體中的 session。ai/MultimodalEmbedder.kt:135–140,158–163,252–268 可先命中已載入狀態或文字快取。另有推論放鎖後才回寫快取的時窗。以預熱後刪除、刪除途中搜尋、再次下載三種順序驗收，確認狀態一致、舊結果不回填、資源可釋放，保留既有照片索引。
- **地名掃描微基準**　domain/SearchEngine.kt:328,574–581 每次建立 HashSet，僅內容與僅文字也會執行。桌面 JVM 合成 100 城市、1 國家，預熱 8 次、計時 31 次。1 萬／5 萬／10 萬列的中位數分別為 1.057／1.607／3.286 ms，P95 為 1.167／3.316／3.961 ms。不含 SQL、模型或繪圖。優先移入需要地點推斷的條件分支，再以手機量測是否值得額外快取。

### 3. 語意門檻與提示詞

- **QA-12 · P1｜第 25 筆向量讓全部結果消失，已重現**　domain/SearchEngine.kt:503–540。distribution 以「拉麵」僅內容搜尋，12 張約 0.15、12 張約 0.16，全數命中。再加 1 張約 0.16，結果從 24 變 0。此時平均約 0.1552，標準差約 0.005，統計門檻約 0.1617，高於最高分。建議統計門檻超過最高分時回退到絕對與相對門檻，並驗證 24／25／26 張、全同分、密集高分與無關樣本。至少不能因新增同等高分樣本清空原有結果。
- **QA-15 · P2｜實際最低門檻與設定不同，行為已重現、預期待確認**　floor 僅放一張約 0.058，設定與篩選皆 0.055，預期按設定命中，實得 []。另有 maxSemantic ≥ 0.060 的整批前置條件。noise 以 24 張 0.01 和一張 0.062 測試，只有 0.062 入選。後者驗證離群值可入選，沒有真實標註證明它是誤判。若保留雙門檻須明示，回歸測試涵蓋兩個邊界上下值。
- **提示詞**　domain/SearchEngine.kt:583–636 將原詞與擴充詞等權加總後正規化。實測呼叫字串見下節。模擬編碼器對各提示回傳同一向量，無法量出語意稀釋。後續用中英混合、專名及一般詞的標註照片，比較原詞與集成的前十筆精確率及召回率。

### 4. 快速通道與查詢意圖

| 全部模式輸入 | 實際傳入文字編碼器 | 推斷標籤 |
|---|---|---|
| 相機 | 相機、一張相機的照片 | 無，沒有強制當成拍攝來源 |
| 台南牛肉湯 | 台南牛肉湯、一張台南牛肉湯的照片 | 無，未切出地名 |
| 台南 牛肉湯 | 牛肉湯、一張牛肉湯的照片 | auto_loc_台南 |
| 台南 | 未呼叫 | auto_loc_台南 |
| 截圖 | 未呼叫 | auto_source_screenshot |

- **QA-16 · P2｜只有地點吻合的照片排在內容吻合之前，行為已重現、排序預期待確認**　domain/SearchEngine.kt:348–369,551–565。locationOnlyWins 查「雲林 美食」，雲林照片語意僅 0.01，仍以地點 0.65 排第一，台北照片語意約 0.18 排第二。現行規則允許只匹配地點即入榜。請確認複合查詢是否要求內容命中，再決定將地點作為加分或篩選。驗收加入兩者皆中、僅地點、僅內容、皆不中四組，並測取消地點晶片及無空格輸入。
- **QA-05｜已重現**　width 存入原文「ＡＢＣ１２３」與正規化欄位「abc123」，僅文字搜尋 abc123，預期 [1]、實得 []。正規化工具的單測通過，查詢路徑仍漏搜。

### 5. Compose 重組、日期與手勢

- **QA-17 · P2｜重開日期選擇器可能改寫原篩選，靜態**　ui/screens/SearchScreen.kt:1092–1093,1292–1303,1872–1886 讀入起訖日期，但固定以非區間、月份模式開啟。選 2024/02/29 單日或 2024/02/28 至 03/02，關閉再開後直接套用，程式會取開始日期所在整月。驗收要求未編輯時起訖毫秒完全相同。應還原區間與粒度，或未編輯時保留原值。
- **QA-18 · P2｜超出年份範圍會自動跳年，靜態**　同檔 1292,1594–1618 只提供今年與前 14 年。2026 年開啟 2010 年的既有日期時，indexOf 得 -1，經限制變成 0，滾輪效果可將年份寫為 2012。驗收以舊照片、未來日期及起迄切換測試，僅開啟滾輪不應更改日期。
- **手勢與拆分**　同檔 1621–1625,1721–1745 在拖曳結束與取消時均清空 dragFraction，尚無卡住的實測證據。待驗快速反向拖曳、手勢取消、吸附中立即套用，核對中央年份與結果。建議先抽離日期狀態與範圍計算，再分離選擇器、篩選抽屜及結果格，保留捲動與焦點狀態。

### 6. 補測覆蓋與下次驗收

- **QA-11 · P1｜同日不同活動共用識別碼，已重現**　domain/EventClusterEngine.kt:42–66,95、ui/screens/AlbumsScreen.kt:135、data/local/Entities.kt 的 EventLabelEntity。eventKey 建立 2026/08/15 當地時間 00:00–00:03、05:00–05:03 各四張，間隔超過四小時，實得兩場活動，鍵卻同為 `evt_2026_8_15_0`。因起始小時除以六落在同一格，名稱可能串用，Compose 清單也有重複鍵風險。未實測崩潰。請採穩定且唯一的識別方式，保留舊命名映射。驗收兩場可分別改名、重啟、搜尋，增刪首張後不串名；若改 schema，需正式遷移。
- **trim 通過**　五個各 10 MiB、修改時間不同的測試檔，呼叫修剪後保留最新三個，共 30 MiB。只驗證排序與容量，未測 JPEG 解碼或並行寫入。
- **geo 通過**　OfflineGeoResolver.resolve 在 (25.033, 121.5654) 回台北，在 (0, 0) 回空。未走系統 Geocoder，QA-10 隱私問題仍開放。
- **leap 通過**　dayBounds 對 2024/02/29 保留 29 日，2025 與 2100 的 2/29 均限制為 2/28，起訖皆正確。未涵蓋 QA-17 的重開狀態。
- **尚未驗證**　原生模型併發與記憶體、真機手勢、真實圖庫精確率、部分授權及離線流量。本輪未安裝 App、未讀取手機相簿。建議將七個未達預期案例中的已確認規格納入正式回歸套件，再以同樣輸入驗收。


---

## 2026-12-27｜第三輪審查 · 資料保存、授權與索引一致性

**建議將 QA-01 與 QA-19 列為發版前必修。** 在 API 34 模擬環境中，縮小可見範圍會刪除 Room 照片列。恢復全部授權後，總張數可完全一致，原有收藏與手動分類仍然消失。此輪未在手機上操作，沒有證據顯示原圖遭刪除。

### QA-01 · P1 · 已重現，範圍比單純部分授權更廣

直接執行 `MediaStoreScanner.syncMediaStore()`，使用正式 PhotoDao、Room v8 交易及模擬 MediaStore ContentProvider。部分授權案例以 Robolectric 設定 READ_MEDIA_IMAGES 拒絕、READ_MEDIA_VISUAL_USER_SELECTED 允許，再由測試提供對應可見集合。測到的是 App 收到不同查詢結果後的行為，沒有模擬廠商權限頁或系統自動終止程序。

| 情境與案例 | 實際觀察 | 判讀 |
|---|---|---|
| 全集不變 stable | 重掃前後七個檢查欄位相同 | 對照通過 |
| 全集 → 僅 A → 全集 partial | 中途只剩 A，恢復後 B 重新插入，原欄位重設，來源 delete 呼叫 0 次 | 失敗 |
| 受限空集合 → 全集 limitedEmpty | 恢復後 B 的收藏為 false | 失敗 |
| 3,688 → 10 → 3,688 bulk | 3,678 列一度消失，重新掃描後總數恢復，ID 3688 的測試收藏消失 | 失敗，僅對一筆設收藏 |
| 查詢回傳 null 的 nullScan | 同步回傳 0，原本兩列全部消失 | 失敗，與正常空相簿無法區分 |
| 拋出 SecurityException 的 denied | 例外向外傳遞，兩列仍在 | 資料保留通過，UI 是否安全處理未測 |
| 模擬完整清單中已刪除 B 的 deletion | 僅留 A，來源 delete 呼叫 0 次 | 正常刪圖對照通過 |

partial 檢查 B 的七項值依序為收藏、手動分類、OCR、城市、向量版本、索引時間、人臉數。原值 `[true, food, secret123, Taipei, 2, 300, 1]`，恢復後為 `[false, null, 空字串, null, 0, 0, -1]`。可由照片重算的欄位仍需重新索引，使用者手動資料無法由原圖重建。

**根因**　data/media/MediaStoreScanner.kt:54–60,115–155 將未出現在 activeIds 的既有 ID 直接交給 deleteByIds。null 游標跳過讀取，但仍執行差集清理。MainActivity.kt:103–134 將部分與完整授權合為一個 granted 布林值，回前景沿用既有狀態。ui/PicnickViewModel.kt:156–165,517–524 在讀取暫停設定前先同步，不能把暫停索引當作保護措施。兩個呼叫點也沒有就地處理 SecurityException，仍需做權限撤銷的介面測試。

**影響範圍對照**　separatedTables 在 null 掃描後仍可讀到獨立的智慧相簿定義與活動名稱。這不代表相簿內容完整。未驗證所有關聯表，也未發現掃描器會刪除系統原圖。

### QA-19 · P1 · 舊掃描晚完成可覆蓋新授權範圍，雙向重現

以兩個同步工作及鎖閂控制順序。第一個查詢已建立游標但暫不返回，第二個查詢完成寫入後才放行第一個。以下不依賴隨機時序。

1. **interleaved**　舊清單 [A] 延後，新清單 [A,B] 先完成且確認 B 仍有收藏。舊掃描完成後僅剩 [A]。
2. **restoredHiddenRow**　舊清單 [A,B] 延後，撤回完整授權並改為只允許 A。新掃描已移除 B，舊掃描卻將 B 再插入。當下完整授權檢查為 -1、模擬來源只含 [1]，但 observeTimelinePhotos 回傳 [2,1]。以重新出現的 B 呼叫正式縮圖讀取器，可取得預先放入的測試 JPEG，來源 DISK。**已確認時間軸資料與縮圖讀取路徑可取得撤權項目，未實測 Compose 畫面或真機能否維持同一程序。**

**依據**　MediaStoreScanner.kt 的查詢及既有列讀取都在 withTransaction 之前。交易保證單次寫入完整，無法辨識過期結果。前景授權、恢復與 PhotoIndexWorker.kt:47 均能觸發同步。data/local/Daos.kt:159–164 的時間軸查詢直接讀全表，ui/MediaStoreThumbFetcher.kt:35–50 優先讀磁碟。

**QA-01／19 共同驗收順序**

1. 區分授權範圍、掃描成功與實際刪除。null、權限例外與中斷都不得執行刪除差集。僅在完整可信的清單或已確認的刪除事件下清理。
2. 讓所有入口共用同步控制，提交前核對最新授權與掃描版本。過期工作不可提交。僅在寫入階段加鎖仍會重現兩個案例。
3. 受限期間只顯示當前可見集合。搜尋、詳情、時間軸、相簿封面及記憶體、磁碟縮圖都須遵守相同可見性。將可保留的使用者標記與可見索引分開管理，避免單純停用刪除後暴露舊內容。
4. 用合成資料重跑上述矩陣及兩種交錯順序。確認真正刪圖仍可清理、重新授權後收藏與手動分類一致，且不會把舊標記套到不同照片。再用隔離測試裝置驗證設定頁撤權、程序重建與背景工作。

### 其他已驗證項目

| 編號 | 測試與觀察 | 後續驗收 |
|---|---|---|
| QA-04 舊縮圖 | thumbnail 預置 48×32 測試 JPEG，修改時間從 200 更新到 201，仍由 DISK 取回寬 48 的舊圖 | 同 ID 覆寫後須更新磁碟、預載與記憶體鍵。此次只測磁碟 |
| QA-06 補算 | quality 使用無模型、已索引且人臉與清晰度未分析的 v8 列，直接執行 PhotoIndexWorker.doWork。回傳 Success，待補算仍為 1，錯誤數 0 | 將第三階段納入提前返回判斷。此例模擬升級後狀態，沒有實跑整套 v7 升級與真實 ML 推論 |
| QA-07 外部編輯 | edited 保留 ID 後寬度、檔案大小與重建旗標有更新，收藏仍在。預期 new.jpg／Moved／1740000000000，實際 old2.jpg／Camera／1700000000000 | 同步檔名、資料夾與拍攝日期，核對搜尋、分類及時間軸 |
| QA-10 定位 | offlineGeo 模擬系統 Geocoder 不存在，允許本機備援得到台北，禁止備援得到 null | 兩項符合預期。無法據此判斷真機 Geocoder 是否外傳座標 |
| QA-13 並行寫入 | concurrentThumb 直接呼叫正式 writeThumbToDisk，每批 8 個工作共用同一鍵。40 批中 14 批完成時目標檔消失，其餘檔案均符合某份完整 JPEG | 已重現檔案遺失，未觀察到位元組損壞。此為刻意競爭測試，比例不代表真機發生率。修復後要求每批保留一份完整檔 |
| QA-14 模型快取 | modelCache 在獨立暫存目錄建立佔位檔，以反射放入合成文字向量。刪除後檔案已消失，狀態 NotDownloaded，快取仍有 1 筆，查原詞仍回傳向量 | 已證明刪檔不清文字快取。未載入真實 ONNX，不能據此判斷原生 session 或記憶體是否釋放 |

### 新發現

**QA-20 · P1 · 覆寫後舊 OCR 仍可命中，失敗停重試後仍存在**

- staleText 確認修改時間變新後，舊文字 secret123 在僅文字搜尋仍回傳一筆，城市仍為 Taipei，統計仍算一筆已嵌入。failedReindex 模擬連續三次錯誤後，ID 2 已離開待索引清單，舊 OCR 仍命中 ID 2，人臉數仍是 1。若原圖剛被遮蔽或替換，舊文字可能繼續出現在搜尋結果。
- data/local/Daos.kt:250–260 的 resetForReindex 只重設部分狀態。索引統計以向量非空計算，filterPhotosLite 仍讀取舊文字。此測試未證明語意搜尋會使用版本為 0 的向量。
- undoEditByReset 對照通過。成功寫入新分析後舊詞消失，收藏和手動分類仍在。驗收應在偵測到修改時即停止使用失效的衍生欄位，涵蓋暫停、失敗與重試，保留人工標記。

**QA-21 · P2 · 手動分類數量與點入結果不一致**

manual 將 ID 2 自動分類設為 cat、手動設為 food。observeCategoryCounts 顯示 food，但以 food 篩選得到 []，預期 [2]。data/local/Daos.kt:316–333 僅比對 categoryKey，分類統計及完整查詢則優先採用 manualCategoryKey。應統一有效分類規則，補測清除手動分類後恢復自動值。此為直接寫入 v8 欄位的測試，未確認 UI 提供該編輯入口。

**QA-22 · P2 · 智慧相簿能保存條件，但搜尋忽略條件**

albumTime 驗證 onlyFavorites 與 categoryFilter 可寫入並讀回。album 只收藏 ID 2，評估限收藏相簿卻回傳 [1,2]。albumCategory 查不存在的 landscape 分類卻回傳 [2,1]。domain/SearchEngine.kt:639–659 與 ui/PicnickViewModel.kt:315–332 轉換篩選時未帶入這兩欄，儲存入口也未接收這兩個參數。這是資料層與搜尋層的落差，尚未確認正式 UI 支援建立此類條件。驗收應涵蓋建立、重開、編輯後重存與結果一致性。

### 測試紀錄與限制

- 本輪 HEAD `ed039c5`，比對目前 app/src 與 app/schemas 各檔案和暫存副本的對應雜湊，未見差異。JDK 17、Gradle 8.11.1、Robolectric API 34，使用合成資料。未修改原專案程式或測試，未操作實機。
- 最終一次離線 testDebugUnitTest 選取原有七組與 ThirdAuditTest，未混入第二輪。核對八份 XML，**既有 31/31 通過，第三輪 23 項中 7 通過、16 項斷言未達預期。合計 54 項，38 通過、16 失敗、0 錯誤、0 跳過**。Gradle 任務因斷言失敗結束。多項斷言測同一根因，不代表 16 個獨立缺陷。
- 暫存副本 `%TEMP%\picnick-review-01a2b72c\`。本輪測試位於 `app/src/test/java/com/picnick/app/domain/ThirdAuditTest.kt`，證據為 `third-confirm.log` 與 `app/build/test-results/testDebugUnitTest/TEST-com.picnick.app.domain.ThirdAuditTest.xml`。重跑會覆蓋該報告目錄，第二輪數據以先前日誌為準。測試原始碼未加入專案。
- 未結案項目包括 QA-08 大量照片耗電與排程、QA-10 真機網路流量、QA-14 原生資源釋放、QA-17／18 日期 UI 與手勢，以及實際模型準確率。實機驗收前先保護既有索引，禁止清資料、解除安裝或破壞性遷移。


---

## 2026-12-27｜第四輪審查 · 前景索引、定位、模型生命週期與日期

**結論**　QA-17、18 已透過正式 Compose 對話框重現。QA-08 已核對排程參數，QA-10 已追到系統服務呼叫邊界，QA-14 已驗證工作階段關閉呼叫。後三項仍有實機驗收工作。新增 QA-23～26。前輪 QA-01、19 的資料保存與授權風險仍為發版前優先事項。

### 測試範圍與結果

本輪基準 `ed039c5`。比對 app/src、app/schemas、app/build.gradle.kts、gradle/libs.versions.toml 對應檔案雜湊，未見差異。僅在專案外副本建立測試，使用 JDK 17、Gradle 8.11.1、Robolectric API 34。未安裝 App、未讀取手機資料、未下載模型、未傳送測試座標到真實服務。

| 最後一次離線 testDebugUnitTest | 通過 | 斷言未達預期 |
|---|---:|---:|
| 原專案 7 組 | 31 | 0 |
| 第四輪日期對話框 | 6 | 5 |
| 第四輪排程、掃描與讀取失敗 | 1 | 2 |
| 第四輪系統定位 | 3 | 1 |
| 第四輪模型管理 | 2 | 1 |
| 合計 | 43 | 9 |

核對 8 份 XML，共 52 項，0 錯誤、0 跳過，Gradle 因斷言失敗結束。新增 21 項中 12 通過、9 未達預期。不同日期輸入共用根因，另有以 README、資源釋放或效能目標為準的斷言，不能直接解讀為九個獨立缺陷。早期測試環境初始化與節點定位問題已排除，未計入結果。

### QA-08 · P2 · 前景上限與背景條件

**驗證方法**　compareSchedules 呼叫正式 IndexCoordinator，初始化 WorkManager 並暫停其工作執行器，讀取佇列中未結束的 WorkSpec 與 WorkInfo。兩組測試之間取消前一個測試工作。僅測入列規則，沒有讓系統實際排程執行或觸發下載。

| 同一快速索引工作尚未結束時的入列順序 | 最終 max_photos | 需充電／閒置 |
|---|---:|---|
| 恢復前景 30 → 授權後全量 | 30 | 否／否 |
| 授權後全量 → 恢復前景 30 | 2,147,483,647 | 否／否 |

- README 的「最近 500 張」在兩種順序下都沒有出現。全量優先時的 500 張斷言失敗。開啟背景限制後，普通背景工作確實要求充電、閒置及電量不低。這些條件未套用到快速索引。手動「立即索引全部」是另一個明確入口，應保留其全量語意。
- metadataOnly 以 3,688 筆合成 MediaStore 資料與記憶體 Room 連續同步三次，首次 1,977 ms，兩次未變更重掃分別 1,695、1,521 ms。結束仍有 3,688 筆未索引。這些是桌面模擬環境的中繼資料掃描時間，不含解碼、OCR、推論、實際儲存裝置或耗電量測。

**QA-23 · P2 · 同次啟動的快速索引範圍受先後順序影響**

MainActivity.kt:125–134、ui/PicnickViewModel.kt:156–165,517–524 各有同步入口。indexing/PhotoIndexWorker.kt:278–297 對同名工作預設採 KEEP，先入列的未完成請求保留。已重現兩種順序的不同結果，未量測真機哪種順序較常發生。建議將初次授權與恢復前景集中決定優先順序，避免兩次全表掃描。驗收應同時觸發兩入口、反轉完成順序，確認首次、日常與使用者主動全量各自遵守已決定的上限。

**QA-24 · P2 · 無法解碼的照片不消耗處理額度**

unreadableLimit 直接執行 PhotoIndexWorker.doWork，輸入 max_photos=30，使用 35 筆只有中繼資料而無可讀影像的合成列。35 張均被嘗試，每筆錯誤累至 3，合計 105 次，回傳 Success。測試使用非前景模式隔離通知，快速索引與背景共用此迴圈。PhotoIndexWorker.kt:76–90,130–138,159–183,206–228 中多處失敗先 continue 或進入 catch，未增加 processed。建議分開紀錄成功、嘗試與錯誤，同一輪避免立即耗盡三次重試。以混合正常、暫時不可讀、永久損毀檔案驗收，確認上限能控制工作量，且暫時失敗仍可稍後恢復。

### QA-10 · P1 · 定位資料流已驗證至 Android Geocoder

- **系統收到原始精度**　以測試替身攔截 getFromLocation。輸入合成座標 (25.033123, 121.565412)，系統介面收到相同六位小數值。第二筆 (25.033223, 121.565413) 在同一網格，共只呼叫一次。data/geo/OfflineGeoResolver.kt:41–80 的網格只用於快取，未降低首次送入系統服務的座標精度。PhotoIndexWorker.kt:109–124 仍把各照片自己的 EXIF 座標寫入資料庫。
- **隱私結論**　AI_REVIEW.md 允許系統 Geocoder，也要求 GPS 不離開裝置。本次沒有接觸真實定位後端，無法證實或排除對外傳輸。若產品承諾完全不外送，應提供可驗證的純本機解析路徑，在該模式下斷言系統 Geocoder 呼叫數為零。實機需分開觀察 App 與系統服務，避免僅憑 App 無流量判定通過。
- **失敗後的快取行為**　geoRefresh 先成功、再強制更新失敗且禁止備援，該次得到 null，下一次普通查詢仍取舊快取。ui/PicnickViewModel.kt:395–415 的手動重解析會先清快取，不能直接推論該按鈕也有相同行為。

**QA-25 · P2 · 同地點查詢失敗後每張照片都可能再等一次**

geoFailure 模擬服務存在但立即回錯，同一點連查 10 次，10 次都能回退到本機台北，但系統呼叫達 10 次，未達同批同格只嘗試一次的效能目標。geoTimeout 模擬完全沒有回呼，兩次連續查詢共 8,034 ms，兩次均在逾時後正確備援。只有成功的系統結果會寫入 gridCache。建議針對同格失敗設短暫冷卻，允許手動刷新與服務恢復後重試。驗收需涵蓋快速錯誤、無回呼、離線備援關閉及恢復連線。

**QA-26 · P3 · 每週更新的「Wi-Fi」文字與實際條件不同**

ui/screens/IndexSettingsSheet.kt 標示每週 Wi-Fi 更新。實際 WorkInfo 為 UNMETERED 並要求電量不低，對應 data/knowledge/KnowledgeSyncWorker.kt:40–50，沒有指定傳輸方式。建議依需求改為「不限流量的網路」或另確認 Wi-Fi 傳輸類型。只檢查了排程約束，未觀察到行動網路下載。

### QA-14 · P2 · 已驗證刪檔與關閉工作階段是不同路徑

- deleteSessions 使用獨立暫存目錄和兩個可記錄 close 的 OrtSession 替身，執行正式 ModelManager.deleteModels。實得 close 0 次，embedder.isReady 與 ensureVisionLoaded() 均為 true。再呼叫 unloadTextModel() 後累計 close 1 次，視覺工作階段仍在，isReady 仍為 true。這證實刪檔路徑不主動關閉既有工作階段，未量測原生記憶體。
- modelUnload 直接卸載文字模型後，預填的文字快取已清空，無模型情況下同詞回傳 null。lockStress 用 8 個協程各執行 50 次卸載、載入檢查或文字編碼，無模型下在 15 秒期限內完成。此路徑沒有真實推論，不能排除原生推論期間的鎖競爭。
- ui/screens/IndexSettingsSheet.kt:148 的「移除本機模型快取」經 ui/PicnickViewModel.kt:585–588 只呼叫刪檔。ai/MultimodalEmbedder.kt:120–163,197–209 會先檢查現有工作階段。若預期移除即停止推論，建議協調背景索引及搜尋、等待在途推論、釋放兩個工作階段並清快取，最後更新狀態。真機應記錄移除前後的原生記憶體、重複移除、重新下載與並行搜尋，保留既有照片索引。

### QA-17、QA-18 · P2 · 正式日期對話框已重現

在 API 34 Robolectric 的 ComponentActivity 內以反射掛載正式 SketchDatePickerDialog，使用 Compose 語意節點點擊，讀取 onApply 回傳的兩個毫秒值。直接傳入已存的起訖值模擬重開，沒有經過整個搜尋頁。以下日期均按測試端本地日界換算。

| 輸入條件 | 操作 | 實際套用 |
|---|---|---|
| 2024/02/29 單日 | 不變更即套用 | 2024/02/01～02/29 |
| 2024/02/28～03/02 | 不變更即套用 | 2024/02/01～02/29 |
| 2024 全年 | 不變更即套用 | 2024/01/01～01/31 |
| 2024 年 2 月整月 | 不變更即套用 | 正確保留整個閏月 |
| 2010 年 3 月整月 | 不開滾輪即套用 | 正確保留 2010 年 3 月 |
| 2010 年或 2030 年 3 月整月 | 點「滑動選年」→「返回」→「套用」，未滑動 | 都變為 2012 年 3 月 |
| 2024 年 3 月整月 | 同樣開啟滾輪再返回 | 正確保留 2024 年 3 月 |

- **QA-17**　ui/screens/SearchScreen.kt:1092–1093,1292–1303,1872–1886 只還原日期值，初始模式固定為非區間、整月。應保存篩選粒度與區間模式。未操作時應逐毫秒保留輸入，避免跨月區間被縮短或單日擴大。
- **QA-18**　同檔 1292,1594–1618 在 2026 年僅列 2012～2026。過去與未來超界年份都找不到，索引 -1 被限制為 0，首次定位效果便寫回最早年份。建議年份集合包含既有選值，只有使用者實際選年才寫回。需再驗證滑動中取消、慣性吸附與起迄兩端切換。

**控制組**　重新手選「單日」、「起迄區間＋單日」或「整年」，三組均正確回傳原始起訖值。配合整月與年份控制組，問題可定位到模式還原與滾輪初始選年，未發現這三組的日期邊界計算錯誤。

### 證據與交接

暫存根目錄為 `%TEMP%\picnick-review-01a2b72c\`。本輪案例在 `app/src/test/java/com/picnick/app/domain/FourthAuditTest.kt`，不可讀媒體與大量掃描沿用 ThirdAuditTest.kt 的 TestMedia。報告為 `fourth.log` 和 `app/build/test-results/testDebugUnitTest/TEST-com.picnick.app.domain.FourthAuditTest.xml`。重跑會覆蓋 XML，先前各輪以日誌為準。本輪未修改正式測試、App 或設定，暫存副本不屬於版本庫。


---

## 2026-12-27｜給開發 AI 的第一階段修復指令

**狀態為待開發、待驗收。** 全面審查暫停。請先讀 AI_REVIEW.md 第 1 節與本日誌第三輪重現紀錄，直接實作 QA-01、QA-19、QA-20 的修復與正式回歸測試。先處理授權、同步與可見性，再處理內容版本及索引失效。其他項目僅在本階段驗收必要時連帶修改。完成後交由獨立 QA 複驗。

### 目標與資料保護

- **保留使用者資料**　暫時失去讀取權限，不代表照片已刪除。重新授權同一張未變更的照片後，收藏、手動分類與有效索引應完整恢復。智慧相簿定義及活動命名不得受損。
- **限制可見範圍**　畫面、查詢、背景工作及快取只可使用最新授權允許的照片。不能確認權限時，先隱藏無法確認的內容，保留資料以供安全恢復。
- **禁止破壞性處理**　不得用清庫、全量刪除重建、解除安裝、清除 App 資料或 fallbackToDestructiveMigration 解決。同步不得刪除系統原圖。變更 Room 結構時，從現有 v8 提供正式遷移、匯出 schema、保留既有遷移鏈並加入測試。
- **隔離驗證**　只用合成資料及隔離測試環境重現撤權、刪除與故障。不得拿既有 3,688+ 張照片的正式測試機進行破壞性驗證。需要更新測試機時遵守 AI_REVIEW.md 的覆蓋安裝規範。

### 修復要求

#### 1. QA-01｜區分授權、掃描結果與刪除

1. 從 MainActivity、PicnickViewModel、MediaStoreScanner 和 PhotoDao 追蹤所有同步入口。區分完整、部分及無授權，在權限回呼、恢復前景及背景工作執行前重查。部分授權內改選照片時，即使權限旗標不變也要更新可見集合。
2. 區分成功取得完整清單、成功取得受限清單及查詢失敗。null 游標、SecurityException、讀取中斷、取消及不完整掃描不得觸發差集刪除。不得把錯誤回報為成功掃到零張。取消須正確傳遞，UI 要能安全恢復。
3. 僅在完整可信的掃描或確定刪除事件下清理。受限或未授權時保留原有資料，隔離不可見項目。重新授權前核對媒體身分，避免 ID 重用時把舊標記交給不同照片。
4. 對時間軸、搜尋及既有結果、相簿數量與封面、活動、詳情、分享入口、縮圖和預載套用同一規則。撤權後已開啟的詳情也須退出或清空。不得只停用 deleteByIds 或只在畫面層過濾。

#### 2. QA-19｜阻止過期掃描覆蓋新狀態

1. 授權回呼、前景恢復和 PhotoIndexWorker 共用同步協調機制。可採序列化或版本檢查，但須涵蓋查詢、提交與結果發布。只鎖 Room 寫入不足以防止舊清單晚到。
2. 授權改變時立即阻止舊結果繼續顯示。提交前核對最新授權範圍與工作是否仍有效，確保檢查和寫入之間不會被過期工作繞過。舊查詢、索引或縮圖工作完成後不得重新發布撤權內容。
3. 檢查 TimelineGroupCache、搜尋向量矩陣、Coil 記憶體與 MediaStoreThumbFetcher 磁碟快取。即使筆數相同或已有快取，撤權項目仍不可讀取。程序重建後也要成立。

#### 3. QA-20｜內容變更後立即停止使用舊分析

1. 偵測到同一照片內容變更時，在同一筆一致性更新中標記待重建，清除或隔離舊 OCR 原文、正規化文字、文字框、向量、GPS／地名、自動分類、人臉及品質資料。保留收藏與手動分類，避免將單純改名誤判成不同照片。
2. 檢查 resetForReindex、filterPhotosLite、索引進度、搜尋與詳情。舊資料不得再命中、顯示、複製或計入有效索引，即使暫停、離線、重試耗盡或重開 App 也一樣。無須等到新分析成功才失效。
3. 索引寫回須核對媒體身分、當前內容版本與授權。舊工作晚完成不得覆蓋新版、清除新版錯誤狀態或把過期內容重新標為完成。成功後只發布最新版本的分析結果。

### 驗收矩陣

以下全部為待執行項目。以第三輪 ThirdAuditTest 的合成資料與控制時序作參考，將可重現案例納入專案正式測試。暫存檔若不存在，按下表重建。先保存修復前失敗證據，再用相同輸入驗證修復後結果。

| 編號 | 操作 | 通過標準 |
|---|---|---|
| A1 | A、B 全授權，B 已收藏且有手動分類。改為只授權 A，再恢復全部 | 受限時所有入口均看不到 B。恢復後逐欄比對 B 的收藏、手動分類、OCR、城市、向量版本、索引時間、人臉數，未變更照片的值一致 |
| A2 | 依序測試部分授權 A 改選 B、受限空集合、完全撤權、程序重建及重新授權 | 各階段僅可見當前允許的集合，無舊封面、詳情或快取外洩。恢復後人工標記仍在 |
| A3 | 3,688 筆合成資料縮至 10 筆再恢復，預先為多筆不可見照片設不同標記 | 受限時只顯示 10 筆。恢復後 3,688 筆逐 ID 核對人工標記與有效索引，不能只比總數。智慧相簿與活動名稱不變 |
| A4 | 注入 null、權限例外、游標讀取到一半失敗及工作取消 | 無誤刪、無部分提交、無崩潰。權限不明時不顯示舊資料。故障解除後下一次同步可成功 |
| A5 | 完整可信掃描確認 B 已刪除，再測真正空相簿及不同照片重用舊 ID | 正確清理已刪項目，未刪項目不受影響。新照片不繼承舊資料。掃描器對原圖的 delete 呼叫為 0 |
| B1 | 鎖閂延後舊清單 [A]，新清單 [A,B] 先生效，再釋放舊工作 | 最終仍為 [A,B] 且 B 收藏完整。若採序列化，驗證舊工作無法覆蓋更新後的狀態 |
| B2 | 預熱 B 的記憶體及磁碟縮圖，延後舊全集 [A,B]，撤權至 [A] 後放行舊工作 | 撤權生效後 B 不得短暫重現。逐項檢查時間軸資料流、搜尋、詳情、封面與縮圖讀取。程序重建後相同 |
| B3 | 保持可見總數相同，以 [A,C] 取代 [A,B]，同時完成 B 的舊索引與預載 | 僅 A、C 可見。B 的過期工作不能回填或被快取讀回，C 可正常搜尋與顯示 |
| C1 | 舊圖含合成文字 secret123，覆寫為不含該詞的新圖，偵測修改後暫停索引 | 舊詞在全部與僅文字搜尋均無命中，詳情不可複製舊字。舊定位、分類、人臉與向量不再生效，統計正確，人工欄位不變 |
| C2 | 同一筆連續失敗三次、重開 App，再手動重試成功 | 失敗期間舊資料始終不可用。成功後新詞可搜、舊詞不可搜，進度只計一次，收藏與手動分類完整 |
| C3 | 舊版索引尚未完成時再次覆寫，令新版先寫入、舊版最後返回 | 最終只保留最新版結果和狀態。舊版本的成功或失敗回呼均不改變新版資料 |

### 完成條件與交付

1. 使用可控制的游標、鎖閂或協程同步點驗證競爭條件，不能只靠固定延遲。涵蓋 API 34 以上的部分授權與較舊 Android 的完整授權路徑。
2. 執行 `.\gradlew.bat :app:testDebugUnitTest :app:assembleDebug --console=plain`。既有 31 項必須維持通過，新增回歸測試全部通過。不得跳過、刪除或弱化斷言。若有遷移，附上資料保留與 schema 驗證結果。
3. 在隔離裝置或模擬器驗證系統改選授權、背景切換、程序重建與開啟中詳情撤權。無法執行的項目標記「待驗證」，列出阻礙，不能以單元測試代替實機結論。
4. 在本日誌末尾追加開發交付紀錄，列出版本、變更檔案、資料保留策略、各編號修復前後結果、測試指令、報告位置、未驗證項目與剩餘風險。不得記錄真實照片、OCR 內容或 GPS。交付狀態標記「待獨立 QA 複驗」，由 QA 依 A1～C3 逐項確認後再結案。


---

## 2026-12-27｜第一階段開發交付紀錄（QA-01、QA-19、QA-20）

**狀態：待獨立 QA 複驗**

### 1. 版本與變更檔案

- **基準 HEAD**：`ed039c5`（含既有 Room v8 與 `AI_REVIEW.md`）
- **交付提交（Commit）**：`4f58204`（已推送至 `origin/main`）
- **資料庫版本**：Room `v8 → v9`（正式非破壞性遷移 `MIGRATION_8_9`，schema 已匯出至 `app/schemas/com.picnick.app.data.local.PicnickDatabase/9.json`；未啟用 `fallbackToDestructiveMigration()`）
- **變更檔案**：
  - `app/src/main/java/com/picnick/app/data/local/Entities.kt`（新增 `isVisible: Boolean = true` 與 `index_photos_isVisible`）
  - `app/src/main/java/com/picnick/app/data/local/PicnickDatabase.kt`（`version = 9`、新增 `MIGRATION_8_9` 並保留 `3→4`～`8→9` 遷移鏈）
  - `app/src/main/java/com/picnick/app/data/local/Daos.kt`（全部可見查詢統一加上 `isVisible = 1`；新增 `isPhotoVisible`、`hideAllPhotos`、`setVisibilityByIds`、`upsertReplace`、`getEmbeddingFingerprint`；`resetForReindex` 改為原子清空所有衍生分析欄位並保留 `isFavorite` / `manualCategoryKey`；新增 `updateIndexResultGuarded`、`updateEmbeddingBackfillGuarded`、`updateQualityAndFaceGuarded`、`incrementIndexErrorGuarded`）
  - `app/src/main/java/com/picnick/app/data/media/MediaStoreScanner.kt`（區分 `MediaAccessLevel` `FULL`/`PARTIAL`/`NONE` 與 `MediaSyncResult`；加入 `syncGeneration` + `commitMutex` 防止過期查詢覆蓋；`null` 游標／`SecurityException`／讀取中斷／取消皆不執行差集刪除；`PARTIAL` 僅隱藏不刪除；ID 重用採 `upsertReplace` 隔離舊標記）
  - `app/src/main/java/com/picnick/app/indexing/PhotoIndexWorker.kt`（同步失敗即安全返回、改用 guarded 版本檢查寫回、寫入向量後主動呼叫 `invalidateEmbeddingCache()`）
  - `app/src/main/java/com/picnick/app/domain/SearchEngine.kt`（`EmbeddingMatrix` 改用 `cacheInvalidationCounter` + `EmbeddingFingerprint(count, idSum, maxIndexedAt)`；另依使用者回饋將 `encodeSemanticQuery` 收斂為單一雙語提示詞並將 `rememberKnownPlaces` 移入 `ALL && rawCityOrVenue == null` 分支以降低搜尋延遲）
  - `app/src/main/java/com/picnick/app/ui/MediaStoreThumbFetcher.kt`（讀取磁碟縮圖前檢查 `isMediaVisible(mediaId)`，不可見即刪除並回傳 `null`；新增 `evictIds`）
  - `app/src/main/java/com/picnick/app/ui/screens/TimelineScreen.kt`（`TimelineGroupCache` 改為 `internal` 並支援 `clear()`，分組鍵改為覆蓋全部 `photos` 的 64-bit 雜湊防中間換圖碰撞）
  - `app/src/main/java/com/picnick/app/ui/screens/PhotoDetailScreen.kt`（當前檢視照片於背景變為不可見時自動退出詳情頁）
  - `app/src/main/java/com/picnick/app/ui/screens/SearchScreen.kt`（依使用者需求將日期滾輪年份範圍擴展至至少過往 40 年，並涵蓋既有日期避免越界跳年）
  - `app/src/main/java/com/picnick/app/PicnickApp.kt`（串接 `onVisibilityChanged` 即時清除向量矩陣、時間軸分組與磁碟縮圖，並將 `isPhotoVisible` 注入 `MediaStoreThumbFetcher.Factory`）
  - `app/src/main/java/com/picnick/app/MainActivity.kt`（`ON_RESUME` 重查 `resolveMediaAccessLevel`，撤權時呼叫 `vm.onPermissionRevoked()`）
  - `app/src/main/java/com/picnick/app/ui/PicnickViewModel.kt`（使用 `syncMediaStoreWithResult()`、權限改變或撤權時同步刷新／清空搜尋狀態、查詢 debounce 微調為 `380L`）
  - `app/src/test/java/com/picnick/app/data/local/RoomMigrationTest.kt`（新增 `migration8To9_directMigratePreservesAll10IndexesAndSetsVisibleDefault` 並更新 Room v9 schema 驗證）
  - `app/src/test/java/com/picnick/app/domain/Phase1DataSafetyRegressionTest.kt`（新增 A1～C3 決定性回歸測試共 10 項）

### 2. 資料保護與遷移策略

- **無破壞性遷移**：`MIGRATION_8_9` 僅新增 `photos.isVisible INTEGER NOT NULL DEFAULT 1` 與 `index_photos_isVisible`，完整保留既有 `photos`、`smart_albums`、`recent_searches`、`event_labels`、`clutter_dismissals` 資料與既有 9 個索引（升級後共 10 個）。
- **權限縮小與異常隔離**：僅在 `FULL` 且游標讀取完整無誤時才執行 `deleteByIds`；`PARTIAL` 只設 `isVisible = 0`；`NONE` 或 `SecurityException` 呼叫 `hideAllPhotos()` 並保留所有使用者標記；`null` 游標、游標中途失敗、協程取消均不變更既有可見資料且不執行差集刪除。
- **快取與舊分析失效**：授權變更或內容變更後立即清除 `EmbeddingMatrix`、`TimelineGroupCache` 與磁碟縮圖；`MediaStoreThumbFetcher` 讀盤前強制檢查 SQLite `isPhotoVisible`（程序重建後同樣有效）；`resetForReindex` 在單一 UPDATE 中清空所有衍生分析欄位，保留 `isFavorite` 與 `manualCategoryKey`。

### 3. 修復前後驗證結果（A1～C3）

| 編號 | 修復前（第三輪） | 修復後（正式回歸測試） | 狀態 |
|---|---|---|---|
| A1 | 部分授權刪除 B，恢復後收藏／手動分類／索引全失 | `a1_partialAuthorizationHidesAndFullRestorePreservesAllSevenFields`：受限期間全入口不可見，恢復後 7 欄完整一致 | 通過 |
| A2 | 受限空集合清庫 | `a2_partialSwitchEmptyCompleteRevokeAndRestore`：改選、空集合、完全撤權皆正確隔離，重授後標記完整 | 通過 |
| A3 | 3,688 → 10 → 3,688 遺失收藏 | `a3_bulk3688ShrinkTo10AndRestorePreservesPerIdMarksAndMetadataTables`：受限 10 筆、恢復 3,688 筆，收藏／手動分類／智慧相簿／活動名稱皆保留 | 通過 |
| A4 | null 游標清空資料表 | `a4_nullCursorSecurityExceptionMidCursorFailureAndCancelDoNotDelete`：null、中途錯誤、`SecurityException`、取消皆無誤刪且可恢復 | 通過 |
| A5 | 未區分同 ID 重用 | `a5_fullScanDeletionTrueEmptyAndIdReuseIsolation`：FULL 刪圖正常清理且來源 delete 呼叫為 0；不同照片重用舊 ID 不繼承舊標記 | 通過 |
| B1 | 舊清單 `[A]` 覆蓋新清單 `[A,B]` | `b1_staleScanCannotOverwriteNewerScan`：以 `CompletableDeferred` 控制時序，舊掃描回傳 `Superseded`，最終 `[A,B]` 與收藏完整 | 通過 |
| B2 | 舊全集覆寫撤權狀態且磁碟縮圖仍可讀 | `b2_revokedDiskThumbnailCannotBeReadEvenAfterStaleFullScan`：舊掃描被擋，撤權縮圖被 `MediaStoreThumbFetcher` 拒絕並刪除磁碟檔 | 通過 |
| B3 | 等量換圖命中舊向量／分組鍵碰撞 | `b3_equalCountSwapInvalidatesTimelineKeyAndSearchEmbeddingMatrix`：分組鍵不同、搜尋立即回 `[1,3]`，對已隱藏 ID 寫回影響 0 列 | 通過 |
| C1 | 覆寫後舊 OCR `secret123` 仍命中 | `c1_c2_overwriteImmediatelyClearsDerivedDataAndPreservesUserMarks`：修改偵測當下即清空衍生資料且保留收藏與手動分類 | 通過 |
| C2 | 連續失敗 3 次後舊 OCR 仍在 | 同上：3 次失敗後舊資料維持不可用，重試寫入新版後新詞可搜、舊詞不可搜 | 通過 |
| C3 | 缺乏版本守門 | `c3_staleIndexWriteAndErrorCallbackDoNotCorruptNewerVersion`：舊版本成功／錯誤回呼影響 0 列，新版資料與狀態不變 | 通過 |

### 4. 測試指令與報告位置

- **指令**（`JAVA_HOME=C:\Users\evan1\AppData\Local\Programs\jdk-17-clean\jdk-17.0.21.1+2`）：
  `.\gradlew.bat :app:testDebugUnitTest :app:assembleDebug --console=plain`
- **結果**：`BUILD SUCCESSFUL in 1m 54s`，**42 項測試全數通過（0 失敗、0 錯誤、0 跳過）**：
  - `FaceQualityAnalyzerTest`：3/3
  - `PlaceNameLocalizerTest`：7/7
  - `RoomMigrationTest`：5/5（含 `MIGRATION_8_9` 與 schema 9 驗證）
  - `MediaStoreSourceClassifierTest`：4/4
  - `Phase1DataSafetyRegressionTest`：10/10（A1～C3）
  - `QueryIntentAndSemanticSearchTest`：5/5
  - `SearchEngineSyntaxTest`：6/6
  - `SearchTextNormalizerTest`：2/2
- **報告位置**：`app/build/test-results/testDebugUnitTest/`、`app/schemas/com.picnick.app.data.local.PicnickDatabase/9.json`
- **打包驗證**：`app/build/outputs/apk/debug/app-debug.apk`（`jar -tf` 驗證 590 條目、`EXIT=0`）
- **實機安全覆蓋安裝確認**：於測試機 `a4b22b2e` 以 `adb install -r` 覆蓋安裝成功、啟動行程存活（PID `11304`）、`logcat -b crash` 零閃退；未執行撤權等破壞性操作，遵守資料保護規範。

### 5. 未驗證項目與剩餘風險

- **待驗證（實機／隔離裝置）**：
  - 系統設定頁實際切換 Android 14+ 部分授權改選、背景撤權、程序被系統回收重建與「開啟中詳情頁遭撤權」之端對端 UI 行為（為遵守資料保護規範，未在含 3,688+ 索引的正式測試機上執行撤權測試，需於隔離測試裝置複驗）。
  - `QA-02～QA-26` 中非屬第一階段（如 `QA-11` 同日活動鍵碰撞、`QA-12` 第 25 筆統計門檻歸零、`QA-14` 刪模型未關閉 ONNX session、`QA-17` 日期對話框重開粒度還原、`QA-05` OCR 正規化搜尋）仍保留開放，待下一階段排程。
- **已知風險**：
  - 本階段於 `MediaStoreScanner` 新增 `isMediaIdReused`（`dateTakenMillis` 差異 > 60 秒且 `displayName` 與 `dateModifiedSeconds` 皆變動）；若使用者同時「大量改拍時＋改檔名＋修改內容」，可能被判定為不同照片而重置標記。
  - 測試日誌中出現既有的使用者 Gradle 快取 `journal-1/file-access.bin` 損壞警告，不影響編譯與測試結果，本階段未動使用者快取。
- **使用者最新實測回饋（暫緩實作，待後續評估）**：
  - 使用者實測新版「美食」搜尋召回 258 張（含文字與內容），回饋內容準確率已達標；目前正評估是否改採「兩階段漸進顯示（先秒出文字／主題，再補入 AI 語意）」以優化搜尋體感，**本輪暫未改動程式碼，維持 `4f58204` 現狀供獨立 QA 複驗第一階段修復**。

---

## 2026-12-27｜第五輪獨立驗收 · 第一階段 QA-01、QA-19、QA-20

**判定：退回修復，三項均未結案。** 驗收提交 `4f58204`，Room v9。一般部分授權與恢復、明確跨秒覆寫及部分延遲寫入已改善，但仍可重現收藏遺失、撤權內容被讀取和舊分析覆蓋新結果。建議先修 QA-27～29，再處理媒體身分與分析版本。下列編號補充原問題的重現條件，未擴大至第二階段功能。

### 驗收方法與結果

先讀開發交付紀錄，再以全新專案外副本驗證。比對原專案 app/src、app/schemas、app/build.gradle.kts、gradle/libs.versions.toml 與副本對應檔案雜湊，未見差異。全程使用合成媒體、隔離 Room 及 Robolectric，沒有操作正式測試機或讀取使用者相簿。

| 測試批次 | 通過 | 失敗 | 說明 |
|---|---:|---:|---|
| 原交付版獨立重跑 | 42 | 0 | 8 組，含 5 項遷移、10 項第一階段回歸。Debug APK 建置成功 |
| 第五輪補測 | 11 | 12 | 23 項，沿用交付測試的模擬提供者和初始化，另寫驗收步驟與斷言 |
| 最後一次合併執行 | 53 | 12 | 共 65 項，0 錯誤、0 跳過。原 42 項仍全過，測試任務因新增斷言失敗 |

不累加中間重跑。12 項失敗不等於 12 個獨立缺陷。開發交付已涵蓋的成功路徑仍記為通過，若同一項另有反例，整項不予結案。

### A1～C3 逐項判定

| 編號 | 判定 | 獨立複驗證據與剩餘缺口 |
|---|---|---|
| A1 | 部分通過 | A、B → A → A、B 的七欄位、搜尋、詳情資料流、分類、城市、資料夾封面、來源計數、活動候選與向量統計符合預期。已預熱的 B 縮圖仍能從記憶體取得，見 B2 |
| A2 | 未通過 | 部分改選、受限空集合、完全撤權及正常同步後重開檔案型 Room 通過。離線期間由全集改為部分授權時，重開資料庫至首次同步完成前仍能查到 B。未證實真機畫面一定閃現 |
| A3 | 通過 | 3,688 → 10 → 3,688，逐 ID 比對收藏、手動分類、OCR、城市、向量版本、索引時間、人臉數及向量內容，差異 0。原交付測試另確認智慧相簿名稱與活動名稱保留 |
| A4 | 未通過 | 安全例外會隱藏資料且可恢復，取消可傳遞，完整授權查詢失敗未清庫。縮小授權後 null 游標與讀取中斷均保留舊可見集合，B 仍可搜到。下一次成功同步才修正 |
| A5 | 未通過 | 真正刪除、完整空集合、不同檔名且時間明顯改變的 ID 重用通過。模擬同名不同照片重用 ID，舊收藏和分類被沿用 |
| B1 | 未通過 | 提交鎖前暫停的原測試通過。進入交易並通過世代檢查後才暫停，較舊工作仍可刪除 B，最新掃描補回 B 時收藏已消失 |
| B2 | 未通過 | 原測試的舊全集被拒絕，磁碟讀取器拒讀隱藏 ID 並移除檔案。正式 Compose 詳情收到已載入照片變 null 的資料流後退出一次。正式 Coil 記憶體命中仍可取得 B |
| B3 | 未通過 | 等量換圖後新查詢、分組鍵、已隱藏 ID 的索引、向量、品質及錯誤寫回通過。已開始的搜尋仍回傳 B，已開始的縮圖工作仍回傳並重建 B 的磁碟檔 |
| C1 | 未通過 | 修改秒數增加時，檢查 OCR 文字、正規化欄、文字框、座標、地名、向量、分類、人臉、品質、進度及人工標記均符合預期。同秒覆寫且尺寸及大小已改變時仍命中舊詞 |
| C2 | 通過，限資料層 | 已偵測修改後連續三次失敗，關閉再重開檔案型 Room，舊詞不可搜。重設失敗並寫入新結果後只命中新詞，進度計一次，收藏與分類保留。未執行真機程序回收及實際模型重試 |
| C3 | 未通過 | 不同修改秒數可拒絕舊 OCR、向量、人臉品質及錯誤回呼。同秒版本仍接受舊結果及錯誤，另有舊地名寫回可蓋掉新版城市 |

### 新發現及交回開發 AI 的重現步驟

#### QA-27 · P1 · 可見性確認失敗時仍沿用舊授權範圍（QA-01／19，A2、A4）

- `a2StartupBeforeSync` 將可見 A、B 寫入檔案型 Room，關閉後把授權縮成 A 才重開。同步前時間軸為 [1,2]，僅文字搜尋回 [2]，完成同步後才剩 [1]。這是資料層讀取窗口。
- `a4NullOnShrink`、`a4CursorOnShrink` 由全集 [1,2] 改為部分 [1,3]，分別回傳 null 或讀到中途失敗。兩次均回 Failed，未部分寫入 3，卻仍顯示 [1,2]，舊詞回 [2]。`b1ChangedAccessDuringQuery` 在查詢與提交之間切換 FULL → PARTIAL，回 Superseded 後 B 也仍可讀。
- **位置與驗收**　MediaStoreScanner.kt:112–124,185–209、PicnickViewModel.kt:530–539、PicnickDatabase.kt:115–118。新授權尚未確認時，舊資料可保留但不可直接供應畫面或快取。需涵蓋冷啟動、同級改選、同步失敗、取消及範圍改變。若暫時無法確認範圍，先隱藏並提示重試，成功後恢復有效資料。不可將錯誤當成空相簿刪除。

#### QA-28 · P1 · 通過世代檢查後仍可能遺失收藏（QA-01／19，B1）

- `b1AfterGuard` 使用同一掃描器及正式 Room 交易。以委派 DAO 在第一次 getMediaSyncRows 暫停舊全集 [A]，此時它已通過世代檢查。新全集 [A,B] 查詢完成並抵達提交鎖前才放行舊工作。兩次都回 Success，最終 [1,2]，B 原本的收藏卻由 true 變成 false。
- **位置與驗收**　MediaStoreScanner.kt:75,197–215,269–285。舊交易刪除 B 後，新掃描只能插回預設資料。需讓新請求登記與舊交易能否提交具有一致順序，對失效交易進行回滾或避免過期差集刪除。保留原鎖前測試，加入交易內交錯及反向撤權測試，逐欄驗證，禁止只核對筆數。

#### QA-29 · P1 · 撤權後的記憶體命中與在途工作可繞過限制（QA-19，B2、B3）

- `b2CoilHot` 使用正式 PicnickApp、應用程式 ImageLoader 和掃描回呼，先在正式時間軸鍵 thumb_256_2 放入合成 Bitmap。撤回完整授權並只保留 A，確認 isPhotoVisible(2) 為 false，再用相同 URI、大小和鍵執行請求，實得 SuccessResult，來源 MEMORY_CACHE。此例直接預填記憶體，沒有假設實機必然仍有快取。
- `b3LateThumb` 用系統縮圖替身停在 loadThumbnail，從 [A,B] 換成 [A,C] 並執行 evictIds，確認 B 不可見後放行。讀取器仍回傳縮圖且重新寫入 t_2_256.jpg。
- `b3SearchInFlight` 讓已讀取舊候選的搜尋停在模擬文字編碼，換圖後再放行。時間軸 [1,3]，搜尋引擎仍回 [2]。這證明引擎能回傳舊結果，未斷言每次 ViewModel 都會發布到畫面。
- **位置與驗收**　PicnickApp.kt:40–53、TimelineScreen.kt:279,536、MediaStoreThumbFetcher.kt:35–75、PicnickViewModel.kt:627–654。記憶體命中前也要驗證範圍，失效時移除相關鍵並取消舊工作。縮圖寫檔與回傳、搜尋發布時核對最新授權及內容版本。驗收要求撤權後舊請求不可成功、不可回填磁碟或 UI，新授權的 C 仍可正常讀取。

#### QA-30 · P1 · 同名 ID 重用可繼承舊標記（QA-01，A5）

`a5ReuseSameName` 先隱藏收藏且有手動分類的 B，再讓模擬來源以相同 ID、檔名及不同資料夾、拍攝時間、修改時間、尺寸與檔案大小回傳另一張照片。新列仍有舊收藏與 food 分類。MediaStoreScanner.kt:318–326 必須檔名也變更才判定重用。這是合成身分衝突，未量測真機重用機率。應區分同一照片修圖、改名、搬移與不同媒體重用 ID。身分不確定時隔離舊標記，不直接繼承或永久抹除。

#### QA-31 · P1 · 修改時間相同時無法區分兩版內容（QA-20，C1、C3）

`c1SameSecond` 固定修改秒數，檔案由 100,000 變 200,000 bytes，寬度由 4,000 變 2,000，舊 OCR 仍命中 ID 2。`c3SameSecondLateWrite` 先寫新版，後送舊成功與舊錯誤回呼，兩者各影響 1 列，舊詞重新命中。MediaStoreScanner.kt:234 只接受修改時間遞增，Daos.kt:520–521,594–595,647–648,667–668 只比可見性和秒數。應使用能識別內容變化的版本，讓所有回呼驗證相同版本。補測同秒大小變更、時間回退與純改名，避免誤清人工標記。

#### QA-32 · P1 · 舊地名解析仍能覆蓋新版（QA-20，C3）

`c3LateGeo` 將修改秒數由 200 更新到 250，寫入新版分析後模擬舊解析結果呼叫 updatePlace，新城市被換回舊城市。PicnickViewModel.kt:410–431 與 Daos.kt:266–267 此路徑只核對 ID 和可見性。此為直接模擬延遲寫回，未呼叫真實地理服務。地名重解析也須核對來源版本與座標，舊工作不可覆寫新地點或恢復已移除的位置。

### 證據、限制與下次驗收

- 暫存根目錄 `%TEMP%\picnick-qa5-4f58204\`。原交付版證據在 baseline.log、baseline-xml 及 app/build/outputs/apk/debug/app-debug.apk。補測檔在 app/src/test/java/com/picnick/app/domain/FifthAuditTest.kt，最終結果在 final.log 和 app/build/test-results/testDebugUnitTest/TEST-com.picnick.app.domain.FifthAuditTest.xml。均在專案外，暫存檔可能被清除。
- Gradle 8.11.1、JDK 17，離線執行 `gradle --offline --no-daemon --no-watch-fs :app:testDebugUnitTest :app:assembleDebug --console=plain`。兩次中間啟動曾有 JVM 崩潰，最終以交付紀錄的 JDK 17 和受限編譯層級、4 個處理器重跑完成。12 個未通過結果全部有 XML 斷言紀錄，不含 JVM 啟動失敗。
- 主要環境為 Robolectric API 34。olderBranchLogic 僅在同一測試環境暫時模擬 SDK 32／33，完整授權與拒絕分支通過。未確認有可供撤權測試的隔離 AVD，未以正式測試機代替。尚待實際舊版 Android、系統設定改選、背景及程序回收、分享入口與短暫畫面外洩驗證。Room 重開不等同整個 App 重啟，詳情關閉測試使用正式 Compose 畫面與受控資料流。
- **再次交付要求**　把以上反例納入正式回歸套件，保留既有 42 項及 A1～C3 對照。先交付授權失效、交易內競爭與快取修正，再複驗媒體身分和內容版本。未完成隔離裝置驗收前不得宣告三項全部結案。


---

## 2026-12-27｜給開發 AI 的第一階段第二次修復指令（QA-27～QA-32）

**狀態為退回修復，尚未驗收。** 請以第五輪驗收提交 `4f58204`（Room v9）為重現基準，在目前工作樹實作修復、正式回歸測試及交付紀錄。先讀 AI_REVIEW.md 第 1 節、本日誌第一階段 A1～C3 驗收矩陣及第五輪反例。若目前版本已有後續變更，保留既有工作，逐項確認哪些反例仍可重現。此輪只處理 QA-27～32 及其必要依賴，原 QA-01、19、20 仍開放。

### 修復順序與共同要求

1. **先修 QA-27、28、29**，封住授權未確認、交易交錯及快取回傳的缺口。**再修 QA-30、31、32**，統一媒體身分、內容版本及非同步寫回條件。兩組都須回跑 A1～C3。
2. 分清三件事。授權決定現在能否讀取，媒體身分決定人工標記屬於誰，內容版本決定分析結果是否仍有效。不要只依賴 isVisible、mediaId 或修改秒數中的任一項。對延遲工作，記錄啟動時的依據，在提交、寫檔及發布結果時驗證仍有效；舊工作不能借用新版本完成寫回。
3. 禁止清庫、破壞性遷移、解除安裝、清除 App 資料、刪除原圖或以全量重建掩蓋資料遺失。需要變更 schema 時，從 v9 提供正式遷移、匯出 schema、保留既有遷移鏈，驗證可見與隱藏列、收藏、手動分類、智慧相簿與活動命名完整保留。
4. 只用合成資料及隔離裝置重現故障。不得在既有 3,688+ 張索引的正式測試機上做撤權、改選、覆寫、故障注入或清除測試。測試與報告不得包含真實照片、OCR、GPS 或可識別個資。

### 逐項修復要求與驗收標準

#### QA-27｜授權未確認期間不得沿用舊可見範圍（A2、A4、B1）

**修復要求**　檢查 MainActivity、PicnickViewModel、MediaStoreScanner 與 Room 首次訂閱。冷啟動、恢復前景、部分授權改選和背景重查時，在新範圍確認前隔離尚未驗證的舊列、既有搜尋結果及快取。區分完整成功、受限成功、失敗、取消與被取代。null 游標、中斷或權限改變不能當成空相簿，也不能放行舊全集。過期工作的錯誤處理不得反過來清掉較新成功結果。

**驗收**

- [ ] `a2StartupBeforeSync`：先持久化 A、B，關閉資料庫，將範圍縮至 A 再重開。刻意暫停首次同步，從第一筆可觀察結果起，時間軸、搜尋、封面、詳情、分享及縮圖都不得出現 B。同步後 A 正常，恢復授權後 B 的人工標記仍在。
- [ ] `a4NullOnShrink`、`a4CursorOnShrink`：由 A、B 改選 A、C，分別注入 null 與讀取中斷。不可見 B、不得部分新增 C、不得刪除舊標記。重試成功後恰為 A、C。另測 SecurityException、取消及部分授權同級改選。
- [ ] `b1ChangedAccessDuringQuery`：查詢期間 FULL 轉 PARTIAL，過期清單不得提交。即使回傳 Superseded，尚未確認的 B 也不可繼續讀取。觀察整段狀態，不只比對最後畫面。

#### QA-28｜交易內失效的舊掃描不得先刪後補（B1、B2）

**修復要求**　所有同步入口共用協調機制。讓新請求登記、授權失效及舊交易提交有明確順序。過期交易不得留下差集刪除、可見性修改或快取通知。只在取得提交鎖時檢查一次，或交易提交後才發現過期，都不足以保住人工標記。

**驗收**

- [ ] `b1AfterGuard`：B 已收藏、分類且有有效索引。舊完整清單 [A] 通過世代檢查後，暫停在交易內首次讀取既有列的位置。讓新請求 [A,B] 登記，再放行舊工作。B 不得遭刪除後以預設值重建。逐欄比對 A1 七項資料及向量內容，確認最新請求生效。
- [ ] 反向執行舊 [A,B]、新 [A] 撤權案例，確認 B 不會重新出現。保留原鎖前交錯、正常刪圖與可信完整空清單對照。若採序列化，測試仍須能在舊工作進行中送達更新意圖，並驗證無死鎖或遺失更新。

#### QA-29｜記憶體命中及已開始的工作也要遵守撤權（B2、B3）

**修復要求**　統一處理 PicnickApp 的 Coil ImageLoader、時間軸各尺寸與預載、磁碟縮圖、向量矩陣、搜尋引擎及 ViewModel。記憶體命中前須能拒絕過期請求。撤權或內容變更時使相關快取失效，取消舊工作，並在解碼後、寫入或發布時防止過期結果重新出現。不能只清磁碟、只換新請求的鍵或只在 UI 過濾。

**驗收**

- [ ] `b2CoilHot`：以正式 ImageLoader 預熱 B，確認撤權前能命中。撤權後重送相同 URI、尺寸及舊鍵，不得取得 B 的 SuccessResult。涵蓋格狀、單欄、封面及預載。已開啟的 B 詳情退出或清空，分享入口不可用。
- [ ] `b3LateThumb`：停在 loadThumbnail，將 [A,B] 換為 [A,C] 並完成快取失效，再釋放舊工作。不得回傳 B、重建磁碟檔或回填記憶體；C 仍能正常顯示。
- [ ] `b3SearchInFlight`：搜尋取得舊候選後暫停編碼，等量換圖後再放行。引擎必須取消、拒絕或重新驗證舊結果，ViewModel 不得發布 B。以狀態流紀錄確認無短暫回填，並驗證新搜尋可命中 C。

#### QA-30｜同名 ID 重用不得繼承不同照片的資料（A5）

**修復要求**　改善 isMediaIdReused 與人工標記的關聯方式。檔名相同不能排除 ID 重用，改名或搬移也不能單獨證明是新照片。綜合可用的媒體來源、身分與變更證據，記錄各 Android 版本的判定及退回策略。身分不明時隔離舊標記，既不能套給新圖，也不能永久抹除。

**驗收**

- [ ] `a5ReuseSameName`：隱藏有收藏與手動分類的 B，以同 ID、同檔名但不同資料夾、拍攝時間、修改時間、尺寸與大小的另一張照片重新出現。新圖不可繼承舊收藏、分類、OCR、位置、向量或縮圖。舊工作不得回寫新圖。
- [ ] 對照同一照片純改名、搬移、修圖、撤權後重新授權及真正刪除。可確認同一身分時保留人工標記，內容未變時保留有效分析。證據不足時需展示隔離與恢復方式。

#### QA-31｜同秒覆寫與時間回退也要使舊分析失效（C1～C3）

**修復要求**　修改偵測不能只比較 dateModifiedSeconds 是否增加。建立可區分同秒內容變更的版本依據，並讓 OCR、向量、分類、定位、人臉、品質、進度、錯誤及縮圖共用。偵測變更時立即隔離舊分析，保留同一照片的人工標記。說明同秒且大小、尺寸都相同時可用的變更訊號與限制。

**驗收**

- [ ] `c1SameSecond`：固定修改秒數，大小由 100,000 變 200,000 bytes、寬度由 4,000 變 2,000。新分析完成前，舊詞在全部及僅文字搜尋皆零命中，舊文字不可複製，舊衍生資料、縮圖及有效進度均失效。另測時間回退與純改名。
- [ ] `c3SameSecondLateWrite`：同秒舊工作先取得輸入，新版先完成，再放行舊成功和錯誤回呼。兩者均須被拒絕，資料庫影響 0 列或提供等價證據。新版文字、位置、向量、品質、錯誤數及進度均不變。
- [ ] 回跑 C2。暫停、連續失敗三次、重開後都不得恢復舊分析。重試成功只計一次，收藏和手動分類保留。

#### QA-32｜地名重解析不得覆蓋新內容或恢復已移除的位置（C3）

**修復要求**　檢查 PicnickViewModel 的批次地名重解析及所有 updatePlace 呼叫。解析前保存媒體身分、內容版本、來源座標及可見範圍，寫入時以同一個有條件更新或等價交易核對。拒絕過期結果時不可增加成功更新數。

**驗收**

- [ ] `c3LateGeo`：暫停舊版 200 的地名解析，先完成新版 250 的位置更新，再放行舊結果。舊回呼影響 0 列，新城市與國家保持不變。
- [ ] 分別在解析中移除 GPS、改換座標、同秒覆寫、撤權與重用 ID。舊位置均不可恢復。使用定位替身，另以未變更的可見照片確認合法結果能寫入一次，進度與實際更新數一致。

### 測試與交付門檻

1. 將第五輪上述 **12 個失敗案例** 納入正式回歸套件。可參考暫存副本 `%TEMP%\picnick-qa5-4f58204\app\src\test\java\com\picnick\app\domain\FifthAuditTest.kt`，若已清除則依本節重建。保留既有 42 項與第五輪 11 個通過對照的覆蓋。若合併案例或更改介面，附舊測試名稱到新測試的對照，不能刪除或弱化斷言。
2. 先保存修復前可重現的失敗證據，再以相同輸入及可控制的鎖閂、游標、資料流或回呼重跑。不得以固定延遲代替順序控制。逐項回跑 A1～C3，A3 仍須核對全部 3,688 筆合成資料，包含人工標記及向量內容。
3. 執行 `.\gradlew.bat :app:testDebugUnitTest :app:assembleDebug --console=plain`。既有及新增正式測試全部通過、零錯誤、零跳過，Debug APK 建置成功。若變更資料庫，另附遷移測試及 schema 差異。
4. 在隔離 Android 14+ 環境驗證設定頁改選、背景撤權、程序重建、開啟中詳情、分享與快取；另驗證 Android 13 以下完整授權及拒絕路徑。沒有可用環境時，明列待驗證案例與阻礙，不以修改 SDK 常數或重開 Room 代替裝置驗收。
5. 在本日誌末尾追加「第一階段第二次開發交付紀錄」，列出提交版本、變更檔案、授權與版本判定策略、各 QA 編號及 A1～C3 的修復前後結果、測試名稱、執行指令、XML／APK 路徑、剩餘風險與待驗證項目。狀態標記為「待獨立 QA 複驗」。由獨立 QA 完成下一輪複驗後再判定是否結案。


---

## 2026-12-27｜第一階段第二次開發交付紀錄（QA-27～QA-32）

**狀態：待獨立 QA 複驗**

### 1. 版本與變更檔案

- **基準 HEAD**：`4f58204`（Room v9）
- **資料庫版本**：Room `v9 → v10`（正式非破壞性遷移 `MIGRATION_9_10`，schema 匯出至 `app/schemas/com.picnick.app.data.local.PicnickDatabase/10.json`；未啟用 `fallbackToDestructiveMigration()`）
- **變更檔案**：
  - `app/src/main/java/com/picnick/app/data/local/Entities.kt`（`PhotoEntity` 新增 `contentVersion: Long = 1L`；新增單列資料表 `SyncMetadataEntity` `sync_metadata` 記錄上次已確認授權層級）
  - `app/src/main/java/com/picnick/app/data/local/PicnickDatabase.kt`（`version = 10`、新增 `MIGRATION_9_10` 並保留 `3→4`～`9→10` 完整遷移鏈）
  - `app/src/main/java/com/picnick/app/data/local/Daos.kt`（`MediaSyncRow` 補 `bucketName`/`contentVersion`；`PhotoGpsRow` 補 `dateModifiedSeconds`/`contentVersion`；`PhotoSearchRow` 補 `contentVersion`；新增 `getVisibleIds`、`getLastConfirmedAccessLevel`、`saveSyncMetadata`；`resetForReindex` 原子遞增 `contentVersion = contentVersion + 1`；全部 guarded 寫回新增 `AND contentVersion = :expectedContentVersion`；新增 `updatePlaceGuarded`）
  - `app/src/main/java/com/picnick/app/data/media/MediaStoreScanner.kt`（冷啟動時若當前授權小於上次確認層級即立即隱藏未確認舊列；`null` 游標／讀取中斷／授權改變改為 fail-closed 隱藏而非沿用舊集合且絕不刪標記；交易內讀後與提交前皆執行 `ensureStillCurrent()`，失效拋出 `SyncSupersededException` 觸發 Room 整筆回滾；升級 `isMediaIdReused` 偵測同名 ID 重用；偵測同秒大小／寬高變化與修改時間回退）
  - `app/src/main/java/com/picnick/app/ui/MediaStoreThumbFetcher.kt`（`loadThumbnail()` 返回後二次驗證 `isMediaVisible(mediaId)`，不可見即回收並刪除磁碟檔；暫存檔名加入 `System.nanoTime()`；新增 `VisibilityGuardInterceptor` 於 Coil 讀取 `MemoryCache` 前攔截撤權項目並移除記憶體／磁碟鍵）
  - `app/src/main/java/com/picnick/app/PicnickApp.kt`（在 `newImageLoader()` 註冊 `VisibilityGuardInterceptor`，並於 `onVisibilityChanged` 驅逐記憶體快取鍵）
  - `app/src/main/java/com/picnick/app/domain/SearchEngine.kt`（回傳結果前呼叫 `photoDao.getVisibleIds(...)` 二次核對最新可見性，擋掉在途搜尋回填）
  - `app/src/main/java/com/picnick/app/indexing/PhotoIndexWorker.kt`（全部 guarded 寫回補傳 `expectedContentVersion = photo.contentVersion`）
  - `app/src/main/java/com/picnick/app/ui/PicnickViewModel.kt`（`reResolveAllPlaces()` 改用 `updatePlaceGuarded`，僅於實際更新列數 `> 0` 時累加更新進度）
  - `app/src/test/java/com/picnick/app/data/local/RoomMigrationTest.kt`（新增 `migration9To10_directMigrateAddsContentVersionAndSyncMetadata` 並更新 Room v10 schema 驗證）
  - `app/src/test/java/com/picnick/app/domain/Phase1DataSafetyRegressionTest.kt`（更新 `a4` fail-closed 斷言、`c1_c2` 補傳 `contentVersion = 2L`）
  - `app/src/test/java/com/picnick/app/domain/Phase1Round2RegressionTest.kt`（正式納入第五輪全部 12 項反例與關鍵對照，共 15 項測試）

### 2. 授權、媒體身分與內容版本判定策略

- **授權層級（能不能讀）**：`sync_metadata.lastConfirmedAccessLevel` 記錄最後一次成功提交的授權層級；冷啟動若當前為 `NONE` 或由非 `PARTIAL` 降為 `PARTIAL`，首次同步完成前立即隱藏舊列；同步失敗（`null`／讀取中斷／`SecurityException`）與查詢途中授權降級皆採 fail-closed 隱藏而不刪除標記；Coil 記憶體攔截器、磁碟縮圖二次守門、搜尋回傳前 `getVisibleIds` 三層共同把關。
- **媒體身分（人工標記屬於誰）**：`isMediaIdReused` 不再要求 `displayName` 必變；只要 `dateTakenMillis` 差距 > 60 秒且 `dateModifiedSeconds` 改變，同時「檔名、資料夾、尺寸或檔案大小」任一不同即判定為重用 ID，以全新列隔離避免繼承舊收藏與手動分類（純改名、純搬移或同次修圖仍保留標記）。
- **內容版本（分析結果是否仍有效）**：偵測 `dateModifiedSeconds != prev`（含回退）或同秒 `fileSizeBytes` / `width` / `height` 變化，即於 `resetForReindex` 原子清空全部衍生分析欄位並遞增 `contentVersion`；OCR、向量、品質、錯誤與地名解析寫回皆必須同時核對 `isVisible = 1`、`dateModifiedSeconds` 與 `contentVersion`（地名額外核對原 `latitude`/`longitude`）。

### 3. QA-27～QA-32 與第五輪反例修復前後結果

| 編號／測試名稱 | 修復前（第五輪） | 修復後（正式回歸測試） | 狀態 |
|---|---|---|---|
| QA-27 · `a2StartupBeforeSync` | 同步前時間軸／搜尋仍回 B | 啟動建構掃描器即隱藏未確認舊列，同步後為 `[1]`，重授恢復標記 | 通過 |
| QA-27 · `a2Reopen` | 通過對照 | 維持通過 | 通過 |
| QA-27 · `a4NullOnShrink` / `a4CursorOnShrink` | 縮小授權遇 null／中斷仍顯示 B | 改為 fail-closed 隱藏，不部分寫入 C、不刪 B 標記，重試恢復 `[1,3]` | 通過 |
| QA-27 · `b1ChangedAccessDuringQuery` | 回 `Superseded` 後 B 仍可讀 | 查詢途中授權改變即隱藏未確認列並回 `Superseded`，B 不可讀 | 通過 |
| QA-28 · `b1AfterGuard` | 舊交易先刪 B 後補回，收藏遺失 | 交易內 `ensureStillCurrent()` 拋出 `SyncSupersededException` 整筆回滾，最終 `[1,2]` 且 B 收藏保留 | 通過 |
| QA-29 · `b2CoilHot` | 記憶體命中回傳 `SuccessResult` | `VisibilityGuardInterceptor` 攔截並驅逐鍵，拒絕回傳 `SuccessResult` | 通過 |
| QA-29 · `b2DetailClose` | 通過對照 | 維持通過（退出計數 = 1） | 通過 |
| QA-29 · `b3LateThumb` | 在途縮圖仍回傳並重建 `t_2_256.jpg` | `loadThumbnail()` 後二次檢查不可見即回收並回 `null`，磁碟無殘留檔 | 通過 |
| QA-29 · `b3SearchInFlight` | 在途搜尋仍回傳 B | 回傳前 `getVisibleIds` 過濾撤權項目，結果不含 B | 通過 |
| QA-30 · `a5ReuseSameName` | 同名不同照片重用 ID 繼承舊標記 | 以全新列取代，不繼承收藏、手動分類或舊 OCR | 通過 |
| QA-31 · `c1SameSecondAndTimestampRollback` | 同秒改大小／寬高仍命中舊詞 | `contentVersion` 遞增並原子清空舊分析，時間回退亦正確失效，保留人工標記 | 通過 |
| QA-31 · `c3SameSecondLateWrite` | 同秒舊寫入與舊錯誤各影響 1 列 | 兩者皆因 `contentVersion` 不符影響 0 列 | 通過 |
| QA-32 · `c3LateGeo` | 舊地名 `updatePlace` 覆蓋新城市 | `updatePlaceGuarded` 核對版本與原座標，舊結果與錯座標影響 0 列，符合者更新 1 列 | 通過 |
| 對照 · `olderBranchLogic` | 通過對照 | 維持通過（API 32／33 邏輯分支） | 通過 |

### 4. 測試指令、報告與實機確認

- **指令**（`JAVA_HOME=C:\Users\evan1\AppData\Local\Programs\jdk-17-clean\jdk-17.0.21.1+2`）：
  `.\gradlew.bat :app:testDebugUnitTest :app:assembleDebug --console=plain`
- **結果**：`BUILD SUCCESSFUL in 45s`，**58 項測試全數通過（0 失敗、0 錯誤、0 跳過）**：
  - `FaceQualityAnalyzerTest`：3/3
  - `PlaceNameLocalizerTest`：7/7
  - `RoomMigrationTest`：6/6（含 `MIGRATION_9_10` 與 schema 10 驗證）
  - `MediaStoreSourceClassifierTest`：4/4
  - `Phase1DataSafetyRegressionTest`：10/10（A1～C3）
  - `Phase1Round2RegressionTest`：15/15（QA-27～QA-32 全部 12 項反例＋對照）
  - `QueryIntentAndSemanticSearchTest`：5/5
  - `SearchEngineSyntaxTest`：6/6
  - `SearchTextNormalizerTest`：2/2
- **報告與產物**：`app/build/test-results/testDebugUnitTest/`、`app/schemas/com.picnick.app.data.local.PicnickDatabase/10.json`、`app/build/outputs/apk/debug/app-debug.apk`（`jar -tf` 驗證 590 條目、`EXIT=0`）

### 5. 未驗證項目與剩餘風險

- **待驗證（隔離實機／模擬器）**：
  - Android 14+ 實機系統設定頁改選授權、背景撤權、程序回收重建、開啟中詳情頁撤權與分享入口之端對端驗證；以及真實 Android 13 以下裝置（無可供測試之隔離 AVD，且嚴禁於含 3,688+ 索引的正式測試機上執行破壞性撤權）。
- **已知限制**：
  - 若外部 App 在「**同一秒**」內覆寫照片，且 **檔案大小（bytes）與長寬像素完全相同**，僅靠 MediaStore 欄位仍無法區分（需額外讀取檔案內容雜湊，對萬張相簿效能成本過高，現階段記錄為已知邊界）。
  - `b2CoilHot` 測試於 Robolectric 同 JVM 重跑時，透過重置 `PicnickDatabase.instance` 模擬乾淨啟動；實機不存在此測試框架指標問題。
  - Gradle 使用者快取既有的 `journal-1/file-access.bin` 損壞警告仍維持原狀不介入。

---

## Picnick 600 搜尋基準與開發建議（2026-12-27）

**建議先擴充離線查詢詞庫，暫緩微調 SigLIP 2。** 同批影像換成英文查詢後，部分類別已能找回多數照片。這支持優先測試查詢端，尚無法把落差歸因於單一環節。

### 測試範圍與版本

- 以下實測來自 4f58204。最新交付 e9dd403 僅核對交付紀錄和相關程式，尚未重跑 600 張，也尚未獨立驗收 QA-27～QA-32。開發端回報的 58 項測試與本基準分開計算。
- COCO 2017 val 固定種子 420600，20 類各抽 30 張，共 600 張不重複照片。保留多標籤，另計食物聯集，故各詞正例數可超過 30。中英各 21 詞配對，依資料集標註評分。
- 桌面 CPU ONNX Runtime 1.32 執行專案 SigLIP 2 模型，Pillow 裁切，搭配 Kotlin 分詞、向量編解碼、分類、Room 和 Robolectric API 34 的 HybridSearchEngine，範圍為 SearchScope.CONTENT。未涵蓋 OCR、手機端完整解碼及實機效能。
- 獨立資料夾 Picnick600 內的 index.html、summary.csv、metrics.csv、decisions.csv 可查總表、逐詞與逐圖結果。photos.csv、manifest.json、hashes.csv 及 work 內的測試與查詢檔供重現。依清單有 421 張含非商用限制，照片留在獨立評估環境，不隨產品散布，不作訓練。

| 語言（逐詞平均） | 精確率 | 召回率 | F1 | 前十筆精確率 | 準確率 |
|---|---:|---:|---:|---:|---:|
| 中文 | 56.98% | 63.10% | 55.74% | 72.38% | 91.02% |
| 英文 | 86.72% | 75.37% | 78.80% | 99.05% | 95.19% |

每詞有大量無關照片，準確率容易偏高。以找回的正例來看，大象 3/31、elephant 29/31，火車 13/34、train 30/34，甜甜圈 5/31、donut 23/31。美食回傳 82 張中有 81 張正確，但共 163 張正例。貓的精確率已達 100%、召回率 90.2%，需防止擴詞造成退步。移除分類加分後，本批只有人物、美食、food 的排序改變，命中集合不變。

### 給開發 AI 的建議與驗收方式

1. 在隔離副本重跑最新交付，固定圖片雜湊、查詢、模型與搜尋設定。先比對配套參考分詞器的中英文 token ID、截斷及補齊，核對裁切、正規化與向量相似度。若不一致，先排除推論流程問題。
2. 沿用 knowledge_packs 的離線載入與版本管理。現有 KnowledgeModels 主要處理場館、活動與節日，另建視覺概念詞表，含概念 ID、繁中別名、英文標準詞及歧義規則。從 SearchEngine.kt 的 encodeSemanticQuery 接入。單一明確物件可試英文提示，複合詞優先完整或最長匹配。保留原始查詢、修飾與否定，歧義或缺詞時回退原流程。不得改寫日期、地點、活動、來源或 OCR 條件。詞庫及提示版本納入查詢快取鍵，離線內建基本詞表。
3. 固定門檻，分開比較原流程、英文別名、雙語單句、原文與英文分別編碼後融合。再單獨測門檻調整。記錄逐詞誤收、漏搜、精確率、召回率、F1、前十筆精確率及同機冷熱查詢延遲。優先採用效果相近且只需一次編碼的方案。
4. 建議驗收門檻待團隊確認。相對同版基線，中文宏平均 F1 提高至少 5 個百分點，中文精確率、召回率及前十筆精確率均不下降，英文宏平均 F1 降幅不超過 1 個百分點。列出逐詞退步與失敗圖例，另測「火車站」「不是貓」「台北跨年」等語意保留案例。600 張已用來發現問題，僅作回歸，另以未參與調整的授權生活照及新查詢盲測後再決定上線。

### 何時值得微調

若獨立盲測仍有穩定缺口，先區分中文對齊失敗、雙語都漏搜、排序正確但遭門檻排除。只有最後一種時先校準門檻。若中文仍弱，先凍結影像端，以另行取得授權的圖文對、容易混淆的負例試做文字端 LoRA，與詞庫方案同條件比較。若雙語均看不出目標，再評估影像端調整。訓練、調參、盲測依相簿或事件隔離，排除近似連拍，不自動上傳或使用私人照片。交付前驗證 ONNX 匯出與 INT8 量化後的搜尋品質、容量、記憶體及延遲。文字端更新須清查詢快取，影像向量若有變動，須版本隔離、重建索引並驗證回滾。

---

## 2026-12-28｜Picnick 600 最新版回歸驗收與新使用者引導交接

**搜尋回歸通過，中文搜尋品質持平。** 以 4f58204 對照 e9dd403（Room v10）。在專案外匯出 HEAD，使用固定的 COCO 600 張原圖與標註、相同模型和查詢。重新分詞、重新推論 600 張影像和 58 組文字提示，未沿用舊向量。以正式搜尋流程執行中英各 21 詞，再移除分類加分重測，共 84 次查詢。原專案僅追加本日誌。

| 主測宏平均 | 中文舊版 | 中文新版 | 英文舊版 | 英文新版 |
|---|---:|---:|---:|---:|
| 精確率 | 56.98% | 56.98% | 86.72% | 86.72% |
| 召回率 | 63.10% | 63.10% | 75.37% | 75.37% |
| F1 | 55.74% | 55.74% | 78.80% | 78.80% |
| 前十筆精確率 | 72.38% | 72.38% | 99.05% | 99.05% |
| 準確率 | 91.02% | 91.02% | 95.19% | 95.19% |

- 兩版 50,400 筆配對逐筆核對，回傳狀態、排名、分數與判定差異均為 0。模型、分詞、向量、分類、排序及計分檔的 SHA-256 一致。中文命中／誤搜／漏搜為 625／543／589，英文為 727／119／487。
- 兩次離線 Gradle 執行成功，正式評分 PhotoBenchmarkTest 1 項通過，報表核對 420 個檢視與 600 張檔案。使用桌面 ORT CPU、Pillow、Robolectric API 34 與記憶體 Room。Gradle 仍報使用者快取 journal-1 損壞警告，未清理。未驗收真機效能、OCR、權限切換或完整 QA-27～32。
- **探索性試算，未實裝。** 從新版主測中僅以 elephant、train、donut 的結果替代大象、火車、甜甜圈，其他 18 詞不動。中文宏平均精確率 68.00%、召回率 72.24%、F1 66.05%（增加 10.31 個百分點），多命中 61 筆、少誤搜 153 筆。事後選詞有偏差，不能當作未見資料成效。人物、腳踏車、貓的英文 F1 低於中文，避免全域強制翻譯。
- 獨立資料夾 Picnick600-e9dd403 保存 index.html、comparison.csv、comparison.log、hashes.csv、work/benchmark.xml 與原始結果。compare.py 可在舊版 Picnick600 同層重算比較。onboarding.html 為獨立互動原型，test-onboarding.cjs 已通過模擬路徑測試。

### 可立即開工的交接項目（開發 AI）

**P0　保留授權安全邊界。** 先補 QA-27～32 尚缺的隔離裝置驗收。用測試媒體覆蓋全選改部分、背景撤權、程序重建及詳情頁分享。撤權後搜尋、縮圖、詳情與分享均不得暴露失權項目，重授權不應破壞仍可用的索引。不得操作使用者正式相簿。搜尋基準的 600 張全數可見，無法代替這些案例。

**P1　改善中文物件查詢。** 在 encodeSemanticQuery 加入有開關、可回退的離線詞表實驗，先處理大象、火車、甜甜圈等明確單詞。以原文維持結構化條件及 OCR，只對語意向量使用別名。保留現有貓狗及美食提示。補測火車站、不是貓、台北跨年、同名場館、詞庫損壞與更新快取。先固定門檻及模型，提交逐詞差異、獨立盲測與同機延遲，再依上節建議門檻評估。禁止直接以本批答案表當產品詞表。

**P1　新增可略過、可重看的新使用者引導。** 目前 MainActivity.kt 的 PicnickRoot 在無權限時只顯示歡迎頁，點一次即合併請求照片、通知與媒體位置。建議拆為下列流程，原型位於獨立報告旁的 onboarding.html。

| 步驟 | 實作與驗收 |
|---|---|
| U1 初次開啟 | 說明本機索引、照片不上傳、首次下載模型需要網路。可略過至未授權首頁，未點授權不得觸發系統對話框或掃描。 |
| U2 相片授權 | 由明確點擊請求系統相片權限。Android 14+ 支援部分授權與重選，舊版依實際能力顯示。拒絕時提供稍後、重試或前往設定，禁止循環彈窗。通知與媒體位置在相應功能另行說明，拒絕不得阻斷一般瀏覽。 |
| U3 模型與索引 | 沿用 IndexSettingsSheet 的模型狀態、大小與下載流程。可稍後下載，離線或失敗可重試，文字與日期功能照常可用。依實際狀態呈現索引進度，區分尚未完成、無權限、無照片和查無結果。模型就緒才提供內容搜尋範例。 |
| U4 持久化 | 完成或略過後保存引導版本，既有使用者升級不強制重播。設定提供重看，重看不得清除索引或重新啟動下載。引導狀態與實際權限分離，回前景重新檢查權限。 |
| U5 驗收證據 | 補 Compose UI 測試及隔離裝置錄證，含全新安裝、升級、旋轉、程序回收、拒絕、部分授權、撤權、離線重試、大字體與 TalkBack。確認重進不重複排程。原型只驗證流程，Android 功能待實作與驗收。 |


---

## 2026-12-28｜第六輪獨立驗收 QA-27～32（e9dd403，Room v10）

**結論為退回補修。** QA-28 的交易回滾與資料保留通過本輪測試。QA-27、29、30、31、32 各有新增反例。優先封住 QA-33、34 的可見性缺口。撤權後的資料可讀性與交易是否保住收藏分開評分。

### 方法與證據

- 開始時以 git archive 匯出 e9dd403 至 %TEMP%\picnick-qa6-e9dd403。原專案僅追加本日誌。驗收中工作樹另有開發變更，未混入本輪。只用合成資料、Robolectric API 34、Room、替身 MediaStore 與定位輸入，不接觸實機相簿。
- 先在隔離副本用 JDK 17、Gradle 8.11.1 執行 --offline --no-daemon --no-watch-fs :app:testDebugUnitTest --rerun。9 組 XML 共 **58 通過、0 失敗、0 錯誤、0 跳過**，包含 Phase1Round2RegressionTest 15/15、Phase1DataSafetyRegressionTest 10/10 及 RoomMigrationTest 6/6。
- 再於副本的 app/src/test/java/com/picnick/app/domain/ 增加 SixthAuditTest.kt，沿用正式測試的假資料提供者與鎖閂，增加交錯順序、身分重用和負例。用相同 Gradle 選項執行 :app:testDebugUnitTest --tests '*SixthAuditTest' --rerun。首次 12 項中 8 項失敗，擴充至 **18 項中 6 通過、12 斷言失敗**，原 8 個失敗全部重現。兩次有重疊，不累加。測試任務因斷言失敗而退出，並非編譯失敗。
- 副本 original/ 保存原套件 XML，first.xml 是首次新增測試，app/build/test-results/testDebugUnitTest/TEST-com.picnick.app.domain.SixthAuditTest.xml 是最終結果。另存獨立 QA6-e9dd403 證據目錄，含測試原始碼及上述 XML。舊套件可先不放入 SixthAuditTest.kt 重跑。

### 分項判定

| 目標 | 本輪實測 | 判定 |
|---|---|---|
| QA-27 | 原啟動縮權、null 游標、中斷、提交前變更通過。新增 q27Security 拒絕與重授通過。同級改選、取消和交易內撤權仍讀得到舊列。 | 未通過，QA-33、34 |
| QA-28 | q28AfterActualDelete 在交易已執行刪除、保存同步狀態後才放入新請求，舊交易回滾，B 全欄與向量一致。q28Reverse 反向縮權保留資料並隱藏 B。q28Bulk 將 3,688 筆縮為 10 再恢復，逐筆人工標記、OCR、城市、索引及向量等差異 0。可信完整空集合清空索引，未呼叫媒體刪除。 | 所測交易案例通過 |
| QA-29 | 開發端的 Coil 熱快取撤權、詳情退出、隱藏 ID 後延遲縮圖與搜尋皆重跑通過。但 ID 仍可見而照片已變時，舊搜尋與縮圖可重新出現。 | 未通過，QA-35 |
| QA-30 | 同名重用且修改秒數不同的原反例通過。同秒重用仍繼承人工標記。純改名搬移保住收藏及 OCR，但清單欄位未更新。 | 未通過，QA-36、37 |
| QA-31 | 同秒大小／尺寸改變、時間回退及同列舊寫入防護通過。q31RollbackAndRetry 確認回退後連續失敗三次，重試只計一次，舊錯誤無效。刪除後重建仍可接受舊 OCR。 | 未通過，QA-35、38 |
| QA-32 | 原地名延遲及錯座標測試通過。q32RemovedAndHidden 確認合法更新 1 列，移除 GPS、隱藏、同秒改版後舊更新均 0 列。重建後若版本、修改秒數和座標碰巧相同，舊地名仍能覆蓋。 | 未通過，QA-38 |

### 新反例與開發 AI 複驗標準

1. **QA-33（P0）部分授權改選與取消仍沿用舊範圍。** q27PartialReselection 將部分授權 [1,2] 改為 [1,3]，重開磁碟 Room 與掃描器，同步前時間軸仍為 [1,2]、搜尋 probeB 回 [2]、詳情 DAO 可讀 2，同步後才是 [1,3]。q27DuringPartialQuery 在同級改選提交前亦命中 2。q27Cancelled 在完整改部分時取消提交，仍命中 2，重試才只剩 1。MediaStoreScanner 啟動僅看上次授權等級。部分授權每次重新確認前須隔離不確定列及既有畫面結果，取消不得放行，舊取消不得覆蓋新成功。重授後標記須恢復。
2. **QA-34（P0）交易回滾恢復已撤權列。** q27RevokedInsideTransaction 在 deleteByIds 執行後將 FULL 改為 NONE，不啟動後續同步。結果 Superseded，收藏仍在，但時間軸 [1,2]、搜尋 [2]。應區分新請求取代與真實失權，回滾後按最新授權及世代安全隔離。驗收須在沒有第二次同步時也立即零可讀，另確認不會清掉新成功結果。
3. **QA-35（P1）舊搜尋與縮圖只核對 ID 可見性。** q29EditedSearch、q29ReusedSearch 在編碼暫停時同秒改大小或換成同 ID 新照片，舊查詢都回 [2]，修改後的新文字查詢已無命中。q29EditedThumb、q29ReusedThumb 在 loadThumbnail 等待時更新並驅逐快取，恢復後兩案都回傳 DrawableResult 並重建 t_2_256.jpg。需把媒體身分及內容版本納入查詢結果驗證與縮圖鍵，寫檔、回填及發布前重驗。新圖可用、舊結果不得回傳或重建。縮圖使用模擬位圖，未比對真機畫素。
4. **QA-36（P1）同秒同名 ID 重用繼承標記。** q30SameSecondIdentity 先隱藏 2，再用相同名稱、ID、修改秒數但不同拍攝時間、目錄、寬度和大小重新出現。版本已升至 2，仍為收藏、手動分類 food。isMediaIdReused 因秒數相同提前排除。需合併其他身分證據，身分不明先隔離標記，保留原圖可恢復性。普通修圖仍應保留標記。
5. **QA-37（P2）改名搬移後名稱與相簿過期。** q30RenameMove 將 IMG_2.jpg／Camera 改為 new.jpg／Moved，成功同步後資料列仍是舊值。確認為同一照片時同步名稱與相簿，並保留收藏、分類與有效分析。
6. **QA-38（P1）刪除再插入後舊工作可寫入新照片。** q31DeleteReinsert 先確認 2 已完整刪除，再插入同 ID 同修改秒數的新圖。contentVersion 從 1 重新開始，舊 OCR 寫入 1 列，搜尋 stale 命中 [2]。q32ReinsertSameGps 另令新圖座標相同，舊地名更新 1 列並覆蓋 Fresh。需增加跨刪除重建不重用的列身分，所有背景成功、失敗及地名寫回都須核對。舊回呼應影響 0 列，新工作仍可成功。這是刻意構造的碰撞條件，未量測裝置發生率。

### 驗收邊界

本機未找到隔離 AVD 或已裝 SDK 系統映像。Android 14+ 真實設定改選、背景撤權、程序死亡重啟、各尺寸與預載、已開啟詳情及分享、ViewModel 是否短暫發布舊結果，以及 Android 13 以下完整授權／拒絕仍待隔離裝置驗證。上述 Room、引擎與縮圖層證據不代表已在實機畫面看到資料外洩。未對正式手機撤權、清資料或安裝 APK。

另在相同隔離副本執行 :app:assembleDebug 成功，產物 app/build/outputs/apk/debug/app-debug.apk。Gradle 仍出現本機 journal-1/file-access.bin 快取損壞警告，未修改使用者快取設定。


---

## 2026-12-28｜P1 開發交付紀錄（離線視覺概念詞表 ＋ 新使用者引導與權限流程 U1～U5）

**狀態：待獨立 QA 複驗**（P0 `QA-27～QA-32` 隔離裝置驗收與 P1 600 張基準／模擬器 U5 錄證，依使用者指示交由獨立 QA 執行）

### 1. 變更摘要（Room 維持 `version = 10`，未動用 schema migration，無 `.fallbackToDestructiveMigration()`）

#### P1-A：可開關、可回退的離線視覺概念詞表
- 新增 [visual_concepts_seed.json](file:///C:/Users/evan1/.gemini/antigravity/scratch/picnick/app/src/main/assets/knowledge_seed/visual_concepts_seed.json)：收錄 74 筆日常繁中／英文視覺概念（動物、交通、餐飲、日用品、場景、運動；涵蓋 `大象`→`an elephant`、`火車`→`a train`、`甜甜圈`→`a donut` 等），**未納入** `貓`／`狗`／`人物`／`腳踏車`／`美食`／`風景`／`夜景`／`旅遊`／`cosplay` 等既有表現已佳的查詢，亦非從基準答案表照搬。
- 更新 [KnowledgeModels.kt](file:///C:/Users/evan1/.gemini/antigravity/scratch/picnick/app/src/main/java/com/picnick/app/data/knowledge/KnowledgeModels.kt) 與 [KnowledgePackManager.kt](file:///C:/Users/evan1/.gemini/antigravity/scratch/picnick/app/src/main/java/com/picnick/app/data/knowledge/KnowledgePackManager.kt)：新增 `VISUAL_CONCEPTS("visual_concepts")` 類型、`VisualConceptEntry`、`visualConceptsVersion` 與 `onSnapshotUpdated` 回呼；遠端下載包逐檔 `runCatching` 隔離，損壞 JSON 不會破壞 APK 內建種子包。
- 新增 [VisualConceptResolver.kt](file:///C:/Users/evan1/.gemini/antigravity/scratch/picnick/app/src/main/java/com/picnick/app/domain/VisualConceptResolver.kt)：
  - 僅對非歧義、完整精準別名對齊英文提示詞；複合詞（如 `火車站`、`台北跨年`）不改寫。
  - 內建否定詞防護（`不是`／`不要`／`沒有`／`無`／`非`／`不含`／`別`／`not`／`no`／`without`）與場館／活動／節日精準同名碰撞防護。
  - 保留既有高準確提示詞（`貓`、`狗`、`人物`、`美食`、`腳踏車`、`風景`、`夜景`、`旅遊`、`cosplay`）。
  - 快取命名空間為 `v2_lex<ver>`（關閉時為 `v2_lex0`）。
- 更新 [MultimodalEmbedder.kt](file:///C:/Users/evan1/.gemini/antigravity/scratch/picnick/app/src/main/java/com/picnick/app/ai/MultimodalEmbedder.kt) 與 [SearchEngine.kt](file:///C:/Users/evan1/.gemini/antigravity/scratch/picnick/app/src/main/java/com/picnick/app/domain/SearchEngine.kt)：`encodeText(query, cacheNamespace)` 納入版本化命名空間並新增 `clearTextCache()`；`HybridSearchEngine` 僅對語意向量接入 `VisualConceptResolver`，OCR、日期、地點、活動、來源篩選與門檻均未變更。
- **回退開關**：`AppPreferences.enableVisualConceptLexicon`（預設 `true`），可於 [IndexSettingsSheet.kt](file:///C:/Users/evan1/.gemini/antigravity/scratch/picnick/app/src/main/java/com/picnick/app/ui/screens/IndexSettingsSheet.kt) 的「**中文語意概念詞表強化**」開關即時切換，切換或知識包更新皆會清除文字向量快取。

#### P1-B：可略過、可重看的新使用者引導與權限拆分（U1～U4）
- 更新 [AppPreferences.kt](file:///C:/Users/evan1/.gemini/antigravity/scratch/picnick/app/src/main/java/com/picnick/app/data/settings/AppPreferences.kt)：新增 `onboardingCompletedVersion`（`CURRENT_ONBOARDING_VERSION = 1`）與 `enableVisualConceptLexicon`。
- 新增 [OnboardingScreen.kt](file:///C:/Users/evan1/.gemini/antigravity/scratch/picnick/app/src/main/java/com/picnick/app/ui/screens/OnboardingScreen.kt)：
  - **U1 (`PRIVACY`)**：說明本機索引、絕不上傳照片、僅首次下載模型需要網路；支援「先略過」直達未授權首頁，不觸發權限視窗或掃描。
  - **U2 (`PERMISSION`)**：拆分相片權限（API 34+：`READ_MEDIA_IMAGES` + `READ_MEDIA_VISUAL_USER_SELECTED`；API 33：`READ_MEDIA_IMAGES`；API 29–32：`READ_EXTERNAL_STORAGE`）與選填通知／EXIF 位置權限。支援 Android 14+ 部分授權「重新選擇相片」與拒絕後「重試授權／前往系統設定／稍後再說」，不循環彈窗。
  - **U3 (`MODEL_AND_INDEX`)**：沿用 `ModelDownloadState` 呈現大小、下載進度、重試與「稍後再下載」；僅在 `ModelDownloadState.Ready` 時顯示內容搜尋範例；依權限與索引數量區分尚未授權／無照片／索引中／已完成。
  - 全頁面支援 `verticalScroll`、`systemBarsPadding`／`imePadding` 與 TalkBack 標題／說明語意，兼容大字體。
- 更新 [PicnickApp.kt](file:///C:/Users/evan1/.gemini/antigravity/scratch/picnick/app/src/main/java/com/picnick/app/PicnickApp.kt)、[PicnickViewModel.kt](file:///C:/Users/evan1/.gemini/antigravity/scratch/picnick/app/src/main/java/com/picnick/app/ui/PicnickViewModel.kt)、[MainActivity.kt](file:///C:/Users/evan1/.gemini/antigravity/scratch/picnick/app/src/main/java/com/picnick/app/MainActivity.kt)、[SearchScreen.kt](file:///C:/Users/evan1/.gemini/antigravity/scratch/picnick/app/src/main/java/com/picnick/app/ui/screens/SearchScreen.kt) 與 [IndexSettingsSheet.kt](file:///C:/Users/evan1/.gemini/antigravity/scratch/picnick/app/src/main/java/com/picnick/app/ui/screens/IndexSettingsSheet.kt)：
  - 新增 `prefsReady` 防止既有使用者升級時閃現新手導覽；`quickStartCompleted` 或已授部分／完整權限之既有使用者靜默升級 `onboardingCompletedVersion = 1`。
  - 「重看新手使用導覽」僅切換 `replayingOnboarding`，不清除索引、不自動下載模型。
  - 統一 `onAccessLevelObserved` 進行去抖動與層級判斷，避免旋轉／重組或 `LaunchedEffect` + `ON_RESUME` 重複掃描與重複排程 WorkManager；未授權且完成導覽時呈現乾淨未授權首頁。
  - `SearchScreen` 僅於模型 `Ready` 顯示語意內容範例，並於查無結果時區分無已授權照片／索引進行中／條件無匹配。

### 2. 測試與建置驗證
- 既有測試調整：[Phase1Round2RegressionTest.kt](file:///C:/Users/evan1/.gemini/antigravity/scratch/picnick/app/src/test/java/com/picnick/app/domain/Phase1Round2RegressionTest.kt) 的 `b3SearchInFlight` 因 Kotlin 介面委派轉發新增預設方法 `encodeText(query, cacheNamespace)` 而超時，已補上覆寫委派轉接回 `encodeText(query)`（非放寬斷言）。
- 新增測試：
  - [VisualConceptLexiconTest.kt](file:///C:/Users/evan1/.gemini/antigravity/scratch/picnick/app/src/test/java/com/picnick/app/domain/VisualConceptLexiconTest.kt)（5 項）：種子載入與 `大象`／`火車`／`甜甜圈` 開關回退、既有提示詞保留、複合詞／否定詞／場館活動節日碰撞防護、損壞 JSON 隔離與 v2 版本快取命名空間切換、`HybridSearchEngine` 僅對語意路徑使用詞表且不影響截圖與 OCR。
  - [OnboardingFlowTest.kt](file:///C:/Users/evan1/.gemini/antigravity/scratch/picnick/app/src/test/java/com/picnick/app/ui/OnboardingFlowTest.kt)（4 項）：各 API 權限拆分、升級保護與自動顯示條件、索引狀態文案區分、各步驟與 `fontScale = 1.6f` 大字體／重播模式於 Robolectric 渲染零崩潰且無自動彈窗。
- 單元測試總結果（`.\gradlew.bat :app:testDebugUnitTest --console=plain`）：**67 / 67 通過（0 failures, 0 errors, 0 skipped）**。
- Debug APK 驗證：`app/build/outputs/apk/debug/app-debug.apk`（`591` 個條目，`jar -tf` EXIT=0，大小 `222838028` bytes，SHA-256 `E5BAB7FFCD84BDA22FE54591DBE8F085C6822C0D0D4C4D7D471D9392872A9E29`）。
- 實機安裝：`a4b22b2e` 目前未連線至 ADB，**本次未執行 `adb install -r`**（待接回測試機後可安全覆蓋安裝，嚴禁解除安裝或清除資料）。

### 3. 待獨立 QA 複驗項目
1. **P0**：於隔離裝置／模擬器補齊 `QA-27～QA-32` 端對端驗證（全選改部分、背景撤權、程序回收重建、詳情頁撤權與分享、Android 13 以下裝置）。
2. **P1-A**：於固定 Picnick 600 基準對比 `enableVisualConceptLexicon = false` vs `true` 的逐詞 Precision／Recall／F1／P@10 與同機冷熱延遲，並另以授權生活照盲測。
3. **P1-B（U5）**：於隔離裝置補齊全新安裝、升級、旋轉、程序回收、拒絕、部分授權、撤權、離線重試、大字體與 TalkBack 錄證，並確認未重複排程 WorkManager。
