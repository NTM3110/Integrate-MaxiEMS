# BMS Modbus Server

- Bundle `apps/shared/modbus-server/io.openems.edge.controller.modbus.server`
  cung cấp `ModbusServer`. Ứng dụng truyền `ProcessImage` riêng, mở TCP hoặc
  Serial RTU và gọi `close()` khi dừng.
- Adapter BMS `ModbusServerImpl` dùng `BmsModbusProcessImage` để giữ bảng
  thanh ghi FC04 và snapshot. Factory PID mới là `Controller.Bms.ModbusServer`.
  Component ID mặc định vẫn là `ctrlBmsModbusTcp0`.

## FC04 v9 và cấu hình cảnh báo tổng hợp

1. **Phạm vi.** Thêm tín hiệu tổng hợp theo chuỗi cho cả TCP và Serial RTU.
2. **API.** `bms.tools.modbusServer.get` trả `dataAlarmTypes` và danh mục
   `registerMap.alarmBits`. `bms.tools.modbusServer.updateAlarmMapping` nhận
   `{dataAlarmTypes: string[]}` và trả trạng thái đã lưu với quyền quản trị.
3. **Thanh ghi.** Bit 13 (`0x2000`) dùng cặp FC04 (35/36) tính từ đầu khối
   chuỗi. Ví dụ `str1` dùng reference 1035/1036, offset 1034/1035. Bit 11
   là Sensor/Module Failure, bit 12 là Collector Communication Loss. Giữ địa
   chỉ và tỉ lệ của v8, kể cả vùng dành trống 37/38.
4. **Kiểm tra đầu vào.** Chấp nhận tên enum của bit 0–10. Từ chối tên lạ,
   trùng lặp và `SENSOR_MODULE_FAILURE` trước khi ghi. Mảng rỗng tắt tín hiệu.
5. **Trạng thái.** Dùng khung giám sát hiện tại của từng chuỗi. Bit trạng thái
   và bit hiệu lực cùng bật khi có cảnh báo được chọn đang hoạt động và hợp lệ.
   Khi tất cả cảnh báo được chọn đều hợp lệ và đều tắt, chỉ bật bit hiệu lực.
   Nếu còn mục chưa đánh giá và chưa có mục đang hoạt động, cả hai bit là 0.
6. **Kiểm thử.** Kiểm tra mặc định chọn cả 11 cảnh báo, lọc cảnh báo đã chọn,
   dữ liệu thiếu, lựa chọn rỗng, từ chối lỗi module và lưu lại qua ConfigAdmin.
7. **Vòng đời.** Lưu mapping cập nhật `dataAlarmMask` trên cấu hình server.
   Controller nhận mask mới cho lần đọc sau. Dùng API mapping riêng để giữ
   transport, listener và quyền sở hữu cổng trong lúc lưu.

## Scenario: Compact string-level input-register contract v3

### 1. Scope / Trigger

- `Controller.Bms.ModbusTcp` exposes one compact read-only register block for
  each configured BMS string.
- The server projects one immutable `BmsMonitoringSnapshot` per FC4 request. It
  does not read TA/TC directly and does not expose per-cell registers.
- Contract v3 replaces the old cell/aggregate map and the v2 per-alarm words.
  There is no compatibility fallback for either earlier mapping.

### 2. Addressing

- Workbook/PLC addresses are one-based; protocol offset is
  `workbookAddress - 1`.
- For `strId = n`, `base = n * 1000`.
- The only mapped addresses are `base+1..base+36`:
  - `base+1..base+34`: 17 measurements, two registers each.
  - `base+35`: Alarm Active Mask.
  - `base+36`: Alarm Validity Mask.
- Examples: str1 `1001..1036`, str2 `2001..2036`, str10 `10001..10036`.
- Only `str1..str10` are valid Modbus string blocks; `str11` and above are
  rejected.
- A request crossing a 1000-address string boundary or touching an address
  outside the 36-word block is illegal. Old v2 addresses `base+37..base+46`
  are therefore rejected.

### 3. Measurement contract

