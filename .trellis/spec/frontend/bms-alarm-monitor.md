# BMS Alarm Monitor UI Contract

## 1. Scope / Trigger

Áp dụng khi frontend hiển thị alarm đã persist bên cạnh live telemetry của
`bms.strings.getData`. UI không tự tính threshold, raise, clear hoặc trạng thái
alarm từ live telemetry.

## 2. Signatures

```ts
getBmsStringTelemetry(stringIndex): Promise<BmsStringTelemetry>
listOpenBmsMonitoringAlarms(stringKey): Promise<BmsAlarmOccurrence[]>
listBmsMonitoringAlarms({ stringKey?, includeCleared?, offset?, limit? }):
    Promise<BmsAlarmOccurrence[]>
```

Dashboard, String Detail và Alarm Monitor lấy live data qua
`bms.strings.getData`; cả ba lấy persisted alarm qua
`bms.monitoring.alarms.list`. `bms.monitoring.get` vẫn tồn tại cho compatibility
nhưng không phải nguồn FE hiện hành.
`bms.monitoring.alarms.acknowledge` vẫn backward-compatible nhưng deprecated và
không tham gia operational Alarm Monitor.

## 3. Contracts

- `alarms.list.limit` tối đa là `200`; UI không được gửi giá trị lớn hơn.
- `bms.strings.getData` giữ `stringData`, `cellsData`, `calculationStatus` và
  thêm `monitoring: object|null`. `monitoring` được lấy từ **cùng một**
  `latestFrame()` mà backend dùng cho string/cell projection; nó chỉ mang
  source/publication identity, mode, quality, thresholds và alarm
  evaluation/details/mask. Không lặp `measurements`, `cells` hoặc
  `calculationSnapshot` trong nhánh này.
- Dashboard và String Detail hiển thị `stringData.tcCurrentA` sau bù offset
  tại ô **Current**, giữ dấu của kết quả với âm là xả và dương là sạc.
  Khi field thiếu, không
  hợp lệ hoặc snapshot stale, hiển thị `—`. `stringData.stringCurrent`
  vẫn dùng cho các phép tính cần dòng theo quy ước nội bộ.
- Thẻ Dashboard thu gọn hiện bốn số đo chính trong **String Data**. Tám số
  đo tổng hợp cell xuất hiện trong **Additional string measurements** khi
  mở chi tiết string. Các ô cực trị hiện số thứ tự cell nếu có. Nút cảnh
  báo mở danh sách cảnh báo của string.
- Battery String Setup chỉ áp dụng `NEGATIVE` cho chiều xả và không cho
  đổi sang dấu dương. Mẫu calibration đã lưu vẫn giữ ngữ nghĩa của mẫu.
- `getBmsStringTelemetry()` parse `monitoring` bằng decoder chung, trả null
  khi backend chưa có frame hoặc readiness/config mismatch. Số đo string/cell
  vẫn lấy từ `stringData`/`cellsData`.
- `bms.monitoring.get` backend trả `contractVersion=3` và không có
  `frame.calculationSnapshot`; client compatibility `getBmsMonitoring()` vẫn
  kiểm tra version 1/2/3 nhưng trang Alarm không gọi nó.
- Trong lúc triển khai lệch phiên bản, FE chấp nhận `contractVersion=1` (có
  field lồng nhưng bỏ qua), `2` và `3`. Version thiếu hoặc khác ba giá trị này phải
  trả `BmsBackendError`, không hiển thị dữ liệu từ payload chưa biết contract.
- `alarmEvaluations` nhận `AVAILABLE`, `UNAVAILABLE` và `INVALID`. Màn Alarm
  báo thiếu tham chiếu khi backend trả `INVALID`. Occurrence còn mở giữ trạng
  thái đã biết gần nhất trong lúc việc đánh giá tạm dừng.
- Cả màn Alarm Monitor và Alarm History đọc bối cảnh tại lúc phát từ
  `activeCalibration` trên occurrence. `processAttemptNumber` có thể để trống
  với bản ghi cũ hoặc lần phát ngoài luồng Calibration.
- `frame:null` hoặc baseline unavailable không được xóa persisted alarm history.
  Không yêu cầu field reference/hash đã bỏ khỏi API; giữ các khóa nghiệp vụ
  event/stage/process nếu response còn cung cấp active calibration context.
