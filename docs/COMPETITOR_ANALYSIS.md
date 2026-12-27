# Picnick vs. Cloud Smart Photo Galleries (Google Photos & Apple Photos) — Team Competitor Comparison Analysis

> **Meeting Date**: 2026-12-27  
> **Baseline Evaluated**: `picnick` at Git tag `checkpoint-pre-competitor-upgrade` (`d0f493a`, Room v7, SigLIP 2 ONNX, ML Kit OCR v2)  
> **Meeting Roles**: Product & Gallery UX Lead · AI, Search & Media Systems Architect · Power-User Advocate & Critical Challenger

---

## 1. Executive Summary

Cloud smart photo galleries (**Google Photos** and **Apple Photos**) set the modern UX benchmark for memory resurfacing, photo stacks, multi-select workflows, interactive Live Text, rich EXIF inspection, and storage clutter cleanup—but they achieve this via **cloud lock-in, storage subscription walls, telemetry/account coupling, and opaque black-box search**.

**Picnick's strategic moat** is being a **100% offline-first, zero-upload AI gallery** with transparent Discord-style composable search, animated OCR highlighter overlays, and local Taiwan event/venue knowledge packs. By adopting **all directly learnable, offline-viable capabilities** from Google Photos and Apple Photos while explicitly rejecting cloud-dependent and fragile traps, Picnick closes every daily-use UX gap without compromising privacy or reliability.

---

## 2. Picnick's Strengths vs. Cloud Competitors

| Dimension | Picnick (`d0f493a`) | Google Photos / Apple Photos Comparison |
| --- | --- | --- |
| **100% Zero-Upload Privacy & Zero Subscription** | Media never leaves `MediaStore`. 768-dim `int16` SigLIP 2 vectors (~1.5 KB/photo) + ML Kit OCR + Room v7 live locally on device. | Google Photos gates semantic "Ask Photos" and storage behind cloud upload + Google One; Apple Photos locks ecosystem features behind iCloud / Apple devices. |
| **Composable Capsule Search + Soft Boosts** | Discord-style prefix autocomplete (`地點:`, `資料夾:`, `時間:`, `範圍:`, `類型:`) converts into removable single-source capsules + dismissible `OfflineQueryParser` inference chips + 9-year-to-1-month tap date selector. | Competitors rely on opaque black-box NLP or rigid category tabs without transparent, composable filter capsules. |
| **Animated OCR Highlighter & Clue-Chaining** | `PhotoDetailScreen` animates yellow highlighter sweeps over normalized `ocrBoxesJson` lines and provides 3 instant jump pivots (`同場拍攝 ±4h`, `找類似畫面`, `定位時間軸`). | Apple Live Text highlights statically; Google Lens often triggers extra sheets/network; neither offers 1-tap session + timeline clue-chaining. |
| **Domain-Specific Event & Venue Packs** | Unidirectional static JSON knowledge packs (`events_tw`, `venues_tw`, `holidays_tw`) + `EventClusterEngine` auto-name ACG/subculture/local shoots (e.g., FF48, PF, 駁二) and recall whole shoots by custom event name. | Generic global POI labels ("Taipei", "Event") miss local venues and subculture gatherings. |
| **Continuous 1..8-Column Pinch Timeline** | Smooth `1f..8f` continuous pinch-to-zoom with focal-photo anchoring, original aspect-ratio 1-column cards, unified 256px thumb cache, and interactive right-edge scrubber with `yyyy 年 M 月` bubble. | Exceeds Google Photos' discrete density steps in responsiveness while staying lightweight on Android `MediaStore`. |

---

## 3. Picnick's Weaknesses & Missing Table-Stakes Features

1. **Write-Only Favorites (`isFavorite`)**: `PhotoEntity.isFavorite` exists in Room and can be toggled in the viewer, but `AlbumsScreen` has no Favorites album, `PhotoDao` has no favorites query/index, and `SearchFilter` / `SmartAlbumEntity` cannot filter favorites.
2. **No Multi-Select Mode & Batch Actions**: Long-pressing thumbnails in Timeline or Search does nothing. Users cannot batch Share (`ACTION_SEND_MULTIPLE`), batch Favorite, batch Category-tag, or batch Delete (`MediaStore.createDeleteRequest`)—forcing repetitive one-by-one actions.
3. **No Timeline Quick Filter & "On This Day / 回顧" Memories**: Timeline mixes life photos with order screenshots and lacks a "hide screenshots / camera-only / favorites" filter and a multi-year *"那年今日"* Memory flashback card.
4. **Viewer Missing Filmstrip, Actionable Live-OCR, EXIF Camera Specs & System Edit**:
   - No bottom thumbnail filmstrip for fast scrubbing across `HorizontalPager` result sets.
   - `ocrText` is plain non-selectable text with only "Copy All"—no partial `SelectionContainer` selection or tappable URL / phone / email / per-line copy actions like Apple Live Text.
   - Info Sheet omits file size (`MB`) and camera EXIF (`model`, `f/`, shutter, `ISO`, focal length).
   - No `Intent.ACTION_EDIT` handoff to system/installed photo editors.
