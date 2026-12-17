# Protocol Bridge Boundaries

## Scope

These rules apply to Modbus, IEC 62056-21, DLMS/COSEM, and EDMI protocol bundles under `platform/protocols`, and to meter bundles under `apps/profile-meter/meters`.

## Ownership rules

1. **One owner for a physical port.** The bridge owns port open/close, reconnect, serial settings, and the only worker that schedules traffic on that port.
2. **One atomic protocol session at a time.** A sign-on, authentication, request sequence, response parsing, and sign-off must not interleave with another component on the same port.
3. **Components register work.** Each meter component registers its protocol/task definitions with the bridge by component ID and removes them when deactivated.
4. **One-shot operations use the same queue.** Console, JSON-RPC, and diagnostic reads must pass through the bridge worker and must not bypass scheduled traffic.
5. **The worker enforces fairness.** A bounded burst of one-shot work is allowed, but recurring work from other components must not starve.

## Generic protocol versus meter model

The protocol bridge may know framing, transport state, association/session lifecycle, retries, timeouts, and generic read/write operations. It must not own the list of addresses that define a specific meter model.

| Layer | Owns |
|---|---|
| Bridge/worker | physical port, serialization, queueing, lifecycle, retries, protocol session |
| Protocol task | generic operation over typed definitions supplied by a component |
| Meter model | OBIS codes, IEC native register addresses, EDMI register IDs, profile channel layout, scaling, units, semantic channel mapping |
| Application/service | persistence, aggregation, business workflow, API presentation |

## Protocol-specific rules

### IEC 62056-21

- The bridge implements IEC sign-on, mode/baud negotiation, frame boundaries, BCC validation, session state, and port scheduling.
- A1700 code owns the Elster identity expectations, P0/P2 authentication behavior, password/challenge configuration, R1/W1 register semantics, register map, and payload decoding.
- The A1700 component must not create a `ScheduledExecutorService`; it registers recurring and one-shot tasks with the IEC bridge worker.

### DLMS/COSEM

- The bridge implements connection/association, security/session state, generic object reads, selective access, profile reads, and transport scheduling.
- Each meter model supplies typed point, billing, and profile definitions. The bridge must not contain a fixed billing OBIS catalog.
- Association-view discovery may validate or inspect a model definition; discovery must not silently define business semantics.

### EDMI

- The bridge implements the native EDMI session and generic register/profile operations.
- EDMI uses vendor register IDs and survey-channel layouts rather than OBIS codes. Those definitions belong to an EDMI meter model.
- Database SQL, billing-field positions, and application persistence must remain outside the protocol bridge.

### Modbus reference pattern

Use the existing Modbus relationship as the architectural reference: components define register elements/tasks, register a protocol with a physical bridge, and the bridge worker aggregates protocols by component. Do not copy Modbus cycle timing where a session protocol requires a complete login/read/logout transaction.

### BMS batch Modbus

Theo quyết định19/11/2026, mỗi BMS bridge có hai role loại trừ nhau: BATTERY hoặc IO, trên cùng worker/cổng. Các quy tắc batch dưới đây áp dụng ở BATTERY. IO được đánh dấu bằng `BmsModbusAuxiliaryComponent`, chỉ chạy khi không có protocol battery; không tạo batch, readiness hoặc calculator ACK. Worker từ chối mixed registration. Chuyển liên kết I/O không tạo/xóa/disable bridge; unregister theo protocol token và fence task cũ. Contract chi tiết: [Module I/O](./bms-io-module.md).

