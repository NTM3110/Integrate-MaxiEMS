# Cấu hình kết nối và IEC 104 slave cho BMS

## Mục tiêu và phạm vi

- Trang Serial & TCP hiển thị và chỉnh sửa cấu hình kết nối hiện có. Mỗi bridge giữ cấu hình giao thức và thông số Serial hoặc TCP. Thiết bị chọn trực tiếp bridge tương thích.
- Giữ cấu hình, ID bridge và liên kết battery string Modbus đã lưu, kể cả sau reboot.
- Thêm IEC 104 slave chỉ đọc và trang cấu hình trong BMS để SCADA lấy số đo cấp string và cảnh báo.
- Hoãn IEC 104 master cho BMS.

## Nghiệm thu

- Battery String Setup chọn trực tiếp bridge Modbus Serial hoặc TCP đã cấu hình trong Serial & TCP. Các string cũ tiếp tục đọc qua cùng bridge ID.
- Kiểm tra giữ quyền sở hữu cổng serial giữa Modbus và các tác vụ hiện có.
- Admin bật/tắt IEC 104 slave, cấu hình port lắng nghe, xem trạng thái thực tế và bảng CA/IOA. Giao diện IEC 104 và Modbus không yêu cầu nhập địa chỉ bind. Địa chỉ mặc định là `0.0.0.0` khi chưa có giá trị lưu.
- SCADA thử nghiệm nhận số đo, cảnh báo và chất lượng qua GI, nhận thay đổi giá trị hoặc chất lượng của từng điểm qua Spontaneous và đồng bộ khi kết nối lại. Điểm cảnh báo hợp lệ bật khi cảnh báo phát sinh và tắt khi đã hết.