5. **No Manual Category Correction / Pinning**: `DefaultCategories` (`美食`, `寵物`, `人物`, etc.) cannot be manually corrected or locked (`manualCategoryKey`), and AI re-indexing can overwrite tags.
6. **Weak CJK/Fullwidth OCR Matching & Fixed Search Sort**: `ocrSearchTokens` is unused (`""`), causing `臺/台`, 繁/簡, and fullwidth `０-９` OCR queries to miss; Search also lacks `最相關 / 最新 / 最舊` sort switching.
7. **Orphaned Places Data & Flat Event Navigation**: `cityCounts` is not surfaced as a browsable **`地點探索`** Places Hub in `AlbumsScreen`, and tapping an `EventCapsuleCard` drops straight into Search instead of an **Event Story** view (custom cover, inline rename, batch share, event photo grid).
8. **No Smart Duplicate / Burst / Blur / Stale-Screenshot Clutter Cleanup**: Users with `TIMEBURST` sequences, blurry shots, large downloaded images, and stale screenshots have no dedicated offline cleanup assistant or Best-Shot ranking.
9. **Coarse People Signal**: SigLIP 2 zero-shot `"people"` cannot distinguish solo vs. group shots or assess open-eyes/smile quality for Best-Shot selection.

---

## 4. Explicitly Rejected Cloud-Only / Fragile Traps (Out of Scope)

- **Cloud Sync, Shared Albums & Web Links**: Violates Picnick's zero-upload, zero-account, zero-subscription core architecture.
- **Generative AI Cloud Erase / Relighting**: Requires multi-GB generative models with high thermal/artifact risk.
- **On-Device Face-Identity Recognition Clustering**: High false-split/merge rate on cosplay/ACG galleries (wigs, stage makeup, masks, colored lenses) and heavy RAM overhead. (Instead, we adopt **lightweight face count + smile/eyes-open detection** via bundled ML Kit Face Detection for solo/group filtering and Best-Shot ranking without identity clustering.)
- **Heavy Vector Map SDKs**: 50–100 MB APK bloat for minimal utility over localized City + Venue hubs.

---

## 5. Directly Learnable Features Selected for R5 Implementation (100% Scope)

Every feature below **must be implemented, tested, and verified on `a4b22b2e` in R5**:

1. **R5-F1 — First-Class Favorites (`我的最愛`)**:
   - `index_photos_isFavorite`, `onlyFavorites` in `SearchFilter` / `SmartAlbumEntity` / `PhotoDao.filterPhotos` / `類型:收藏` Discord prefix, **"我的最愛"** collection card in `AlbumsScreen`, and Favorites capsule/chip in `SearchScreen` & `SmartAlbumEditorDialog`.
2. **R5-F2 — Multi-Select & Batch Actions (Timeline + Search + Event Story)**:
   - Long-press or top-bar `選取` toggle enters multi-select mode with count bar and bottom actions: **批量分享** (`ACTION_SEND_MULTIPLE`), **批量收藏/取消**, **批量更改分類**, and **批量刪除** (`MediaStore.createDeleteRequest` chunked `<= 100` URIs on API 30+, sequential `RecoverableSecurityException` fallback on API 29).
3. **R5-F3 — Timeline Quick Source Filters & "On This Day / 那年今日" Memories**:
   - Collapsible Timeline top filter pills (`全部` / `隱藏截圖` / `僅相機實拍` / `僅收藏`) preserving continuous 1..8-col zoom & scrubber.
   - `MemoriesEngine`: surfaces prior-year `±3 day` highlights (burst-deduped, non-screenshot, ranked by favorites/faces/sharpness) as a dismissible Memory card strip opening directly into the viewer/story.
