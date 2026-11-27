# Gói chỉ cài autostart Sway/Chromium

Gói này chứa service, supervisor và cấu hình Sway từ full release ghi trong
`release.txt`, đồng thời nhận diện cấu hình kiosk của v0.0.21 khi nâng cấp.
Cài được cả khi máy chưa có `/opt/maxiems/current`: supervisor được lưu tại
`/opt/maxiems/kiosk-autostart/current`. Service ưu tiên supervisor này để
hiện trang chờ có nút Reload và tự chuyển sang BMS khi trang sẵn sàng. Gói
không chuyển `/opt/maxiems/current`,
không thay OpenEMS, UI, database hay cấu hình BMS.

Trên thiết bị Ubuntu 24.04, chép cả thư mục release rồi chạy:

```bash
./install.sh --verify-package
sudo ./install.sh
systemctl is-enabled maxiems-kiosk.service
systemctl status maxiems-kiosk.service
```

Installer chỉ gọi `apt-get` khi thiếu Chromium hoặc Sway. Chromium trên Ubuntu
24.04 được cung cấp qua gói chuyển tiếp `chromium-browser` tới snap; lần cài
đầu cần nguồn apt/snap truy cập được. Nếu tty1 đã chạy phiên Sway cũ, logout
hoặc reboot để cấu hình autostart mới có hiệu lực và tránh hai browser cùng
chạy trong phiên cũ. Service chờ trang BMS tại `http://localhost:80`; nếu máy
chưa cài UI, browser hiển thị trang chờ và tự chuyển khi UI sẵn sàng. Bàn phím ảo trong Sway chỉ
hoạt động khi helper của full release được cài.

Nếu full release nguồn có hình nền AT Energy, gói kiosk-only mang cả ảnh và
tham chiếu qua `kiosk-autostart/current`. Installer bổ sung `swaybg` cùng Sway
khi cần và reload phiên Sway hiện có sau khi áp dụng. Full release cũ không có
hình nền vẫn được hỗ trợ; gói không tự thêm tham chiếu tới ảnh vắng mặt.
