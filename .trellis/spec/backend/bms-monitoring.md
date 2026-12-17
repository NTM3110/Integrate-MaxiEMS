# BMS Monitoring contract

## Scenario: Khởi động backend, chờ batch đầy đủ đầu tiên

Yêu cầu người dùng ngày 18/11/2026 thay hợp đồng raise ngay khi chưa có snapshot.

### Nguồn và điều kiện sẵn sàng

- Calculator không publish snapshot đầu tiên từ một batch chỉ có một phần
  component OpenEMS đang đăng ký. Batch phải bắt đầu sau activation của
  calculator, đã kết thúc, chứa outcome cho TC và mọi TA đã cấu hình; mọi
  component phải resolve được. SUCCESS và FAILED đều là lần đọc đã thực hiện;
  SKIPPED chưa đủ điều kiện.
- Batch đầy đủ có module đọc lỗi vẫn publish snapshot cảnh báo. Không đòi
  mọi module khỏe trước khi bật Sensor Module Failure, tránh che mất thiết bị
  không phản hồi ngay từ startup.
- Batch ban đầu chưa đủ điều kiện được acknowledge để acquisition tiếp tục,
  không dùng nó làm phép đo đầu tiên hoặc tăng debounce.

### Monitoring và persistence

- Khi chưa có snapshot đầu tiên, publisher cung cấp frame đang chờ nguồn:
  không có alarm active, mọi alarm evaluation UNAVAILABLE, measurement null.
  Thời điểm phát hiện chờ nguồn không được coi là physical capture time.
- Alarm store trả WAITING_FOR_SOURCE trước khi ghi state/checkpoint/evidence.
  Chờ startup không raise, clear, tăng debounce hoặc xóa membership của
  occurrence đã tồn tại. Không hạ GPIO chỉ vì component backend đang khởi tạo.
- Sau batch đầy đủ đầu tiên, lỗi module thật được xử lý theo incident nhóm.
  Thiếu nguồn/stale sau khi đã có snapshot vẫn báo Sensor Module Failure
  bình thường. Recovery vẫn cần ba mẫu vật lý khỏe theo policy, không phải
  ba lần scheduler poll.

### Kiểm chứng

- No source khi startup => không incident/checkpoint mới; alarm cũ giữ nguyên.
- Batch thiếu component hoặc SKIPPED => còn chờ; batch đầy đủ tất cả FAILED
  vẫn phải phát hiện lỗi, không treo startup vô hạn.
- Batch đầu khỏe => không alarm khởi tạo; outage sau đó vẫn raise; replay
  không tăng sample và clear chỉ sau đủ batch vật lý.
- GPIO logic/readback được giữ theo trạng thái đã commit; không chạy kiểm
  cổng vật lý khi chỉ thay logic startup.

## Scenario: Một TA lỗi nhưng các cell khác vẫn có dữ liệu

- Calculator giữ readback cũ của cell lỗi kèm quality để UI thấy nguyên nhân, nhưng không dùng cell đó cho phép tính mới. Số tổng, average/min/max và SoC/SoH của giàn dùng các cell có dữ liệu mới trong batch. Midpoint là tổng các cell còn dữ liệu mới ở nửa đầu giàn.
- Monitoring tiếp tục publish các measurement và alarm có đủ đầu vào từ tập cell mới. `SENSOR_MODULE_FAILURE` vẫn active để báo thiếu module; nó không vô hiệu hóa mặc định các bit khác. Active/validity mask Modbus thể hiện kết quả độc lập của từng bit.
- Lifecycle không raise/clear occurrence của cell lỗi bằng readback cũ. Occurrence của cell khỏe và alarm giàn có đủ đầu vào vẫn được xử lý mỗi batch mới. Alarm trả `UNAVAILABLE` khi thiếu số đo hoặc chế độ vận hành và `INVALID` khi thiếu giá trị tham chiếu bắt buộc.
- Tổng điện áp từ tập cell còn lại là **tổng từng phần** theo yêu cầu vận hành; alarm điện áp giàn dùng chính tổng từng phần này. Client phải đọc bit `SENSOR_MODULE_FAILURE` cùng measurement để biết giàn đang thiếu module. Khi không còn cell nào có dữ liệu mới, các measurement phụ thuộc cell là unavailable; không thay chúng bằng zero.

## Scenario: Initial Baseline reference và atomic monitoring frame

### Estimator rollout contract

- Calculator config nhận `AUTO|LEGACY|BASELINE_V1` và mặc định `AUTO`.
- `AUTO` đọc immutable published-reference và active-calibration providers mỗi
  cycle, không mutate ConfigAdmin: no reference dùng voltage/resistance fallback,
  active Initial Baseline dùng provisional state, published reference dùng
  measured per-cell capacity cho authoritative SoH và coulomb-counting SoC.
- Reference appearance/rollover invalidates state thuộc identity cũ trước khi
  bootstrap lại. `LEGACY` là emergency rollback explicit; `BASELINE_V1` là
  compatibility alias của baseline-aware path.
- Lifecycle tạo calculator mới với `AUTO` và giữ valid explicit mode hiện có
  trong reconciliation, vì vậy string update không vô tình hủy rollback.

### 1. Scope / Trigger

- Áp dụng khi monitoring cần kết hợp snapshot realtime với Initial Baseline đã
  hoàn tất và approve.
- Chưa áp dụng `SIX_MONTH_INSPECTION`, partial-DOD capacity estimation hoặc
  generated curve.

### 2. Signatures

- Core: `InitialBaselineReferenceDataset`,
  `InitialBaselineReferenceDatasetProvider`, `BmsMonitoringFrame`,
  `BmsMonitoringDataProvider`, `ActiveCalibrationContextProvider`.
- Platform: `InitialBaselineReferenceDatasetService.loadApprovedByEventId(long)`,
  `loadActiveByStringId(UUID)`, `loadActiveByStringKey(String)` và cache refresh
  ngoài cycle thread.
- ConfigAdmin factory: `Controller.Bms.Monitoring`; component mặc định
  `ctrlBmsMonitoring-str1`.

### 3. Contracts

- Loader đọc event/configuration, active curve, Recovery Float/Voc
  FINAL_SNAPSHOT, evidence, cutoff và curve points trong một transaction
  read-only `REPEATABLE_READ`.
