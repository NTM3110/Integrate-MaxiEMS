# Kiểm thử PostgreSQL BMS bằng cluster tạm

Chạy từ thư mục `Integrate-MaxiEMS`, bằng user thường có Java 21, Python 3 và bộ CLI PostgreSQL 16. Gradle dùng dependency đã có trong cache vì runner luôn truyền `--offline`.

```bash
python3 tools/testing/run-bms-postgres-tests.py '*TypedDatabaseBackupRestorePostgresTest'
```

Không truyền pattern sẽ chạy chính fixture backup/restore đó. Có thể truyền nhiều pattern để kiểm tra cùng lượt:

```bash
python3 tools/testing/run-bms-postgres-tests.py \
  '*MeasurementSampleStorePostgresTest' \
  '*Section14StorePostgresTest' \
  '*CalibrationLists*Test' \
  '*CalibrationReport*Test' \
  '*TypedCalibrationSchemaPostgresTest' \
  '*LegacyDischargeArchivePostgresTest' \
  '*TypedDatabaseBackupRestorePostgresTest'
```

## Runner làm gì?

- Tìm workspace từ vị trí file script; không phụ thuộc đường dẫn máy lập trình.
- Dùng `pg_config` tìm PostgreSQL 16; tạo cluster riêng trong thư mục tạm với user `bms_test_admin`, database `bms_test_normalization_<random>` và cổng loopback ngẫu nhiên.
- Chỉ cluster test mới dùng trust authentication. Runner không sửa PostgreSQL hệ thống, không đọc cấu hình/credential ứng dụng và không dùng database đang vận hành.
- Xóa thiết lập libpq được kế thừa và đặt `PGPASSFILE` trỏ file tạm rỗng. CLI không hỏi mật khẩu hoặc dùng `~/.pgpass`/service definition của máy.
- Đặt cả `BMS_TEST_POSTGRES_*` và `BMS_SESSION_TEST_POSTGRES_*` sang cluster vừa tạo. Không cần tự export các biến đó.
- Chạy service bundle bằng JUnit 4 với một test worker và một Gradle worker. Các fixture dùng chung schema `bms`, nên không được chạy song song trong cùng database.
- Bật XML JUnit và in `BMS_TEST_SUMMARY` cho số test chạy, đạt, lỗi, bỏ qua. Lượt không chạy hoặc bị skipped không phải bằng chứng fixture đã qua.
- Khi hoàn tất, lỗi hoặc nhận Ctrl-C/SIGTERM: dừng process kiểm thử, dừng cluster và xóa toàn bộ database/file tạm. Dump của fixture nằm trong thư mục cluster test để vẫn được dọn nếu JVM bị ngắt.

Chỉ chạy một lệnh Gradle trên workspace tại một thời điểm. Không tự sửa runner để trỏ fixture vào DB thật: nhiều fixture cố ý `DROP SCHEMA bms CASCADE` và chỉ chấp nhận tên database thực bắt đầu bằng `bms_test_`.

## Bằng chứng backup/restore

`TypedDatabaseBackupRestorePostgresTest` bootstrap bằng `BmsSchema` và `FeatureSchemaMigration` thật. Fixture tạo một observation có ba cell, số đo NULL/quality/context, NUMERIC nhiều chữ số, binding Calibration Event/process-attempt và hai reason mốc xả 10/20 Ah cùng trỏ sample đó.

Sau đó fixture gọi **`pg_dump --format=custom` thật** và **`pg_restore` thật** sang một database `bms_test_restore_<random>` khác trong cùng cluster. Nó kiểm model đọc lại, các FK/reason/NULL/timestamp/precision; đồng thời thử ghi sai FK, sửa cell bất biến và xóa reason cuối để xác nhận ràng buộc được khôi phục. Nguồn ban đầu không bị restore đè. Cả database restore và dump đều được dọn.

Thiếu CLI hay thiếu URL disposable sẽ được báo là không đủ điều kiện chạy, không được tính thành một restore thành công. Không cần và không được dùng dump của DB vận hành để chạy fixture.