All measurements are signed 32-bit two's-complement in big-endian word order.
The unavailable sentinel is `0x80000000`.

| Relative address | Scale | Unit | Measurement |
| ---: | ---: | --- | --- |
| 1–2 | ×100 | V | Battery Voltage |
| 3–4 | ×100 | V | Midpoint Voltage |
| 5–6 | ×10 | A | Battery Current từ TC trước offset, dương là sạc và âm là xả |
| 7–8 | ×1 | W | Battery Power |
| 9–10 | ×100 | A | Float Current |
| 11–12 | ×1000 | V | Min Cell Voltage |
| 13–14 | ×1000 | V | Max Cell Voltage |
| 15–16 | ×1000 | V | Average Cell Voltage |
| 17–18 | ×1 | µΩ | Max Cell Resistance |
| 19–20 | ×1 | µΩ | Average Cell Resistance |
| 21–22 | ×10 | °C | Ambient Temperature |
| 23–24 | ×10 | °C | Max Cell Temperature |
| 25–26 | ×10 | °C | Average Cell Temperature |
| 27–28 | ×100 | % | Battery SOC |
| 29–30 | ×100 | h | Remaining Discharge Time |
| 31–32 | ×100 | % | Battery SOH |
| 33–34 | ×100 | % | Minimum Cell SOH |

Từ Modbus contract v10, Battery Current dùng mẫu TC gốc trước offset. Điểm
Battery Current của IEC 104 (IOA 1003) dùng cùng mẫu, dưới dạng float đơn
vị A. Dashboard và String Detail tiếp tục dùng dòng TC sau offset. Quy
tắc chất lượng và các giá trị dẫn xuất giữ theo hợp đồng của từng điểm.

### 4. Alarm contract

Relative address `35` is one unsigned 16-bit Alarm Active Mask. Relative address
`36` is one unsigned 16-bit Alarm Validity Mask. For each alarm, validity is one
iff its evaluation is available; active is one iff it is both valid and active.
A missing frame returns both masks as zero. Bits `12..15` are always zero.
Threshold evaluation belongs to `BmsMonitoringEvaluator`; Modbus publishes the
already evaluated state and never recalculates thresholds.

| Bit | Mask | Alarm enum | Meaning |
| ---: | ---: | --- | --- |
| 0 | `0x0001` | `LOW_CELL_VOLTAGE` | Low Cell Voltage Alarm |
| 1 | `0x0002` | `HIGH_CELL_VOLTAGE` | High Cell Voltage Alarm |
| 2 | `0x0004` | `BATTERY_VOLTAGE_LOW` | Battery Voltage Low |
| 3 | `0x0008` | `BATTERY_VOLTAGE_HIGH` | Battery Voltage High |
| 4 | `0x0010` | `CELL_RESISTANCE` | Cell Resistance Alarm |
| 5 | `0x0020` | `CELL_TEMPERATURE` | Cell Temperature Alarm |
| 6 | `0x0040` | `FLOAT_CHARGE_OVERCURRENT` | Float Charge Overcurrent Alarm |
| 7 | `0x0080` | `CHARGE_OVERCURRENT` | Charge Overcurrent Alarm |
| 8 | `0x0100` | `LOW_SOC` | Low SOC Alarm |
| 9 | `0x0200` | `HIGH_AMBIENT_TEMPERATURE` | High Ambient Temperature |
| 10 | `0x0400` | `MIDPOINT_VOLTAGE` | Midpoint Voltage Alarm |
| 11 | `0x0800` | `SENSOR_MODULE_FAILURE` | Sensor/Module Failure |

### 5. Runtime và transport contract