- Historical result không đọc từ `calibration_process_runtime`.
- Baseline liên kết bằng business key event/process/attempt; không lưu
  `curveVersionId` hoặc content/reference hash. Lựa chọn baseline hiện hành dùng
  `selectedAt` lấy từ `calibration_active_baseline.activated_at` để fence job async
  cũ, kể cả publish lại cùng kết quả hoặc A→B→A.
- Frame reference mở rộng identity tới discharge `calibrationProcessId`,
  `processAttemptNumber`, canonical Recovery Float sample và Voc sample; consumer
  không được suy đoán reference chỉ từ event id.
- Operating mode trong frame luôn là typed evidence gồm mode, source, quality,
  resolved time và source snapshot generation/sequence. Khi resolver chưa có dữ
  liệu hợp lệ phải publish explicit `UNKNOWN`, không thay bằng `IDLE` hoặc `FLOAT`.
- Calculator và Monitoring của string HUASU luôn dùng
  `dischargeCurrentDirection=NEGATIVE`. Giá trị TC âm là xả, TC dương là sạc.
  Resolver, alarm và bộ ước tính SoC dùng trực tiếp dấu TC sau offset.
  Chỉ chuyển sang quy ước dương là xả khi tạo đầu ra tương thích đã dùng
  quy ước đó. ConfigAdmin cũ chứa `POSITIVE` không đổi quy tắc runtime.
- `bms.strings.getData` trả `stringData.tcCurrentA` cho giao diện live. Đây là
  số ampere từ TC sau giải mã dấu, bù offset phần mềm và chia cho 10. Dashboard
  và String Detail hiển thị đúng dấu của kết quả. Giá trị đi cùng frame hiện
  hành và bị ẩn khi frame không cho phép hiển thị dòng. `stringData.stringCurrent`
  tiếp tục dùng quy ước dấu tương thích với các luồng hiện có.
- Checkpoint SoC phiên bản 3 đánh dấu trạng thái tích phân theo quy ước
  thống nhất. Calculator bỏ qua checkpoint phiên bản cũ và khởi tạo lại
  theo logic estimator hiện hành. Lịch sử mẫu đo đã lưu vẫn giữ giá trị
  của thời điểm ghi.
- Coulomb counting cộng `I_TC × Δt / dung lượng` vào SoC. Trong EKF
  legacy, cùng dấu TC được dùng cho dự đoán SoC, phân cực và điện áp đầu
  cực. Kiểm thử cả dòng dương và âm, với các điều kiện khác giữ cố định.
- Resolver không dùng số lần scheduler chạy làm stable duration; chỉ snapshot
  generation/sequence mới được tính. Sau restart, Float phải qua stable window.
  Snapshot/current stale reset mode về `UNKNOWN` với quality `STALE`.
- `FLOAT_CHARGE_OVERCURRENT` chỉ evaluate khi mode `FLOAT/VALID`.
  `CHARGE_OVERCURRENT` chỉ evaluate dòng charge trong `CHARGING/VALID` hoặc
  `FLOAT/VALID`. Nếu Float vượt cả hai threshold phải giữ hai alarm details/bits.
- Cache Platform refresh trên executor riêng; `Controller.run()` chỉ đọc cache,
  không gọi JDBC/email/network.
- Scheduler phải chạy `ctrlBmsHuasuCalc-*` trước
  `ctrlBmsMonitoring-*`. Controller publish frame hoàn chỉnh bằng một volatile
  assignment sau khi set next-value channels.
- Alarm mask dùng bit cố định 0..11 theo thứ tự enum `BmsMonitoringFrame.Alarm`.
- Per-cell TA provenance là additive: calculation cell giữ `measuredAt` và
  `FRESH|RETAINED|UNAVAILABLE`; monitoring cell expose `measuredAtEpochMs`,
  `ageMs` và `FRESH|RETAINED|STALE|UNAVAILABLE`.
- TA lỗi chỉ retain đúng cell đó. Trong cửa sổ `snapshotFreshnessSeconds`, API
  được expose retained value cùng quality/warning/age. Tại `age >=` giới hạn,
  monitoring trả `null` cho toàn bộ measurement của cell lỗi nhưng giữ các cell
  khác live. Partial channel dùng quality bảo thủ theo provenance cũ nhất.
- Low/High Cell Voltage, Cell Resistance và Cell Temperature chỉ `AVAILABLE`
  khi đủ input của mọi configured cell trong monitoring projection. Cell stale
  làm bốn alarm này unavailable; `SENSOR_MODULE_FAILURE` vẫn available+active,
  alarm string-level không phụ thuộc cell tiếp tục evaluate độc lập.

### 4. Validation & Error Matrix

| Điều kiện | Kết quả |
| --- | --- |
| Event không phải approved/completed Initial Baseline | Reject dataset |
| Thiếu Recovery Float hoặc Voc FINAL_SNAPSHOT | Reject dataset |
| Cell FINAL thiếu/invalid hoặc index không liên tục | Reject dataset |
| Current/midpoint evidence không link canonical Recovery sample | Reject dataset |
| Cutoff coverage khác configured cell count | Reject dataset |
| Curve cell/point count không khớp | Reject dataset |
| Chưa có active baseline trong cache | Controller clear frame/channels, không giữ frame cũ |
| Snapshot stale/quality warning | Set `SENSOR_MODULE_FAILURE` bit |
| Restart + một sample gần Vfloat | Mode `UNKNOWN/CANDIDATE`, chưa coi là Float |
| Current lớn nhưng mode `DISCHARGING`/`UNKNOWN` | Không raise hai charge-current alarm |
| Thanh ghi TC `0x0004`, offset raw `−5` | Live hiện `−0,10 A` từ kết quả bù offset. Áp dụng deadband hiện tại khi xác định mode. |

### 5. Good/Base/Bad Cases

- Good: event `#42` trả đủ 110 cell, cutoff, evidence và curve point; frame giữ
  đúng business event/process/attempt và evidence.
- Base: string chưa có approved baseline; provider trả empty và monitoring chờ.
- Bad: gọi PostgreSQL từ `Controller.run()` hoặc đọc TA/TC trực tiếp; việc này
  phá cycle latency và atomic snapshot boundary.

### 6. Tests Required