- `Bridge.BmsModbus.Serial` thuộc bundle BMS riêng; mỗi instance sở hữu đúng một port và một worker. TA/TC vẫn đăng ký `ModbusProtocol` và channel như trước. `Bridge.Modbus.Serial` của meter và app khác giữ worker, retry và timeout cũ.
- Worker BMS chụp danh sách component ở đầu batch, thử từng read task một lần với `responseTimeoutMs` mặc định 100 ms, ghi `SUCCESS`/`FAILED`/`SKIPPED` cho từng source. Trước batch đầy đủ đầu tiên, không bỏ qua source. Chỉ bật backoff sau khi toàn bộ TA/TC được cấu hình trong DB thành công trong cùng batch và lưu mốc vào `bms.first_full_acquisition_batch`. Sau lỗi lần 1–9: thử ở batch kế tiếp; ngay sau lỗi lần 10: chờ 2 batch giữa các lần thử; ngay sau lỗi lần 20: chờ 10 batch giữa các lần thử; thành công reset. Khởi động lại hoặc thay đổi registration yêu cầu batch đầy đủ mới. DB chưa sẵn sàng/lưu thất bại thì tiếp tục đọc mọi source. SQL thuộc BMS service, bridge chỉ gọi contract `BmsFirstFullBatchStore`. Không cắt ngang danh sách theo một `readingDuration` cố định.
- Core Cycle vẫn switch raw channel `nextValue → value` mỗi giây. Worker chỉ đặt marker `pending` sau khi đã đi qua danh sách; bridge công bố marker sau lần process-image switch kế tiếp. Calculator chỉ tính Snapshot cho marker mới và chỉ coi source `SUCCESS` là fresh, rồi ACK marker kể cả khi toàn bộ source lỗi.
- Worker bắt đầu batch kế tiếp ngay sau ACK của Calculator. Trong một batch, timeout đọc phản hồi `responseTimeoutMs` áp dụng cho mỗi request; worker chờ tới khi đủ `responseTimeoutMs` tính từ lúc bắt đầu request, kể cả khi phản hồi thành công hoặc lỗi sớm; sau đó nghỉ thêm `moduleRestMs` rồi mới đọc module kế tiếp. Nếu Core Cycle hoặc Calculator chậm, worker chờ và không ghi đè dữ liệu của batch chưa xử lý. Monitoring/API/Modbus Server chỉ đọc Snapshot đã công bố.
- Một batch chỉ có TC trả lời vẫn cập nhật `capturedAt` nếu có dòng điện hoặc nhiệt độ môi trường mới. Tuổi và chất lượng của từng cell TA tiếp tục tính theo phép đo của chính cell đó. Nếu cả TA và TC đều không có dữ liệu mới, giữ mốc lần cuối có dữ liệu mới để snapshot hết hạn bình thường. `bms.strings.getData` có thể báo `active` khi snapshot hợp lệ còn dữ liệu TC mới dù không có điện áp cell. Điều kiện readiness và giới hạn độ mới vẫn áp dụng.
- Chẩn đoán đọc serial: `batchLogMode=ALL_CELL_RESULTS` ghi một dòng INFO `BMS batch cell result` cho mọi read task TA/TC; `SUMMARY_AND_FAILURES` bỏ dòng per-cell `SUCCESS` ngay trong `BmsModbusBatchWorker` nhưng vẫn ghi từng `FAILED`/`SKIPPED` cùng start/completion của batch. Mặc định khi property vắng là `SUMMARY_AND_FAILURES`. Dòng cell có `bridge`, `generation`, `batchId`, `source`, `address`, `outcome`, `durationMs`, `durationUs` và `error`; `SUCCESS` có `error=none`, `FAILED` ghi loại/lý do lỗi, `SKIPPED` ghi `error=backoff` và thời gian 0 vì không gửi request. Thông báo lỗi được gộp thành một dòng và giới hạn 512 ký tự. Dòng `BMS batch read completed` giữ tổng `success/failed/skipped` và `failedIds`; dùng cùng `(generation,batchId)` để nối các dòng, không giới hạn chẩn đoán ở năm lỗi đầu. Đổi `batchLogMode` chỉ đổi lệnh logger, không đổi request, timeout, nghỉ, channel, marker hoặc Calculator ACK.
- Deployer chỉ migrate ba bridge BMS quản lý `modbus0..2` sang factory mới; giữ ID, đường serial, tham chiếu TA/TC và string. Snapshot transaction phải khôi phục cả file factory cũ và mới khi rollback.