4. **R5-F4 — PhotoDetail Pro (Filmstrip + Actionable Live-OCR + EXIF Specs + System Edit)**:
   - Synced bottom `LazyRow` thumbnail filmstrip in `PhotoDetailScreen` when chrome is visible and `size > 1`.
   - Actionable Live-OCR sheet & Info Sheet (`SelectionContainer`, clickable URL/phone/email/per-line copy chips, quick `Live Text` toolbar button).
   - `MediaStore.SIZE` (`fileSizeBytes`) + cached async `ExifInterface` (`Dispatchers.IO`) camera specs (`model · focal · f/ · shutter · ISO · MB · MP`).
   - `編輯` button launching `Intent.ACTION_EDIT` (`FLAG_GRANT_READ_URI_PERMISSION`) with automatic incremental re-index on resume.
5. **R5-F5 — Manual Category Pinning (`manualCategoryKey`) + CJK OCR Search Normalization + Sort Order**:
   - `PhotoEntity.manualCategoryKey` (never overwritten by `PhotoIndexWorker`; `COALESCE(manualCategoryKey, categoryKey)` in DAO queries) editable in Info Sheet and Multi-Select batch bar (`DefaultCategories.all` + `"恢復 AI 自動分類"`).
   - `SearchTextNormalizer` (NFKC + lowercase + `TradToSimpConverter`) populating `ocrSearchTokens` in `PhotoIndexWorker` and queried in `HybridSearchEngine` (`臺/台`, 繁/簡, fullwidth/halfwidth).
   - `SearchSortOrder` (`最相關` / `最新優先` / `最舊優先`) toggle on `SearchScreen`.
6. **R5-F6 — Places Hub (`地點探索`) & Dedicated Event Story View (`AlbumsScreen`)**:
   - `CityCount` with `coverUri` powering a browsable **`地點探索`** shelf in `AlbumsScreen` (localized Chinese city names).
   - Dedicated **Event Story Overlay/Sheet** when tapping an `EventCapsuleCard`: hero cover with customizable `EventLabelEntity.coverUri`, inline rename, date/location/count summary, 1-tap **分享整場精選**, "在搜尋中開啟", and 3-column photo grid with multi-select.
7. **R5-F7 — Lightweight People / Portrait & Quality Signals (`faceCount`, `blurScore`, `qualityScore`)**:
   - Single-decode `PhotoIndexWorker` pipeline adds 256px Laplacian `blurScore` + bundled ML Kit Face Detection (`com.google.mlkit:face-detection`, fast mode + smile/eyes-open, skipped on screenshots, safe `runCatching` fallback) -> `faceCount` (`0`, `1` 單人, `>=2` 合照) & `qualityScore` for Best-Shot ranking and `人像:單人|合照` / `People` search chips.
8. **R5-F8 — Smart Clutter, Burst/Near-Duplicate & Blur Cleanup Assistant (`空間與雜訊整理`)**:
   - `ClutterAnalyzer` (bounded paginated/windowed scan—never global $O(N^2)$) grouping:
     1. **連拍／重複精選** (`TIMEBURST` groups & `<=10 min` + cosine `>= 0.90f` bursts, auto-recommending Best Shot to keep and pre-selecting lower-scored duplicates),
     2. **過期舊截圖** (`sourceType == 'screenshot' && age > 30d && !isFavorite`),
     3. **模糊照片** (`blurScore in 0f..0.12f && !isFavorite`),
     4. **大檔案下載圖** (`sourceType == 'downloaded' && fileSizeBytes >= 5 MB && !isFavorite`).
   - Persists `"保留／略過"` decisions in `clutter_dismissals` table, displays reclaimable `MB` total, and executes single-prompt safe batch delete.

---

## 6. Room Migration Strategy (`v7 → v8`)

- Bump `PicnickDatabase` to `version = 8, exportSchema = true` (export `app/schemas/.../8.json`).
- **NEVER** call `.fallbackToDestructiveMigration()`.
- Formal `MIGRATION_7_8` must preserve **all 7 existing `photos` indexes** (`index_photos_dateTakenMillis`, `index_photos_bucketName`, `index_photos_categoryKey`, `index_photos_indexedAtMillis`, `index_photos_embeddingVersion`, `index_photos_cityName`, `index_photos_sourceType`), add `index_photos_isFavorite` and `index_photos_manualCategoryKey`, add new v8 columns (`fileSizeBytes`, `manualCategoryKey`, `faceCount`, `qualityScore`, `blurScore` on `photos`; `onlyFavorites`, `categoryFilter` on `smart_albums`; `coverUri` on `event_labels`), create `clutter_dismissals`, and verify `6 -> 7 -> 8` and `7 -> 8` in `RoomMigrationTest`.