- Unit: collection immutability, stable alarm bits, derived power/SoH,
  resistance/float-current alarm, stale quality alarm, mode transition và ma
  trận applicability của hai current alarm.
- Kiểm tra dấu TC cho cả mẫu sạc và xả, offset khác 0, cấu hình cũ
  `POSITIVE` và việc xuất `tcCurrentA` từ đúng frame trên API.
- Lifecycle: create/reconcile/delete gồm đúng monitoring component cho string.
- Read-only smoke: env `BMS_REFERENCE_SMOKE_URL`,
  `BMS_REFERENCE_SMOKE_USER`, `BMS_REFERENCE_SMOKE_PASSWORD`, optional
  `BMS_REFERENCE_SMOKE_EVENT_ID` (default 42). Test không migrate/drop schema.
- PostgreSQL invalid fixtures phải dùng disposable database, không dùng
  database vận hành `maxiems`.

### 7. Wrong vs Correct

#### Wrong

```java
public void run() {
    var baseline = jdbc.loadActiveBaseline(stringKey);
    var voltage = ta.getVoltage();
}
```

#### Correct

```java
public void run() {
    var snapshot = calculator.latestSnapshot();
    var baseline = baselineCache.activeByStringKey(stringKey).orElse(null);
    var mode = resolver.resolve(snapshot, activeContext,
            baseline.recoveryFloatSnapshot().stringVoltageV(), policy, now);
    var frame = BmsMonitoringEvaluator.evaluate(stringKey, snapshot, baseline,
            activeContext, policy, mode, now);
    this.latestFrame = frame;
}
```

## Scenario: Lịch sử số đo typed theo mục 14

### 1. Scope / Trigger

Áp dụng cho lưu số đo mới theo mục 14 của tài liệu VRLA, theo thiết kế đã duyệt
trong task `10-20-bms-alarm-trigger-configuration`. Hợp đồng này thay toàn bộ
writer raw/5m/10m/hourly và retention cũ. Flow Calibration Event giữ nguyên;
việc gắn evidence không thêm stage/process, guard hoặc thao tác vận hành.

### 2. Signatures và schema

- `Section14Selector.select(frame, previous, context, now)` là hàm chọn mẫu thuần.
- `Section14Store.persist(frame, deadband, freshness, now)` lưu off-cycle.
- `Section14Store.recordDischarge(...)` gắn process+attempt;
  `recordStageDischarge(...)` gắn stage+attempt cho luồng xả không có process con.
- Component `Bms.Monitoring.Section14`; không khởi tạo lại `Bms.Monitoring.History`.
- PostgreSQL: `measurement_sample`, `measurement_cell_sample`, `section14_record`,
  `section14_record_reason`, `section14_log_state`. Transaction, ownership và
  equality theo [canonical measurement](../integrate-maxiems/backend/bms-typed-measurement.md).
- API: `bms.monitoring.measurementHistory.list/get/export`.

### 3. Contracts

- `POLICY_VERSION=1`: 30 phút cho tín hiệu định kỳ, 5 phút cho current;
  trigger độ lớn current trên `0,1C` và điện áp ngoài `0,85..1,10 × Vfloat`.
  Không tạo bảng policy không có consumer cho các hằng số này.
- Đủ điều kiện lưu SoC/thời gian xả còn lại tạm suy từ current mới, hữu hạn,
  không có warning và đã chuẩn hóa đang xả vượt deadband. Reason
  `DISCHARGING_30M`, `eligibility_source=CURRENT_INFERRED`; không khẳng định
  trạng thái charger vật lý. Live estimator không bị tắt ngoài điều kiện này.
- Chỉ frame vật lý mới được chọn; duplicate/late/stale/future/no-source không
  sinh thêm bản ghi. Chưa đến cadence thì chỉ tiến durable cursor/runtime.
- Mỗi lần vượt mốc 10 Ah thực được gắn reason riêng. Một frame có thể vượt
  nhiều mốc và cùng được gắn nhiều reason, không tạo số đo hoặc timestamp nội suy.
- Kết quả test giữ SoH mean và minimum/cell ID riêng. Thiếu baseline/evidence
  hợp lệ thì giữ NULL cùng warning/method; không lấy IR estimate làm kết quả test.
- Source generation/sequence phục vụ replay; không chỉ dựa identity để reuse
  sample. Tất cả measurement/context/cell phải bằng nhau mới dùng chung canonical.
- Không lưu JSON/JSONB hoặc JSON-as-TEXT; không EAV, raw fallback hoặc rollup
  đổi tên. Không tự hết hạn dữ liệu vì tài liệu chưa quy định retention.
- Bỏ storage/writer/job/PID/DDL cũ: `monitoring_raw`, `monitoring_5m`,
  `monitoring_10m`, `monitoring_hourly`, `monitoring_history_state`.
  Migration chỉ drop sau kiểm chứng/backfill theo kế hoạch task; component
  khởi động muộn không được tạo lại bảng đã retirement.
- API list/get trả quality, coverage, reason và optional
  `availabilityWarning`, `socMethod`, `sohMethod` từ context thực. CSV giữ đủ
  17 tín hiệu; mỗi reason một dòng để không mất nhiều mốc trong cùng phép đo.
- JDBC nằm ngoài Core Cycle. Sample, reason/binding và watermark cùng commit;
  failure rollback cả ba. Filter event phải tìm cả process-owned và stage-owned.

### 4. Validation & Error Matrix

| Tình huống | Kết quả |
| --- | --- |
| Snapshot trùng/late/stale/future | Không tạo sample/reason mới |
| Current thiếu/cũ/invalid | Không suy discharge; giá trị phụ thuộc giữ NULL |
| Frame vượt 10/20/30 Ah cùng lúc | Một phép đo thực, ba reason nghiệp vụ |
| Xả ở stage không có process con | Gắn stage+attempt; không tạo process giả |
| Giá trị/context khác dù source identity giống | Không reuse canonical sai |
| Thiếu dữ liệu SoH của test | NULL + warning/method thực |
| Lỗi khi ghi reason/watermark | Rollback sample/binding trong cùng transaction |

### 5. Good/Base/Bad Cases

- Good: một frame vừa đến cadence vừa có trigger được lưu một canonical phù hợp
  cùng các reason tương ứng; lịch sử truy vấn được theo event/string/time/quality.
