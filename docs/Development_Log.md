# MariaDB4j IntelliJ 插件開發日誌

## 2025-06-22
### 已完成事項
1.  **專案結構建立**：
    *   建立 Gradle 子專案 `mariadb4j-intellij-plugin`。
    *   整合 `mariaDB4j-core` 並提供 `build.gradle.kts`。
2.  **版本配置優化**：
    *   設定 `since-build` 為 `222` (IDEA 2022.2)，確保內建 JDK 17 相容性。
    *   開發版本目前設為 `2024.1` (穩定同步版本)。
3.  **插件核心代碼實作**：
    *   `PlatformDetector`: 偵測 OS 與架構（x64/arm64）。
    *   **`BinaryDownloader`**: 
        *   接入實際下載邏輯：使用 IntelliJ `HttpRequests` 下載官方二進制壓縮包。
        *   接入解壓邏輯：支援 `.zip` (Windows) 與 `.tar.gz` (Linux/Mac) 自動解壓。
    *   `MariaDB4jProjectService`: 
        *   實作 `loadSql()` (SQL 載入)。
        *   實作 `resetAndMock()` (資料庫重置)。
        *   實作通知系統 (Notification System)。
        *   實作 `Disposable` 介面，支援隨專案關閉而自動停止資料庫。
        *   整合 `DependencyChecker` 檢查 OS 層級依賴。
    *   `MariaDB4jSettings`: 
        *   實作專案級持久化設定，包含 Port、Auto Start/Stop、DB Name。
    *   `MariaDB4jStartupActivity`: 
        *   實作 `ProjectActivity` 支援隨專案開啟而自動啟動資料庫。
    *   `MariaDB4jConfigurable`: 
        *   提供 IDE 設定頁面 (Settings > MariaDB4j)。
    *   `MariaDB4jToolWindowFactory`: 
        *   UI 介面擴充：增加 "Reset & Mock", "Copy JDBC URL", "Auto Connect" 等按鈕。
        *   使用 GridLayout 優化按鈕佈局。
3.  **問題調查**：
    *   確認原始碼位於 `mariaDB4j-core` 而非使用者誤以為的 `mariaDB4j` 目錄（後者僅含測試）。

### 待處理事項
*   **二進制下載網址接入**：需要填入實際的 MariaDB binary 下載 URL。
*   **SQL 載入功能**：實作 `Load SQL` 按鈕與文件選擇器。
*   **Database Explorer 整合**：自動建立 Data Source。
*   **環境依賴檢查**：增加對 `openssl` 與 `ncurses` 的檢查。

### 備註
*   套件名稱使用 `ch.vorburger.mariadb4j.intellij`，延伸自原始專案。
