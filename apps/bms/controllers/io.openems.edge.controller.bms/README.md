# BMS Modbus Server

`Controller.Bms.ModbusTcp` phục vụ thanh ghi FC4 theo phiên bản 8. Mỗi request
đọc từ một `BmsMonitoringSnapshot` bất biến. `transport` chọn `TCP` hoặc
`SERIAL_RTU`. TCP mặc định lắng nghe trên `0.0.0.0:1502`. Khi dùng RTU,
server lấy cấu hình serial từ cổng được chọn trong PORT1–PORT3.

Địa chỉ trong bảng bắt đầu từ 1. Offset FC4 bằng địa chỉ trừ 1. Với String
`n`, địa chỉ bằng `n * 1000 + địa chỉ tương đối`.

- Địa chỉ tương đối `1..34` chứa 17 phép đo 32-bit có dấu, word cao trước.
  Giá trị đo không khả dụng dùng `0x80000000`.
- `35` và `36` là hai mặt nạ U16 cho trạng thái và khả năng đánh giá cảnh báo.
  Các bit `0..11` theo thứ tự `BmsMonitoringSnapshot.Alarm`. Bit `12` theo dõi
  lỗi giao tiếp của toàn bộ bộ thu thập. Bit trạng thái bật khi snapshot xác
  nhận TC và tất cả TA đều lỗi giao tiếp. Một phép đo TC hoặc TA mới đủ để
  xác nhận vẫn còn giao tiếp. Nếu chưa đủ dữ liệu hoặc snapshot hết hạn,
  bit khả năng đánh giá bằng 0. Các bit `13..15` được dành riêng.
- `37..38` là khoảng trống dành riêng. FC4 trả về 0 ở hai vị trí này để hỗ
  trợ đọc một dải liên tục.
- `39` chứa số cell đã cấu hình. Các khối dữ liệu cell bắt đầu tại `40`, mỗi
  cell dùng 7 thanh ghi.

`BmsMonitoringModbusMap` khai báo danh mục địa chỉ, bit, đơn vị và hệ số
chuyển đổi của Modbus Server.