- Base: frame mới chưa đủ cadence chỉ cập nhật state; NULL không biến thành zero.
- Bad: tạo process rỗng để lưu xả định kỳ, thay reason bằng chuỗi JSON hoặc tiếp
  tục ghi mỗi batch rồi đặt tên bảng khác để né yêu cầu bỏ raw.

### 6. Tests Required

- Selector: sát biên cadence, 0,1C, float band, current freshness/direction,
  replay/restart và missing/null.
- PostgreSQL disposable: canonical ownership/reuse, nhiều reason/10 Ah,
  process attempt 0, stage-only attempt, event filter, CSV và rollback.
- Contract migration: JSON/domain/array/composite còn sót phải chặn cutover;
  runtime bootstrap không tái tạo storage cũ. Không chạy fixture trên DB vận hành.

### 7. Wrong vs Correct

Wrong: gọi JDBC từ `Controller.run()`, lưu mỗi poll hoặc tạo snapshot nội suy
cho từng mốc 10 Ah. Correct: worker lấy atomic frame rồi chọn reason; lifecycle
xả hiện hành chỉ cung cấp binding evidence trong transaction đang sở hữu.

## Scenario: Alarm lifecycle và persistence

### 1. Scope / Trigger

- `Bms.Monitoring.Alarms` consume atomic `BmsMonitoringFrame` và quản lý vòng
  đời alarm ngoài OpenEMS scheduler cycle.
- Scope này chỉ dùng Initial Baseline reference; JSON API, Modbus và email
  delivery thuộc stage sau.

### 2. Signatures và schema

- Policy: `AlarmLifecyclePolicy.defaults()` với policy version `2` và đúng một
  rule cho mỗi stable alarm bit `0..11`.
- State machine: `AlarmLifecycleStateMachine.apply(...)`.
- Resolver/store: `AlarmConditionResolver`, `MonitoringAlarmStore.process(...)`,
  `MonitoringAlarmStore.acknowledge(...)`.
- Schema cũ dùng `monitoring_alarm_processor_state`, `monitoring_alarm_state`,
  `monitoring_alarm_occurrence`, `monitoring_alarm_transition`.
- R3 dùng `string_runtime`, `alarm_condition`, `alarm_occurrence`, `alarm_transition`.
  `bms.monitoring.alarms.list` đọc bối cảnh từ `trigger_run_id` và
  `trigger_charge_current_limit_a`. RPC trả `activeCalibration.processAttemptNumber`
  nếu lịch sử có lần chạy đã chốt.

### 3. Contracts

- Mỗi alarm state được định danh bởi `(string, alarm, subject)`, subject là
  `STRING` hoặc `CELL:<cell_index>`; occurrence chỉ có tối đa một row chưa đóng.
- Mỗi sample xác nhận raise phải là physical frame mới. Publication lặp hoặc
  frame đi lùi bị bỏ qua. Khi ngưỡng đã lưu thay đổi, monitoring có thể phát
  lại cùng mẫu còn mới để clear mà không đếm thêm một sample raise. Checkpoint
  và alarm transitions commit trong cùng transaction.
- Lifecycle policy v3 dùng raise/clear `3/1` frame cho mọi alarm trừ
  `SENSOR_MODULE_FAILURE`, vốn dùng `1/1`. Quy tắc mặc định non-latching,
  hysteresis bằng 0. Clear dùng ngưỡng áp dụng trên frame hiện tại.
- Felix Console → **MaxiEMS BMS Monitoring Alarm Processor** (PID
  `Bms.Monitoring.Alarms`) có một số sample clear chung cho mọi alarm. Biên
  hồi phục cấu hình riêng cho từng alarm có ngưỡng số. Đơn vị là V, °C,
  điểm phần trăm SoC hoặc phần trăm của ngưỡng hiện hành tùy loại alarm.
  Sensor / Module Failure dùng số sample chung và điều kiện hồi phục chất lượng.
  Giá trị mặc định cho số sample là 1 và các biên là 0.
- Khi có biên, alarm ngưỡng cao đủ điều kiện clear ở mức ngưỡng hiện hành
  trừ biên trở xuống; alarm ngưỡng thấp dùng ngưỡng hiện hành cộng biên trở
  lên. Khi cấu hình nhiều sample clear, chỉ frame đo mới tăng bộ đếm.
- Lần đánh giá hợp lệ đầu tiên mà điều kiện hết persist cả
  `CONDITION_CLEARED` và `CLEARED`, state về
  `INACTIVE`; occurrence đóng vẫn được giữ làm History. State `LATCHED` từ policy
  cũ tự đóng ở clear observation tiếp theo khi policy hiện tại non-latching.
- API/store ACK cũ vẫn backward-compatible để đọc/audit client cũ nhưng lifecycle
  mặc định không phụ thuộc ACK.
- Frame stale hoặc current quality khác `FRESH` phải raise sensor ngay và suspend
  tất cả alarm khác, kể cả khi producer phát nhầm `AlarmDetail`. Sensor vẫn được
  evaluate khi producer thiếu detail.
- Hai current alarm phải kiểm tra mode/quality trước `AlarmDetail`: `UNKNOWN` hoặc
  mode quality khác `VALID` là `SUSPENDED`; mode `VALID` ngoài applicability là
  clear observation. Trong `FLOAT`, hai alarm được tồn tại đồng thời.
- `CELL_RESISTANCE` ưu tiên nội trở cùng `cellIndex` trong Recovery Float đã
  duyệt. Khi cả string thiếu nội trở tham chiếu dùng được, dùng trung bình
  của ít nhất hai cell trong cùng frame có nội trở dương, hữu hạn và `FRESH`.
  Ngưỡng của cell là tham chiếu nhân `resistanceBaselineMultiplier`. Nếu tham
  chiếu đã duyệt chỉ có một phần, các cell thiếu tham chiếu riêng vẫn tạm dừng.
- `FLOAT_CHARGE_OVERCURRENT` dùng bằng chứng `CHARGER_OUTPUT_CURRENT`. Nếu quy
  tắc thiếu tham chiếu dùng được, frame trả `INVALID` và bộ xử lý giữ occurrence
  đang mở. Modbus chỉ bật bit hợp lệ cho `AVAILABLE`.
