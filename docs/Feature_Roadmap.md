# MariaDB4j Manager 功能研究與 Roadmap

本文件整理 IntelliJ IDEA 插件 **MariaDB4j Manager** 的功能研究來源、產品定位、已實作清單與下一批候選功能。

本插件在 IDE 內管理嵌入式 MariaDB 的生命週期，主要服務天堂私服（L1J）開發：免另外安裝 MySQL，即可在專案內啟動 MariaDB、匯入私服 schema、驗證關鍵表，並把連線資訊交給私服程式使用。

---

## 1. 研究來源

研究目的不是逐項複刻其他資料庫工具，而是確認成熟工具常見的工作流，再判斷哪些能力適合放進「嵌入式 MariaDB 生命週期管理」這個定位。

### 1.1 Databee

- 連結：<https://plugins.jetbrains.com/plugin/19161-database-tool>
- 觀察到的能力：
  - Schema 瀏覽。
  - SQL 補全。
  - 以 `Ctrl+Enter` 執行查詢。
  - 結果格（result grid）編輯。
  - 匯出 CSV、TSV、JSON、Excel、SQL。
  - Run SQL Script，包含 `DELIMITER` 處理。
  - 以 mysqldump 做 Backup / Restore，並支援 `.sql.gz`。
  - 驅動下載。
- 對本插件的啟示：
  - `Ctrl+Enter`、查詢歷史、備份／還原、多檔 SQL 匯入是開發者已熟悉的基本工作流，值得優先補齊。
  - 完整 SQL 補全、可編輯結果格與多格式匯出屬於完整 DB client 的範圍；本插件只取其中能直接支援私服驗證的部分，不追求全面對齊。

### 1.2 Lattice

- 連結：<https://plugins.jetbrains.com/plugin/34772-lattice>
- 觀察到的能力：
  - Database Explorer。
  - 互動式資料格，支援分頁、篩選與批次 commit。
  - Query Console，支援歷史、timeout 與取消查詢。
  - 匯出 CSV、JSON、SQL INSERT 與 DDL。
- 對本插件的啟示：
  - Tables 瀏覽與 Query Console 能大幅降低「只是想確認某張表有沒有資料」時切換外部工具的成本。
  - 分頁、篩選、批次 commit 與完整資料編輯會把插件推向通用 DB client；現階段先提供唯讀瀏覽與快速查詢，查詢取消／timeout 列入下一批候選。

### 1.3 JetBrains Database Tools

- 連結：<https://www.jetbrains.com/help/idea/relational-databases.html>
- 觀察到的能力：
  - Query console、data editor、export／import、schema 比較。
  - 上述完整能力需要 IntelliJ IDEA Ultimate；Community 版受限。
  - Data source 設定存放在專案的 `.idea/dataSources.xml`。
- 對本插件的啟示：
  - 已使用 Ultimate 的開發者已有成熟 DB client，本插件不應與之正面競爭。
  - Community 使用者正是本插件能補位的一群：至少要在 IDE 內完成起 DB、匯入、查詢驗證與備份還原。
  - 「Auto Connect」若要真正寫入 `.idea/dataSources.xml`，必須先評估格式與覆寫風險（見第 4.1 節）；目前 Auto Connect 仍是 stub，僅做偵測，尚未真正寫入 data source。

### 1.4 MariaDB4j core API

- 連結：<https://www.baeldung.com/java-mariadb-embedded-mariadb4j>
- 觀察到的能力：
  - `source`：執行 SQL 檔案／腳本。
  - `dumpSQL`、`dumpXML`：匯出資料庫內容。
  - `createDB`：建立資料庫。
  - `port = 0` 時自動挑選 free port。
- 對本插件的啟示：
  - 插件應優先封裝 core 已提供的生命週期與匯入／匯出能力，而不是自行重寫 mysqld 管理邏輯。
  - Port 被占用時自動換 port 有 core 層面的先例；插件實作時必須把實際 port 明確顯示給使用者，避免私服程式仍連舊 port 而誤判。

---

## 2. 定位判斷

### 2.1 不複刻完整 DB client

Databee、Lattice 與 JetBrains Database Tools 已覆蓋 schema 瀏覽、SQL 補全、資料編輯、匯出與 schema 比較等完整 DB client 能力。本插件若全面追趕，會同時承擔驅動管理、多資料庫相容、編輯交易與大量 UI 的維護成本，且與 Ultimate 內建功能重疊。

因此本插件的邊界是：