- `listOpenBmsMonitoringAlarms()` phân trang `offset` với `limit=200` cho tới
  trang cuối; Dashboard và String Detail không được chỉ xem 200 alarm đầu.
  `includeCleared=false` nghĩa là `clearedAt=null` (occurrence còn mở), **không**
  đồng nghĩa mọi hàng đều có điều kiện hiện đang active. Dùng
  `conditionActive=true` cho số alarm đang kích hoạt; hàng latched/open với
  `conditionActive=false` phải hiển thị riêng, không gọi là current active.
- `alarms.list` là nguồn duy nhất cho badge/trạng thái alarm của Dashboard,
  String Detail và Alarm Monitor. Không suy alarm R/T/V từ threshold ở FE;
  `monitoring.activeAlarms` chỉ là điều kiện tức thời, không phải occurrence.
- `alarms.list.processorCheckpoint` là metadata backend cho lần xử lý cuối,
  nhưng tạm thời FE không dùng nó để phân loại alarm, không hiển thị trạng thái
  “Alarm syncing” khi hai request khác revision. Alarm list đã persist vẫn là
  nguồn của badge/current/history; lỗi đọc list vẫn là unavailable.
- Lỗi `alarms.list` phải thành trạng thái **unavailable**, không chuyển string
  hay cell thành normal và không hiển thị “No active alarm”.
- Hiển thị cảnh báo Initial Baseline unavailable nhưng vẫn render occurrence.
- Poll 15 giây và không tạo request chồng nhau. Response của string/filter cũ
  không được ghi đè selection mới.
- Chi tiết condition và transitions mặc định thu gọn; không có control cho
  reference ID/curve-version/hash metadata đã bỏ.
- UI đọc lifecycle đã lưu. Với policy v3, backend tự clear ở lần đánh giá
  hợp lệ đầu tiên khi điều kiện hết, và lần poll tiếp theo tải trạng thái đã lưu.
- History hiển thị `triggerThresholdValue` cho lúc raise và
  `thresholdValue` của transition `CONDITION_CLEARED` mới nhất cho lúc clear.
  Bản ghi thiếu số liệu lúc clear hiển thị `—`.
- Mục điều hướng `alerts` mở Alarm Monitor. Trên BMS, Alarm Mapping là tab thứ
  hai. Measurement History mở từ mục `measurement-history` trong nhóm
  Monitoring & Operations.
- Alarm Mapping chứa cấu hình relay I/O và Selected Data Alarm. Modbus bit 13
  và IEC 104 IOA 1102 dùng cùng lựa chọn Selected Data Alarm. Cấu hình relay
  I/O giữ bộ lựa chọn riêng và kiểm tra version khi lưu. Hai biểu mẫu dùng
  API lưu hiện có.

## 4. Validation & Error Matrix

| Điều kiện | Hành vi UI |
| --- | --- |
| Không có BMS session | Hiển thị authentication error |
| Không có string | Empty state, không gọi monitoring API |
| `getData.monitoring:null`/baseline unavailable | Cảnh báo nguồn live, vẫn tải history |
| `getData` lỗi, list thành công | Giữ và hiển thị persisted history |
| `alarmEvaluations.CELL_RESISTANCE=INVALID` | Báo thiếu tham chiếu, giữ occurrence hiện có |
| List API lỗi | Hiển thị unavailable; không gán badge normal/no alarms |
| Monitoring API version 1, 2 hoặc 3 | Parse cùng projection; bỏ qua `calculationSnapshot` nếu v1 còn gửi |
| Monitoring API version thiếu/khác 1, 2 và 3 | Báo lỗi live monitoring; persisted alarm history vẫn hiển thị nếu list thành công |
| Điều kiện hết trên một lần đánh giá hợp lệ | Backend đóng occurrence; UI hiện trong History ở lần tải tiếp theo |

## 5. Good/Base/Bad Cases

- Good: người vận hành chọn string, thấy điều kiện và chất lượng từ
  `getData.monitoring`. Khi backend đóng alarm, History hiển thị ngưỡng lúc
  raise và lúc clear riêng. String/cell telemetry và monitoring metadata cùng
  source sequence.
- Base: chưa có Initial Baseline; page cảnh báo nhưng history cũ vẫn hiện.
- Base trong lúc rollout: backend v1 còn gửi `calculationSnapshot`, FE bỏ qua
  field này và vẫn render projection.
