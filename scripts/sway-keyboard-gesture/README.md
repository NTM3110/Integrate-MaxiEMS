# Vuốt để mở bàn phím trong Sway

Helper chạy trong phiên Sway với quyền người dùng phiên. Vuốt một ngón lên từ
dải 12 pixel logic sát cạnh dưới màn hình để gọi
`/usr/local/sbin/maxiems-keyboard normal`. Có thể dùng trên nền màn hình
chào Sway hoặc khi một ứng dụng đang mở. Bàn phím cần controller hiện hữu đang
chạy trong cùng phiên. Nếu màn hình chào thuộc trình đăng nhập trước khi Sway
chạy thì cấu hình ở đây chưa có hiệu lực.

Vuốt lại sau khi nhấn Hide sẽ hiện bàn phím đang chạy, hoặc khởi động bàn phím
nếu đã thoát. Hai lần mở liên tiếp cách nhau ít nhất 100 ms. Thời gian vuốt
được ghi trong chế độ debug để chẩn đoán và không dùng để loại cử chỉ.

Helper tạo một dải overlay trong suốt trên màn hình do Sway chọn. Các thao tác
bắt đầu trong dải có thể được dải nhận, kể cả khi có cửa sổ toàn màn hình hoặc
khi bàn phím chạm cạnh dưới. Các phần còn lại vẫn được compositor gửi đến ứng
dụng. Helper giữ nguyên keyboard focus.

## Cài cho người dùng Sway

Biên dịch trên máy đích hoặc dùng binary đúng kiến trúc đã build. Nếu tự biên
dịch trên Ubuntu, cần `cc`, `pkg-config`, `libwayland-dev` và `libwayland-bin`.
Chạy trong thư mục này ở workspace gồm mã nguồn `wvkbd-bms-1/proto`.

```sh
mkdir -p ~/.local/bin
bash build.sh ~/.local/bin/maxiems-keyboard-gesture
```

Thêm dòng sau vào cấu hình Sway đang dùng, dưới dòng khởi động controller bàn
phím nếu có. Thêm một lần là đủ.

```sway
exec ~/.local/bin/maxiems-keyboard-gesture
```

Dòng `exec` có hiệu lực khi bắt đầu phiên Sway tiếp theo. Để thử trong phiên
đang chạy, gọi `swaymsg exec ~/.local/bin/maxiems-keyboard-gesture` một lần
từ terminal của người dùng Sway. Vuốt từ dưới lên ít nhất 72 pixel logic rồi
thả tay. Để gỡ, bỏ dòng `exec` và bắt đầu lại phiên Sway.
