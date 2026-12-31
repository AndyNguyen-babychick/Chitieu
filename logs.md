# Nhật ký Kỹ thuật & Sơ đồ Kiến trúc: Chi Tiêu Tự Động (`com.andy.moneytracker`)

**Cập nhật:** 31/12/2026  
**Phiên bản hiện tại:** `versionCode = 12` | `versionName = "2.1"`  
**Commit gần nhất:** `277bfe6` (`sua loi dong bo gg`)  
**Cơ chế đồng bộ:** Google Sign-In / OAuth 2.0 (`drive.appdata`) + Google Drive REST API v3 (`appDataFolder`, qua `HttpURLConnection`) + `WorkManager` (`2.9.0`)

---

## 1. Tổng kết toàn bộ file đã sửa / thêm / xóa

### 1.1. Các file thay đổi trong đợt chuyển đổi NAS SMB (`v2.0`) → Google Drive (`v2.1`)

| File | Hành động | Tóm tắt thay đổi |
| :--- | :--- | :--- |
| `app/build.gradle.kts` | Sửa | Nâng `versionCode = 12`, `versionName = "2.1"`. Gỡ `com.hierynomus:smbj:0.13.0` và các `excludes` BouncyCastle/Netty (giữ nguyên `excludes` Apache POI + `META-INF/*.kotlin_module`). Thêm `play-services-auth:21.2.0` và `work-runtime-ktx:2.9.0`. Giữ nguyên Compose BOM `2024.02.00` và `signingConfigs`. |
| `app/src/main/java/com/andy/moneytracker/NasSmbSyncManager.kt` | Xóa | Gỡ bỏ hoàn toàn đồng bộ NAS SMB. |
| `app/src/main/java/com/andy/moneytracker/service/BankNotificationService.kt` | Sửa | Chặn ghi giao dịch khi `sync_role == "in"`. Sau `transactionDao().insert(...)` gọi `DriveSyncManager.markDirtyAndScheduleSync(applicationContext)`. |
| `app/src/main/java/com/andy/moneytracker/DriveSyncManager.kt` | Thêm mới & Nâng cấp | Quản lý Google Sign-In, OAuth token (`GoogleAuthUtil.getToken` + retry `401`), Drive REST API v3 (`HttpURLConnection`), `syncMutex`, `local_rev`/`synced_rev`, `deviceId`, `schemaVersion = 2`, `saved_remote_mod_ms`, `viewer_last_sync_at`, `viewer_account_email`, sao lưu bản Drive cũ khi `forceOverwrite = true`, tự tắt `auto_sync_enabled` sau khi xóa file Drive, `orderBy=modifiedTime%20desc`, retry HTTP `403` rate-limit. |
| `app/src/main/java/com/andy/moneytracker/DriveSyncWorker.kt` | Thêm mới & Nâng cấp | `CoroutineWorker` lấy `capturedRev` trước khi đọc `db.transactionDao().getAll().first()`, không tự ghi đè khi xung đột, trả `Result.retry()` cho lỗi mạng/tạm thời và `Result.failure()` kèm notification (`drive_sync_status`, kiểm tra `POST_NOTIFICATIONS` trên Android 13+) khi mất quyền hoặc xung đột. |
| `app/src/main/java/com/andy/moneytracker/MainActivity.kt` | Sửa | Gỡ toàn bộ tham chiếu `NasSmbSyncManager` và nút Đồng bộ trên top bar. Tách UI 3 trạng thái (`ROLE_OUT`, `ROLE_IN`, `ROLE_UNSET` màn hình chọn vai trò). Tích hợp `PullToRefreshContainer` (M3 `1.2.0`), nút **Đồng bộ ngay** trong `HiddenConfigDialog` (`"out"`), hộp thoại xác nhận ghi đè (mặc định **Hủy**), khóa nút Lưu khi chưa chọn vai trò, xóa danh sách khi `res.cacheCleared == true`, tự gọi `scheduleSyncIfNeeded()` khi mở app ở `"out"`. |

### 1.2. Các file giữ nguyên ổn định (không sửa trong đợt `v2.1`)