### Đóng gói và nạp cấu hình factory BMS batch

#### 1. Phạm vi

Áp dụng khi thêm/sửa bundle `io.openems.edge.bms.bridge.modbus` hoặc cấu hình `Bridge.BmsModbus.Serial`. Gradle compile thành công chưa chứng minh OSGi có thể tạo bridge.

#### 2. Chữ ký

- Factory PID: `Bridge.BmsModbus.Serial`; component ID ví dụ `modbus0`.
- `bnd.bnd` phải có `Export-Package: io.openems.edge.bms.bridge.modbus.api` và `Private-Package: io.openems.edge.bms.bridge.modbus`.
- Với PID instance `Bridge.BmsModbus.Serial.local-demo`, file ConfigAdmin là `Bridge/BmsModbus/Serial/local-demo.config` dưới `felix.cm.dir`.

#### 3. Hợp đồng cấu hình

File instance cần `service.factoryPid="Bridge.BmsModbus.Serial"`, `service.pid="Bridge.BmsModbus.Serial.local-demo"`, `id="modbus0"`, `portName`, serial settings và `responseTimeoutMs=I"100"` (hoặc giá trị đã cấu hình). Tên file phải là phần cuối của `service.pid` sau đường dẫn chuyển dấu chấm thành dấu `/`. Runtime thử local phải có cấu hình PostgreSQL trỏ tường minh tới database demo/disposable trước khi khởi động; `BmsDatabaseImpl` có mặc định `database=maxiems`.

#### 4. Ma trận xác minh/lỗi

| Điều kiện | Dấu hiệu | Xử lý |
| --- | --- | --- |
| Bundle chỉ có `.api` | Felix báo factory `no config`/không có bridge; TA/TC `unsatisfied (reference)` | Thêm `Private-Package`, build lại bundle |
| Tên file khác suffix của `service.pid` | Factory `no config` dù file hiện diện | Đổi tên file khớp PID |
| Export cùng lượt build module | Executable có thể nhúng bundle cũ | Chạy `resolve.BMSApp` rồi `export.BMSApp --rerun` trong hai lượt riêng; so hash JAR nhúng |
| Thiếu file DB trong demo | Runtime có thể mở mặc định `localhost:5432/maxiems` | Tạo file DB demo/disposable tường minh trước khi chạy |

#### 5. Trường hợp mẫu

- Đúng: `Bridge/BmsModbus/Serial/local-demo.config` khai báo PID `.local-demo`; executable chứa `BridgeBmsModbusSerialImpl.class` và `OSGI-INF/Bridge.BmsModbus.Serial.xml`.
- Cơ sở: TA/TC đăng ký `modbus0`, bridge đọc một batch rồi Calculator và Monitoring công bố snapshot tương ứng.
- Sai: `demo.config` khai báo PID `.local-demo`, hoặc executable chỉ chứa `BmsModbusBatchBridge.class`.

#### 6. Kiểm tra bắt buộc

- Chạy module `check`; kiểm tra JAR module và JAR nhúng chứa implementation, worker và OSGi descriptor. So SHA-256 của JAR nhúng với JAR module sau export.
- Khi chạy demo, kiểm tra Felix instance `Bridge.BmsModbus.Serial` active và log một `batchId` có `read started` → `read completed` → `calculator batch processed` → `monitoring snapshot published`. Một lần local-demo 110 TA + 1 TC cho `success=111`, `failed=0`, `stale=false`; đó là bằng chứng simulator, không thay thế đo appliance thật.

#### 7. Sai/đúng

```text
Sai:  Private-Package vắng mặt; demo.config có service.pid=Bridge.BmsModbus.Serial.local-demo
Đúng: Private-Package: io.openems.edge.bms.bridge.modbus
      local-demo.config có service.pid=Bridge.BmsModbus.Serial.local-demo
```

## Security and diagnostics

- Never log passwords, challenge responses, keys, or complete credential-bearing frames.
- Logs should identify bridge ID, component ID, operation, duration, and sanitized failure state.
- A failure for one component must release the port and allow other registered components to run.