- Factory PID: `Controller.Bms.ModbusServer`. Khi backend khởi động, sao chép
  cấu hình `Controller.Bms.ModbusTcp` sang factory mới nếu chưa có cấu hình đích.
  Giữ giá trị và kiểu dữ liệu. Xóa cấu hình cũ sau khi lưu đích, hoặc giữ cấu
  hình đích đã có để lần khởi động lại không ghi đè cài đặt. Khi dùng
  installer, bước sửa trước startup xử lý file legacy, cấu hình thiếu và
  xung đột trong giao dịch. Xem [hợp đồng triển khai](../integrate-maxiems/backend/bms-deployment.md#phục-hồi-cấu-hình-modbus-server-qua-installer).
- Config: `id`, `enabled`, `transport=TCP|SERIAL_RTU`, `bindAddress` là
  IPv4/IPv6 literal (default `0.0.0.0`), property compatibility `port` (TCP
  default `1502`), `unitId` (1–247), và serial fields chỉ do backend
  copy từ managed bridge. Config cũ thiếu `transport` vẫn là TCP.
- RPC `bms.tools.modbusServer.get/update`; get cần session hợp lệ, update cần
  `PLATFORM_ADMIN`, authenticate trước parse. Browser chỉ gửi `serialPortId`
  exact `modbus0|modbus1|modbus2`, không gửi raw path/format.
- UI không có trường địa chỉ bind. RPC update giữ địa chỉ đã lưu khi thiếu
  `bindAddress` và dùng `0.0.0.0` nếu chưa có địa chỉ. Client RPC vẫn có thể gửi
  địa chỉ IP literal.
- Page `Modbus Server` là BMS-only sidebar item riêng. `Serial & TCP` tiếp tục
  chỉ quản lý outbound master bridges.
- Serial RTU reserve Port 1/2/3 bằng marker namespaced, nhớ/restore trạng thái
  bridge `enabled`. Port có TA/TC/string consumer bị từ chối; string lifecycle
  và serial update cũng từ chối port đang reserved.
- Controller publish runtime state `DISABLED|STARTING|ACTIVE|ERROR` và exact
  error. UI không suy đoán Active từ desired ConfigAdmin state.
- Khi mở listener thất bại, controller đóng đối tượng đã đăng ký với
  j2mod để lần cấu hình sau có thể dùng lại cổng. Controller chỉ đóng listener
  do chính nó tạo và công bố `DISABLED` sau khi đóng thành công.
- FC4 only; FC3 and writes are rejected.
- `BmsMonitoringModbusMap` is the single canonical catalog for address, label,
  type, unit and scale. Docs/tests must consume or verify this catalog rather
  than recreate mapping logic.
- The process image captures the provider map and frame once per request so a
  multi-register read cannot combine two snapshots.

### 6. Validation matrix

| Condition | Result |
| --- | --- |
| Provider for requested `strId` is missing or ambiguous | Illegal address |
| Provider có cấu hình và chưa có frame | Phép đo trả sentinel S32, các mặt nạ cảnh báo bằng 0, thanh ghi tương đối 39 trả `BmsMonitoringSnapshotProvider.configuredCellCount()` |
| FC04 chứa địa chỉ sau cell cuối của giàn | Trả lỗi địa chỉ cho cả yêu cầu. Cell đã cấu hình thiếu dữ liệu vẫn trả sentinel S32. |
| Measurement null, non-finite, out of int32 range, or equals sentinel | `0x80000000` |
| Alarm evaluation unavailable | Validity bit and active bit are both zero |
| Old per-cell/aggregate address outside the compact block | Illegal address |
| Request crosses string boundary or exceeds 125 words | Illegal address |
| FC3/write | Reject without changing BMS state |
| RTU port đang dùng bởi TA/TC/string | Reject và giữ nguyên mọi config |
| String/serial update chọn port đang reserved | Reject |
| ConfigAdmin mutation giữa chừng lỗi | Restore server/bridge snapshots |

### 7. Tests required

- Assert all 17 catalog entries, addresses, scales, units and signed-32 order.
- Assert all 12 alarm bits exactly match stable alarm bit order and upper bits
  stay zero.
- Assert str1, str2 and str10 address translation with a 1000-address stride.
- Assert signed negative values, rounding, sentinel behavior and one-frame
  atomic reads.
- Assert old per-cell ranges, old aggregates, holes and cross-string reads are
  rejected when they are not a compact block for a configured string.
