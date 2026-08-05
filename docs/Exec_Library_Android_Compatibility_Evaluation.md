# ch.vorburger.exec 程式庫於 Android 環境之相容性評估

本文件針對 `ch.vorburger.exec:exec` 程式庫（MariaDB4j 的核心依賴）在 Android 平台上的運行可行性進行深入分析。

## 1. 程式庫定位
`ch.vorburger.exec` 是一個 Java 工具庫，旨在簡化 JVM 內部啟動與管理外部進程（External Processes）的複雜度。它提供超時控制、控制台日誌監控（Wait for String）以及自動關閉掛鉤（Shutdown Hook）等功能。

## 2. Android 平台核心限制分析

### A. 執行權限限制 (W^X 限制)
*   **現狀**: 自 **Android 10 (API Level 29)** 起，系統強制執行 **W^X (Write XOR Execute)** 政策。
*   **影響範圍**:
    *   **內部存儲 (`/data/data/...`)**: 包括 `getFilesDir()` 與 `getCacheDir()` (tmp/cache 目錄)。雖然這些目錄位於應用私有空間，但 SELinux 政策明確禁止對其中的文件調用 `execve()`。
    *   **外部存儲 (`/sdcard/Android/data/...`)**: 該分區在掛載時帶有 **`noexec`** 標誌，底層文件系統直接禁止任何執行操作。
*   **結論**: 無論是內部私有目錄、快取目錄還是外部資料夾，只要是「應用程式可寫入」的空間，系統一律禁止執行二進制文件。這是為了防止應用在運行時下載並啟動惡意程式碼。

### B. C 運行庫與架構不相容 (Bionic vs. glibc)
*   **現狀**: 
    *   Android 使用的是 **Bionic libc**，而非一般 Linux 發行版的 **glibc**。
    *   Android 裝置主要是 **ARM/ARM64** 架構，而 MariaDB4j 內置的二進制文件多為 **x86/x64**。
*   **影響**: 即使解決了執行權限，缺乏針對 Android NDK 編譯的二進制文件，外部進程仍無法啟動。

### C. 進程生命週期與資源管理
*   **現狀**: Android 的 Low Memory Killer (LMK) 會隨時回收背景資源。
*   **影響**: `ch.vorburger.exec` 啟動的外部進程不受 Android `Service` 或 `Activity` 生命週期管理。當應用進入後台時，數據庫進程極易被系統殺死，導致數據損壞或連接中斷。

## 3. 規避限制的技術可行性探討 (Native Library 方案)

若一定要在 Android 上執行外部二進制文件，必須繞過上述 W^X 限制，唯一的技術路徑如下：

### A. 偽裝為 Native Library
1.  **打包方式**: 將二進制執行檔（如 `mysqld`）重新命名為符合 JNI 規範的名稱，例如 `libmysqld.so`。
2.  **存放位置**: 放入 Android 專案的 `src/main/jniLibs/[ABI]/` 目錄中（如 `arm64-v8a`）。
3.  **系統處理**: 在應用安裝時，Android 系統會將其解壓至 **`nativeLibraryDir`**（如 `/data/app/.../lib/arm64/`）。此目錄是**唯讀**的，因此系統允許其具備執行權限。

### B. 實施難點
*   **不可寫入性**: `nativeLibraryDir` 是唯讀的。MariaDB 運行時需要寫入數據（Data Directory）和臨時文件（Socket, PID）。這些寫入路徑**必須**重定向到 `context.getFilesDir()`，而執行檔本身則留在 `nativeLibraryDir`。
*   **修改 MariaDB4j/Exec 核心**: 必須完全拋棄目前的「解壓到臨時目錄」邏輯，改為偵測 Android 系統安裝目錄並手動拼接執行路徑。

## 4. 評估結果

| 維度 | 評估結果 | 說明 |
| :--- | :--- | :--- |
| **技術可行性** | **極低** | 受限於 Android 10+ 的安全沙箱機制。 |
| **移植成本** | **極高** | 需要為 Android 全新編譯 MariaDB 二進制文件並修改啟動邏輯。 |
| **建議等級** | **不建議使用** | 違背 Android 平台設計原則。 |

## 4. 替代方案建議

如果您在 Android 環境下有數據庫需求，建議採用以下原生或相容方案：

1.  **SQLite / Room Persistence Library**:
    *   Android 官方標準方案，原生支持，效能最優。
2.  **H2 Database (Android 模式)**:
    *   如果您需要 Java 生態的數據庫，H2 支持在 Android 上以 Embedded 模式運行（不啟動外部進程）。
3.  **遠端連線**:
    *   將 MariaDB 部署在伺服器端，Android App 透過 JDBC 或 REST API 進行通訊。

## 5. 結論
`ch.vorburger.exec:exec` 雖然在桌面版 IntelliJ Plugin 中運作良好，但其設計理念（管理外部 OS 進程）與 Android 的安全架構衝突。**本專案若計畫移植至 Android 平台，必須完全替換掉此組件及其相關的外部二進制執行邏輯。**
