# Trang BMS I/O Module

## Phạm vi và điểm vào

Trang dành cho product BMS, kết nối một Lonhand LH-IO404-485 qua onboard
PORT1, PORT2 hoặc PORT3 với bốn digital input và bốn relay. PORT3 là mặc định.
Không cung cấp lựa chọn USB adapter. Frontend chỉ hiển thị configuration/runtime status do
backend trả về; không truy cập serial, tạo Modbus frame hoặc tính OR alarm.

- Page: `maxicom-frontend-updated/src/lib/features/connectivity/IoModulePage.svelte`.
- Typed client: `maxicom-frontend-updated/src/lib/services/bms-io-module.ts`.
- Sidebar item `io-module` trong nhóm Connectivity của `src/lib/navigation.ts`.
- `static/config/device-config.bms.example.json` phải bật item; đây cũng là
  profile đầu vào cho dev BMS và payload release.
- `src/lib/device-config.ts` loại item khỏi RTS/unified; chỉ thêm sidebar item
  không đủ nếu quên profile hoặc product guard.
- `src/routes/+page.svelte` render page theo activeItem và truyền
  `canConfigure={canAdministerBms}`. Không thêm item vào administratorItems:
  user đăng nhập được xem trạng thái, chỉ admin được sửa/test.

## API và giải mã

Các wrapper tái sử dụng `bmsRpc`, nên vẫn dùng platform token/session handling
hiện có. Không gọi Felix management hoặc helper trực tiếp từ FE.

| Thao tác | Method | Params ngoài token |
| --- | --- | --- |
| Đọc | `bms.ioModule.get` | Không có command field |
| Lưu config | `bms.ioModule.save` | `expectedVersion`, `config` không có version |
| Chuyển mode | `bms.ioModule.setMode` | `mode`, `expectedModeVersion` |
| Ghi relay | `bms.ioModule.setOutput` | `channel`, `value`, `expectedModeVersion` |

Tất cả trả envelope `config`, `status`, `ports`, `strings`, `dataAlarmTypes`.
SetOutput còn yêu cầu `accepted: true`; accepted không phải confirmed. Client
không retry mutation tự động khi timeout hoặc lỗi, vì thiết bị có thể đã nhận.

`decodeIoEnvelope` kiểm enum, integer/version, hai slot, bốn channel độc nhất
1..4 cho DI/DO và nullable fields đúng kiểu. Thiếu bit, bit dạng số, mode lạ
hoặc thiếu channel là lỗi, không được chuyển thành OFF. Backend cần serialize
null tường minh cho các field nullable trong contract của task.

## Configuration và alarm mapping

- Mặc định form disabled, unitId254, 9600 baud, dataBits8, parityNONE,
  stopBitsONE. Khi GET thành công, config backend là nguồn authoritative.
- PORT3 mặc định được backend phân giải từ đường port đã cấu hình cho modbus2;
  FE không tự đặt `/dev/ttyS9` hoặc suy ra đường serial theo nhãn PORT. Draft
  trước GET không tạo kết nối giả. Nếu backend dùng đường khác cho PORT3,
  frontend giữ nguyên giá trị đó khi đọc và Save.
- Address có thể sửa 1..254. UI nói rõ 254 dành cho một module trên bus; việc
  Save thay tham số kết nối BMS, không reprogram địa chỉ/baud của phần cứng.
- Serial choices chỉ là ba DTO PORT1/PORT2/PORT3 do backend cung cấp cùng trạng
  thái ownership/reservation. Không thêm scan USB hoặc bộ lọc/map path riêng
  ở FE. Giữ selected port dù không còn khả dụng; không tự suy ra free port từ
  việc bridge battery có hay không có dữ liệu. Backend quyết định port được
  reserve/release và từ chối xung đột trước thao tác I/O.
- Cấu hình ánh xạ relay nằm trong Alarm → Alarm Mapping. Trang I/O Module
  chứa cấu hình kết nối, trạng thái, chế độ và điều khiển relay thủ công.
- Nút Alarm Mapping trong Control settings mở trực tiếp tab ánh xạ nếu mục
  Alarm có trong thanh điều hướng. Nút dùng được khi module tắt và khi người
  dùng chỉ có quyền xem. Lưu hoặc hủy thay đổi I/O trước khi chuyển trang.