| File | Vai trò |
| :--- | :--- |
| `app/src/main/AndroidManifest.xml` | Đã có sẵn `INTERNET`, `ACCESS_NETWORK_STATE`, `POST_NOTIFICATIONS`, `QUERY_ALL_PACKAGES`, `android:allowBackup="false"`. |
| `app/src/main/java/com/andy/moneytracker/data/AppDatabase.kt` | Room DB schema v2, dùng `.addMigrations(MIGRATION_1_2)` (không dùng `fallbackToDestructiveMigration`). |
| `app/src/main/java/com/andy/moneytracker/data/Transaction.kt` | Entity `transactions` (`id`, `type`, `amount`, `accountLast4`, `bankPackage`, `rawContent`, `source`, `imageHash`, `imagePath`, `timestamp`). |
| `app/src/main/java/com/andy/moneytracker/data/TransactionDao.kt` | DAO (`insert`, `update`, `delete`, `getByType`, `getAll`, `isImageHashExists`). |
| `app/src/main/java/com/andy/moneytracker/util/ParserUtil.kt` | Bóc tách số tiền, `IN`/`OUT`, đối tác (`CounterpartyInfo`), quản lý PIN 4 số, `initialBalance`, `ClosingPeriod` (`txIds: List<Long>`). |
| `app/src/main/java/com/andy/moneytracker/util/ExcelExporter.kt` | Xuất `.xlsx` đa sheet trên `Dispatchers.IO`. |

---

## 2. Cấu trúc thư mục `app/src/main`

```text
app/src/main/
├── AndroidManifest.xml
├── java/com/andy/moneytracker/
│   ├── DriveSyncManager.kt          # Lõi đồng bộ Google Drive REST API v3 + Mutex + Rev + Role
│   ├── DriveSyncWorker.kt           # Worker chạy nền đẩy snapshot + notification lỗi quyền/xung đột
│   ├── MainActivity.kt              # UI Compose (3 trạng thái role, HiddenConfigDialog, ConflictDialog, PullToRefresh)
│   ├── data/
│   │   ├── AppDatabase.kt           # Room DB v2 (MIGRATION_1_2)
│   │   ├── Transaction.kt           # Entity giao dịch
│   │   └── TransactionDao.kt        # DAO truy vấn Flow/suspend
│   ├── service/
│   │   └── BankNotificationService.kt  # Lắng nghe thông báo bank + hook markDirtyAndScheduleSync
│   └── util/
│       ├── ExcelExporter.kt         # Xuất báo cáo Excel đa sheet
│       └── ParserUtil.kt            # Regex bóc tách giao dịch, đối tác, PIN, ClosingPeriod
└── res/
    ├── drawable/ic_launcher_custom.xml
    ├── values/strings.xml
    └── xml/file_paths.xml
```

---

## 3. Sơ đồ kiến trúc tổng thể

```mermaid
flowchart LR
    subgraph OUT["Pixel 9 Pro (sync_role = out)"]
        BNS["BankNotificationService"]
        OCR["ACTION_SEND / Camera OCR"]
        UI_OUT["MainActivity (Nhận / Chuyển / Tổng kết)"]
        DB["Room DB v2 (transactions)"]
        PREFS_OUT["SharedPreferences (bank_prefs)"]
        WORKER["DriveSyncWorker (WorkManager)"]
    end

    subgraph CLOUD["Google Cloud"]
        DRIVE["Google Drive appDataFolder (chitieu_snapshot.json v2)"]
        OAUTH["Google OAuth 2.0 (drive.appdata)"]
    end

    subgraph IN["Redmi K90 Pro Max (sync_role = in)"]
        UI_IN["ViewerFollowTab (Read-only + PullToRefresh)"]
        CACHE["Cache JSON cục bộ (viewer_snapshot_cache)"]
    end

    BNS -->|"insert()"| DB
    OCR -->|"insert()"| DB
    UI_OUT -->|"update/delete/balance/close"| DB
    BNS -->|"local_rev++"| PREFS_OUT
    OCR -->|"local_rev++"| PREFS_OUT
    UI_OUT -->|"local_rev++"| PREFS_OUT

    PREFS_OUT -->|"debounce 4s + CONNECTED"| WORKER
    WORKER -->|"syncMutex + PATCH/POST"| DRIVE
    UI_OUT -->|"Đồng bộ ngay / PullToRefresh"| DRIVE
    UI_OUT -.->|"GoogleAuthUtil.getToken"| OAUTH
    WORKER -.->|"GoogleAuthUtil.getToken"| OAUTH

    DRIVE -->|"GET alt=media (so saved_remote_mod_ms)"| UI_IN
    UI_IN --> CACHE
    UI_IN -.->|"GoogleAuthUtil.getToken"| OAUTH
```

---

## 4. Sơ đồ luồng chống ghi đè & đồng bộ an toàn