- 只管理插件自己啟動的嵌入式 MariaDB 實例，不做任意外部資料庫連線管理。
- 查詢與瀏覽以「快速驗證」為主，不做完整資料編輯器。
- 新功能先問「是否縮短私服開發迴圈」，而不是「其他 DB client 有沒有」。

### 2.2 差異化：嵌入式 DB 生命週期＋私服開發工作流

本插件的差異化在於把 L1J 私服開發最常重複的步驟收進 IDE：

1. **一鍵起 DB**：Start／Stop／Restart，不需先安裝或啟動外部 MySQL。
2. **匯入 schema**：Load SQL 支援單檔、多檔與資料夾，方便依序匯入私服 schema 與種子資料。
3. **備份／還原**：Backup／Restore 與 Reset 前備份，降低改壞資料後重建的成本。
4. **重置種子**：Reset & Mock 快速回到乾淨狀態，方便反覆測試。
5. **快速查詢驗證**：Query Console、Tables 分頁與 Verify 面板，直接確認關鍵表（如 accounts、characters、etcitem、droplist）的狀態。
6. **連線資訊交接**：面板明確顯示 JDBC URL、port、帳號等資訊，讓私服程式設定能直接對照；port 被占用自動更換時也必須明說實際 port。

---

## 3. 已實作清單

### 3.1 第一批

- **狀態機**：以明確狀態管理 DB 啟動、運行、停止與錯誤，避免 UI 顯示與實際進程狀態不同步。
- **連線資訊區**：顯示 JDBC URL、port、使用者等連線資訊，方便交接給私服程式設定。
- **Reset 確認＋備份**：Reset & Mock 執行前先確認，並可選擇先備份，避免誤刪資料。
- **Verify 面板**：檢查結果直接顯示在面板中（包含關鍵表列數），不再只跳通知。
- **Log 主控台**：面板內顯示插件與 `mariadbd` 輸出，方便判讀啟動失敗原因。
- **JB 原生分區 UI**：以 JetBrains 原生元件分區呈現狀態、連線資訊、操作與 log。

### 3.2 第二批

- **SQL Query Console**：
  - 以 `Ctrl+Enter` 執行查詢。
  - 保留查詢歷史，可回顧先前執行過的語句。
  - 危險語句（例如刪除／清空類操作）執行前跳出確認，避免誤操作。
- **Tables 分頁**：
  - 列出資料表、列數近似值與大小。
  - 可對單表執行 `SELECT * LIMIT 100` 快速預覽內容。
- **Backup / Restore / Open folders**：
  - Backup：匯出目前資料庫備份。
  - Restore：還原先前備份。
  - Open folders：開啟 data／backup 等相關資料夾，方便手動檢查檔案。
- **多檔與資料夾 Load SQL**：一次選取多個 `.sql` 檔，或直接選資料夾匯入，依序執行 schema 與種子腳本。
- **Restart**：一鍵重新啟動嵌入式 MariaDB，不需手動 Stop 再 Start。
- **Port 占用自動換並明說**：預設 port 被占用時自動改用可用 port，並在 UI 明確告知實際 port，避免連線資訊與私服設定不一致。
- **健康資訊**：顯示 uptime、MariaDB 版本與資料表數量，快速判斷實例是否正常運行。
- **Settings 擴充**：
  - `characterSet`：資料庫字元集設定。
  - `customDataDir`：自訂 data 目錄位置。
  - `keyTables`：自訂 Verify 要檢查的關鍵表清單。
- **Tools 選單 actions**：主要操作同時掛到 IDE 的 Tools 選單，不必先打開面板才能執行。
- **Gradle wrapper**：補齊 wrapper，讓專案能以 `./gradlew` 一致地建置與執行沙盒測試。

### 3.3 第三批（多實例）

