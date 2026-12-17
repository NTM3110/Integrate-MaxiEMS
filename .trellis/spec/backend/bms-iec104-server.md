# IEC 104 Server của BMS

## 1. Phạm vi

BMS phục vụ vai trò IEC 104 controlled station qua TCP để SCADA đọc số đo và cảnh báo cấp string và cấp cell. Trang Serial & TCP và Battery String Setup giữ liên kết trực tiếp đến bridge Modbus hiện có. IEC 104 master không thuộc tính năng này.

Bundle `apps/shared/iec-104-server/io.openems.edge.controller.iec104.server`
cung cấp `Iec104Server` cho các ứng dụng. Bên gọi cung cấp snapshot điểm theo
Common Address và tự quyết định khi gọi `publishChanges()`. Adapter BMS giữ
bảng ánh xạ, PID và lịch phát hiện thay đổi của BMS.

## 2. RPC và cấu hình

- `bms.tools.iec104Server.get({token})` yêu cầu phiên BMS hợp lệ.
- `bms.tools.iec104Server.update({token, enabled, tcpPort, bindAddress?})` yêu cầu `PLATFORM_ADMIN`, lưu qua ConfigAdmin PID `Controller.Bms.Iec104Server`. UI chỉ gửi trạng thái bật/tắt và port. Khi thiếu `bindAddress`, giữ cấu hình đã lưu, hoặc dùng mặc định khi chưa có cấu hình.
- Cả hai trả cấu hình đã lưu, `status`, `clientCount`, `pointMap` và `error` nếu có. Mỗi điểm có `commonAddress`, `stringKey`, `ioa`, `typeId`, `label`, `unit`. Điểm cấp cell có thêm `cellIndex` bắt đầu từ 1.

## 3. Hợp đồng runtime và bảng điểm

- Mặc định tắt, bind `0.0.0.0:2404` khi được bật mà chưa có địa chỉ lưu. Listener nhận tối đa bốn kết nối. Tắt hoặc đổi cấu hình listener đóng cả socket đang nghe và các kết nối cũ.
- Common Address là số của string, ví dụ `str2 → CA=2`. Với mỗi CA, IOA 1001–1017 là 17 số đo cấp string đã có trong danh mục Modbus, theo cùng thứ tự và dùng đơn vị kỹ thuật kiểu `M_ME_NC_1` (13). IOA 1101 là Module Missing, IOA 1102 là Selected Data Alarm, cùng kiểu `M_SP_NA_1` (1).
- Bảng điểm cấp string có 14 cảnh báo. IOA 1110–1120 ứng với bit 0–10 của Modbus. IOA 1101 ứng với bit 11 (Module Missing), IOA 1122 ứng với bit 12 (Collector Communication Loss), và IOA 1102 ứng với bit 13 (Selected Data Alarm). Mỗi điểm mang giá trị active và cờ IV tương ứng trạng thái valid.
- Mỗi cell đã cấu hình có bảy điểm. Tính `base = 2000 + (cellIndex - 1) × 10`. Offset 0–2 lần lượt là điện áp (V), điện trở (µΩ) và nhiệt độ (°C), dùng type 13. Offset 3–6 lần lượt là điện áp thấp, điện áp cao, điện trở và nhiệt độ, dùng type 1. Dùng cùng điều kiện active/valid như Modbus. Thiếu snapshot hoặc dữ liệu cell hiện hành giữ nguyên địa chỉ điểm và báo chất lượng không hợp lệ.
- Selected Data Alarm dùng cùng quy tắc active/valid của Modbus. Khi có runtime Modbus server, dùng mask của runtime đó. Nếu chưa có, chọn mặc định toàn bộ nhóm data alarm.
- Khi nhận GI (`C_IC_NA_1`, QOI 20), chụp một snapshot cho mỗi string trong yêu cầu. Trả activation confirmation, số đo và cảnh báo với COT 20, rồi activation termination. Chia các điểm qua nhiều ASDU khi vượt giới hạn kích thước bản tin. CA 65535 trả chuỗi phản hồi riêng cho từng CA có cấu hình.
- Điểm cảnh báo hợp lệ có giá trị ON (SPI = 1) khi cảnh báo đang hoạt động và OFF (SPI = 0) khi đã hết hoặc chưa xuất hiện. Cờ IV và NT biểu diễn chất lượng riêng với giá trị cảnh báo.
- Sau STARTDT, kiểm tra snapshot khoảng mỗi giây và gửi các điểm có thay đổi qua Spontaneous (COT 3). So sánh giá trị gửi của mọi điểm, gồm cả số thực cấp string và cấp cell, cùng các cờ chất lượng. Các điểm giữ nguyên giá trị và chất lượng không phát lại sau lần đồng bộ đầu tiên. Mọi số đo thiếu, không hữu hạn, snapshot stale/quá tuổi hoặc nguồn retained phải unavailable: wire placeholder0, IV=true; NT=true khi snapshot stale/quá tuổi hoặc nguồn retained. Không trả số đo retained với NT đơn lẻ. Số0fresh hữu hạn vẫn hợp lệ. Cờ chất lượng cảnh báo giữ hợp đồng riêng. GI sau khi kết nối lại đồng bộ trạng thái hiện tại.
- Bản `BMSApp` đóng gói controller và thư viện j60870 1.7.2.

## 4. Xác thực và lỗi

