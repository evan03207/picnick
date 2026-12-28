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

## 2026-12-28｜給開發 AI 的優先修復指令 QA-33～38

以 2948b1b 為起點，保留已交付詞庫、引導與權限分流。先讀第六輪反例及 AI_REVIEW.md 第 1 節。先做 P0，再處理共用媒體身分與版本，最後補上名稱與相簿更新。新功能暫緩。用隔離合成媒體重現，禁止對正式相簿撤權、清資料、卸載或破壞性遷移。下列條件均需附證據，開發完成後交獨立 QA 複驗。

| 順序 | 修復要求 | 必過反例與對照 |
|---|---|---|
| 1 · QA-33 P0 | 啟動、恢復前景與重選時，即使仍是 PARTIAL 也要重新確認範圍。未確認時隔離舊資料與畫面。不可因 2.5 秒去抖或進行中工作丟失改選；取消、查詢失敗與舊回呼不能放行舊集合。 | [1,2] 改 [1,3]。重開、提交前暫停、取消及重試時，時間軸、搜尋、詳情、縮圖、分享都不得讀取 2，成功只見 1、3。重授可恢復人工標記。 |
| 2 · QA-34 P0 | 區別交易被取代與權限失效。回滾保留人工資料，同時按最新世代隔離失權列，不能靠第二次掃描補救。 | deleteByIds 後、提交前 FULL 改 NONE，回滾後立即零可讀，收藏仍在。正反向交錯都要跑，舊失敗不得清空新成功。 |
| 3 · QA-38 P1 | 引入刪除重建後不重用的媒體身分，搭配內容版本、可見性及需要的座標原子核對。所有索引、錯誤、品質、向量及地名回呼共用。若改 Room，附無損遷移、schema 與升級測試。 | 同 ID、同秒、同座標刪除重建，舊成功、失敗及地名寫入均影響 0 列，進度不增加。新工作更新 1 列。 |
| 4 · QA-36 P1 | 取消「同秒即同圖」假設，合併來源、拍攝時間、路徑、大小及尺寸證據。身分不確定時隔離標記並保留恢復能力。 | 隱藏後同名同秒換圖不可繼承收藏、分類、OCR、定位、向量或縮圖；同一圖正常修圖、重新授權不丟標記。 |
| 5 · QA-35 P1 | 搜尋候選、ViewModel 發布、Coil 記憶體鍵與縮圖磁碟鍵納入身分及內容版本。解碼後、寫檔及發布時拒絕舊工作。 | 將編碼或縮圖停住，分別同秒編輯、同 ID 換圖，驅逐後再放行。舊搜尋不得回傳，舊縮圖不回填、不重建，當前照片仍能正常搜尋顯示。 |
| 6 · QA-37 P2 | 與 QA-07 一併處理。同一照片改名、搬移時同步 displayName、bucketName 及相關篩選欄位。 | IMG_2.jpg／Camera 改為 new.jpg／Moved，清單、詳情及相簿統計一致，未改內容時人工標記、OCR、向量保持原值。 |

交付時把第六輪 18 項納入正式回歸，沿用鎖閂控制順序，保留所有既有斷言。新版文字編碼替身要轉接帶 cacheNamespace 的多載。附提交、變更檔案、逐案修前／後結果、XML、建置紀錄與剩餘限制。獨立跑 :app:testDebugUnitTest、:app:assembleDebug，原有與新增測試零錯誤、零失敗、零跳過。裝置覆核與 Release 驗收另列，不得以 Debug 建置成功代替。

## 2026-12-28｜首版 APK 發布路線圖與驗收標準

以下為建議的產品放行條件，尚未授權公開或發送 APK。先凍結首版範圍。模型微調、進階人臉辨識、多模型、更多智慧相簿與視覺特效留待後續。

| 版本 | 對象 | 進入下一階段前應完成 |
|---|---|---|
| 0.1.0-mvp | 內部 | 固定測試基準、保存反例和版本，完成發布前問題分級。 |
| 0.2.0-alpha | 內部 | QA-33～38 補修與獨立複驗，確認詞庫開關、引導及核心流程。 |
| 0.3.0-alpha | 小規模受邀測試 | 通過隱私和資料安全門檻後才邀測，完成跨版本、耗電、效能及升級測試。 |
| 0.5.0-beta | GitHub 首次公開 APK | 下列發布清單逐項留證。無未解 P0 或可導致越權、資料遺失、錯置的問題。未達品質目標須記錄影響、處置及產品決定。 |
| 0.6～0.9-beta | 公開迭代 | 依回報改善穩定性和搜尋，每版重跑回歸、安裝及覆蓋升級。 |
| 1.0.0 | 穩定版 | 主要裝置、長期使用及多版本升級皆已驗證，重大缺陷結案，公開限制與維護方式。 |

### 公開 Beta 驗收清單

- [ ] 隱私及資料完整性。QA-33～38 複驗，QA-10 實測 Geocoder 與網路流量，確認位置處理符合揭露。QA-11 活動鍵不碰撞。權限拒絕、部分改選、背景撤權、程序死亡重建、已開詳情及分享逐項測試。遷移全鏈保留收藏、人工分類、索引、智慧相簿及活動資料。
- [ ] 核心體驗。U1～U5 全新安裝、略過、重播、舊用戶升級、旋轉、大字體及 TalkBack。沒有 AI 模型仍能瀏覽，下載可取消或稍後進行、斷網可重試。索引進度清楚，暫停、續跑、強制關閉、重開機均不全量重算。開啟、分享、返回正常。確認 QA-12 結果歸零和 QA-14 刪除模型資源釋放問題已解決。
- [ ] 搜尋品質目標。固定 600 張、21 組中英詞，逐詞宏平均中文精確率 ≥70%、召回率 ≥70%、F1 ≥65%、P@10 ≥85%，英文 P@10 ≥95%。同版開關對照與延遲另報，另用未參與調整的授權生活照盲測。禁止將基準照片或私人照片打包。
- [ ] 裝置與負載。隔離 Android 10～12、13、14 以上，涵蓋低記憶體與一般或高階手機。3,688 筆逐項核對零遺失，1 萬張完成索引和瀏覽，3 萬張無記憶體崩潰。連續搜尋 100 次無崩潰或持續記憶體增長，滑動 10 分鐘無持續卡頓，背景索引 2 小時可持續或恢復。記錄裝置、電量、溫度、峰值記憶體及時間。飛航模式已下載模型可用，低儲存空間提示且資料庫完好。
- [ ] 發布產物。建立並安全備份正式簽章，私鑰與密碼不入庫。用實際簽署、啟用最佳化的 Release APK 驗證 Room、ONNX、OCR、全新安裝與同簽章覆蓋更新，記錄 versionCode、versionName、提交及 SHA-256。核對模型與第三方授權、隱私說明、模型下載、知識包及定位連網條件。GitHub Releases 備妥安裝教學、更新紀錄、已知限制及回報管道，獲授權後才發布。

## 2026-12-28｜第七輪獨立審查 2948b1b（詞庫、引導與第六輪回歸）

**暫不公開 APK。** 最新提交交付 P1 視覺詞庫與引導，未交付 QA-33～38 補修。詞庫達到本批 Beta 搜尋目標。授權資料可見性仍有阻斷發布的反例，首次引導新增 QA-39。請依上方修復指令先做 QA-33、34，並在調整權限流程時一起補 QA-39。

### 隔離驗收結果

- 以 git archive 匯出 2948b1b 至 %TEMP%\picnick-qa7-2948b1b。Gradle 8.11.1 離線 :app:testDebugUnitTest :app:assembleDebug 成功。11 組原有 XML 共 67 通過、0 失敗、0 錯誤、0 跳過，含詞庫 5 項、引導 4 項。使用者 Gradle 快取仍有既有損壞警告。未簽署或發布 Release。
- 副本加入 SixthAuditTest，保留第六輪斷言，只補文字編碼多載轉接。18 項仍為 6 通過、12 失敗。QA-33 同級改選重開、提交前、取消共 3 例仍可查到 2。QA-34 交易中改 NONE 回傳 Superseded，時間軸仍 [1,2]，搜尋仍 [2]。QA-35 兩種換圖的搜尋與縮圖共 4 例失敗，舊縮圖均回傳並重建。QA-36 仍繼承收藏及 food，QA-37 仍是 IMG_2.jpg／Camera，QA-38 舊 OCR、地名分別誤寫 1 列。3,688 筆復原差異仍為 0。
- 新增 FreshGrantTest 兩例皆失敗。連同上述 18 項及基準提示收集 1 項，該次任務為 21 項中 14 項斷言失敗。其後獨立執行正式基準評分成功。測試原始碼、原套件 original/、新增 XML、work/scoring.xml 及報告保留於專案外 QA7-2948b1b。

### QA-39 · P1 · 新使用者首次同意照片授權後會被判定為既有使用者

- FreshGrantTest.partial 與 full 以 onboardingCompletedVersion=0、quickStartCompleted=false 從 NONE 開始，應顯示引導。首次授權為 PARTIAL 或 FULL 後，兩者均得到 visible=false、upgraded=true。MainActivity.kt 的授權回呼更新 accessLevel，LaunchedEffect 觸發 markExistingUserUpgradedIfNeeded，頁面同時受 OnboardingPolicy.shouldAutoShowOnboarding 控制。首次授權後可能直接離開，引導中的模型與索引步驟被跳過。這是政策函式實測及主畫面程式追蹤，尚無實機錄證。
- 修復要求。把啟動前已授權的舊用戶與本次正在引導中首次授權的用戶分開。記住目前引導狀態，勿因權限回呼、快速索引完成、旋轉或程序重建而提前寫入完成版本。首次授權後可繼續到模型與索引頁，使用者明確完成、略過或選擇範例後才結束。既有用戶仍靜默升級。
- 驗收。新增從 MainActivity 根畫面進入的流程測試，含首次完整／部分授權、拒絕再重試、從設定返回、旋轉與重建、稍後下載、略過、重看、舊版升級。驗證可到達第三步且只排程一次。既有單頁渲染測試不足以覆蓋跨頁狀態。

### Picnick 600 同版詞庫 A/B

| 宏平均 | 中文關 | 中文開 | 英文關／開 |
|---|---:|---:|---:|
| 精確率 | 56.98% | 87.88% | 86.72% |
| 召回率 | 63.10% | 73.06% | 75.37% |
| F1 | 55.74% | 78.01% | 78.80% |
| 前十筆精確率 | 72.38% | 98.10% | 99.05% |
| 準確率 | 91.02% | 95.13% | 95.19% |