- Hai slot chọn hai string khác nhau, cho phép Not assigned và hiển thị rõ
  string đã mất khỏi cấu hình. Port ownership và validation cuối nằm ở backend.
- Mỗi slot có checkbox các dataAlarmTypes do backend cho phép; nhãn tái dùng
  `monitoringLabel`. Sensor failure được hiển thị cố định, tách khỏi checkbox.
- Mapping cố định: DO1 slot1 data, DO2 slot1 sensor, DO3 slot2 data, DO4 slot2
  sensor. FE không suy ra desired output từ checkbox hoặc active alarm list.

## State, polling và concurrency

- Poll 2 giây, tối đa một poll đang chạy; không phát poll mới trong mutation.
- Draft copy riêng với config baseline/version. Poll vẫn cập nhật status nhưng
  không ghi đè draft dirty. Save dùng version của chính draft; backend từ chối
  stale version thay vì FE âm thầm ghi đè config mới.
- Mỗi request có generation. Bắt đầu mutation hoặc unmount làm response poll
  cũ hết hiệu lực; response muộn không được đưa mode/status về trạng thái cũ.
- Pending ngăn Save/mode/relay double submission; chỉ apply response mutation
  authoritative, không đổi mode hoặc actual relay trước khi có phản hồi.
- Readback bit null hoặc connection khác ONLINE hiển thị Unknown. Poll lỗi
  cũng làm cached actual không còn được hiển thị như giá trị live. Requested,
  pending và confirmed hiển thị riêng; FC5 acknowledgement không thành ON/OFF
  đã xác nhận. Backend chịu trách nhiệm freshness và post-write FC1 readback.
- GET lỗi không tạo configuration giả để vận hành relay. Nếu chưa có envelope,
  page báo trạng thái không khả dụng và cho Refresh.

## Auto và Manual Test

Admin mở in-app HTML dialog trước khi vào Manual Test. Dialog nêu rõ automatic
alarm control của cả bốn relay sẽ ngừng, kể cả output đang có alarm active;
Cancel không phát RPC. Không dùng browser-native confirm cho flow mới này.

Manual Test cho ON/OFF explicit từng relay khi backend online và actual known.
Automatic output chỉ tiếp tục khi admin chọn Auto; không có timeout tự ép về
Auto và FE không đổi mode khi rời page. Backend restart trở về Auto theo contract.
Khi chọn Auto, UI nói rõ cần xem readback để biết khi nào outputs đồng bộ.

`idleReturnBlocked()` trả true khi pending, draft dirty, dialog mở hoặc mode
MANUAL_TEST. Vì vậy idle return không tự đưa user khỏi trang trong lúc test;
điều hướng chủ động vẫn theo shell hiện hữu. Dialog focus-trapped bằng
`showModal`, có Cancel/Enable, và không đóng bằng Escape khi request pending.

Quyền FE chỉ là presentation: mọi handler kiểm canConfigure/pending và điều
kiện runtime; endpoint backend luôn phải kiểm platform session/admin trước
parse command. Không dùng username để suy ra quyền.

## Kiểm thử và lỗi cần tránh

- `node tests/io-module.test.mjs` chạy decoder, RPC wrapper, actual Svelte
  handler và navigation/profile filtering; không kiểm bằng source-string snapshot.
- Giữ các hồi quy session recovery và kiosk restart khi sửa client API chung.
- `npm run check` và `MAXICOM_DEVICE_PROFILE=bms npm run build` phải chạy trên
  snapshot /tmp riêng để không tranh `.svelte-kit` với Vite dev đang hoạt động.
- Không coi handler tests là browser focus/layout acceptance; ghi riêng những
  viewport/dialog cases thực sự đã chạy. Không bấm relay thật trong UI QA nếu
  chỉ được giao implement/test bằng simulator.
- Sai: optimistic set actual=true sau accepted, missing bit thành false,
  bỏ modeVersion, poll đè draft, lưu Manual Test bằng localStorage hoặc
  tự mở một serial connection từ GET/status.

Đối chiếu backend protocol/ownership tại
`.trellis/spec/integrate-maxiems/backend/protocol-bridge-boundaries.md` và
task `.trellis/tasks/11-18-lonhand-io-alarm-outputs/api-contract.md`.
