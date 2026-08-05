# MariaDB4j IntelliJ 插件實作計畫書 (完整整合版)

## 1. 核心動機與可行性分析
針對 `Lineage` 專案在開發環境中面臨的「MySQL 安裝繁瑣」與「SQLite 語法不相容 (如 `NOW()`, `TINYINT`)」的雙重困境，將 MariaDB4j 轉化為 IDE 插件具備**極高可行性 (High Feasibility)**。

### MariaDB4j 的核心優勢：
*   **零安裝 (Zero Install)**：開發者無需預裝任何資料庫軟體。
*   **平台感應 (Platform Awareness)**：自動識別 OS 並執行對應二進制文件。
*   **純 Java 控制**：透過 Java 代碼管理資料庫生命週期（啟動、關閉、初始化數據）。
*   **100% MySQL 兼容**：享受與正式伺服器完全一致的語法支持，解決 SQLite 的相容性痛點。

---

## 2. 平台自適應與下載機制 (Gradle-like Wrapper)

為實現如 Gradle Wrapper 般「開箱即用」的體驗，插件將採取運行時動態下載機制：

### 2.1 偵測平台與架構 (OS/Arch Detection)
```java
public class PlatformDetector {
    public static String getPlatformKey() {
        String os = System.getProperty("os.name").toLowerCase();
        String arch = System.getProperty("os.arch").toLowerCase();
        
        String osKey = os.contains("win") ? "win" : (os.contains("mac") ? "mac" : "linux");
        // 考慮到 M1/M2 晶片 (aarch64) 與 Intel (x64)
        String archKey = (arch.contains("64")) ? "x64" : "x86";
        if (arch.contains("aarch64") || arch.contains("arm64")) archKey = "arm64";
        
        return osKey + "-" + archKey;
    }
}
```

### 2.2 下載器實作路徑
1.  **快取結構**：模仿 Gradle，在用戶目錄建立 `~/.mariadb4j/bin/{version}/{platform}/`。
2.  **按需下載**：首次啟動時，根據 `PlatformKey` 從遠端倉庫下載對應的二進制壓縮包。
3.  **權限修復**：在 Linux/macOS 上，解壓後必須執行 `chmod -R +x` 以給予二進制文件執行權限。

---

## 3. 解決 OS 級別基礎庫依賴 (openssl, ncurses)
這是跨平台運行的主要技術難點，插件提供兩套處理策略：

*   **方案 A (推薦：友善提示)**：
    在啟動 `mysqld` 前，執行指令檢查環境（如 `ldconfig -p | grep libncurses`）。若缺失，透過 IDE Notification 彈出通知，給出對應系統的安裝指令（例如：`brew install openssl` 或 `sudo apt install libncurses5`）。
*   **方案 B (進階：內置 Shared Libraries)**：
    將常用的 `.so` 或 `.dylib` 文件也一併打包下載，並在啟動時透過 `LD_LIBRARY_PATH` (Linux) 或 `DYLD_LIBRARY_PATH` (macOS) 指向這些庫的目錄。

---

## 4. 插件功能模組設計

### 4.1 Tool Window (手動控制面板)
*   **狀態監控**：實時顯示資料庫運行狀態（啟動中/運行中/已停止）。
*   **手動按鈕**：
    *   `Start / Stop`：手動管理生命週期。
    *   `Load SQL`：彈出文件選擇器，載入 `*.sql` 腳本進行數據初始化。
    *   `Reset & Mock`：執行 `DROP DATABASE` 並重載腳本，確保每次 API 驗證都在乾淨的初始狀態下進行。
*   **日誌查看器**：直接在 IDE 視窗中嵌入控制台，查看 `mysqld` 的輸出日誌。

### 4.2 Project Service (自動化整合)
*   **自動連線**：檢測到專案中有 MySQL 驅動時，自動在 IDE 的「Database Explorer」中建立對應的 Data Source。
*   **生命週期綁定**：支援設定「隨專案開啟而自動啟動資料庫」，「關閉專案時自動關閉」。
*   **數據持久化**：配置數據目錄於專案內的 `.idea/mariadb4j/data`，實現不同專案間的數據隔離。

---

## 5. MariaDB4j API 調用範例 (Kotlin/Java)

```java
// 初始化配置
DBConfigurationBuilder config = DBConfigurationBuilder.newBuilder();
config.setPort(3306); 
config.setBaseDir(localBin.getAbsolutePath()); // 指向剛才下載的目錄
config.setDataDir(projectPath + "/.idea/mariadb-data"); // 數據存放在專案目錄

DB db = DB.newEmbeddedDB(config.build());

// 點擊 "Start" 時
db.start();

// 點擊 "Load SQL" 時
db.source("setup_tables.sql"); 
db.source("test_data.sql");

// 點擊 "Stop" 時
db.stop();
```

---

## 6. 建議開發步驟 (Milestones)
1.  **Phase 1 (驗證期)**：在 `GameServer` 專案中寫一個簡單的 `main` 方法，手動下載 binary 並用代碼啟動成功。
2.  **Phase 2 (組件化)**：撰寫 `PlatformDetector` 與 `Downloader` 模組，處理下載與解壓邏輯。
3.  **Phase 3 (UI 實作)**：建立 IntelliJ 插件專案，實作 `ToolWindow` 介面與按鈕事件。
4.  **Phase 4 (深層整合)**：實作 Database Explorer 的自動連線與生命週期監聽。

---
**文件編撰**: AI Assistant
**日期**: 2026-08-05