- Frame dùng trung bình trả thêm `liveResistanceAlarmReferenceUohm` trong
  `bms.monitoring.get` và projection `monitoring` của `bms.strings.getData`.
  Khi raise từ trung bình, lưu `triggerFacts.referenceKind=LIVE_AVERAGE`, giá
  trị trung bình và đơn vị `uohm`. ID mẫu Float để trống vì nguồn là frame live.
- R3 nối occurrence tới đúng lần chạy đã công bố trong frame bằng chuỗi
  `stringId → eventId → stageId → processId → processAttemptNumber`.
  Lệnh làm lại có thể đổi con trỏ lần chạy hiện hành trong lúc frame chờ lưu.
- Occurrence lưu trigger measurement/threshold, full Initial Baseline
  business event/process/attempt, active calibration context và lifecycle rule
  thực tế bằng field typed. Transition giữ source frame, observed/threshold/reason
  thực tế. Khi clear, `CONDITION_CLEARED.thresholdValue` ghi ngưỡng hiện tại,
  còn `triggerThresholdValue` giữ ngưỡng lúc raise.
- Processor bind động `BmsMonitoringDataProvider`, poll trên daemon executor;
  scheduler producer không gọi JDBC. `enabled=false` luôn dừng executor; modified
  config không hợp lệ giữ processor đang chạy.

### 4. Validation & Error Matrix

| Điều kiện | Kết quả |
| --- | --- |
| Duplicate generation + sequence | `DUPLICATE`, counter không đổi |
| Sequence lùi cùng generation hoặc time không tăng | `LATE`, checkpoint không lùi |
| String chưa tồn tại | `STRING_NOT_FOUND`, frame được retry |
| Frame stale/degraded | Sensor active; alarm khác `SUSPENDED` |
| Current alarm + mode `UNKNOWN`/không `VALID` | `SUSPENDED`, không raise/clear |
| Điều kiện hết trên lần đánh giá hợp lệ đầu tiên | Ghi `CONDITION_CLEARED` + `CLEARED`, state `INACTIVE` |
| Điện áp 240,8 V, ngưỡng cao đổi từ 210 lên 242 V | Clear với ngưỡng 242 V và giữ ngưỡng raise 210 V trong occurrence |
| Không có ngưỡng hoặc tham chiếu hiện hành để đánh giá điều kiện | Tạm dừng đánh giá; không dùng lại ngưỡng lúc raise để quyết định |
| State `LATCHED` cũ + policy non-latching + clear | Ghi `CLEARED`, state `INACTIVE` |
| Frame/reference/context đổi | Transition/occurrence giữ identity thực tế của frame |
| Thiếu nội trở tham chiếu đã duyệt trên cả string, có ít nhất hai cell `FRESH` có nội trở dương và hữu hạn | Dùng trung bình live để raise hoặc clear theo chính sách hiện tại |
| Cell thiếu nội trở tham chiếu của chính nó trong baseline có một phần | Tạm dừng condition của cell dù cell khác có tham chiếu |
| Thiếu cả baseline nội trở lẫn trung bình live dùng được, hoặc riêng quy tắc dòng Float thiếu `CHARGER_OUTPUT_CURRENT` | `INVALID`, bit Modbus không hợp lệ |

### 5. Good/Base/Bad Cases

- Good: ba frame Float vượt cả hai current threshold tạo hai occurrence độc lập,
  giữ đúng business event/process/attempt, số đo và active calibration context.
- Khi run 2 đang hoạt động, frame đã công bố từ run 1 vẫn giữ run 1 ở
  occurrence mới. Khi ngưỡng đổi và vi phạm lại sau khi tự đóng, API trả hai
  occurrence với ngưỡng và mốc thời gian riêng.
- Base: frame fresh không có condition chỉ cập nhật durable checkpoint và sensor
  state inactive.
- Nội trở 1800, 1800 và 3600 µΩ trên string chưa có tham chiếu đã duyệt cho
  trung bình 2400 µΩ. Hệ số 1,25 cho ngưỡng 3000 µΩ và cell đo 3600 µΩ vượt
  ngưỡng. Chỉ một cell có nội trở hợp lệ thì chưa tính ngưỡng live.
- Bad: tin `AlarmDetail` trước quality/mode gate, dùng executor poll lặp làm tăng
  debounce, hoặc chờ ACK mới đóng occurrence đã clear.

### 6. Tests Required

- Unit test đủ 12 stable bit/rule, debounce lúc raise và clear ngay, legacy latch,
  reactivation, stale freeze, sensor fallback và current-mode applicability.
- Disposable PostgreSQL fixture cho migration idempotent, reference/context
  provenance, per-cell subject, duplicate/late/restart durability, simultaneous
  Float alarms, automatic clear, ngưỡng 210/242 V trên cùng mẫu 240,8 V và ACK compatibility.
- Test evaluator kiểm trung bình live chỉ dùng số đo hợp lệ, cần ít nhất hai
  cell và nhường ưu tiên cho baseline đủ hoặc có một phần.
  `R3SensorBatchAlarmPostgresTest` kiểm lịch sử raise/clear, ngưỡng và tham chiếu
  `LIVE_AVERAGE` không có ID mẫu. `R3StringRepositoryPostgresTest` kiểm bối cảnh
  khi phát, lịch sử ngưỡng và lần phát lại. `BmsMonitoringJsonApiTest` kiểm
  `INVALID`, bit Modbus và `processAttemptNumber`.
- Platform check, `buildEdge`, DS descriptor dynamic bind/unbind và metatype
  poll interval tối thiểu một giây phải pass.

### 7. Wrong vs Correct

#### Wrong

```java
if (frame.alarmDetails().contains(detail)) {
    raise(detail); // bỏ qua stale quality và UNKNOWN mode
}
```

#### Correct

```java
var observation = AlarmConditionResolver.resolve(frame, alarm, cellIndex,
        previousThreshold, occurrenceOpen, rule);
var result = AlarmLifecycleStateMachine.apply(previous, observation.observation(), rule);
// Persist kết quả và checkpoint trong cùng giao dịch ngoài cycle.
// Tra `trigger_run_id` bằng attempt trong frame để giữ lịch sử qua lệnh Làm lại.
```

Với nội trở, bộ lưu lịch sử dùng trực tiếp tham chiếu live trên frame lúc
raise. Trung bình số đo hiển thị của string có thể lấy từ aggregate khác và
mẫu Float dùng cho alarm dòng có thể không chứa nội trở.