- **InstanceProfile 清單**：每筆含 id/name/port/databaseName/characterSet/customDataDir/memoryLimitMb/maxConnections/preset(LIGHT/NORMAL/CUSTOM)/autoStart/idleStopMinutes，持久化於 settings；全域 maxRunningInstances（預設 3）與 selectedProfileId。舊單組設定遷移為 Default profile，沿用舊 `.idea/mariadb4j/data` 與 backups 路徑；新 profile 預設 `.idea/mariadb4j/instances/<slug>/data`（備份同理）。
- **InstanceManager 式 service**：每 profile 一個 runtime（db、DbState、lastError、log buffer、query history、startedAt、serverVersion、tableCount、activePort），ConcurrentHashMap 管理；所有操作以 profileId 為參數、預設 selected，Tools actions 作用於 selected。狀態/log listener 帶 profileId，UI 只顯示 selected 的 log。
- **Log 分流**：core `DB.outputLineListener` per-instance，dispatcher 以 constructor 參數接收；全域 companion listener 僅作 fallback，多實例不混流。
- **性能限制**：啟動加 `--innodb-buffer-pool-size`（16..8192MB 驗證）、`--max-connections`（10..1000）；LIGHT preset 額外 `--performance-schema=OFF`、`--table-open-cache=64`、`--key-buffer-size=8M`。同時 active 實例達上限時 Start 拒絕並通知；idle auto-stop 定期檢查（30 秒）最後插件操作時間，逾時自動 stop（外部連線不計，預設關閉）。
- **Port 管理**：profile 間 port 唯一性驗證；新增/複製自動配下一個未占用 port；Start 前占用檢查只換該 profile 的 port 並明說。
- **UI**：Tool Window 頂部實例下拉（名稱＋port＋狀態）、Add/Edit（DialogWrapper 表單含驗證）/Duplicate/Remove（運行中先確認並先 stop；不刪 data 目錄並明說路徑）、Start All/Stop All；切換實例刷新連線資訊/狀態/log/history/tables/verify。
- **跨實例串聯輔助**：Cross-Instance SQL 產生 FEDERATED 建表範本（欄位 TODO、INSTALL SONAME 說明）填入 Query Console，不自動執行。
- **其他**：Settings 頁加 maxRunningInstances（profile 編輯以 Tool Window 為主）；StartupActivity 啟動所有 autoStart profiles（受上限約束、跳過時 log 明說）；dispose 依全域 autoStop 停所有實例；BinaryDownloader 多實例同時首次啟動只下載一次、callback 排隊。

### 3.4 第四批（shared subproject 抽 core + headless CLI）

- **三模組結構**：`:mariadb4j-core`（無 IntelliJ 依賴）+ `:mariadb4j-intellij-plugin`（UI/Settings/Actions 適配層）+ `:mariadb4j-cli`（headless）。不採 sourceSets 共用原始碼，編譯期保證 core 純淨。
- **Core 內容**：MariaDB4j runtime 9 檔、BinaryUrlProvider/PlatformDetector/DependencyChecker、模型型別（InstanceProfile/DbState/ConnectionInfo/TableInfo，套件名保留舊 `...intellij` 使 FQCN 不變、既有 `.idea/mariadb4j.xml` 反序列化相容）、BinaryDownloaderCore（java.net 下載＋zip 解壓＋progress callback＋並發序列化只下載一次）、InstanceEngine（多實例狀態機、start/stop/restart、load/reset/verify/query/tables/backup/restore、port 換號、資源參數、同時啟動上限、idle auto-stop、per-instance log；通知/路徑以 listener 與 resolver 抽象）。
- **插件適配層**：ProjectService 只剩 profile CRUD/持久化、legacy .idea 路徑、file chooser、Task 進度、通知；公開 API 不變，UI/Settings/Actions 未改。plugin id 不變；插件 zip 內含 core jar 與 spring/exec/jakarta.annotation 依賴（CI 檢查）。
- **CLI**：`serve`（前景、Ctrl+C/SIGTERM 乾淨停）/`load`（多檔/資料夾、`--keep-running`）/`verify`（exit code 表現空 DB/關鍵表缺失）/`query`（自起實例或 `--existing` 連既有 port）/`backup`；參數 `--port/--db/--data-dir/--charset/--memory/--max-connections/--preset/--key-tables/--sql/--out/--config`（properties 或扁平 JSON）；手寫參數解析（指令面小，不引入 picocli 依賴）；application plugin 產 distZip，Actions 上傳 artifact。
- **CI 功能實測**：`cli-smoke` job 真起 MariaDB 跑 load schema（四關鍵表）→ verify → query → serve＋query --existing＋SIGTERM → backup 內容檢查；失敗以 annotation 吐 log 尾段並上傳 log artifact，不吞失敗。
- **剩餘限制**：插件 UI 行為不變需使用者真 IDEA 確認；CLI 僅 CI 驗證 Linux，Windows/macOS 未驗；設定 XML 往返靠 FQCN 不變保證、未實測舊 XML 載入；CLI 單實例（多實例仍為插件功能）。

### 3.5 尚未實作（避免誤解）

- **Auto Connect 仍是 stub**：目前僅偵測 Database Tools 相關狀態，尚未真正寫入 `.idea/dataSources.xml`，也不會自動建立 data source。是否實作與如何實作，見第 4.1 節的風險評估。