```mermaid
sequenceDiagram
    participant OUT as "Máy out (App / Worker)"
    participant M as "DriveSyncManager (syncMutex)"
    participant D as "Google Drive API v3"
    participant IN as "Máy in (ViewerFollowTab)"

    OUT->>M: capturedRev = getLocalRev() → đọc Room DB
    M->>D: GET metadata (id, modifiedTime)
    alt File tồn tại & lệch modifiedTime (hoặc chưa từng đẩy)
        M->>D: GET alt=media (đọc remote snapshot)
        alt Khác deviceId & forceOverwrite = false
            M-->>OUT: Lưu pending_conflict_* (Worker báo notification, App hiện hộp thoại mặc định Hủy)
        else Cùng deviceId hoặc forceOverwrite = true
            M->>M: Nếu forceOverwrite → sao lưu vào filesDir/drive_backups/
            M->>D: PATCH uploadType=media&fields=id,modifiedTime
            M-->>OUT: Lưu last_pushed_remote_mod_ms + setSyncedRev(capturedRev)
        end
    else Chưa có file
        M->>D: POST multipart&fields=id,modifiedTime
        M-->>OUT: Lưu fileId + last_pushed_remote_mod_ms + setSyncedRev(capturedRev)
    end

    IN->>M: downloadSnapshotIfNewer(force)
    M->>D: GET metadata (id, modifiedTime)
    alt Không còn file & đúng viewer_account_email
        M-->>IN: Xóa cache cục bộ + refresh UI (cacheCleared = true)
    else remoteModMs == saved_remote_mod_ms & !force
        M-->>IN: Giữ cache hiện tại (không tải lại)
    else Có bản mới hoặc force = true
        M->>D: GET alt=media
        M-->>IN: Lưu cache + saved_remote_mod_ms + viewer_last_sync_at
    end
```

---

## 5. Bảng khóa `SharedPreferences` (`bank_prefs`)

| Khóa | Kiểu | Mô tả |
| :--- | :--- | :--- |
| `sync_role` | `String` | `"out"`, `"in"`, hoặc `""` (chưa chọn; tự migrate từ `nas_role` cũ). |
| `auto_sync_enabled` | `Boolean` | Bật/tắt tự động đồng bộ (tự tắt sau khi xóa file Drive ở `"out"`). |
| `local_rev` / `synced_rev` | `Long` | Bộ đếm phiên bản cục bộ / đã đẩy thành công (`isDirty = local_rev > synced_rev`). |
| `sync_device_id` | `String` | UUID cố định của thiết bị, ghi vào `deviceId` của snapshot để chống xung đột nhầm. |
| `drive_filename` | `String` | Tên file snapshot (mặc định `chitieu_snapshot.json`). |
| `drive_file_id` | `String` | ID file trên Google Drive `appDataFolder`. |
| `last_pushed_remote_mod_ms` | `Long` | `modifiedTime` từ Google của lần đẩy cuối trên máy `"out"`. |
| `last_sync_at` | `Long` | Thời điểm đẩy thành công gần nhất trên máy `"out"`. |
| `viewer_snapshot_cache` | `String` | JSON snapshot cache trên máy `"in"`. |
| `saved_remote_mod_ms` | `Long` | `modifiedTime` từ Google của bản cache hiện tại trên máy `"in"`. |
| `viewer_last_sync_at` | `Long` | Thời điểm tải thành công gần nhất trên máy `"in"`. |
| `viewer_account_email` | `String` | Email Google đã tải cache (chỉ xóa cache khi đúng tài khoản xác nhận mất file). |
| `pending_conflict_*` | Hỗn hợp | Thông tin xung đột từ Worker (`reason`, `remote_count`, `local_count`, `remote_updated_at`, `remote_device`). |

---

## 6. Lịch sử commit gần nhất

* `277bfe6` — `sua loi dong bo gg` (bản nâng cấp A–D, R, I, E, F, G)
* `56c5389` — `fix: cast Int to Long at DriveSyncManager line 367`
* `13e1e97` — `test again`
* `e3e0d84` — `fix: parse ClosingPeriod txIds as Long in DriveSyncManager`
* `f105ebd` — `bổ sung ngoặc`

---

## 7. Việc còn lại / Kịch bản test thực tế

- [ ] Đảm bảo OAuth 2.0 Client ID (Android) trên Google Cloud Console khớp đúng SHA-1 của `app/release.jks` và package `com.andy.moneytracker` (hết lỗi `ApiException: 10`).
- [ ] Cân nhắc chuyển OAuth consent screen từ **Testing** sang **In production** để tránh hết hạn quyền sau 7 ngày.
- [ ] Test đẩy từ Pixel 9 Pro (`"out"`) và kéo về Redmi K90 Pro Max (`"in"`), đối chiếu số dư và kỳ chốt sổ.
- [ ] Test thêm giao dịch trong lúc đang đẩy trên mạng chậm (`local_rev`/`synced_rev` + `syncMutex`).
- [ ] Test cài lại máy `"out"`: xác nhận bản trên Drive không bị tự ghi đè.
- [ ] Test xóa file trên Drive rồi đồng bộ ở máy `"in"`: xác nhận cache bị xóa; tắt mạng rồi đồng bộ: xác nhận cache còn nguyên.