## Scenario: API, Modbus và downstream consumer của atomic frame

### 1. Scope / Trigger

- Áp dụng khi UI, PLC hoặc downstream service cần đọc realtime BMS monitoring
  sau khi `ctrlBmsMonitoring-str<n>` đã publish frame.
- API và Modbus là projection của cùng `BmsMonitoringFrame`; không query JDBC,
  TA/TC hoặc chạy lại calculation để tạo live value.

### 2. Signatures

- Read-only API: `bms.monitoring.get({token,stringKey})`.
- Alarm read: `bms.monitoring.alarms.list({token,stringKey?,includeCleared?,offset?,limit?})`.
- Alarm mutation: `bms.monitoring.alarms.acknowledge({token,occurrenceId})`.
- Modbus: `Controller.Bms.ModbusServer`, FC4; với
  `base = strId * 1000`, 17 measurement nằm tại `base+1..base+34`, Alarm Active
  Mask tại `base+35` và Alarm Validity Mask tại `base+36`. Chi tiết nằm trong
  `bms-modbus-tcp.md`.

### 3. Contracts

- `bms.monitoring.get` trả `contractVersion=3` và exact source generation,
  sequence, captured time/current measured time, full reference, 17 string
  measurement, per-cell measurement, applied thresholds, active calibration,
  typed mode evidence, direction mapping, mask, active alarms, alarm details và
  quality warning. Provider có nhưng chưa có frame trả `frame:null`.
- `BmsMonitoringSnapshot.calculationSnapshot()` được giữ **nội bộ backend**
  cho `BmsStringDataReader`, nhưng `frame` JSON **không có**
  key `calculationSnapshot`. API chỉ project `measurements` và `cells` cần cho
  FE; không gửi lặp nguyên source snapshot gồm 110 cell. Quyết định payload từ
  version 2 này tiếp tục được giữ trong contract version 3; không thay object
  hoặc provider nội bộ.
- Authentication chạy trước parse/lookup. `BMS_VIEWER` và `BMS_OPERATOR` được
  đọc; chỉ `BMS_OPERATOR` hoặc `PLATFORM_ADMIN` được ACK.
- `offset`, `limit` và `occurrenceId` chỉ nhận JSON integer nằm trong range;
  không truncate số thập phân. Token thiếu, null, sai type hoặc blank đều trả
  security error trước khi parse các field còn lại.
- Alarm list là persisted authoritative lifecycle, gồm trigger frame,
  reference/context/policy và ordered transitions. Limit là `1..200`.
- ACK actor lấy từ authenticated principal username, không nhận actor từ client.
  Kết quả idempotent expose enum của store; ACK không bao giờ tự clear condition
  đang active. Endpoint này được giữ backward-compatible nhưng operational UI
  hiện tại không dùng và automatic-clear lifecycle không phụ thuộc endpoint này.
- Modbus monitoring request capture một frame reference duy nhất. Compact map
  v3 thay thế workbook legacy và v2; 12 alarm dùng đúng enum bit `0..11` trong
  Active Mask và Validity Mask, bits `12..15` luôn bằng `0`.
- API trả null cho unavailable. Modbus dùng sentinel typed đã version hóa; zero
  vẫn là measurement hợp lệ và không được dùng thay unavailable.

### 4. Validation & Error Matrix

| Điều kiện | Kết quả |
| --- | --- |
| Token thiếu/hết hạn | Security error trước provider/DB lookup |
| Role không đủ | Reject read hoặc ACK theo operation |
| Không có provider cho `stringKey` | API error / Modbus illegal address |
| Trùng provider cho cùng `stringKey` | Fail closed; API error / Modbus illegal address, không chọn theo bind order |
| Provider trả frame mang `stringKey` khác identity của provider | Fail closed; API error / Modbus illegal address |
| Provider chưa publish frame | API `frame:null`; phép đo Modbus trả sentinel S32, mặt nạ cảnh báo bằng 0 và thanh ghi tương đối 39 trả số cell đã cấu hình |
| Yêu cầu FC04 chứa địa chỉ sau cell cuối đã cấu hình | Trả lỗi địa chỉ cho cả yêu cầu |
| API frame được publish | `contractVersion=3`; không có key `calculationSnapshot`; `measurements` và `cells` vẫn đầy đủ |
| Measurement null/non-finite/out-of-range | API null; Modbus signed32 sentinel |
| ACK occurrence đã ACK | `ALREADY_ACKNOWLEDGED`, không thêm ACK mới |
| ACK occurrence condition active | `ACKNOWLEDGED_ACTIVE`, occurrence chưa clear |

### 5. Good/Base/Bad Cases

- Good: API và Modbus project cùng 17 measurement và 12 alarm từ một atomic
  frame; API giữ metadata riêng và không serialize `calculationSnapshot`.
- Base: monitoring component đã cấu hình nhưng chưa publish; consumer nhận
  explicit unavailable thay vì value cũ hoặc zero.
- Bad: API serialize nguyên `calculationSnapshot` lặp 110 cell, đọc PostgreSQL
  để dựng live frame, Modbus đọc calculator/TA/TC cho block monitoring mới,
  hoặc ACK nhận username do client gửi.

### 6. Tests Required

- Core map: compact contract v3 catalog, word order, signed positive/negative,
  từng scale measurement, sentinel, đúng thứ tự 12 alarm bit và semantics của
  hai mask active/validity.
- API: assert `contractVersion == 3`, `frame` không có
  `calculationSnapshot`, `measurements` có 17 field và `cells` còn đầy đủ;
  authorization, no-session/no-provider/null frame, alarm list provenance và
  operator ACK actor.
- Cross-consumer: cùng fixture frame phải cho cùng 17 measurement sau decode
  scale và cùng 12 alarm state; metadata identity chỉ thuộc API.
- Live E2E: đối chiếu 17 measurement, signed current, unavailable sentinel và
  hai alarm mask với API từ cùng thời điểm quan sát ổn định.
- J2Mod FC4 test giữ non-default unit ID và compact map v3; build/JAR phải có
  dynamic reference tới monitoring provider và JSON API route component.
- `BmsModbusProcessImageTest` kiểm giàn cấu hình 48 cell chưa có frame.
  Thanh ghi 1038 theo offset FC04 trả 48, các phép đo vẫn trả sentinel
  và bit hợp lệ của cảnh báo bằng 0.