## Review checklist

- Does exactly one worker control each physical port?
- Can any component bypass the bridge queue?
- Are vendor/model addresses present in a generic bridge class?
- Is a complete session protected against interleaving?
- Can a busy component starve another component?
- Are component removal and bridge shutdown deterministic?
- Are credentials absent from logs and exceptions?
# Chẩn đoán TA qua nhiều lượt và log batch

- `bms.tools.maintenance.irScan` nhận `loops` từ 1 đến 10; không truyền thì dùng 1 để giữ tương thích client cũ. Mỗi lượt đọc toàn bộ dải TA theo thứ tự ID bằng register 1..3 và timeout serial mặc định 100 ms, transaction scan không retry nội bộ, chờ 10 giây trước lượt kế tiếp. Bridge polling được tạm dừng trong suốt tác vụ và được khôi phục khi kết thúc.
- `scanResults` giữ danh sách TA trả lời và TA lỗi của từng lượt. `intermittentIds` là TA có cả lần thành công và lần lỗi; `missingIds` cuối cùng chỉ gồm TA không trả lời ở mọi lượt hoàn tất. Tác vụ dừng giữa chừng không kết luận `missingIds` cho các TA chưa được thử đủ lượt.
- Khi service unit BMS đặt `maxiems.bms.batch.log.file`, Core.Logger gắn RollingFile riêng cho logger batch worker và IR scan. File đang ghi là `/var/log/openems/bms-batch.log`, xoay ở 10 MB và giữ tối đa 5 bản cũ. `additivity=true` giữ log ở console/journald và PaxOsgi; cấu hình Logger bằng file XML riêng của operator không bị thay thế.

## Chọn nhịp đọc và cổng bảo trì BMS

- Trong Calibrate TC, `transformerRange` giữ giá trị thanh ghi nguyên 16-bit. `transformerRangeAmps` bằng `transformerRange / 10.0`. UI nhận bước 0,1 A rồi gửi giá trị nguyên bằng số ampe nhân 10. Readback xác thực giá trị thanh ghi.

- Trong `Bridge.BmsModbus.Serial`, timeout, phản hồi thiếu byte và lỗi giao thức vẫn được ghi nhận là lỗi của request. Worker giữ cổng mở và tiếp tục theo lịch polling. `onRequestFailure` đóng kết nối khi driver báo cổng đã đóng, thao tác đọc trả số âm hoặc thao tác ghi gửi thiếu byte. Request kế tiếp sẽ mở lại cổng. Kiểm thử hồi quy cần xác nhận TA không phản hồi và TC trả lời trên cùng kết nối, sau đó xác nhận cổng được mở lại khi driver mất kết nối.

- Bridge batch `Bridge.BmsModbus.Serial` dùng `responseTimeoutMs` mặc định 100 ms, giới hạn 10–10000 ms; đây là timeout nhận phản hồi và thời lượng tối thiểu của mỗi request tính từ lúc bắt đầu. `moduleRestMs` mặc định 0, giới hạn 0–20000 ms; nghỉ sau mỗi request hoàn tất dù thành công hay lỗi. UI `Serial & TCP` có `Batch reading settings` gọi `bms.tools.serial.batchTimingUpdate` để đặt cùng timeout, rest và `batchLogMode` cho `modbus0..2` sau khi xác nhận cả ba là bridge batch; khi ghi lỗi, service thử khôi phục nguyên dictionary cũ gồm cả log mode. Client cũ không gửi `batchLogMode` thì giữ mode hiện tại riêng của từng bridge. Baud rate/đường serial riêng của từng bridge không đổi. Giá trị timeout đã lưu trên bridge hiện hữu được giữ cho đến khi cập nhật. API `bms.tools.serial.list/update` trả và nhận timing cùng log mode cho từng bridge batch; bridge serial legacy không nhận.
- Maintenance `irScan`, `irActivate`, `tc`, `addressChange` nhận `bridgeId` là `modbus0`, `modbus1` hoặc `modbus2`, tương ứng PORT1–PORT3 trên UI. Với tác vụ truy cập phần cứng, service kiểm tra component serial tồn tại, tạm dừng polling trên chính bridge đó, mở cổng độc quyền và khôi phục trạng thái khi xong. ID module và dải quét do người vận hành nhập, không suy ra bridge từ string. Riêng `irScan` dùng `responseTimeoutMs` 10–10000 ms, mặc định 100 ms, cho mỗi request TA; `moduleRestMs` 0–20000 ms nghỉ thêm sau kết quả thành công hoặc lỗi trong mọi loop. Tác vụ bảo trì khác vẫn dùng timeout 1000 ms. Client cũ dùng `stringIndex` ở service vẫn có thể phân giải bridge như trước.