- Bad: UI tính alarm từ voltage, coi API alarm lỗi là normal, tự đánh dấu
  cleared, hoặc gửi
  `limit=250` làm backend reject toàn bộ list; hoặc âm thầm parse version mới
  không được hỗ trợ.

## 6. Tests Required

- Type-check và production build frontend.
- Parser tests/review cho null/missing optional response fields.
- Backend test assert `getData.monitoring.sourceSequence` cùng
  `calculationStatus.snapshotSequence`; readiness/config mismatch trả null.
- Dashboard/String Detail/Alarm Monitor dùng occurrence list, và alarm API
  lỗi hiển thị unavailable thay vì normal.
- Assert API v2/v3 không cần `calculationSnapshot`; v1 vẫn parse projection;
  version thiếu/khác 1,2,3 báo `BmsBackendError` và không làm mất history.
- Active/history filter, string-switch race và non-overlapping polling.
- Automatic-clear/history và stale `LAST KNOWN ACTIVE` cases.
- Responsive và keyboard/ARIA review tại 320, 375, 768 và 1280 px.

## 7. Wrong vs Correct

### Wrong

```ts
await listBmsMonitoringAlarms({ limit: 250 });
alarm.status = 'CLEARED';
return monitoringFrame(response.frame); // bỏ qua contractVersion chưa biết
```

### Correct

```ts
const [telemetry, alarms] = await Promise.all([
    getBmsStringTelemetry(stringIndex),
    listOpenBmsMonitoringAlarms(`str${stringIndex}`),
]);
// telemetry.monitoring: mode/quality/conditions; alarms: persisted lifecycle.
```

## 8. Trigger Conditions và lịch sử typed

### Phạm vi và chữ ký

Triển khai ở `AlarmTriggerConditions`, `AlarmHistoryPage`,
`MeasurementHistoryPage` và client `bms-monitoring-history.ts`. Không thay flow
Calibration Event, không tự tạo số đo từ live telemetry để lấp history.

```ts
getAlarmPolicy(stringKey): Promise<AlarmPolicy>
saveAlarmPolicy({ stringKey, expectedVersion, mode, policy }): Promise<AlarmPolicy>
listBmsMonitoringAlarmPage({ stringKey?, alarm?, status?, cellIndex?,
    from?, to?, cursor?, limit? }): Promise<BmsAlarmListResult>
listMeasurementHistory({ stringKey?, from?, to?, reason?, quality?,
    cursor?, limit? }): Promise<MeasurementPage>
getMeasurementHistory(recordId): Promise<MeasurementDetail>
downloadMeasurementHistory(filters): Promise<void>
```

### Hợp đồng

- Trigger Conditions đọc `DEFAULT|CUSTOM`, 12 threshold fields, version và
  `editable` authoritative. Server chỉ cho `PLATFORM_ADMIN` save; UI không suy
  quyền từ tên user. Save gửi đúng `expectedVersion`, sau đó GET readback;
  conflict tải lại version hiện hành, không tự retry ghi đè.
- Percentage deviation hiển thị phần trăm và gửi fraction; giữ đơn vị V/°C/C/×
  theo từng field. Bit sensor/module failure không có ngưỡng tùy ý trên UI.
  Không dùng threshold draft để tự raise/clear alarm.
- Alarm History dùng trang 50 occurrence cùng keyset cursor, filter
  string/alarm/status/cell/raised-time. Giữ phân biệt occurrence đã đóng,
  điều kiện đang active và đang clearing; transition detail sắp time rồi ID.
  Không có thao tác ACK mới hoặc control reference/hash.
- Measurement History dùng trang 50, filter string/time/reason/quality.
  Response cũ không ghi đè filter/selection mới; request detail cũng có fence
  riêng. Lỗi API là unavailable, khác với empty result hợp lệ.
- Detail giữ 17 measurement fields, extrema cell ID, quality/coverage và tất cả
  reason facts riêng. SoH average và minimum là hai giá trị khác nhau; NULL là
  `—`, không zero và không tính lại từ cell/live data.
- `availabilityWarning`, `socMethod`, `sohMethod` đọc từ canonical context thực;
  thiếu/sai kiểu giữ NULL. Warning hiển thị ở detail, không suy phương pháp từ
  reason hoặc từ giá trị NULL. Giữ nguyên quality `VALID` của evidence; không
  đổi thành `FRESH`. Filter hỗ trợ `FRESH`, `PARTIAL`, `VALID`, `STALE`,
  `CONFIGURATION_MISMATCH`, `CURRENT_UNAVAILABLE`, `CELL_DATA_INCOMPLETE`, `INVALID`.