### 7. Wrong vs Correct

#### Wrong

```java
var snapshot = calculator.latestSnapshot();
return calculateMonitoringAgain(snapshot);
// Hoặc: json.add("calculationSnapshot", gson.toJsonTree(frame.calculationSnapshot()));
```

#### Correct

```java
var frame = provider.latestFrame(); // capture exactly once
return BmsMonitoringModbusMap.registers(frame);
// API chỉ project những field monitoring cần cho client;
// reader nội bộ vẫn có thể dùng frame.calculationSnapshot().
```

## Tổng hợp String SoC và String SoH (2026-10-26)

### 1. Phạm vi

User yêu cầu String SoC là trung bình, giữ nguyên String SoH. Áp dụng ở
calculator và khi Monitoring phải tính lại từ tập cell còn mới. Không đổi
thuật toán estimator của từng cell hay dùng LEGACY như cách đổi aggregation.

### 2. Chữ ký

- `StringEstimatorAggregation.averageValid(Double[] values)`.
- `aggregateStringEstimate(..., boolean soc)` chọn average cho SoC.
- Snapshot SoC provenance ở AUTO/BASELINE_V1 dùng `method=CELL_AVERAGE`;
  LEGACY giữ nhãn `LEGACY_AGGREGATE` hiện có.

### 3. Hợp đồng

- Chỉ SoC hữu hạn của cell `FRESH` tham gia phép tính. Bỏ null, NaN, infinity,
  RETAINED và stale. Mẫu số là số cell tham gia, không phải configuredCellCount.
- Không còn giá trị hợp lệ thì String SoC là null, không trả 0 hoặc giữ trung bình cũ.
- Full snapshot, TC channel và UI/API lấy SoC đã tổng hợp ở calculator. Monitoring
  partial/stale frame tính lại trung bình từ cell hợp lệ của chính frame.
- SoH không đổi: AUTO/BASELINE_V1 lấy minimum hợp lệ; LEGACY giữ hành vi cũ.
- SoC average không mượn provenance của một cell dù giá trị trung bình tình cờ
  bằng cell đó. Kiểm tra từng trường metadata riêng: state không đồng nhất dùng
  `MIXED_ESTIMATORS`, quality không đồng nhất dùng `ESTIMATED`, reference không
  đồng nhất dùng null; trường còn đồng nhất được giữ.

### 4. Ma trận dữ liệu

| Đầu vào SoC | Kết quả |
| --- | --- |
| 60, 80, 100 đều FRESH | 80 |
| 60 FRESH, 80 FRESH, 5 RETAINED | 70 |
| Không còn SoC FRESH hữu hạn | null |
| 0 FRESH, 100 FRESH | 50, không loại SoC bằng 0 |

### 5. Trường hợp đúng/cơ bản/sai

Đúng: frame thiếu cell lấy trung bình số cell thực sự mới và có SoC hợp lệ.
Cơ bản: mọi cell mới thì dùng toàn bộ SoC cell. Sai: chỉ sửa UI, chia cho tổng
số cell cấu hình hoặc để Monitoring partial tiếp tục lấy minimum.

### 6. Kiểm thử

- Average khác minimum ở AUTO/BASELINE_V1; LEGACY vẫn average.
- SoH baseline minimum và legacy behavior giữ nguyên.
- Thiếu cell, retained/stale, null/NaN/infinity, all-invalid và SoC bằng 0.
- Provenance không khớp nhầm cell có giá trị bằng average; shared/mixed metadata.
- Monitoring partial/stale trả average SoC và giữ nguyên SoH.

### 7. Sai và đúng

Sai: dùng `minimumValid` cho cả SoC lẫn SoH trong baseline-aware branch.
Đúng: SoC dùng `averageValid`; SoH giữ nhánh aggregation hiện có.

### Nguồn thử nghiệm của Alarm trên PostgreSQL R3 v12

- Đọc cùng nguồn với Asset theo giàn. Chọn sự kiện Initial Baseline hoặc sáu
  tháng đã hoàn tất và được duyệt gần nhất trước khi đọc kết quả Float, theo
  thời điểm duyệt. Đọc mẫu Float cuối hợp lệ của lần chạy thuộc sự kiện đó.
- Ngưỡng nội trở ưu tiên Ri của đúng cell. Nếu không có Ri tham chiếu dùng
  được trên cả string, áp dụng quy tắc trung bình live ở trên. Ngưỡng dòng
  Float dùng độ lớn dòng tại mẫu Float đã lưu và trả `INVALID` khi thiếu mẫu.
- Nhận diện chế độ Float dùng điện áp Float từ cùng nguồn. Nếu thiếu giá trị
  này, dùng điện áp Float cấu hình của giàn để nhận diện chế độ.
- Chuẩn dung lượng dùng cho bộ ước tính vẫn là lựa chọn riêng. Đổi chuẩn dung
  lượng không đổi nguồn số đo thử nghiệm của Alarm.
- Khi phát cảnh báo dựa trên mẫu Float, `alarm_occurrence.trigger_reference_sample_id`
  liên kết `measurement_use(id)`. API đọc ID mẫu và sự kiện nguồn từ liên kết
  này. Giá trị, ngưỡng và nguồn đã lưu thuộc lần phát đó; bản ghi cũ trước
  migration có thể thiếu ID mẫu.


## Sensor Module Failure: một incident, nhiều module (R3 v13)

- Mỗi atomic calculation frame là nguồn của một tập module lỗi. Không nhóm
  dựa trên timestamp gần nhau. Trong cùng string, một đợt lỗi liên tục tạo
  một occurrence `SENSOR_MODULE_FAILURE` subject `STRING`, thay vì một
  occurrence mới cho từng cell. String khác vẫn độc lập.
- `affectedCellIndices` là hợp các module từng ảnh hưởng trong incident;
  `currentAffectedCellIndices` là tập của batch vật lý mới nhất;
  `triggerAffectedCellIndices` bất biến theo lần raise. Transition có
  `affectedCellIndices` chụp tập tại transition.
- Partial recovery không clear alarm khi còn module lỗi. Clear dùng số mẫu
  chung của processor (mặc định 1). Khi cần nhiều mẫu, lần poll lặp hoặc
  publication của cùng một lần đo không tăng bộ đếm.
