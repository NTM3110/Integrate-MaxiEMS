# Thiết kế

## Liên kết thiết bị

Component thiết bị tham chiếu trực tiếp ID bridge giao thức. Bridge giữ thông số kết nối và sở hữu phiên TCP hoặc tty. Ví dụ TA/TC của một string tham chiếu bridge Modbus RTU `modbus1`; cấu hình bridge giữ device path, baud rate và parity. Cấu hình Modbus TCP giữ host/IP và port đích. Dùng ConfigAdmin và API bridge hiện có, giữ nguyên định danh và cơ chế giữ cổng.

## IEC 104 slave

Server quản lý một TCP listener với bind IP và port cục bộ. SCADA chủ động kết nối. Controller server lấy dữ liệu từ `BmsMonitoringSnapshotProvider`, ánh xạ số đo cấp string, Module Missing và Selected Data Alarm sang CA, IOA và Type ID. Bảng điểm hiển thị qua UI. Nếu Selected Data Alarm xuất hiện trên hai giao thức, dùng chung quy tắc xác định trạng thái và hiệu lực.

GI dùng một snapshot cho mỗi string trong yêu cầu. Spontaneous gửi từng điểm có giá trị hoặc chất lượng thay đổi, gồm cả số đo float cấp string và cấp cell. Cảnh báo hợp lệ dùng ON khi đang hoạt động và OFF khi đã hết hoặc chưa xuất hiện. Mất snapshot phải phản ánh qua cờ chất lượng. API quản trị đọc cấu hình, cập nhật và trả trạng thái listener thực tế. Khi tắt server, đóng listener và session đang mở. Đóng gói controller và j60870 vào BMSApp.
