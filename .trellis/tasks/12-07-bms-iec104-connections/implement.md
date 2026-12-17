# Trình tự triển khai và kiểm tra

1. Đối chiếu Serial & TCP, Battery String Setup và API hiện có. Chỉnh UI nếu cần để thể hiện thiết bị gán trực tiếp vào bridge, giữ cấu hình, ID và hành vi Modbus đang dùng.
2. Xây dựng IEC 104 slave và bảng điểm từ snapshot. Kiểm thử STARTDT và GI, cảnh báo bật/tắt, chất lượng, kết nối lại và tắt server.
3. Thêm cấu hình slave trên UI, đặt quyền quản trị, trạng thái thực tế và bảng điểm. Thêm dependency và thành phần vào BMSApp.
4. Chạy test backend theo bundle, frontend check/build và kiểm thử hai giao thức trên môi trường demo. Kiểm tra danh sách bundle trong artifact BMSApp.

## Kết quả kiểm tra

- Hai bài kiểm thử TCP j60870 chạy qua trong suite controller. Kiểm tra GI theo CA và GI toàn cục, từ chối CA lạ, giá trị và cờ chất lượng, Spontaneous lúc cảnh báo bật/tắt, kết nối lại và đóng phiên khi server tắt.
- Suite controller và API BMS đạt. Bài kiểm thử `BmsMonitoringModbusMapTest` đạt. Khi chạy toàn bộ suite service, hai ca trong `IrScanResultsTest` lỗi ở bước bắt đầu tác vụ scan IR.
- Frontend `npm run check` 0 lỗi và `npm run build` đạt. Chromium với WebSocket mô phỏng kiểm tra menu, bảng điểm, phân quyền, lưu cấu hình, giữ bản nháp và thử lại sau lỗi bind.
- Đã export `BMSApp.jar` và kiểm tra có j60870 1.7.2, controller và API. Khởi động JAR với PostgreSQL disposable, tạo string qua bridge Modbus nối simulator TA/TC, đối chiếu điện áp/dòng điện trong phản hồi GI với snapshot API. Auth, bật/tắt listener và đóng phiên TCP khi tắt đều đạt.
- Kiểm chứng dùng loopback và simulator. Thiết bị ARM64 và client SCADA của người dùng chưa được kiểm thử.

## Bổ sung dữ liệu từng cell và đầy đủ cảnh báo Modbus

- Giữ CA và IOA cấp string hiện có. Bổ sung toàn bộ tín hiệu của alarm active/validity mask Modbus dưới dạng điểm IEC 104 single point, gồm Collector Communication Loss, Module Missing và Selected Data Alarm.
- Ánh xạ điện áp, điện trở, nhiệt độ và bốn cảnh báo từng cell bằng cùng quy tắc snapshot/quality với Modbus. Tạo điểm cho mọi cell đã cấu hình kể cả khi chưa có dữ liệu. Backend cung cấp `cellIndex` trong bảng điểm, UI có bộ chọn Cell theo String ID.
- Chia ASDU theo kích thước APDU. Kiểm thử General Interrogation với 200 cell và đối chiếu dữ liệu nhiều cell với server demo. Xác nhận lại Modbus vẫn giữ hợp đồng cũ.

## Điều hướng lịch sử số đo và ánh xạ cảnh báo

- Measurement History có mục riêng trong nhóm Monitoring & Operations. Tab thứ hai trong Alarm là Alarm Mapping, chứa cấu hình relay I/O và cấu hình Selected Data Alarm dùng chung cho Modbus bit 13 và IEC 104 IOA 1102.
- Đọc dữ liệu từ demo qua IEC 104 TCP đạt 703 điểm ở giàn 96 cell và 367 điểm ở giàn 48 cell. Chromium kiểm tra danh sách điểm, chuyển giàn/cell và cuộn bảng trên màn hình hẹp.
- Chromium trên demo xác nhận mục Measurement History, vị trí tab Alarm Mapping và các trang kết nối. `npm run check` 0 lỗi với 134 cảnh báo có sẵn. Bản build BMS frontend đạt.
- Nút Alarm Mapping trong I/O Module → Control settings mở trực tiếp tab ánh xạ. Chromium xác nhận nút dùng được khi module tắt, yêu cầu lưu hoặc hủy bản nháp trước khi chuyển và giữ Alarm Monitor khi chọn Alarm từ thanh bên. Frontend check/build và 13 test điều hướng/cảnh báo đạt. 17 ca I/O cũ tham chiếu fixture `slotsDraft` đã lỗi từ trước khi thêm nút.

## Di chuyển factory PID của Modbus Server

- Backend nhận diện cấu hình `Controller.Bms.ModbusTcp` khi khởi động và chuyển sang `Controller.Bms.ModbusServer`, kể cả khi bỏ qua các bản phát hành trung gian. Giữ component ID và kiểu dữ liệu từng giá trị. Cấu hình mới đã lưu luôn được ưu tiên khi chạy lại.
- Deployer sao lưu cấu hình hai factory, gồm tên file Felix dùng `%007e`, và khôi phục khi rollback. Giao dịch không được chốt nếu còn file cấu hình legacy.
- Kiểm thử service/controller, rollback deployer và hai lần khởi động Felix cô lập đều đạt. Sau lần khởi động lại, giá trị mới được giữ và chỉ còn một cấu hình hiện hành.

## Phát giá trị đo thay đổi qua Spontaneous

- So sánh toàn bộ giá trị và chất lượng điểm theo từng IOA. Kiểm thử loopback
  xác nhận COT 3 báo nhiệt độ từ 25 lên 40 °C khi chất lượng giữ nguyên,
  chỉ gửi điểm thay đổi và không gửi lặp ở lần kiểm tra tiếp theo.
- Kiểm thử bảng điểm xác nhận nhiệt độ 25 → 40 → 25 °C đi cùng trạng thái
  OFF → ON → OFF của cảnh báo nhiệt độ cell, cảnh báo nhiệt độ string và
  Selected Data Alarm khi snapshot cho biết cảnh báo đã phát sinh rồi đã hết.
- Hai nhóm kiểm thử Gradle `Iec104ServerTest` và `BmsIec104PointMapTest` đạt.
  Chưa xác minh hành vi hiển thị trên client SCADA của thiết bị đích.

## Số đo trên dashboard và bù dòng TC theo string

- Dashboard bỏ khối String status và hiển thị tám số đo cell trong String Data ở cả chế độ thu gọn và mở rộng. Nút alarm vẫn chọn đúng string. Current dùng dòng có dấu sau bù.
- Battery String Setup nhận offset theo A. Cấu hình TC của string giữ giá trị khi đổi bridge. Cấu hình cũ dùng offset legacy cho đến khi lưu riêng. Calibrate TC đọc dòng trước bù. Modbus Server và IEC 104 Server giữ giá trị dòng trước bù, trong khi tính SoC dùng giá trị sau bù.
- Frontend check/build, render component và các test frontend tập trung đạt. Bộ test frontend toàn bộ vẫn có lỗi fixture `slotsDraft` đã biết từ I/O Module. Kiểm thử Gradle tập trung cho API string, lifecycle, bảo trì TC, snapshot và hai bảng điểm đạt.