---

## 4. 下一批候選

每項依「價值／風險／前提」評估；排序不代表已排定實作順序，需再依實際使用回饋決定。

### 4.1 Auto Connect 真寫 `dataSources.xml`

- **價值**：DB 啟動後自動在 JetBrains Database Tools 建立 data source，使用者可直接用 Ultimate 的 query console 與 data editor，不需手動填 JDBC URL。
- **風險**：
  - `dataSources.xml` 格式不是公開 API，IDE 版本之間可能有差異，寫錯可能造成 data source 損壞或 IDE 讀取異常。
  - 直接改寫檔案可能覆寫使用者既有設定，或與 IDE 正在記憶體中維護的狀態衝突。
  - Community 版沒有 Database Tools 時，寫入也無意義，只會留下用不到的設定檔。
- **前提**：先確認目標 IDE 版本的檔案格式與合併策略（只新增／更新本插件管理的項目、不碰其他 data source），並在寫入前備份原檔。
- **建議**：先做「偵測＋產生可複製的設定片段」——偵測到 Ultimate／Database Tools 時，提供可一鍵複製的 JDBC URL 與設定片段由使用者自行貼上；待格式風險有把握後，再評估真寫入。

### 4.2 Before Run Task：啟動前自動起 DB

- **價值**：執行私服程式前自動確保嵌入式 MariaDB 已啟動，省去忘記先按 Start 就啟動私服、再看連線錯誤排查的迴圈。
- **風險**：與 IDE 的 Run Configuration 整合方式需確認；若 DB 啟動失敗，必須清楚中止或提示，不能讓私服在無 DB 狀態下默默啟動。也要避免每次 Run 都重複啟動已在運行的實例。
- **前提**：狀態機能可靠判斷「已運行／啟動中／未啟動」，且啟動失敗有明確錯誤訊息可回報給 Run 流程。

### 4.3 Seed profiles：一鍵重置＋種子

- **價值**：把「Reset＋依序匯入固定一組 SQL」封裝成具名 profile（例如乾淨 schema、含測試帳號、含完整種子），一鍵回到已知狀態，適合反覆測試不同情境。
- **風險**：Profile 定義格式與存放位置需設計（專案內檔案較易版控）；匯入順序與失敗中途的狀態要明確，避免留下半套資料卻顯示成功。
- **前提**：多檔／資料夾 Load SQL 已具備（第二批）；需再定義 profile 的檔案格式與執行失敗時的回報方式。

### 4.4 `.sql.gz` 備份

- **價值**：私服資料量成長後，壓縮備份能明顯減少磁碟占用，也方便把備份檔傳給其他人重現問題。Databee 的 Backup／Restore 亦支援 `.sql.gz`，屬使用者熟悉的格式。
- **風險**：Restore 時需正確辨識壓縮格式並處理損壞檔案；備份檔命名與既有未壓縮備份的相容性要一併考慮。
- **前提**：現有 Backup／Restore 流程穩定後，再加上壓縮／解壓縮層，並決定預設是否啟用。

### 4.5 查詢結果匯出 CSV／JSON

- **價值**：Query Console 查到的結果可直接匯出分享或留存，不需再切到外部工具重查一次。Databee 與 Lattice 均提供此能力。
- **風險**：大結果集匯出可能佔用大量記憶體；CSV 跳脫、NULL 表示、編碼（UTF-8／Big5）等細節若處理不一致，匯出檔會難以再利用。
- **前提**：Query Console 結果模型穩定；先限定匯出目前查詢結果，不做整表／整庫匯出（那是 Backup 的工作）。

### 4.6 多實例 profiles（已實作，見 3.3 與第 5 章）

- 第三批已完成同時運行多實例；剩餘限制見 5.7。

### 4.7 Status bar widget

- **價值**：在 IDE 狀態列常駐顯示 DB 狀態與實際 port，不打開面板也能確認 DB 是否運行、連哪個 port。
- **風險**：狀態列空間有限，資訊必須極簡；狀態更新頻率要避免造成 UI 負擔或與狀態機不同步。
- **前提**：狀態機與健康資訊（uptime／版本／表數量）已穩定，widget 只做唯讀呈現與點擊開啟面板。

### 4.8 SQL 檔案編碼選擇（Big5／UTF-8）