- Hiển thị `CURRENT_INFERRED` là suy tạm từ current đang xả; không nói phần cứng
  xác nhận charger off. Đủ điều kiện/cadence được backend quyết định.
- Saved cell evidence đọc từ detail; không yêu cầu mọi record 30 phút có đủ
  cell rows. CSV xuất string metrics/extrema/quality/context và một dòng cho
  mỗi reason, không hứa xuất toàn bộ cell rows.
- Export đi hết các trang backend với limit 500, nối một header và giữ tất cả
  reason rows; cursor lặp hoặc một trang lỗi phải báo lỗi, không tải file thiếu
  nhưng báo thành công. Khoảng giờ nhập/hiển thị dùng UTC+07:00 rõ ràng.
- Email Alerts chọn đúng 12 alarm categories; thông báo dựa transition đã
  commit, giữ config SMTP/recipient và readback status, không tự so threshold.

### Verification

- Boundary tests kiểm NULL/zero/sign, mean/min SoH, nhiều mốc cùng frame,
  quality/method/warning, version conflict/readback, CSV nhiều trang và cursor lặp.
- Chạy `npm run check` và `npm run build` sau source changes. Browser phải kiểm
  riêng năm tab, quyền read-only/admin, filter/pagination/detail/export và bố cục
  320/375/768/1280; compile hoặc boundary test không thay cho browser evidence.

## Đồng bộ số alarm và điều hướng từ Dashboard (2026-11-05)

### Phạm vi và chữ ký

Áp dụng Dashboard fleet header, badge string và Alarm Monitor trong `maxicom-frontend-updated`.

```ts
countActiveAlarms(alarms: readonly AlarmCondition[] | null | undefined): number | null
countFleetActiveAlarms(stringKeys: readonly string[], alarmsByString): number | null
initialAlarmStringKey(strings: readonly { id: string }[], requestedKey: string): string
onOpenAlerts(stringKey: string): void
```

### Contract

- Active count chỉ lấy `conditionActive=true` từ authoritative occurrences. Mỗi regular occurrence tính một; `SENSOR_MODULE_FAILURE` gộp tối đa một mục mỗi string, thống nhất với Alarm Monitor.
- Header cộng active count trên toàn bộ string, không đếm số string có statusalarm và không chỉ tính panel đang expanded. Một string có3 activealarms và string khác0 thì header3.
- List null/undefined làm tổng unavailable, không trả0. Hàng open nhưng conditionActivefalse không cộng active.
- Badge active là button truy cập bằng keyboard, mở Alerts tab Alarm Monitor và chọn đúng stringKey trước request đầu tiên. Không trigger expand hoặc calibration.
- Rootpage giữ mô hình activeItem; truyền initialStringKey qua AlertsPage. Sidebarentry bình thường reset badgecontext. Requestedkey không tồn tại không được fallback sang string đầu tiên; hiển thị lỗi và cho chọn lại.
- Response từ string cũ hoặc component đã unmount không được thay selection/frame mới. Không đổi API, policy, lifecycle hoặc persistence.

### Ma trận, ví dụ và kiểm thử

| Tình huống | Kết quả |
|---|---|
| str1 có3active, str2 có0 | Header3; badge str1=3 |
| Nhiều sensorfailure active cùng string | Cộng một mục sensorfailure |
| Occurrence open/latched nhưng inactive | Không cộng active |
| Một list unavailable | Headerunavailable, không normal/0 giả |
| Click str2 trong khi API list str1 đầu tiên | Alarm Monitor chọn str2 |
| Requested string bị xóa | Báo lỗi, không hiển thị nhầm str1 |

Good: dùng helper chung cho header/panel/monitor, fixture actualrootpage chứng minh click badge→đúngstring. Base: mở Alerts từ sidebar chọn string đầu tiên theo behavior hiện có. Bad: gắn nhãn alarm cho số affectedstrings hoặc helpertest đúng nhưng header vẫn dùng affectedstringcount.

Kiểm thử bắt buộc: count/group/null/inactive fixtures, initialselection hợp lệ/không hợp lệ và browser click/keyboard qua actualcomponents; frontend check/build và shared authoritativealarm contract còn đạt.