| Trường hợp | Kết quả |
|---|---|
| Phiên thiếu hoặc hết hạn | RPC từ chối |
| Viewer cập nhật cấu hình | RPC từ chối |
| IP chưa đúng literal hoặc port ngoài 1–65535 | RPC từ chối trước khi lưu |
| ConfigAdmin chưa áp dụng cấu hình mới | Trạng thái `STARTING` |
| Đã bật nhưng bind thất bại | Trạng thái `ERROR` với lý do. Admin có thể thử lại cấu hình đã lưu |
| Không có CA được yêu cầu | Phản hồi âm với COT unknown common address |
| Lệnh điều khiển hoặc loại ASDU chưa hỗ trợ | Phản hồi âm, không thay đổi BMS |

## 5. Ví dụ

- Tốt. `str1` có thể trả điện áp ở CA 1, IOA 1001 và Module Missing ở CA 1, IOA 1101 trong cùng một GI.
- Mặc định. Chưa bật server thì API trả `DISABLED`, cấu hình mặc định vẫn hiển thị.
- Lỗi. Trùng cổng trả `ERROR`. UI giữ cấu hình đã lưu và cho admin thử listener lại.

## 6. Kiểm thử

- Loopback j60870 kiểm tra GI cho đủ 200 cell và STARTDT, GI theo CA và CA toàn cục, từ chối CA chưa cấu hình, thay đổi giá trị float khi chất lượng giữ nguyên, cờ chất lượng, cảnh báo bật/tắt, kết nối lại và đóng phiên khi tắt.
- Đối chiếu đầu ra Modbus để xác nhận việc dùng chung quy tắc cảnh báo giữ các bit thành phần và hai bit của Selected Data Alarm theo đúng hợp đồng.
- Kiểm tra frontend bằng quyền admin và viewer, lưu/đọc lại cấu hình, retry khi bind lỗi và bảng điểm. Kiểm tra JAR chứa runtime, điểm vào API và j60870.

## 7. Nguồn dữ liệu

Sai. IEC 104 mở thêm cổng Modbus để tự đọc TA/TC khi SCADA chạy GI.

Đúng. IEC 104 nhận `BmsMonitoringSnapshotProvider` và chỉ ánh xạ snapshot đã có thành các điểm IEC 104.


## Chính sách số đo unavailable (2026-12-08)

### 1. Phạm vi / Trigger

Khi TC/TA không cung cấp số đo hiện hành, không xuất ambient25°C hoặc số đo cũ như điểm IEC104 hợp lệ. Áp dụng17số đo string và số đo cell; không thay lịch sử, estimator provenance hoặc semantics alarm.

### 2. Signatures

`BmsIec104PointMap.values(commonAddress, frame, alarmMask, ageCurrent, configuredCellCount)` giữ nguyên signature và địa chỉ điểm. Live calculation phải cho ambient null khi raw ambient thiếu hoặc channel không fresh trong batch hiện tại, không lấy previous snapshot hoặc rawchannel cũ làm fallback.

### 3. Contracts

- Fresh yêu cầu frame có dữ liệu, `ageCurrent=true`, `frame.stale=false`; cell còn yêu cầu qualityFRESH.
- Numeric thiếu/null/NaN/Infinity hoặc không fresh: value0, IV=true. NT biểu diễn stale/retained độc lập; IV không được bỏ chỉ vì còn số cũ hữu hạn.
- CurrentQuality khácFRESH làm current/power/float-current/remaining-discharge-time unavailable, kể cả RETAINED. Dữ liệu retained có NT=true.
- Ambient thiếu khi cell còn fresh vẫn unavailable/IV; không làm toàn bộ measurement khác thành invalid nếu chúng còn fresh.
- Số0fresh thực tế phải value0, IV=false. Nguồn phục hồi phải khôi phục số đo và chất lượng hợp lệ.

### 4. Validation và lỗi

| Nguồn | Numeric wire | Chất lượng |
|---|---|---|
| Fresh finite (kể cả0) | Giá trị thật | IV=false, NT=false |
| Null/nonfinite trong frame fresh | Placeholder0 | IV=true |
| Frame stale/quá tuổi có số cũ | Placeholder0 | IV=true, NT=true |
| Retained current dù còn số hữu hạn | Placeholder0 cho các điểm phụ thuộc current | IV=true, NT=true |
| Missing TC ambient, còn TA fresh | IOA1011 placeholder0, các điểm TA fresh giữ nguyên | IOA1011 IV=true |

### 5. Good / Base / Bad

Good: TC mất ambient nhưng TA vẫn đọc được; IOA1011 invalid trong khi cell voltage vẫn valid. Base: nguồn mất hoàn toàn, địa chỉ điểm vẫn tồn tại với IV. Bad: chỉ đặt NT trên ambient25cũ rồi để master coi nó là số đo hợp lệ.

### 6. Tests Required

Regression kiểm ambient missing sau giá trị25đã có; frame stale/quá tuổi với17số đo hữu hạn; retained/missing current; stale/retained cell; null/nonfinite; freshzero và phục hồi. Giữ test alarmON/OFF/quality và mapping địa chỉ.

### 7. Sai / Đúng

Sai: raw ambientnull → previousSnapshot.ambientTemperature; numeric hữu hạn nhưng snapshotstale → IV=false, NT=true.

Đúng: raw ambientnull → null; stale/retained numeric → placeholder0+IV, NT theo tuổi/chất lượng nguồn. Unavailable không có nghĩa là số đo thực bằng0.