- **價值**：L1J 私服的舊 SQL 檔案可能為 Big5 編碼；匯入時能指定編碼，可避免中文資料變亂碼後才發現要整庫重匯。
- **風險**：編碼選錯的結果是資料內容損壞且不易察覺；自動偵測編碼不可靠，UI 必須讓使用者明確知道目前用哪種編碼匯入。
- **前提**：Load SQL 流程能傳遞編碼參數到底層執行；建議預設 UTF-8、匯入前可改選，並在 log 記錄實際使用的編碼。

### 4.9 查詢取消／timeout

- **價值**：Query Console 執行到慢查詢或誤下全表掃描時可即時取消，並以 timeout 避免查詢無限期卡住面板。Lattice 的 Query Console 已提供歷史、timeout 與取消。
- **風險**：取消必須真正送達 MariaDB 並釋放連線，只停 UI 等待會留下仍在執行的查詢；timeout 預設值太短會誤殺合法的慢查詢（如大表統計）。
- **前提**：Query Console 的連線管理能支援取消訊號；timeout 應可設定，且取消／逾時後面板狀態要能正確恢復。

## 5. 多實例評估（A/B 公司、A/B 產品模擬）

需求情境：同時模擬多套環境（例如 A 公司與 B 公司、A 產品與 B 產品各一顆 DB），甚至跨 DB 串聯查詢，並能限制每個實例的資源用量。本節原為評估，第三批已依此設計實作（見 3.3）；5.7 列剩餘限制。

### 5.1 先分清三個層次

| 層次 | 是什麼 | 隔離程度 | 資源成本 |
| --- | --- | --- | --- |
| Instance（實例） | 一個 mysqld/mariadbd 程序，自己的 port、dataDir、設定與版本 | 最高：程序、檔案、參數全分開 | 最高：每顆都吃一份記憶體與程序 |
| Schema / Database | 同一實例內的邏輯資料庫（`CREATE DATABASE`） | 中：共用程序與參數，資料表分開 | 低：幾乎零額外程序成本 |
| Table | schema 內的資料表 | 低 | 最低 |

關鍵判斷：**多數「A/B 模擬」其實只需要同實例多 schema**。例如 `company_a`、`company_b` 兩個 database 放在同一顆嵌入式 MariaDB 裡，應用程式改連線字串的 db 名即可切換。只有在需要「不同版本、不同參數（charset/buffer pool）、程序級隔離、模擬真實跨機部署」時，才真的需要多 instance。

### 5.2 跨 DB 串聯查詢的取捨

- **同實例多 schema**：可直接跨 schema JOIN（`SELECT ... FROM company_a.accounts a JOIN company_b.accounts b ...`），原生支援、零設定。這是串聯模擬最便宜的路。
- **不同 instance**：不能原生 JOIN。可選方案各自有代價：
  - **FEDERATED / CONNECT storage engine**：在 A 實例建外部表指向 B 實例，查詢時即時拉取。需啟用 engine、建 server 定義，效能與型別相容性有限，適合少量對照查詢，不適合當主路徑。
  - **應用層串聯**：程式分別連兩顆 DB、在記憶體 join。最可控、無 DB 端設定，但插件只能提供連線資訊，串聯邏輯在使用者程式裡。
  - **dump/restore 同步**：定期把 B 的資料 dump 進 A 的另一個 schema，之後同實例 JOIN。資料是快照非即時，但簡單可靠；現有 Backup/Restore/Load SQL 已能手動做到。
  - **Replication**：主從複寫讓資料即時同步到另一實例再 JOIN。設定最重（server-id、binlog、帳號），嵌入式開發場景通常不值得，除非就是要模擬 replication 本身。

建議：串聯模擬優先用同實例多 schema；真要跨實例，先用 dump/restore 快照，FEDERATED/CONNECT 與 replication 列為進階選項不預設提供。

### 5.3 目前架構限制

- `MariaDB4jProjectService` 只持有單一 `db` 與單一狀態機；settings 只有一組 port/dbName/dataDir/charset。
- mariadbd 輸出走全域 log listener（`MariaDBOutputStreamLogDispatcher.lineListener`），多實例同時跑 log 會混在一起、最後啟動者贏。
- Tool Window 是單實例版面（單一狀態/連線資訊/操作區），Query Console、Tables、Verify 都綁單一 dbName。
- Binary 共用同一份下載（`~/.mariadb4j/bin/11.4.5/...`）沒問題，多實例不需要多份 binary，只需要不同 dataDir 與 port。

### 5.4 建議架構（若確定要做多實例）

