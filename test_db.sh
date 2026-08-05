#!/bin/bash

# MariaDB4j 智慧測試腳本 (Updated 2028/08/05)
# 用於驗證 任何資料庫的狀態

VERSION="11.4.5"
PLATFORM=$(uname -s | tr '[:upper:]' '[:lower:]')
ARCH=$(uname -m)

if [[ "$PLATFORM" == "darwin" ]]; then
    PLATFORM="mac"
fi
if [[ "$ARCH" == "arm64" ]]; then
    PLATFORM="$PLATFORM-arm64"
else
    PLATFORM="$PLATFORM-x86_64"
fi

PORT=3306
DB_NAME="test"

# 1. 尋找下載的 mariadb 客戶端工具
CLIENT_PATH=$(find ~/.mariadb4j/bin/$VERSION/$PLATFORM -name "mariadb" -type f | head -n 1)

if [ -z "$CLIENT_PATH" ]; then
    echo "❌ 找不到 mariadb 客戶端工具，路徑搜尋: ~/.mariadb4j/bin/$VERSION/$PLATFORM"
    echo "💡 請先在 IDE 中點擊 'Start MariaDB' 觸發下載。"
    exit 1
fi

echo "✅ 找到客戶端: $CLIENT_PATH"
chmod +x "$CLIENT_PATH"

echo "------------------------------------------------"
echo "🔍 正在檢查資料庫狀態 (Port: $PORT, DB: $DB_NAME)"
echo "------------------------------------------------"

# 執行查詢：顯示所有資料表數量
TABLE_COUNT=$("$CLIENT_PATH" -h 127.0.0.1 -P $PORT -e "SELECT COUNT(*) FROM information_schema.tables WHERE table_schema = '$DB_NAME';" -sN)

if [ $? -ne 0 ]; then
    echo "❌ 無法連線至資料庫。請確認 MariaDB 是否已啟動。"
    exit 1
fi

echo "📊 總資料表數量: $TABLE_COUNT"

if [ "$TABLE_COUNT" -gt 0 ]; then
    echo "📝 資料表清單 (前 20 個):"
    "$CLIENT_PATH" -h 127.0.0.1 -P $PORT -e "SHOW TABLES FROM $DB_NAME;" | head -n 21

    echo ""
    echo "💎 [關鍵資料檢查]"
    # 定義常見的核心表
    KEY_TABLES=("accounts" "characters" "etcitem" "droplist" "armor")

    for table in "${KEY_TABLES[@]}"; do
        COUNT=$("$CLIENT_PATH" -h 127.0.0.1 -P $PORT -e "SELECT COUNT(*) FROM $DB_NAME.$table;" 2>/dev/null | tail -n 1)
        if [ ! -z "$COUNT" ]; then
            printf "  %-12s: %s 筆資料\n" "[$table]" "$COUNT"
        fi
    done
fi

echo ""
echo "🖥️  伺服器版本: $("$CLIENT_PATH" -h 127.0.0.1 -P $PORT -e "SELECT VERSION();" -sN)"
echo "------------------------------------------------"
echo "✅ 驗證完成！"