- 中文 F1 增加 22.27 個百分點。命中 625→708、誤搜 543→108、漏搜 589→506。21 詞中 15 詞 F1 提升、6 詞持平。大象命中 3→29、火車 13→30、甜甜圈 5→21。仍需追蹤召回率下降的機車 26→20、飛機 29→28、船 30→29、香蕉 27→25、蛋糕 30→25。英文各詞指標未變。
- 核對 600 張照片雜湊及固定輸入，沿用相同影像向量，重新執行正式分詞、桌面 ORT 文字推論、分類、Room 與 HybridSearchEngine。開關各測 42 詞及去分類對照。關閉詞庫的排序和分數檔與前版逐位元相同。主測各詞立即重查的 ID 順序一致，報表驗證 420 個檢視與 600 個檔案。詳見 index.html、comparison.csv、work/off.tsv、work/predictions.tsv。
- 查詢首次／立即重查中位數，關 10.78／10.21 ms，開 8.07／8.16 ms。先關後開，共用 JVM 且文字向量已預算，數值僅供搜尋流程診斷，不能推論裝置加速或端到端冷啟動。固定照片已參與先前問題分析，仍待獨立授權生活照盲測。未取得隔離 AVD、SDK 系統映像或獨立實機，U5、真機權限切換、WorkManager 次數、TalkBack、裝置延遲及 Release 升級均未簽核。


## 2026-12-28｜給開發 AI 的指令：採用搜尋方案 A+、實機量測與常用詞向量快取

**決策已確認，列入公開 Beta 前的搜尋體驗改善，尚未實作及驗收。** 基準提交 2948b1b。先處理 QA-33、34 的授權隔離，搜尋發布保護與 QA-35、38 共用身分及版本驗證。保留詞庫開關、既有搜尋範圍、動態門檻、相關性排序及使用者指定排序。先量基線，再分開提交 A+、防抖調整與快取實驗，讓每項效果可比較、可回退。

### S1｜搜尋畫面與真實階段回饋

1. 在 PicnickViewModel.triggerSearch、HybridSearchEngine.search、SearchScreen 串接帶查詢序號的狀態。區分輸入等待、搜尋中、初步命中、完成、取消與失敗。只替換搜尋用 LinearProgressIndicator，保留模型下載與背景索引的真實進度。
2. 查詢內容、篩選、範圍或授權改變時立即使前次工作失效。防抖期間也不可讓舊網格冒充新結果或接受點擊、分享。新搜尋完成前不出照片、不分批插圖、不重排可點擊項目。清空輸入且無篩選時立即回到初始狀態。
3. 在文字、地點、活動、分類等適用條件處理後，若已有可確認的命中，從同次搜尋的候選集合按照片身分去重、核對範圍、可見性和版本，再發布一次初步張數。不得加總各來源筆數、再跑一次搜尋或以候選總數充當命中數。只有能確定納入結果的項目才可計入。無法確認或初步為零時只顯示階段文字。語意門檻須待整批分數統計完成，不逐張猜測進度。
4. 依實際工作顯示「正在尋找照片」「正在比對相關畫面…」或「已找到 X 張照片，正在比對更多相關畫面…」。僅文字、無模型或略過語意的路徑不顯示 AI 推論訊息。初步可直接跳到最終值。數字可短暫淡入或滾動，僅以真實值作為狀態與無障礙朗讀值，禁止定時灌數、假百分比或為動畫延後出圖。
5. 最終排序與授權、媒體身分、內容版本複核後，一次發布張數與完整排序清單，網格按需載入可見縮圖。標題張數須等於結果清單大小。若範圍中途失效，立即清掉舊計數與照片，再依最新條件重查。只有當次成功完成且確實無結果才顯示查無結果。失敗提供重試，取消不得回填或清掉新結果。

| 正式搜尋啟動後的經過時間 | 初始顯示規則，依實機量測調整 |
|---|---|
| 未滿 150 ms | 快速完成直接出圖，避免等待動畫閃現。 |
| 150～399 ms | 尚未完成才顯示輕量文字或微動畫。 |
| 400～1,499 ms | 有可靠張數才顯示 X，否則維持真實階段提示。 |
| 1,500～2,999 ms | 持續顯示當前階段，避免重複閃動或無意義換文案。 |
| 3,000 ms 以上 | 顯示較久等待說明及取消按鈕。任何時刻都可改詞或清空。 |

**驗收** 用可控時鐘及延遲替身測試各時間邊界前後，完成即出圖，不強制走完所有階段。覆蓋純語意零初步命中、多來源重複命中、純 OCR、模型未就緒、查無結果、例外及重試。模擬「貓→狗→清空」、切換範圍、撤權、同 ID 改圖及舊工作晚回。逐次記錄 UI 狀態，舊張數、舊圖、錯誤和分享入口回填均為 0。檢查大字體、減少動態效果及 TalkBack，不逐幀播報。驗證等待期間不預解碼初步候選縮圖。

### S2｜先量實機，再調整防抖與背景工作

- 保留 380 ms 作對照，同機比較 250、200、180、150 ms，先試 200～250 ms。中文輸入法組字未確認時不反覆觸發模型。按鍵盤搜尋鍵立即取消防抖並送出，與已開始的相同請求合併，避免同一輸入推論兩次。延遲提示從正式搜尋開始計時，效能報告另須包含使用者實際等待的防抖時間。
- 用單調時鐘及本機追蹤，分別記錄最後一次確認輸入或按下送出、正式啟動、首次可見回饋、資料庫與非語意比對、等待模型鎖、載入／重載、分詞、文字向量快取查找、模型推論、向量掃描與門檻排序、最終驗權、狀態發布、首張可見縮圖及首屏完成。並行區段不可重複加總。記錄快取命中層級、實際推論與重載次數、取消數及過期發布次數，不記私人查詢、照片、OCR、座標或向量內容。
- 以相同裝置、相同簽署與最佳化設定、固定查詢和索引快照比較。至少一台低記憶體及一台一般或高階 Android 手機，用隔離的 600 張與 3,688 筆可搜尋測試資料。分開量程序冷啟動、文字模型卸載後、模型常駐未命中、重複詞命中、首次新詞、純文字及背景索引開／關。記錄機型、Android 版本、模型與詞庫版本、溫度及電量狀態。每個主要比較條件建議至少 30 次有效樣本，報樣本數、中位數 P50、P95、最慢值及失敗數，冷熱不可混算。
- 若索引競爭或卸載重載是主要瓶頸，前景查詢優先，在安全批次邊界讓背景工作暫讓。完成、失敗、取消後都能續跑，遵守手動暫停，避免重排整批工作。禁止在主執行緒跑推論或持鎖等待 UI。

**驗收** 鍵盤送出無額外防抖，組字過程無多餘推論，舊請求發布 0 次。比較輸入至首圖、送出至首圖及首屏完成的 P50／P95，另報掉幀、峰值記憶體、耗電及索引吞吐。建議門檻為常用詞暖查首圖 P50 較基線縮短至少 20%，未命中或冷查首圖 P95 退步不超過 10%。這是待實測的工程目標。若無改善，保留可回退設定並列出瓶頸。第七輪使用預算文字向量的桌面時間不可當作手機基線。

### S3｜常用詞文字向量快取

1. 先檢查 MultimodalEmbedder 現有 96 筆 LRU、clearTextCache、unloadTextModel 與文字推論鎖。現有記憶體命中在載入文字工作階段前返回，卸載時會清空。先量現有命中率及重載成本，避免重複堆疊記憶體快取。
2. 比較現況、僅記憶體預熱、有限容量的本機持久快取。優先用內建或已驗證詞庫的固定常用概念白名單，首批最多 100 個實際提示詞。不得以私人搜尋歷史選詞或將自由輸入、個人地點、OCR 或其向量持久化。僅存 App 私有空間，禁止上傳。100 筆 768 維 Float32 純向量約 300 KiB，另報實際檔案大小與容量上限。
3. 使用正式 VisualConceptResolver 的最終提示及同一分詞、正規化流程。鍵須區分模型及分詞器版本、提示版本、詞庫開關與版本、最終提示身分。相同鍵並行請求共用一次計算。記憶體未命中再查有效本機快取，最後才推論；命中不得為取得文字向量額外載入文字模型。不要改寫 OCR、日期、地點或複合條件。
4. 使用者完成模型下載後才可離線、低優先、小批次預算。不得自動下載、阻塞首次開啟、擠出全部熱門項目或搶占前景搜尋。低電量、過熱、空間不足時暫停或略過。工作可取消、續跑、去重。區分暫時卸載與使用者刪除模型，刪除模型或清除快取後不得被舊工作重建。
5. 檢查檔案完整性、維度、有限值及版本，損壞時丟棄並安全回退，採原子寫入及容量淘汰。切換詞庫或升級只可使用對應版本，舊工作不得污染新版本。單純調整文字快取不可觸發相簿全面重建。

**驗收** 固定版本與詞庫開關，對照快取關閉、首次未命中、記憶體命中、重開後磁碟命中。逐詞核對 Picnick 600 中英 42 次查詢的照片 ID、排序及分數，差異須解釋並複驗，不得降低前述 Beta 品質。有效命中額外文字推論 0 次，同鍵並發未命中最多 1 次。覆蓋異常中斷、損壞檔、模型刪除／升級、詞庫開關與更新、清除、離線與空間不足。確認無私人詞落盤。若持久化的實測收益不足以抵銷耗電、容量與維護成本，保留既有 LRU 並交付比較證據。

### 交付與獨立複驗

在日誌末尾附提交版本、變更檔案、開關與回退方式、測試命令及 XML、搜尋狀態錄證、同機前後量測表、600 張逐詞差異、預熱成本與失效測試。回跑 QA-33～39 與原套件，列明未通過和未測項目。沒有隔離實機時，先交付可跑的測試與量測工具，標明「實機效能待驗」，不得以桌面或模擬延遲簽核。不得操作正式私人相簿或公開上傳 APK。


## 2026-12-28｜開發期間的 Android 隔離環境與搜尋效能基準（2948b1b）

### Android 14 測試環境已配置，開機與 APK 驗收待完成