- **InstanceProfile 清單**：每筆含 `name / port / dbName / dataDir / charset / memoryLimit / autoStart`，存 project settings；預設一筆（現行行為）確保相容。
- **InstanceManager**：管理多個實例的狀態機（每實例一份 DbState、health、log buffer），start/stop/restart 以 profile 為單位；port 占用檢查與自動換 port 沿用第二批邏輯逐實例執行。
- **UI**：左側實例清單（狀態燈＋名稱＋port），右側沿用現有詳情（連線資訊、Query/Tables/Verify/Log 分頁綁選取實例）；操作按鈕作用於選取實例。
- **Log 分流**：core dispatcher 改 per-DB listener（每個 DB 物件帶自己的 output listener，不再全域單例），log 行加實例名前綴。這是唯一需要動 core 的地方。
- **同時啟動上限**：設定可勾選/輸入最多同時跑幾顆（預設例如 3），超過時 Start 擋下並提示先停其他實例，避免開發機被吃光。

### 5.5 性能限制設計

每個 profile 可設資源上限，啟動時透過 `DBConfigurationBuilder.addArg` 傳給 mariadbd：

- `innodb_buffer_pool_size`：最主要的記憶體大戶，Light preset 可設 64M、Normal 256M（或自訂 MB 數）。
- `max_connections`：限制連線數（Light 20 / Normal 100）。
- `performance_schema=OFF`：關掉可省一份常駐記憶體，開發模擬通常不需要。
- 其他可選：`table_open_cache`、`tmp_table_size`、`max_allowed_packet`（現行 core 預設 64M）。
- **Preset**：UI 提供 Light / Normal / Custom 三選一，Custom 才展開數字欄位；勾選或輸入 limit 都收斂到同一組參數。
- **Idle auto-stop**：實例閒置 N 分鐘（無查詢/連線）自動停止釋放資源，可 per-profile 開關；需注意私服長連線會被誤判，預設關閉。
- 注意：這些參數多數需重啟實例才生效，UI 要明說「下次啟動套用」。

### 5.6 分階段實作建議（歷史紀錄）

1. **階段一（先做，低成本）同實例多 schema 支援**：settings 加 schema 清單或「切換目前 database」下拉；Load SQL/Verify/Tables/Query Console 可選目標 schema；一鍵建立新 schema（`CREATE DATABASE`）。這已覆蓋多數 A/B 模擬與跨 schema JOIN，完全不用改狀態機。
2. **階段二 多實例 profiles**：InstanceProfile＋InstanceManager＋UI 清單＋log per-DB 分流＋同時啟動上限。此階段改動面大（service/UI/settings 全動），需獨立一批並保留單實例預設行為。
3. **階段三 性能限制與進階串聯**：memory preset/addArg 參數、idle auto-stop；跨實例串聯先提供 dump/restore 快照捷徑（把 B 實例某 schema 同步進 A 實例），FEDERATED/CONNECT 與 replication 僅在有明確需求時再評估。

### 5.7 第三批實作後剩餘限制

- **同實例多 schema 專屬 UI 未做**：目前每個 profile 對應一個 databaseName；同實例其他 schema 仍可用 Query Console 以 `schema.table` 直接查詢/JOIN，但 Load SQL/Verify/Tables 只作用於 profile 的 databaseName。階段一的 schema 下拉切換仍是候選。
- **FEDERATED 只產生範本**：不自動建表、不自動抓來源表欄位定義（需使用者對照 SHOW CREATE TABLE 補 TODO），也不保證目標 MariaDB 已啟用 FEDERATED 引擎；跨實例即時 JOIN 的效能/型別相容性未驗證。
- **Idle auto-stop 只看插件操作**：Query/Load/Verify/Tables/Backup 等更新 lastActivityAt；私服程式的外部長連線不計，開啟 idle auto-stop 的實例可能在私服連著時被停，預設關閉且 UI/文件均有說明。
- **資源參數需重啟生效**：preset/memory/connections/port/dataDir/charset 編輯後對運行中實例不即時套用，Edit 對話框與 log 均明說下次啟動套用；改名會改變預設 data 目錄 slug（除非設 customDataDir），對話框有警告。
- **未在真 IDEA / 真 MariaDB 驗證**：多實例同時啟動、log 分流、FEDERATED 範本、idle auto-stop、settings XML 序列化往返均只有編譯層級驗證（IDEA 2024.1 jars + Kotlin compiler），需使用者實機試裝回報。
- **Replication 未做**：跨實例即時同步仍建議 dump/restore 快照或應用層串聯。