### Phạm vi hiệu chỉnh dòng TC theo string

Quản trị viên đặt **Current offset (A)** trong Battery String Setup khi tạo hoặc sửa string. Dòng âm là xả và dòng dương là sạc. Maintenance → Calibrate TC đọc dòng gốc theo dấu và tiếp tục hỗ trợ thao tác range phần cứng.

#### Chữ ký

- `bms.strings.create` và `bms.strings.update` nhận `tcCurrentOffsetA` tùy chọn trong cùng request cấu hình. API đọc và phản hồi lưu string trả giá trị hiệu lực theo ampere.
- Runtime lưu số đếm có dấu theo bước 0,1 A ở thuộc tính `tcCurrentOffsetRaw` trong ConfigAdmin của TC. Calculator đọc thuộc tính qua component TC. Migration `016-r3-tc-current-offset.sql` cung cấp ba giá trị cũ theo bridge trong `bms.site`.

#### Hợp đồng dữ liệu

- `currentA = (decodedSignedRaw + offsetRaw) / 10.0`. Snapshot dùng kết quả có dấu cho dashboard, chi tiết string, alarm và SoC. Modbus Server và IEC 104 Server xuất dòng TC gốc trước offset. Dữ liệu TC thiếu hoặc lỗi giữ chất lượng tương ứng.
- Khi string cũ chưa có offset riêng, đọc giá trị hiệu lực từ bridge đã lưu. Khi lưu string, lưu giá trị riêng và giữ nó khi đổi bridge. Giá trị riêng `0` có hiệu lực và vô hiệu hóa bù cho string.
- `Read Current 20s` báo dòng TC gốc đã giải mã dấu và đổi đơn vị sang A. Các RPC bảo trì cũ chỉ truy cập offset legacy theo bridge và không thay giá trị riêng đã lưu.

#### Ma trận kiểm tra

| Đầu vào | Kết quả |
| --- | --- |
| Số hữu hạn từ −3276,7 đến 3276,7 A theo bước 0,1 A | Lưu chính xác theo đơn vị 0,1 A |
| Ngoài phạm vi hoặc sai độ phân giải | Báo lỗi trường offset |
| Cập nhật từ client cũ bỏ trường offset | Giữ offset hiệu lực hiện tại |
| Chưa đọc được offset legacy khi đổi bridge | Cần nhập offset trước khi lưu để giữ hành vi xác định |

#### Trường hợp chuẩn

- TC trả `11` và offset là `−1.1 A`. Dashboard hiển thị `0.0 A` và hai server công bố `1.1 A`.
- Hai string lưu offset khác nhau. Chuyển bridge của một string giữ offset đã lưu của string đó.
- Nhập offset `0.05 A` không thay cấu hình đang chạy.

#### Điểm kiểm thử

Đối chiếu đọc lại sau lưu, chuyển bridge, giá trị legacy, offset 0, thiếu mẫu, dấu dòng cho SoC và giá trị gốc ở server giao thức.

#### Cách áp dụng

Dùng offset từ cấu hình của string cho phép tính snapshot. Tra offset theo bridge chỉ khi chưa có cấu hình riêng. Đổi bridge không được đổi giá trị offset đã lưu.