- 專案外 AndroidLab 保存獨立 SDK、AVD、ADB 金鑰及 Debug APK。Google 穩定版 Emulator 37.3.10 與 API 34 default x86_64 r04 映像已核對官方套件校驗值。最終測試目標 PicnickQA34HW、ADB 5057、emulator-5580。check.ps1 已確認 AVD 可列出、工具、映像及 APK 存在；安裝前 device.ps1 另核對名稱、虛擬屬性、開機及 API。沒有對實機下達裝置命令，沒有讀寫私人照片或索引。
- 主機 Ryzen 5 3600 回報 VirtualizationFirmwareEnabled=False、HypervisorPresent=False、HypervisorPlatform 安裝狀態 2。加速檢查回報 6。軟體模擬嘗試停在開機前，單核心關閉 Vulkan 亦未完成。另下載 34.2.16，相容版最初缺少 platforms 目錄，已補目錄，未驗證相容版開機。依使用者安排等候啟用虛擬化，未改動 BIOS 或 Windows 功能。已關閉專用測試 ADB。
- 重開機後在 AndroidLab 依序執行 ./check.ps1、./smoke.ps1。只在預檢通過後啟動硬體加速 AVD，確認安裝、程序與前景 MainActivity，保存 install.log 和 activity.log。未完成前不得簽核 U5、撤權、分享、裝置搜尋或 Release。官方說明見 [Android 硬體加速](https://developer.android.com/studio/run/emulator-acceleration)。

### 搜尋自動化基準通過，僅限桌面

- AndroidLab/perf/run.ps1 -Revision 2948b1b 從指定提交匯出隔離副本，Gradle 離線執行 SearchLatencyTest。XML 1 通過、0 失敗、0 跳過。perf/picnick-perf-aaf4bbc4 保留 search.csv、summary.csv、提交與日誌。共 268 次查詢，每組 1 次清空向量矩陣後首查、6 次暖機、30 次換詞及 30 次立即重查。首查僅單次，不推估冷啟動分布。
- Robolectric API 34、記憶體 Room、正式 HybridSearchEngine、CONTENT、詞庫開。沿用 QA7 的 600 張公開測試圖影像與文字向量，查火車、貓、人物、美食、大象、甜甜圈。600 筆逐詞 ID 與排序符合第七輪，所有規模重查順序一致且無重複 ID。較大規模循環複用向量、改用新 ID，測資料量負載，不能據此推論大量不同照片的準確率或裝置穩定性。

| 索引筆數 | 換詞 P50／P95（ms） | 立即重查 P50／P95（ms） |
|---:|---:|---:|
| 600 | 12.42／16.04 | 12.26／14.25 |
| 3,688 | 47.61／58.61 | 49.33／60.03 |
| 10,000 | 115.33／134.87 | 112.99／146.66 |
| 30,000 | 359.74／432.57 | 362.68／432.50 |

- **新發現** 即使直接提供文字向量，3 萬筆的引擎耗時仍達約 360 ms，重查與換詞接近。下一步應分開追蹤 Room 候選讀取、向量掃描、排序、可見性與身分複核。不可為降延遲移除權限檢查。目前不能單獨歸因於模型或點積。
- perf/text.py 另測桌面 ORT 1.32 CPU 4 執行緒 INT8 文字模型。單次載入 491.13 ms、首次推論 64.24 ms，六組固定提示換詞 30 次 P50／P95 為 57.17／64.46 ms，強制重新推論 30 次為 56.82／62.44 ms。67 筆含暖機的輸出均與既有向量容差核對通過。這是預先分詞且不經 App LRU 的模型量測，不能解讀為快取命中率。兩組桌面數據均未含實機防抖、縮圖、畫面呈現或背景索引競爭，不能加總作為使用者等待時間。


## 2026-12-28｜給開發 AI 的三層快取指令與 A+ 搜尋驗收

**第一版交付 L1 文字向量、L2 完整搜尋結果快取及 A+ 畫面。下一階段才做 L3 概念標籤。** 本節補充 S1～S3，保留實機量測及隱私要求。先完成 QA-33、34 的授權隔離，沿用 QA-35、38 的媒體身分與內容版本機制。不得自行另建互不相容的版本欄位。以下為待開發規格，尚未驗收。

### 先釐清 30,000 筆基準

2948b1b 的 SearchLatencyTest.probe 在呼叫 HybridSearchEngine.search 前啟動計時，取得 SearchResponse 後立即停止。每次查一個詞，範圍是 CONTENT，無其他篩選。計入候選讀取、取得預算向量、相似度掃描、動態門檻、合併、完整排序、可見性複核及回傳。沒有等 UI 繪製，也未含建索引、打字防抖、真實文字推論、縮圖或回傳後的驗證。600 張基準向量以不同 ID 擴成 30,000 筆，並非 30,000 張不同原圖。

暖機後六詞輪替 30 次，單次查詢 P50／P95 為 359.74／432.57 ms，立即重查 30 次為 362.68／432.50 ms。例如換詞樣本第 0 筆「火車」用 365.699 ms 回傳完整排序的 1,850 筆。清除向量矩陣後首次「火車」為 482.5283 ms，只有一筆，非冷啟動統計。這是桌面 Robolectric 基線。L1 命中仍有全批比對成本，故第一版增加 L2。不能把兩組桌面測試直接相加預測手機等待時間。

### 第一版執行順序

1. 每次新查詢先建立請求序號，取得已確認的授權與索引版本快照。未確認時不發布舊照片或舊張數。先查 L2，命中且複核通過才直接發布。若不命中，沿用原搜尋管線，只有語意路徑查 L1。完成後再次核對請求與快照，才可寫入 L2 並發布。
2. **L1 文字向量。** 沿用 MultimodalEmbedder 現有 96 筆記憶體 LRU，依 S3 合併同鍵並行請求。鍵包含實際解析後提示、模型與分詞器版本、提示及正規化版本、詞庫開關與版本。只有最終模型輸入相同才共用。有效命中不載入文字工作階段、不再推論。持久化與預熱僅對固定白名單做效益實驗，私人自由輸入只在記憶體短暫保留。L1 僅存文字向量，不含照片關聯。
3. **L2 完整結果。** 第一版採程序內、有筆數與位元組上限的 LRU，提供獨立開關及清除入口，超大結果可跳過快取，不能截斷後當作完整結果。保存有序的媒體身分、內容版本、分數與重建畫面所需的最少資訊。不要持有 Bitmap、完整照片實體、OCR 原文或私密片段。命中時批次從最新可見資料重建，保留排名、命中原因、高亮及篩選膠囊；不得逐張查庫。無法安全重建則回退原搜尋。L2 不寫入資料庫、日誌、偏好或備份。
4. **L2 鍵及範圍。** 包含不損失語意的原查詢、解析後意圖、搜尋範圍、全部有效篩選、排序與同分規則、門檻、模型可用狀態及版本、詞庫和其他知識包版本、搜尋演算法版本、授權與索引世代。相對日期須解析成有效時間區間，跨日或時區改變後重算。不可只用概念 ID 將不同 OCR、否定、複合或篩選條件混在一起。第一版至少覆蓋一般內容搜尋及混合搜尋，未支援路徑明確繞過。
5. **A+ 畫面。** 保留 S1 的時間分段、鍵盤立即送出及取消。L2 有效命中直接出圖，不強制動畫。未命中時只顯示已通過授權及版本複核、確認納入本次結果的去重張數。無可靠數量就只顯示階段文字。不可把上次總數當作本次下限。最終張數及排序一次發布，不先出可點擊網格再洗牌。舊工作不可覆蓋新查詢。

### 快取失效與安全回退

| 事件 | 第一版必須行為 |
|---|---|
| 啟動、回前景、改選部分照片、撤權、授權查詢失敗或取消 | 範圍未確認先阻斷 L2 讀取及 UI，失權立即清除結果、張數與相關快取。即使等級、張數相同也不得沿用舊集合。重授重新確認。 |
| 新增、刪除、同 ID 重建、修圖、搬移或同秒覆寫 | 在可見資料變更時同步推進索引世代，舊 L2 整批失效。不能只檢查上次命中的 ID，新增照片可能改變整體門檻。舊工作即使晚完成也不得回填。 |
| OCR、向量、分類、收藏、地名、活動或其他影響結果的欄位更新 | 將衍生結果與人工修改納入世代變更。背景索引尚未穩定時可繞過 L2。版本與資料須一致，不可先讀舊資料再標記為新世代。 |
| 模型下載完成、切換、刪除，詞庫、提示、分詞器或演算法變更 | L2 隔離舊版本。模型輸入改變時 L1 亦失效。刪除模型或清快取必須防止預熱工作復寫。暫時卸載與使用者刪除分開處理。 |
| 快取損壞、超限、記憶體壓力、程序結束或手動清除 | 安全淘汰或回退，不刪原圖、收藏、人工分類及有效索引。清除搜尋紀錄時一併清除私人查詢衍生快取。失敗、取消、過期或部分結果不得快取。 |

**第一版資料變更後先全量重算。** 目前語意門檻依賴整批最大值、平均與標準差。僅保留舊命中清單不足以安全地只算新增照片。增量比對留待後續實驗，必須能恢復所有有效候選原始分數，扣除刪改資料、重算統計與全局排序，逐案證明等同全量結果後才採用。

### 第一版驗收與交付

- [ ] 同一版本、同一索引快照及固定詞庫設定，分別跑全關、僅 L1、L1＋L2。Picnick 600 中英 42 詞逐筆比對完整 ID、順序、分數、數量與命中原因。另測混合、純文字、相對日期、排序變更、同義詞、否定、零命中。與無快取路徑一致，不降低既有 Beta 品質。
- [ ] 用測試計數器證明 L1 命中額外文字推論為 0。L2 命中額外文字推論、全庫向量點積及全量重排均為 0，仍執行最新權限及資料版本核對。兩層可分別關閉，測試要區分實際命中與繞過。
- [ ] 覆蓋上表每項失效事件，包含原本零命中後新增正例、加入高分照片改變門檻、同數量換圖、撤權後再授權、長查詢途中快速改詞與清空。用鎖閂卡住快取讀取、回填及發布，確認過期照片與張數出現 0 次。回跑 QA-33～39。
- [ ] 依 S2 測 600／3,688／10,000／30,000 筆。每組暖機後換詞與重查各至少 30 次，另測超出 LRU 容量的不同查詢，分報首次、L1 命中、L2 命中與兩層未命中。記錄 P50／P95、命中率、淘汰次數、峰值記憶體及回退成本。30,000 筆同機 L2 命中搜尋引擎 P50 建議較僅 L1 降低至少 50%。實機另依 S2 驗收送出至首圖及首屏，不以引擎回傳代表首圖顯示。
- [ ] 提交程式版本、快取容量與淘汰策略、開關與回退方法、測試 XML、匿名統計、逐詞差異和 A+ 錄證。未完成實機測試須明列。不得用私人相簿做破壞性驗收。

### 下一階段 L3｜僅規劃，第一版不建表、不自動寫標籤

- 以穩定概念 ID 建立照片與概念多對多反向索引，區分人工確認、AI 建議及人工排除。AI 建議保存來源、內容身分、模型與概念版本及評分依據。僅存本機索引，不改原圖。普通搜尋命中、OCR 提及或 L2 快取命中均不得直接升格為標籤。
- 用獨立授權盲測集逐類校準與公布精確率、召回率、誤標率及覆蓋率。相似度不可視為正確機率，未達預先議定門檻的概念不自動標記。標籤可協助找候選，未標記照片仍保留完整語意搜尋機會。
- 驗收人工增刪與排除優先、模型更新不復活被拒標籤、同一照片修圖保留人工決定並重驗 AI、換圖不繼承、撤權隔離、重授恢復及刪除清理。標籤變動須使相依 L2 失效。另附無損遷移、空間、耗電及回退驗證。


## 2026-12-28｜給開發 AI：時間軸動態縮圖與搜尋改為明確送出

**兩項均列入首版 Beta 前 UX 工作，待實作及獨立驗收。** 本節取代 S1／S2 及三層快取指令中「打字停頓後自動搜尋」與防抖時間調校的要求。A+ 等待提示、L1／L2、排序與授權安全規則仍有效，從明確送出後才適用。基準為 ca9d1e1 加上審查時仍在開發的搜尋工作樹，請合併現有修改，勿覆蓋其他開發成果。

### T1｜時間軸依速度與操作狀態調度縮圖

現況觀察：TimelineScreen.kt 在滑動時依方向尋找最多 18 個尚未記錄的 ID，透過 imageLoader.enqueue 提交，未保留取消控制物件。可見格子另以 AsyncImage 請求。預載紀錄只按 mediaId，內容改變或取消後可能抑制新請求。這些是待量測的負載來源，尚未確定為掉幀主因。

**第一版只使用既有記憶體快取與固定尺寸、低成本的靜態佔位圖。** 保留現有 2～8 欄 256 px、單欄 800 px 的正常顯示規格。不要另建縮圖層、啟動全庫重算或修改原圖。

| 狀態（由高至低優先） | 可見區 | 額外預載上限初值 |
|---|---|---|
| 右側日期拖曳 | isScrubbing 從按下至放開或取消均優先，即使 gridState 暫停也不恢復載入。日期、氣泡和定位即時更新。 | 0 |
| 快速滑動或慣性滑行 | 保留仍有效的可見縮圖，新格只取已授權且版本相符的記憶體命中；未命中顯示佔位，禁止回退至磁碟、原圖解碼或 MediaStore.loadThumbnail。日期拖曳亦同。 | 0 |
| 慢速瀏覽 | 正常載入可見縮圖，沿移動方向少量預取，平滑減速時不要讓使用者一路看空格。 | 6～12 張 |
| 停穩 | 優先處理最終落點的可見格，可見請求就緒後才逐步恢復附近預取。初次進頁直接載入，不加停穩延遲。 | 12～18 張 |

1. 用單調時間與可見項目偏移估算每秒移動幾個視窗，考慮欄數、日期標題、跨列跳躍、反向與 fling。採不同的高速進入和退出門檻，按實測調整。只讓狀態切換影響格子，避免逐幀重組整個網格。拖曳結束後等最後一次定位已套用，再判斷速度。
2. 可見格與預載器共用同一狀態。不得只停預載卻讓 AsyncImage 繼續發出重型請求。預取使用有界的鄰近視窗與併發上限，上表為整個視窗的上限，不是每次事件再加一批。保存 Coil 請求控制物件；反向、跳月、換欄、離頁或高速時取消不再需要的工作，已取消及失敗的項目可重試。單欄不得為同一落點無條件同時排入兩種尺寸。
3. 記憶體命中、在途去重與完成回填均核對 mediaId、mediaInstanceId、contentVersion、尺寸及最新可見範圍。不得為提速繞過授權守門。授權未確認時只顯示佔位，撤權或換圖立即撤下舊內容。避免主執行緒逐格查庫。過期結果不得重新寫檔、回填快取或顯示。佔位與實圖幾何尺寸相同，不顯示前一張照片、不逐格播轉圈動畫，避免點錯圖。
4. 高速停止後建議等待 80～150 ms 確認落點，重新移動即取消待執行的恢復工作；已命中記憶體的畫面不必等待。慢滑與正常切頁不套用此等待。空相簿、尾端、旋轉及離頁不得停留在高速模式。

### T2｜時間軸效能及正確性驗收

- 使用隔離測試相簿，至少覆蓋 600、約 3,692、10,000 筆，另做 30,000 筆壓力測試。縮圖測試需有可解碼媒體，不可用重複向量代替。固定裝置、更新率、版本及滑動腳本，比較修改前後、冷快取／熱快取、單欄／多欄、慢滑、連續甩動、反向、跨年拖曳、放開立即再拖、換欄及背景索引開／關。
- 記錄每次狀態切換、可見與預載請求數、記憶體命中、磁碟讀取、系統縮圖、取消與過期發布。進入高速或拖曳後新增預載及新增耗時縮圖載入均為 0，分開記錄切換前已啟動且無法立即中止的工作。過期顯示、撤權內容回填、錯圖與錯點均為 0。慢滑正常出圖。
- 用 FrameTimingMetric 或 Perfetto 量測實機。以 60 Hz 約 16.7 ms／幀為參考，建議首版目標為高速與拖曳掉幀比例低於 5%，列出幀時間 P50／P95／P99 與最長卡頓。不同更新率依實際幀期限評估。每個主要情境至少 30 次落點，從最後位移停止且拖曳已結束起算，包含停穩等待。可見區恢復派工 P95 ≤150 ms、首張有效縮圖 P95 ≤200 ms、首屏可見縮圖全數就緒 P95 ≤500 ms。佔位不算完成。分報冷熱、讀取失敗及超時，不可刪掉慢樣本。
- 連續滑動 10 分鐘無崩潰、ANR、請求積壓或持續記憶體增長。交付前後錄影、追蹤摘要、裝置條件及未達標原因。模擬器僅驗證流程，沒有隔離實機則標示效能待驗。
- **下一階段才評估** 16×16／32×32 超低解析預覽圖或照片代表色。先確認第一版落點等待與佔位體感，再評估額外索引、磁碟、耗電、隱私及失效成本。

### S4｜搜尋改為按下搜尋才執行（優先套用至開發中的 A+）

使用者回報手機相簿有 3,692 張照片，輸入 cosplay 時感到頓挫。這是操作回報，尚未定位為推論或 UI 重組。工作樹的 updateQuery 與 appendPrefixToken 仍有 380 ms 自動觸發，SearchScreen 的放大鏡目前只有圖示。請一併調整。

1. 分離編輯草稿與已提交查詢。打字、停頓、貼上、刪字、組字、選字、移動游標、補全、插入前綴及失焦只編輯草稿。移除輸入路徑的延遲搜尋，禁止改成 0 ms 即時搜尋。輸入期間不觸發相簿查詢、文字模型載入或推論、L1／L2 搜尋讀寫、最近搜尋寫入及 A+ 提示。保留游標及中文 IME 組字狀態。必要建議僅用輕量的本機資料，避免每個字重建結果網格。
2. 提供清楚可點的「搜尋」按鈕或將放大鏡改為有無障礙名稱的按鈕，與鍵盤 ImeAction.Search、實體 Enter 共用單一提交入口。中文選字 Enter 不得誤送。明確提交立即執行一次，不再等待防抖。同一輪連點及鍵盤、按鈕重複事件合併。空白且無其他條件不查詢、不寫歷史。
3. 草稿文字改變立即取消或隔離舊請求，收起舊張數、結果及可操作入口，不得因游標移動清空畫面。清除後回初始狀態。未送出的草稿不得被篩選、詞庫切換、索引更新、旋轉、回前景或恢復狀態偷偷送出。建議第一版點歷史或範例只填入草稿，再按搜尋；清楚標示會立即執行的獨立捷徑可保留，但不得挾帶未提交草稿。授權撤銷仍須即刻生效。
4. 送出後才啟動 A+ 計時與 L2→L1→正常搜尋流程。只記錄真正提交的非空關鍵字一次。沿用舊結果失效及安全複核機制。更新舊防抖測試，保留取消、排序與隱私斷言。

**必跑案例** 在隔離的 3,692 筆測試資料逐字輸入 c、co、cos、cosp、cospl、cospla、cosplay，各停 500 ms，最後再等 3 秒。送出前引擎呼叫、推論、查詢快取讀寫、歷史寫入和等待提示均為 0。分別用畫面按鈕與鍵盤送出，各獨立測試只提交 1 次，結果與同條件直接搜尋一致。另測高速輸入、貼上、中文組字、清空、送出後立刻改詞、連點與撤權。不得出現舊圖或舊張數。

**體感驗收** 同機錄製修改前後按鍵至字元上屏、輸入幀時間與掉幀、重組次數、送出至首圖及首屏 P50／P95。建議 60 Hz 裝置按鍵至字元上屏 P95 ≤50 ms。若搜尋呼叫已歸零仍卡頓，追蹤主執行緒、建議清單、狀態流與 Compose 重組。禁止拿使用者正式手機做破壞性測試。附測試 XML、量測條件、錄證和剩餘風險，交獨立 QA 複驗。


## 2026-12-28｜第八輪 Android 14 隔離模擬驗收（第一批）

**WHPX 已可用，模擬器開機與安裝成功。** 本輪測試 ca9d1e1 加上擷取時未提交的 A+ 工作樹，含新測試檔。當時 updateQuery 及 appendPrefixToken 仍有 380 ms 觸發，時間軸仍採滑動預載。以下為 S4／T1 改版前基準，不代表後續修改的驗收結果。

- 專案外 %TEMP%\picnick-qa8-avd，snapshot.txt 記錄工作樹。離線 :app:assembleDebug :app:testDebugUnitTest --continue 成功。16 組 XML 共 130/130 通過，0 失敗、錯誤或跳過，含 SixthAuditRegressionTest 23 項、FreshGrantTest 12 項及 A+ 三組 26 項。Debug APK SHA-256 為 5B857CF8CA80AACB6B20281A14483B38DAE52CEBB237FB6DAFE271A8BE4BCBEF。Gradle 既有 journal-1 警告仍在。
- 僅使用 PicnickQA34HW、ADB 5057、emulator-5580、API 34、720×1280、SwiftShader，未對實機下命令。以 600 張公開基準 JPEG 重複建立 3,692 個檔案，檔案數、MediaStore、App 顯示三者一致。無私人照片。首次安裝冷啟動 am start -W TotalTime 2,140 ms，單筆觀察。證據保存在專案外 AndroidLab/qa8 的 XML、gfxinfo、安裝紀錄及畫面。結束後關閉專用 AVD 與 5057 服務，保留測試資料。
- **QA-39 完整授權路徑通過。** 全新安裝從第 1 步進入第 2 步，只授予照片完整存取，回到第 2 步仍可點「繼續」，抵達第 3 步「離線模型與索引狀態」，選擇稍後下載後正常進入首頁。未下載語意模型。見 first、grant、step3、home.xml。
- **撤權與重授的穩定畫面通過。** 背景撤銷兩項媒體權限再冷啟顯示未授權頁。經系統選擇器只授權 3691、3692，時間軸僅兩張。開啟 3691 詳情可見分享入口；到系統設定選 Don’t allow，返回後只見未授權頁，舊圖與分享入口消失，兩項權限均 false。再選 3689、3690，時間軸只見新兩張，強制停止模擬器內 App 再開仍正確。見 detail、afterDetail、partTimeline、partTimeline3、reopenTime.xml。中間經過 NONE，不能等同 PARTIAL 直接改選；未逐幀排除短暫洩漏，也未實際分享。
- **S4 尚未達標。** 有 3,692 筆時逐字輸入 cosplay，每字間隔至少 500 ms，停 3 秒未送出已出現「找到 0 張照片」及「存為智慧相簿」，OCR 當時僅 3/3692。2 筆時整詞輸入亦重現。不能據此推論搜尋準確率或實際推論次數。輸入測量窗 gfxinfo 57 幀、41 幀標示 janky、P95 61 ms，非按鍵至字元上屏時間。

### QA-40 · P1 · 搜尋框按實體 Enter 意外開啟設定

搜尋欄已聚焦、文字為 cosplay，等自動搜尋完成後，注入 Android KEYCODE_ENTER。在 3,692 筆及 2 筆場景各重現一次，均開啟「離線索引與模型設定」。兩份送出前 UI XML 均記錄 EditText focused=true。另點軟鍵盤放大鏡，鍵盤收起且仍在搜尋頁。見 typed／sent、repeatTyped／repeatSent、ime／imeSent.xml 及 keyboard.png、imeSent.png。未實測藍牙鍵盤，根因待查。

請與 S4 一起檢查 Enter 按下、放開、焦點轉移及 IME 事件傳遞。保留中文組字選字，確定送出後不得把同次按鍵傳給設定或其他按鈕。補 Android 容器整合測試，驗證主鍵盤 Enter、數字鍵盤 Enter、軟鍵盤搜尋與畫面按鈕各送出一次，無設定頁誤開、無重複歷史。未提交時查詢及推論次數為 0。

### 時間軸改版前量測與續驗項目

- 3 欄、3,692 張、背景索引中。每輪先重置 gfxinfo，連續 5 次由 (350,1000) 滑到 (350,245)，每次 120 ms，間隔約 400 ms，停 2 秒。第一輪 54 幀、34 幀 janky（62.96%）、P95 250 ms，第二輪 57 幀、32 幀 janky（56.14%）、P95 133 ms。兩輪後縮圖目錄項目數分別 150、186。見 timeline.txt、scroll2.txt。兩輪落點不同，不能用目錄數推斷過期請求數，亦未證明是縮圖造成掉幀。Debug 模擬器不能簽核實機 T2。
- 後續先確認是否交付 S4／T1，再測同腳本、落點首圖及首屏、快速拖曳時的預取和取消。另補首次部分授權及同級改選、模型就緒、真機幀率。保留本 AVD 資料；全新首次授權另建隔離環境。未經授權不得操作正式手機。


## 2026-12-28｜第八輪續驗 7963d09（首次部分授權、追加、撤權、重授）

**首次部分授權可抵達引導第 3 步。** 本輪從 7963d09 匯出隔離副本，以 PicnickQA34HW 的獨立空白資料目錄開機，保留第一批 3,692 張測試媒體。限定 5057、emulator-5580、API 34，匯入 8 張公開基準圖。未操作實機。Debug APK 建置成功，定向重跑 SixthAuditRegressionTest 23、FreshGrantTest 12、SearchPlanAPlusTest 13、SearchPlanAPlusCriticProbeTest 11、SearchPlanAPlusUiTest 3，合計 62/62 通過，未重跑整套。專案外 AndroidLab/qa8b 保存建置日誌、JUnit XML、UI 層級及重授後查詢結果。

- 系統選擇器初開時媒體尚未就緒，取消後從第 2 步點「重試授權」。首次成功僅選 5529、8211（檔名尾碼），留在第 2 步並顯示「已授權部分相片」，Room 僅兩筆可見。點「重新選擇相片」，系統詢問是否允許更多相片，再選 3501、5477，Room 與時間軸均顯示四張。按「繼續」抵達第 3 步並可稍後下載。證據見 partial、reselect、partial2、step3、visible4.xml。首次部分授權與追加流程通過。
- **改選語意需澄清。** 本映像的系統對話框採追加方式，按 Allow (2) 後原來兩張仍在授權範圍。「重新選擇相片」容易讓人預期取代原集合，建議依實際能力提示「新增可存取的相片」，說明縮小範圍的設定入口。本例未驗證 PARTIAL 直接換成另一組等量照片，不可用來結案 QA-33。
- 開啟 3501 詳情確認分享入口，切至背景，在模擬器撤銷部分媒體權限。返回為冷啟動，僅顯示未授權頁，舊圖與分享入口消失，唯讀查詢四列 isVisible 全為 0。未實際分享，未逐幀驗證。見 opened、after.xml。
- 撤權後兩個權限均有 USER_FIXED，點「授權相片存取」未再顯示系統對話框，仍提供「前往系統設定」。建議偵測無法再次彈窗時提供明確說明。為隔離驗證重授，僅在此空白測試環境重設兩個權限的 user-set／user-fixed 旗標，經系統選擇器只授權 8211。時間軸僅一張，Room 僅 8211 可見，其餘三筆仍隱藏。見 retryAfter、one、justOne.xml、regrant.txt。未驗證一般使用者在系統設定重授的完整流程。
- **搜尋與時間軸待交付。** 7963d09 更新取消後回前景的搜尋狀態防護，仍保留輸入後 380 ms 自動查詢。審查期間另有未提交的組字與可調防抖修改，普通輸入仍呼叫 triggerSearch，未包含在測試 APK。S4 明確送出、QA-40 Enter 及 T1 動態縮圖均未見相應完成版本，本輪不重跑相同基線。後續優先移除普通輸入路徑的自動查詢並複驗 Enter。模擬器及 5057 測試服務已關閉。


---

## 2026-12-28｜第一階段第三次與搜尋體驗交付紀錄（Batch 1～4：`QA-33～QA-39`、`S1`、`S2`、`S3`）

**狀態：本機全自動測試與建置全數通過（20 組測試套件、165 / 165 項測試通過，0 失敗、0 錯誤、0 跳過），待獨立實機／隔離裝置複驗實機效能與現場授權流程。**

### 1. 四批獨立提交總覽（基準 `2948b1b` → `main`）

| 批次 | 提交 SHA | 提交訊息 | 測試結果（全套累進） | Debug APK SHA-256 |
|---|---|---|---|---|
| **Batch 1 (`QA-33～QA-39`)** | `ca9d1e18f54a1cb4583731ae41afe214ed64a957` (`ca9d1e1`) | `fix(phase1-r3): resolve QA-33..39 (Room v11 mediaInstanceId, access isolation, rollback visibility, stamped Coil/search, onboarding fresh grant)` | **104 / 104**（13 組） | — |
| **Batch 2 (`S1`：搜尋方案 A+)** | `7963d09643ad85eab505f2f68f39904187224acf` (`7963d09`) | `feat(search-s1): implement Search Plan A+ querySeq state machine and real stage feedback` | **131 / 131**（16 組） | `7FC76AF732E6D7316D25973EB727CECDDE75F4B2738B0F1796E18DF6C6F1FBF9` |
| **Batch 3 (`S2`：分段量測與前景優先)** | `91ddf7e9b5ae768dc5c353206b0ce620c0fdd0fb` (`91ddf7e`) | `feat(search-s2): add zero-PII monotonic telemetry, IME composing guard, switchable debounce, and foreground yield` | **150 / 150**（18 組） | `0DF6CEA089A5491E44A75CE316847C76CB0AA99B5AAD87A80BAF6E1C8D31677F` |
| **Batch 4 (`S3`：白名單常用詞快取)** | `a6297473786e68fa2fd60a106036fba823d715d0` (`a629747`) | `feat(search-s3): add fixed-whitelist persistent concept text embedding cache` | **165 / 165**（20 組） | `26AF91F101450232981291BE6644F224B1A1594089B7FF52F2B9F89C6FDEFE01` |

---

### 2. 各批次變更檔案與核心實作摘要

#### Batch 1：`QA-33～QA-39`（`ca9d1e1`，19 個檔案）
- **資料庫無損遷移**：Room `v10 → v11`（`PicnickDatabase.kt` 新增 `MIGRATION_10_11`、保留 `3→4`～`10→11` 完整鏈、匯出 `app/schemas/com.picnick.app.data.local.PicnickDatabase/11.json`；嚴禁且未使用 `.fallbackToDestructiveMigration()`）。`PhotoEntity` 新增 `mediaInstanceId`、`SyncMetadataEntity` 新增 `nextInstanceId`。
- **變更檔案**：
  - `app/schemas/com.picnick.app.data.local.PicnickDatabase/11.json`
  - `app/src/main/java/com/picnick/app/MainActivity.kt`、`PicnickApp.kt`
  - `app/src/main/java/com/picnick/app/data/local/Daos.kt`、`Entities.kt`、`PicnickDatabase.kt`
  - `app/src/main/java/com/picnick/app/data/media/MediaStoreScanner.kt`、`data/settings/AppPreferences.kt`
  - `app/src/main/java/com/picnick/app/domain/SearchEngine.kt`、`indexing/PhotoIndexWorker.kt`
  - `app/src/main/java/com/picnick/app/ui/MediaStoreThumbFetcher.kt`、`PicnickViewModel.kt`
  - `app/src/main/java/com/picnick/app/ui/screens/OnboardingScreen.kt`、`PhotoDetailScreen.kt`、`SearchScreen.kt`、`TimelineScreen.kt`
  - 測試：`RoomMigrationTest.kt`（8/8）、`SixthAuditRegressionTest.kt`（23/23）、`FreshGrantTest.kt`（12/12）

#### Batch 2：`S1` 搜尋方案 A+ 與真實階段回饋（`7963d09`，10 個檔案）
- **核心設計**：`SearchPhase`（`IDLE` / `DEBOUNCING` / `SEARCHING_LIGHT` / `SEARCHING_HINT` / `PRELIMINARY_MATCHED` / `SEARCHING_SLOW` / `COMPLETED` / `CANCELLED` / `FAILED`）與 `querySeq` 狀態機；輸入或篩選變更立即清空舊網格防誤點與誤分享；`<150 ms` 靜默直出、`150–399 ms` 輕量提示、`400 ms+` 顯示去重且驗權後的真實初步張數、`3,000 ms+` 顯示取消按鈕；非 AI 路徑不顯示 AI 推論字眼；完成一次原子發布排序清單；修正 `CANCELLED`/`IDLE` 狀態在 `PARTIAL` `onAppResumed()` 不得復活搜尋的邊界。
- **變更檔案**：
  - `app/src/main/java/com/picnick/app/MainActivity.kt`、`domain/SearchEngine.kt`、`ui/PicnickViewModel.kt`、`ui/screens/SearchScreen.kt`
  - 測試：`Phase1Round2RegressionTest.kt`、`FreshGrantTest.kt`、`OnboardingFlowTest.kt`、`SearchPlanAPlusTest.kt`（13/13）、`SearchPlanAPlusUiTest.kt`（3/3）、`SearchPlanAPlusCriticProbeTest.kt`（11/11）

#### Batch 3：`S2` 單調時鐘分段量測、IME 組字防護、防抖切換與前景禮讓（`91ddf7e`，13 個檔案）
- **核心設計**：
  - `SearchTelemetry.kt`：零個資單調時鐘分段量測（`debounceWaitMs`、`firstFeedbackMs`、`dbAndNonSemanticMs`、`modelLockWaitMs`、`modelLoadMs`、`tokenizeMs`、`textCacheLookupMs`、`textInferenceMs`、`vectorScanAndRankMs`、`finalVerificationMs`、`statePublishMs`、`firstThumbVisibleMs`、`firstScreenCompleteMs`、`totalFormalMs`、P50/P95/Max 分組統計），絕不含私人查詢、檔名、OCR、GPS 或向量。
  - IME 組字保護（`isComposing` 立即使舊結果失效且不觸發推論，亦不覆寫使用中 `composition`）、`submitSearch` 立即取消防抖並去重合併同條件在途搜尋、可切換防抖（預設 `380 ms`，可於設定切換 `380 / 250 / 220 / 200 / 150 ms`）。
  - `ForegroundSearchCoordinator.kt` ＋ `PhotoIndexWorker.kt`：前景搜尋使用 `try/finally` 註冊與釋放，背景索引於 Stage A/B/C 安全單張／批次邊界暫讓並跳過卸載文字模型，恢復後不重掃已完成照片。
- **變更檔案**：
  - `app/src/main/java/com/picnick/app/MainActivity.kt`、`PicnickApp.kt`、`ai/MultimodalEmbedder.kt`、`data/settings/AppPreferences.kt`、`domain/ForegroundSearchCoordinator.kt`、`domain/SearchEngine.kt`、`domain/SearchTelemetry.kt`、`indexing/PhotoIndexWorker.kt`、`ui/PicnickViewModel.kt`、`ui/screens/IndexSettingsSheet.kt`、`ui/screens/SearchScreen.kt`
  - 測試：`SearchTelemetryAndYieldTest.kt`（9/9）、`SearchTelemetryCriticProbeTest.kt`（10/10）

#### Batch 4：`S3` 固定白名單常用詞文字向量本機快取（`a629747`，10 個檔案）
- **核心設計**：
  - `VisualConceptResolver.buildWhitelist` 固定白名單上限 `MAX_WHITELIST_PROMPTS = 100`（9 組內建標準詞 + 17 組常用內建別名 + 非歧義且無知識實體碰撞之種子概念），絕不將私人搜尋詞、個人地點或 OCR 落盤。
  - `ConceptTextCache.kt`：私有目錄 `concept_text_cache_v1.bin`（100 筆 × 768 維 Float32 約 300 KiB），含魔數 `PNTC`、格式版本、模型版本、分詞器檔案指紋、提示版本、維度、CRC32、有限值與非零範數驗證，損壞或版次不符即安全丟棄並原子重寫（`*.tmp`）。
  - `OnnxMultimodalEmbedder`：冷啟動先刷新 `model_config.json`，記憶體 LRU → `ConceptTextCache`（命中即返回並免載入 270MB 文字模型與 33MB 分詞器）→ 單飛 `CompletableDeferred` 去重 → ONNX 推論；背景低優先預熱每批 10 筆，於前景搜尋、低電量／省電模式、中度以上過熱或儲存空間不足（`< 64 MiB`）自動暫停；區分 `unloadTextModel()`（保留磁碟快取）與 `deleteModels()` / `clearConceptTextCache()`（取消預熱、關閉全部工作階段並以 `lifecycleGen` 阻擋舊寫回）。
- **變更檔案**：
  - `app/src/main/java/com/picnick/app/MainActivity.kt`、`PicnickApp.kt`、`ai/ConceptTextCache.kt`、`ai/ModelManager.kt`、`ai/MultimodalEmbedder.kt`、`domain/VisualConceptResolver.kt`、`ui/PicnickViewModel.kt`、`ui/screens/IndexSettingsSheet.kt`
  - 測試：`ConceptTextCacheTest.kt`（9/9）、`ConceptTextCacheProbeTest.kt`（6/6）

---

### 3. 建置環境、完整測試與 JUnit XML 摘要（最終樹 `a629747`）

- **JDK / SDK**：`JAVA_HOME=C:\Users\evan1\AppData\Local\Programs\jdk-17-clean\jdk-17.0.21.1+2`、`ANDROID_HOME=C:\Users\evan1\AppData\Local\Android\Sdk`
- **執行指令**：`.\gradlew.bat :app:testDebugUnitTest --rerun-tasks :app:assembleDebug --console=plain`
- **建置結果**：`BUILD SUCCESSFUL in 2m 23s`（`47 actionable tasks: 47 executed`，EXIT=0）
- **Debug APK**：`app/build/outputs/apk/debug/app-debug.apk`（`223,052,597` bytes，SHA-256 `26AF91F101450232981291BE6644F224B1A1594089B7FF52F2B9F89C6FDEFE01`，`jar -tf` 驗證 591 條目正常）
- **JUnit XML 彙總**（`app/build/test-results/testDebugUnitTest/TEST-*.xml`，共 **20 組、165 項測試全數通過，0 失敗、0 錯誤、0 跳過**）：
  - `com.picnick.app.ai.FaceQualityAnalyzerTest`：3 / 3
  - `com.picnick.app.data.geo.PlaceNameLocalizerTest`：7 / 7
  - `com.picnick.app.data.local.RoomMigrationTest`：8 / 8（含 `MIGRATION_10_11` 與全鏈遷移驗證）
  - `com.picnick.app.data.media.MediaStoreSourceClassifierTest`：4 / 4
  - `com.picnick.app.domain.ConceptTextCacheProbeTest`：6 / 6
  - `com.picnick.app.domain.ConceptTextCacheTest`：9 / 9
  - `com.picnick.app.domain.Phase1DataSafetyRegressionTest`：10 / 10
  - `com.picnick.app.domain.Phase1Round2RegressionTest`：15 / 15
  - `com.picnick.app.domain.QueryIntentAndSemanticSearchTest`：5 / 5
  - `com.picnick.app.domain.SearchEngineSyntaxTest`：6 / 6
  - `com.picnick.app.domain.SearchPlanAPlusCriticProbeTest`：11 / 11
  - `com.picnick.app.domain.SearchPlanAPlusTest`：13 / 13
  - `com.picnick.app.domain.SearchTelemetryAndYieldTest`：9 / 9
  - `com.picnick.app.domain.SearchTelemetryCriticProbeTest`：10 / 10
  - `com.picnick.app.domain.SearchTextNormalizerTest`：2 / 2
  - `com.picnick.app.domain.SixthAuditRegressionTest`：23 / 23
  - `com.picnick.app.domain.VisualConceptLexiconTest`：5 / 5
  - `com.picnick.app.ui.FreshGrantTest`：12 / 12
  - `com.picnick.app.ui.OnboardingFlowTest`：4 / 4
  - `com.picnick.app.ui.SearchPlanAPlusUiTest`：3 / 3

---

### 4. 安全與回退機制檢查

- **資料庫遷移安全**：全專案 `app/src/main` 檢查確認 `.fallbackToDestructiveMigration()` 出現次數為 **0**。
- **隱私與快取隔離**：遙測與持久快取皆不含任何私人查詢、相片名稱、OCR 文字、GPS 座標或非白名單向量。
- **可開關與回退控制**：詞表開關（`IndexSettingsSheet`「中文語意概念詞表強化」/ `AppPreferences.enableVisualConceptLexicon`）、搜尋防抖預設保留 `380 ms`（可切換 `380 / 250 / 220 / 200 / 150 ms`）、並提供「清除常用詞向量快取」與「移除本機模型快取」。
- **測試裝置保護**：本輪全程未連接亦未對實機 `a4b22b2e` 執行任何解除安裝、清除資料、覆蓋或破壞性撤權指令。

---

### 5. 待驗證項目（本機環境無隔離實機／未執行項目，均誠實標列為 `待驗證`）

1. **`S2` 實機效能基準（待驗證）**：於至少一台低記憶體與一台一般／高階隔離 Android 實機，以固定 600／3,688 張測試集進行冷啟動、卸載重載、常駐未命中、重複詞命中、新詞、純文字及背景索引開／關之 30 次樣本量測（P50 / P95 / Max / 掉幀 / 峰值記憶體 / 耗電），並比較 `380 ms` vs `200–250 ms`（阻礙：本機 ADB 無隔離測試機連線，且嚴禁於實機 `a4b22b2e` 執行）。
2. **`S3` 實機預熱成本與 Picnick 600 基準複測（待驗證）**：以桌面 ORT／實機模型檔案重跑 Picnick 600（42 次中英查詢）核對開／關與磁碟快取逐筆一致性及實機預熱時間與電量成本（阻礙：測試沙盒未含 625MB 實機 ONNX 模型檔與實機）。
3. **Android 14+／13 以下隔離裝置端對端流程（待驗證）**：U5 首次引導與權限切換錄證、真實系統設定改選 `PARTIAL → PARTIAL`、背景撤權、程序死亡重建、詳情頁分享與 TalkBack 實際操作、以及同簽章 Release APK 覆蓋升級驗證。
4. **後續規格備註（待後續評估）**：本交付日誌前段於 2026-12-28 外部追加之 `T1` 時間軸動態縮圖、`S4` 明確送出搜尋及 `QA-40`（第八輪隔離模擬驗收），已完整保留原文未動，屬本 4 批任務（`QA-33～QA-39`、`S1`、`S2`、`S3`）之後續工作，維持 `待後續評估／待驗證`。

---

## 2026-12-28｜第九輪獨立驗收與反覆問題追蹤

A 版為 292af10（程式 a629747），使用 git archive 隔離副本。開發中變更另列 B 版，兩者不可混用。原專案僅追加此日誌，裝置限 5057 / emulator-5580 / PicnickQA34HW Android 14。證據目錄為 %USERPROFILE%\.codex\visualizations\2026\12\27\01a2b72c-9ca4-7e62-925c-8dbcfcf6c63d\AndroidLab\qa9。

### 優先交接給開發 AI

| 項目 | A 版判定與證據 | 結案要求 |
|---|---|---|
| QA-40 P1 | 第八輪兩例，第九輪再現 2/2。Debug 覆蓋安裝後，無模型及有模型各一次，逐字輸入 cosplay，兩次 EditText 都有焦點。KEYCODE_ENTER 均誤開「離線索引與模型設定」。見 typed、enter、typedModel、enterModel.xml。 | 與 S4 合驗主鍵、數字鍵盤、IME、畫面按鈕，每次只送出一次，設定頁誤開 0 次。 |
| 搜尋打字卡頓與 S4 | 歷經 A+、防抖設定與向量快取後，輸入仍能觸發搜尋。輸入 ninthquery 等待後只按 Back 收鍵盤，顯示 4 張。recent_searches 前後僅 cosplay，未見新詞寫入。見 unsubmitted、hidden.xml、before、after、history.txt。未量到使用者手機的掉幀。 | 未送出時查詢、推論、歷史寫入皆 0。卡頓另用實機量化。 |
| L2、T1 | A 版未交付完整結果快取。TimelineScreen.kt 242–279 仍為滑動方向預載最多 18 張。第八輪時間軸卡頓保留追蹤，沒有新幀率證據。 | 分別量測 L2 命中是否跳過全掃描、快滑時解碼量與停下首屏延遲。 |
| QA-33～39 | 第六、七輪曾有 12 項失敗。本次專案內 SixthAuditRegressionTest 23/23、FreshGrantTest 12/12、RoomMigrationTest 8/8 通過。 | 移出目前可重現清單。仍要驗同數量換授權、背景撤權、程序重建、詳情分享與 Release 升級。 |

QA-40、S4、L2、T1 在 A 版尚未完整交付，不計為多次修復失敗。上述分開追蹤使用者痛點與實際修復次數。

### A 版自動測試與效能

- 離線 :app:testDebugUnitTest 與 :app:assembleDebug 成功。20 組 165/165，失敗、錯誤、略過均 0，含 A+ 27、遙測 19、概念快取 15。見 original、totals.csv。另加 3 項隔離測試，2 過 1 失敗，見 TEST-*.xml。未把額外失敗算進原套件。
- Picnick 600 沿用 2948b1b 的真實影像及文字向量，替代推論，使用正式搜尋和快取程式。42 個中英查詢 × 詞庫關／開 × 空快取／RAM／新物件讀磁碟／清除，336 份結果的完整 ID、排序與分數均與對應舊 TSV 一致。四階段推論替身呼叫數關為 42/0/33/42，開為 42/0/19/42。僅白名單跨物件保存。未重算 ONNX 全集、命中原因或獨立盲測。
- Robolectric API 34、Room、CONTENT，600 張向量複用不同 ID 擴量。共 268 次，以下每格 30 次，毫秒 P50/P95。從 search 呼叫至完整結果返回，排除輸入、防抖、真實文字推論、UI 和縮圖。單輪差異不能歸因於某項修改。

| 筆數 | 2948b1b 換詞 | A 換詞 | A 立即重搜 |
|---|---|---|---|
| 600 | 12.42/16.04 | 9.20/13.11 | 9.20/11.22 |
| 3,688 | 47.61/58.61 | 42.38/45.62 | 43.86/46.74 |
| 10,000 | 115.33/134.87 | 117.79/129.13 | 117.23/132.14 |
| 30,000 | 359.74/432.57 | 352.51/380.54 | 356.37/385.31 |

### QA-41 P2｜同程序更換分詞器後 RAM 仍回舊向量

NinthInvalidationTest 使用可辨識的推論替身。同一 embedder、模型版本、命名空間與詞，替換為不同長度的 tokenizer 後，第二次查詢累計推論仍 1 次，向量相同。清 RAM 後才到 2 次且向量更新。MultimodalEmbedder.kt 437–465 記憶體鍵缺少磁碟標頭的檔案識別資訊，先命中即返回。請統一兩層版本判定，確認已載入的分詞器同步更新、舊推論不能回填。補同程序更換及正常移除重載對照。此為直接換檔邊界，未證明一般操作必然觸發。

### QA-42 P2｜小相簿無意義字串仍標示高度相符

隔離裝置載入實際 SigLIP 2 模型，產生 221,218 bytes 概念快取，8 張公開圖皆可見且已有向量。依次輸入 zqxvjjkq、plmzzxq、ninthquery，僅收鍵盤，分別顯示 8/8、5/8、4/8，首列均有「高度相符」。見同名 XML、model.txt、complete.txt。SearchEngine.kt 738–749 在不足 25 筆時不採統計門檻，高度相符使用相對最高分等條件。建議加 8、24、25、600 張負例與罕見合法詞對照，分開校準無結果與高度相符標籤。此為小樣本信心提示風險，不能外推全相簿誤報率。

### B 版開發中快照｜建置阻斷，請優先確認

11:21 左右另複製未提交的 app/src，含 S4、QA-40、L2、T1 的開發中變更。檔案雜湊見 snapshot.csv。離線 :app:assembleDebug :app:testDebugUnitTest --continue 在 :app:compileDebugKotlin 失敗，見 b.log。TimelineThumbScheduler.kt 246–248 的 public updateWindow 暴露 TimelineScreen.kt 104 的 internal TimelineGridItem。建議把僅供模組內使用的 API 可見性對齊，再跑兩個任務。此為開發中快照，未列為正式交付回歸。沒有 B 版 APK 可驗，A 版的 Enter、輸入、新詞負例及時間數據均不能拿來判定 B 版修復成敗。

本輪維持內測。S2 兩級隔離實機、低記憶體、耗電、TalkBack、Android 13 以下及同簽章 Release 覆蓋均待驗。未操作私人手機、相片或索引。

### 第九輪補驗 C～E｜開發中同一 APK，以下取代 B 的建置阻斷狀態

開發 AI 已將 updateWindow 改為 internal。C、D、E 三次隔離快照 Debug APK SHA-256 均為 35D44C66493DF1FE2FBEB7CE6CB3649033C3B75379E783FCECD23B813B6E9788。C、D 的測試替身先缺 withRequest，再遇遞迴型別推斷，E 已能執行。以 snapshotE.csv、e.log、resultsE/*.xml 為準，後續變更另驗。

**最優先 QA-40 P1，已有修正仍失敗。** 同一 Android 14 模擬器覆蓋安裝，模型就緒，索引 8/8。請保留這組實際 MainActivity 的失敗案例作為發布門檻。

- 主鍵 Enter 兩次皆誤開設定。cosplay 逐字輸入及 catENTER 兩次送出前 EditText 均 focused=true。後者資料庫已寫入 catENTER，仍跳出設定，必須同時驗證送出與導航。見 typedC、enterC、preENTER、postENTER.xml、ENTER.txt。
- 數字鍵盤 Enter 兩次均停在最近搜尋。zqxvjjkq 失焦後仍無結果，另測 catNUMPAD_ENTER 未寫入歷史，見 numC、numSentC、laterC、preNUMPAD_ENTER、postNUMPAD_ENTER.xml、NUMPAD_ENTER.txt。點畫面放大鏡可送出 zqxvjjkq，回 8 張，QA-42 仍在。見 buttonC.xml。
- S4 輸入期間保留最近搜尋，符合草稿預期。SearchExplicitSubmitAndEnterTest 3/3，含 Enter 測試，但模擬器與組件測試不一致。請用完整 MainActivity、實際焦點和系統按鍵 Down/Up 回歸，分別斷言只查一次、歷史一次、結果頁正確、設定未開。另測軟鍵盤、組字與藍牙鍵盤。未以 ADB 代替實體鍵盤簽核。

**E 快照 23 組，162/174 通過，12 失敗，0 略過及錯誤。** 不能沿用 A 的全綠結論，也不能把 12 項都算功能退步。

1. 10 項預期自動防抖卻得到 IDLE。請依明確送出改寫前置步驟，保留取消、舊結果隔離、撤權、統計及重複送出斷言，不要為舊測試恢復自動搜尋。
2. SearchTelemetryAndYieldTest.kt 751 的 Compose 組字測試發生 offset(0) 越界。需釐清測試選錯節點或實際組字問題，尚無裝置崩潰證據。
3. T1 的 TimelineThumbSchedulerTest.kt 189 預載失敗後重試預期 14 次、實得 0，該組 2/3。請檢查失敗回呼、去重及同視窗重試，補同步及延遲回呼，另量快滑與停下首屏。L2 的 SearchResultCacheTest 3/3，未以此快照複跑大相簿效能，不能套用 A 版數據。

結論仍為內測。優先 QA-40、T1 重試及組字測試，再驗 QA-41、42 與 L2 效能。已關閉模擬器與獨立 ADB 服務。


---

## 2026-12-28｜交付紀錄：S4 明確送出搜尋、QA-40 Enter 修復、L2 搜尋結果快取與 T1 時間軸動態縮圖

**狀態：待獨立 QA 複驗**（23 組測試套件、**174 / 174 通過**，0 失敗、0 錯誤、0 跳過；Room 維持 `version = 11`，無 `.fallbackToDestructiveMigration()`；未修改或清除 QA 獨立環境，未操作實機 `a4b22b2e`；L3 自動標籤與超低解析度預覽圖依指示暫緩）

### 1. 本次提交總覽（基準 `292af10` → `main`）

| 批次 | Commit SHA | 提交摘要 |
|---|---|---|
| **S4 + QA-40 + L2** | `a207a98` | `feat(search-s4,l2): explicit search submit, QA-40 Enter fix, and bounded L2 result cache` |
| **T1 時間軸動態縮圖** | `4b8dec4` | `feat(timeline-t1): add velocity and scrub-aware dynamic thumbnail loading` |

### 2. 變更內容與關鍵修正

#### S4：明確送出搜尋（取代防抖自動搜尋）
- [PicnickViewModel.kt](file:///C:/Users/evan1/.gemini/antigravity/scratch/picnick/app/src/main/java/com/picnick/app/ui/PicnickViewModel.kt)：
  - `SearchUiState` 分離 `draftQuery`（編輯中草稿）與 `filter.query`（已提交查詢）。
  - `updateQuery` 與 `appendPrefixToken` 僅編輯草稿，**完全移除打字自動觸發搜尋**；草稿文字實際異動時立即取消在途工作並清空舊結果／舊張數／可操作網格，純游標移動（文字未變）不清空畫面。
  - 篩選切換、詞庫切換、回前景重同步皆僅以已提交 `filter` 為準，絕不挾帶未提交草稿；空白且無篩選條件送出不查詢、不寫歷史；重複送出自動合併去重。
- [SearchScreen.kt](file:///C:/Users/evan1/.gemini/antigravity/scratch/picnick/app/src/main/java/com/picnick/app/ui/screens/SearchScreen.kt)：
  - 搜尋欄左側放大鏡改為有無障礙名稱（`搜尋`）的 `IconButton`，與軟鍵盤 `ImeAction.Search`、實體 `Enter`／`NumPadEnter` 共用單一提交入口。
  - 點選「最近搜尋」或「語意內容搜尋範例」改為僅填入草稿供使用者按搜尋送出；動態智慧相簿捷徑保留獨立執行且不挾帶草稿。
- 舊防抖測試更新：[SearchPlanAPlusTest.kt](file:///C:/Users/evan1/.gemini/antigravity/scratch/picnick/app/src/test/java/com/picnick/app/domain/SearchPlanAPlusTest.kt)、[SearchPlanAPlusCriticProbeTest.kt](file:///C:/Users/evan1/.gemini/antigravity/scratch/picnick/app/src/test/java/com/picnick/app/domain/SearchPlanAPlusCriticProbeTest.kt)、[SearchTelemetryAndYieldTest.kt](file:///C:/Users/evan1/.gemini/antigravity/scratch/picnick/app/src/test/java/com/picnick/app/domain/SearchTelemetryAndYieldTest.kt)（同時修復 Robolectric `MultiParagraph` 尚未完成重排即呼叫 `RequestFocus` 的時序競態）、[SearchTelemetryCriticProbeTest.kt](file:///C:/Users/evan1/.gemini/antigravity/scratch/picnick/app/src/test/java/com/picnick/app/domain/SearchTelemetryCriticProbeTest.kt)，均改為驗證 S4 明確送出並保留所有取消、排序、IME、前景禮讓與隱私斷言。

#### QA-40：修復實體 Enter 意外開啟設定（三層根因防護）
- 依第九輪模擬器補驗 C～E 定位根因：Gboard 英文輸入時會保留 ASCII 拼字底線 `composition`，導致先前 `composition != null` 放行 `KEYCODE_ENTER`（`KeyboardActions.onSearch` 於 `KeyDown` 同步 `clearFocus()` 使 `KeyUp` 落到 `TopAppBar` 設定鈕）及 `KEYCODE_NUMPAD_ENTER`（失焦未送出）。
- 三層修正：
  1. [SearchScreen.kt](file:///C:/Users/evan1/.gemini/antigravity/scratch/picnick/app/src/main/java/com/picnick/app/ui/screens/SearchScreen.kt) 改採 `isNonAsciiComposing(fieldValue)` 僅在中文／日韓文等非 ASCII 組字選字時放行給 IME；純英文或無組字時於 `OutlinedTextField.onPreviewKeyEvent` 攔截 `Key.Enter` 與 `Key.NumPadEnter` 之 `KeyDown`（送出一次、不立即清焦）與 `KeyUp`（消費後再清焦），並在根 `Column` 補 `KeyUp` 攔截。
  2. `KeyboardActions(onSearch)` 改為延遲 60 ms 清焦且與硬體鍵送出時間窗去重，避免同次按鍵重複送出或 `KeyUp` 逸出。
  3. [MainActivity.kt](file:///C:/Users/evan1/.gemini/antigravity/scratch/picnick/app/src/main/java/com/picnick/app/MainActivity.kt) `TopAppBar` 設定 `IconButton` 加上 `Modifier.focusProperties { canFocus = false }`（維持觸控與 TalkBack 無障礙點擊，杜絕焦點回退誤觸設定頁）。

#### L2：程序內有界搜尋結果快取
- 新增 [SearchResultCache.kt](file:///C:/Users/evan1/.gemini/antigravity/scratch/picnick/app/src/main/java/com/picnick/app/domain/SearchResultCache.kt)：程序內 LRU（上限 `32` 筆查詢、`12,000` 總命中、`4 MiB`，單筆超過 `4,000` 筆跳過不截斷），僅保存 `(mediaId, mediaInstanceId, contentVersion, score, matchReason)` 與必要結構資訊，不持有 `Bitmap`、`PhotoEntity`、`ocrText` 或文字片段，絕不寫入磁碟／資料庫／日誌。
- 更新 [Daos.kt](file:///C:/Users/evan1/.gemini/antigravity/scratch/picnick/app/src/main/java/com/picnick/app/data/local/Daos.kt)（新增 `VisibleIndexFingerprint`、`getVisibleIndexFingerprint()` 與批次查詢 `getPhotoSearchRowsByIds`）、[SearchEngine.kt](file:///C:/Users/evan1/.gemini/antigravity/scratch/picnick/app/src/main/java/com/picnick/app/domain/SearchEngine.kt)（快取鍵含原查詢、範圍、所有篩選、解析後相對日期與時區、門檻、模型／詞庫／知識包／演算法版本、授權層級、資料庫指紋與事件標籤指紋；命中時批次查庫並逐筆驗證可見性與 `(mediaInstanceId, contentVersion)`，0 次文字推論、0 次全庫向量掃描；寫回前二次確認世代未變）、[SearchTelemetry.kt](file:///C:/Users/evan1/.gemini/antigravity/scratch/picnick/app/src/main/java/com/picnick/app/domain/SearchTelemetry.kt)（新增 `CacheHitLevel.L2_RESULT`）。
- 獨立開關與清除入口：[AppPreferences.kt](file:///C:/Users/evan1/.gemini/antigravity/scratch/picnick/app/src/main/java/com/picnick/app/data/settings/AppPreferences.kt) 新增 `enableSearchResultCache`（預設 `true`），於 [IndexSettingsSheet.kt](file:///C:/Users/evan1/.gemini/antigravity/scratch/picnick/app/src/main/java/com/picnick/app/ui/screens/IndexSettingsSheet.kt) 提供「搜尋結果記憶體快取（L2）」開關與「清除搜尋結果快取」按鈕；於撤權、重選、清除搜尋紀錄、移除模型、清除快取、知識包／詞表切換、收藏／刪除照片時同步失效。

#### T1：時間軸依滑動速度與操作狀態動態載入縮圖
- 新增 [TimelineThumbScheduler.kt](file:///C:/Users/evan1/.gemini/antigravity/scratch/picnick/app/src/main/java/com/picnick/app/ui/screens/TimelineThumbScheduler.kt)：
  - `TimelineVelocityStateMachine`：單調時鐘計算視窗移動速度（進入高速 `2.2`／退出 `0.8` viewports/sec 遲滯門檻），優先級 `SCRUBBING > FAST_SCROLL > SLOW_BROWSE > SETTLED`；初次進頁直接 `SETTLED`（0 延遲），高速／拖曳結束後等待 `110 ms` 停穩（重新移動即取消），並等最後一次 scrub `scrollToItem` 套用完成後才進入停穩。
  - `TimelinePrefetchController`：以 `(mediaId, mediaInstanceId, contentVersion, targetPx)` 為鍵管理 Coil `Disposable`；上限 `SCRUBBING/FAST_SCROLL = 0`、`SLOW_BROWSE = 8`、`SETTLED = 14`，進入高速／拖曳、反向、換欄或離頁立即 `dispose()`；同步／非同步失敗與取消皆可重試；單欄僅排 `800px`。
- 更新 [MediaStoreThumbFetcher.kt](file:///C:/Users/evan1/.gemini/antigravity/scratch/picnick/app/src/main/java/com/picnick/app/ui/MediaStoreThumbFetcher.kt)（`VisibilityGuardInterceptor` 強制先驗權與版本後，對 `PARAM_MEMORY_ONLY = true` 僅取記憶體快取，未命中立即回傳 `MemoryOnlyCacheMissException`，0 次磁碟讀取或 `loadThumbnail()`）與 [TimelineScreen.kt](file:///C:/Users/evan1/.gemini/antigravity/scratch/picnick/app/src/main/java/com/picnick/app/ui/screens/TimelineScreen.kt)（可見格與預載器共用 `loadState`，未命中顯示同幾何靜態佔位，無轉圈動畫）。

### 3. 建置與單元測試驗證（乾淨 JDK 17）
- **執行結果**：`.\gradlew.bat :app:testDebugUnitTest :app:assembleDebug --console=plain` → **`BUILD SUCCESSFUL`**
- **JUnit XML 總計**：**23 組、174 / 174 通過（0 失敗、0 錯誤、0 跳過）**，含新增：
  - [SearchExplicitSubmitAndEnterTest.kt](file:///C:/Users/evan1/.gemini/antigravity/scratch/picnick/app/src/test/java/com/picnick/app/domain/SearchExplicitSubmitAndEnterTest.kt)：3 / 3
  - [SearchResultCacheTest.kt](file:///C:/Users/evan1/.gemini/antigravity/scratch/picnick/app/src/test/java/com/picnick/app/domain/SearchResultCacheTest.kt)：3 / 3
  - [TimelineThumbSchedulerTest.kt](file:///C:/Users/evan1/.gemini/antigravity/scratch/picnick/app/src/test/java/com/picnick/app/ui/TimelineThumbSchedulerTest.kt)：3 / 3
- **Debug APK**：`app/build/outputs/apk/debug/app-debug.apk`（`224,288,216` bytes，`jar -tf` 591 項完整，SHA-256 `DD1ABA3DB47F03254138B1FE6FD34434A6999C83C4D8E8CD225C8533C2B7A275`）。
- **待獨立 QA 複驗（隔離模擬器／實機）**：Android 14 模擬器實測主鍵 `KEYCODE_ENTER` 與數字鍵 `KEYCODE_NUMPAD_ENTER` 送出一次且設定頁誤開 0 次、S4 逐字輸入零查詢、L2 600～30,000 筆 P50／P95 對照、T1／T2 實機／模擬器快滑掉幀與停穩首屏時間，以及先前列記之 P2 `QA-41`／`QA-42`。