Sai: `items.filter(item => statusFor(item) === 'alarm').length` rồi hiển thị alarm.
Đúng: cộng activeoccurrences theo helper trên từng string; unavailable tiếp tục là unavailable.

## Nguyên nhân alarm trong bảng cell

- Dùng các occurrence có `conditionActive=true` và `cellIndex` khớp cell đang hiển thị. Liệt kê từng nguyên nhân ngay dưới dòng cell trên mọi tab số đo.
- Nếu có `triggerObservedValue` hoặc `triggerThresholdValue`, hiển thị với nhãn thời điểm kích hoạt và đơn vị tương ứng. Các cột số đo hiện tại vẫn lấy từ snapshot.
- Chỉ nhấn mạnh cột có số đo liên quan nếu cột đó hiện diện. Khi frame cũ, ghi rõ đây là alarm active gần nhất đã biết.

### Nguồn tham chiếu cho alarm nội trở

`bms.strings.getData` trả thêm `monitoring.cellResistanceEvaluations` theo ID cell
khi có frame. Cảnh báo nội trở đang mở ưu tiên trạng thái của chính cell đó.
`INVALID` giữ hiển thị trạng thái hoạt động lần cuối kèm lý do thiếu hoặc sai
tham chiếu. `UNAVAILABLE` giữ trạng thái lần cuối và báo thiếu đầu vào. Nếu
backend cũ chưa trả map, giao diện dùng trạng thái tổng hợp. Lịch sử giữ dữ liệu
tại lần phát. Trong chi tiết lịch sử, `triggerFacts.referenceKind=LIVE_AVERAGE`
hiển thị nguồn **Live cell average** và giá trị đã lưu tại lần phát.

`StringJsonApiTest` kiểm map trên projection rút gọn. `alarm-summary.test.mjs`
kiểm cell thiếu tham chiếu, cell có thể đánh giá, frame cũ và fallback.


## Danh sách module trong Sensor Module Failure

Backend trả các array `affectedCellIndices`, `currentAffectedCellIndices`,
`triggerAffectedCellIndices` cho occurrence và `affectedCellIndices` cho
transition. FE chỉ hiển thị các tập đó; không nhóm alarm bằng timestamp.
Monitor hiển thị tập hiện tại và history hiển thị hợp của incident, cùng chi
tiết lúc raise/transition. `AlarmModuleList` trình bày số lượng và các khoảng
liên tiếp, có mở rộng danh sách đầy đủ. Hỗ trợ tối đa 200 cell theo cấu hình
string. Response cũ thiếu array vẫn đọc được; legacy cell_index làm fallback.
Historical row giữ ID và transition cũ, không tự hợp nhất audit ở FE.

Array membership hiện tại là chỉ số TA/cell, không phải ID TC. Fault cấp
string hoặc mất nguồn có thể chưa xác định module cụ thể; array rỗng hiển thị
“Specific modules not identified”, không khẳng định có 0 lỗi hoặc đoán TC.


## Admin xóa lịch sử khỏi DB

Nút Clear alarm history chỉ hiện cho principal có PLATFORM_ADMIN. RPC dùng
`confirm:true`, response ba số `deletedCount`, `deletedTransitionCount`,
`deletedEmailCount`. Native modal nêu permanent database deletion mọi string,
không phụ thuộc filter, không undo; active/clearing/latched và evidence khác
được giữ. Không dùng cutoff hoặc chỉ ẩn row. Chờ server thành công mới reset
cursor/page/detail và reload; lỗi không được coi là đã xóa. Xem hợp đồng
[backend purge](../backend/bms-alarm-history-purge.md).

## Cấu hình và log của Alarm Processor

- **Alarm → Alarm Processor** là tab riêng dành cho quản trị viên để lưu cấu
  hình chung của thiết bị. **Trigger Conditions** giữ ngưỡng riêng của string
  đang chọn và đặt thao tác lưu cùng thanh điều khiển ở đầu tab.
- **Alarm → Debug → Monitoring Alarm** cho quản trị viên bật/tắt log chẩn
  đoán. Công tắc dùng trạng thái backend và cho biết khi thay đổi còn chờ
  áp dụng. Cả hai khung hiển thị trạng thái processor, database và số nguồn
  monitoring. Lỗi đọc hiển thị unavailable.
- Dùng hợp đồng [backend Alarm Processor](../backend/bms-monitoring.md#cấu-hình-và-chẩn-đoán-alarm-processor).