- Migration `013-r3-sensor-batch-evidence.sql` thêm ba cột array vào
  `alarm_occurrence`, một cột array vào `alarm_transition`; vẫn 29 bảng.
  Migration giữ nguyên ID và lifecycle của history cũ, bổ sung module đã biết
  cho legacy cell occurrence. Không xóa/gộp lại lịch sử audit.
- Legacy cell state INACTIVE không được raise lại sau nâng cấp. Legacy đang
  active được xử lý phục hồi bình thường, tránh alarm bị mắc kẹt.
- API lọc cell phải xét membership của incident cùng fallback cell_index cũ;
  Graph/FE không tự suy diễn batch từ thời gian.
- Kiểm chứng: test PG thật đi qua process/list với nhiều module cùng batch,
  đổi tập module, recovery/replay, incident mới, khác string, legacy state;
  migration replay giữ version 13 và 29 bảng. Fixture phải là DB riêng.

## Bản đồ thanh ghi Modbus v8

- Gộp tín hiệu mất liên lạc toàn bộ bộ thu thập vào bit 12 của hai mặt nạ cảnh báo. Các bit 0–11 vẫn ánh xạ cảnh báo BMS hiện có.
- API bản đồ Modbus trả `version = 8` và công bố bit 12 trong `alarmBits`. Hai thuộc tính `stringSiStateRelativeAddress` và `stringSiValidityRelativeAddress` được bỏ.
- Với string 1, 1035 và 1036 là mặt nạ trạng thái và hợp lệ. Các địa chỉ 1037–1038 được dành trống và trả 0 khi đọc FC04. Số cell ở 1039 và khối cell đầu tiên ở 1040. Offset FC04 bằng địa chỉ tham chiếu trừ 1.
- Bit 12 hợp lệ và bật khi snapshot còn hiệu lực xác nhận TC và tất cả TA cấu hình đều lỗi giao tiếp. Bit hợp lệ và tắt khi có dữ liệu TC hoặc TA mới. Nếu chưa đủ bằng chứng, cả hai bit đều bằng 0. Quy tắc giới hạn dải cell của FC04 vẫn áp dụng.
- Một TA lỗi trong khi TC vẫn đọc được có thể bật bit 11, đồng thời bit 12 hợp lệ và tắt. Một frame hết hạn không cung cấp kết luận về bit 12.
- Kiểm thử API công bố đúng bit 12 và loại hai thuộc tính cũ. Kiểm thử FC04 đọc liền dải qua hai địa chỉ trống, kiểm vị trí số cell và phân biệt mất liên lạc toàn bộ, còn liên lạc và chưa xác định.
- Khi giải mã mặt nạ, chỉ xét trạng thái sau khi đã kiểm bit hợp lệ tương ứng. Địa chỉ trống giữ vị trí khối cell cho các bộ đọc theo dải cố định.

## Cấu hình và chẩn đoán Alarm Processor

### 1. Phạm vi

Một cấu hình cho toàn thiết bị. Ngưỡng trigger vẫn thuộc policy của từng string.

### 2. Giao diện

Các phương thức JSON-RPC sau dùng tiền tố `bms.monitoring.alarmProcessor.`
và yêu cầu session của `PLATFORM_ADMIN`.

| Phương thức | Tham số ngoài `token` |
| --- | --- |
| `get` | Không có |
| `update` | `settings` có `enabled`, `pollSeconds`, `clearSamples` và 11 trường biên trong `AlarmProcessorSettings.Margin` |
| `setDebugLogging` | `enabled` kiểu boolean |

### 3. Hợp đồng

- ConfigAdmin lưu vào PID `Bms.Monitoring.Alarms`. GET không tạo cấu hình. Khi
  chưa có bản lưu, đọc mặc định từ cấu hình thành phần. Lưu settings giữ cờ
  log hiện có; lưu cờ log giữ các trường lifecycle. Không cần migration DB.
- Cả ba phương thức trả cấu hình lưu dạng phẳng, `debugLoggingEnabled`,
  `applied`, `running`, `databaseAvailable` và `providerCount`.
  `applied` cho biết cấu hình lưu khớp cấu hình executor hiện dùng. Có
  executor chưa đồng nghĩa đã nhận được frame hoặc đã ghi được alarm.
- Log chẩn đoán mặc định tắt. Khi bật, journal ghi dòng `BMS alarm debug`
  về trạng thái nguồn và quyết định đánh giá. Log định kỳ giới hạn tần suất
  theo string và chỉ lấy tối đa sáu chi tiết cấp cell mỗi lần. Các lỗi vận
  hành vẫn được ghi theo mức log hiện có.

### 4. Kiểm tra

| Tình huống | Kết quả |
| --- | --- |
| Thiếu session, hết session hoặc thiếu quyền | Từ chối trước khi đọc hoặc ghi cấu hình |
| `pollSeconds` hoặc `clearSamples` không phải số nguyên dương | Từ chối lưu |
| Biên âm, không hữu hạn hoặc sai kiểu | Từ chối lưu |
| ConfigAdmin đã lưu nhưng executor cũ còn chạy | Trả `applied: false` để UI đọc lại |
| Felix lưu `enabled=false` cùng trường khác sai | Dừng executor, giữ các giá trị hiệu lực gần nhất để báo trạng thái |

### 5. Ví dụ

Với mẫu mới 240,8 V và ngưỡng lưu thay đổi từ 210 lên 242 V, publisher phát
lại mẫu còn hợp lệ theo ngưỡng 242 V. Khi dùng biên 0 và một mẫu clear, alarm
đóng và giữ riêng hai ngưỡng trong lịch sử. Lúc mất dữ liệu hoặc thiếu
tham chiếu, log nêu trạng thái chờ hoặc tạm dừng; occurrence còn mở.

### 6. Kiểm thử

Kiểm tra quyền admin, giá trị nhập, readback pending/applied, hai thao tác
lưu độc lập và publisher phát lại mẫu khi đổi policy. Kiểm tra log chẩn đoán
tắt theo mặc định và giữ nguyên kết quả lifecycle khi bật.

### 7. Cách áp dụng

Sau khi lưu, UI đọc trạng thái đã áp dụng của processor. Việc gọi thành
công ConfigAdmin chỉ xác nhận cấu hình đã lưu.
