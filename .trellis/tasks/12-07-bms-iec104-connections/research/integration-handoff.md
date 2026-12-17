# Bàn giao triển khai

Người dùng đã duyệt triển khai mô hình thiết bị chọn bridge trực tiếp và IEC 104 slave trên BMS. Phạm vi đã duyệt nằm trong PRD và thiết kế.

- `SerialTcpPage.svelte` và `BatteryStringsPage.svelte` đã gọi API bridge BMS để liệt kê, chỉnh sửa và gán ID. Giữ ID bridge và hợp đồng API cũ cho string đã lưu.
- `ModbusServerImpl` đăng ký động với `BmsMonitoringSnapshotProvider`. Đây là mẫu để IEC 104 lấy snapshot theo string và giữ độc lập với lịch polling TA/TC.
- `BmsMonitoringModbusMap` tính hiệu lực và trạng thái Selected Data Alarm từ snapshot và mask. Nếu tách logic dùng chung, giữ nguyên các trường hợp mask rỗng, cảnh báo chưa đánh giá và cảnh báo đang bật.
- `BmsModbusServerJsonApi` là mẫu xác thực và trả trạng thái cùng bảng điểm ở backend. Dùng `BmsModbusServerPage.svelte` và `navigation.ts` để đối chiếu cách nối route trong frontend.
- Có sẵn j60870 1.7.2 trong workspace. Kiểm tra `BMSApp.bndrun` và danh sách bundle của JAR thực tế khi thêm phụ thuộc.
