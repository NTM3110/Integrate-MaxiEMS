# Deployer trên Linux

Build trên máy có SDK đúng version trong `global.json`:

```bash
./publish-linux.sh /path/to/new/linux-release
./verify-linux-release.sh /path/to/new/linux-release
```

Artifact `linux-x64` có runtime đi kèm; máy điều khiển không cần cài .NET.
Script build chỉ chạy project CLI và test CLI, không build WPF. Payload BMS
được tạo riêng bởi pipeline đóng gói, rồi đưa vào cùng bộ phát hành.

## Deploy sang Ubuntu 24.04

Chuẩn bị private key và public key cùng tên có hậu tố `.pub`. Giữ private key
chỉ đọc được bởi chủ sở hữu. Tài khoản bootstrap trên thiết bị cần quyền sudo.

```bash
./maxiems-deployer deploy --host 192.168.1.50 --port 22 --user operator \
  --payload /path/to/payload.zip --identity "$HOME/.ssh/id_ed25519"
```

Lần kết nối đầu, đối chiếu fingerprint SSH với thiết bị rồi trả lời `y` hoặc
`yes` tại prompt `Trust this host key? [y/N]:`. CLI pin đúng fingerprint vừa
probe. Key thay đổi bị từ chối; không tự động thay key tin cậy.
Sau đó CLI hỏi mật khẩu SSH/sudo, passphrase của key và mật khẩu quản trị
OpenEMS bằng input ẩn. Mật khẩu quản trị OpenEMS là bắt buộc và không được để
trống; dùng lại khi cập nhật. Đây là tài khoản quản trị nội bộ, tách khỏi BMS
`admin/admin`.
Không truyền mật khẩu qua argument hoặc file JSON. CLI yêu cầu terminal tương tác.

`--manifest <components.json>` cung cấp cấu hình component tùy chọn.
`--require-reboot` yêu cầu reboot và kiểm tra sau reboot trong transaction.
Không thêm tùy chọn này nếu chưa muốn reboot thiết bị.

CLI kiểm tra local input trước khi probe SSH. Nếu file thiếu, error nêu đúng
`Payload ZIP`, `SSH private key`, `SSH public key sidecar` hoặc
`Optional component manifest`. Path payload/manifest được hiển thị để sửa lệnh;
path private key và sidecar được redact trong output.

Trust store và report nằm ở `$XDG_DATA_HOME/maxiems-deployer`, mặc định
`~/.local/share/maxiems-deployer`; thư mục chỉ cho phép user hiện tại truy cập.
Report dùng cơ chế redaction của deployment engine. Ctrl+C yêu cầu hủy và
cho engine thực hiện rollback; không kill cưỡng bức tiến trình trong lúc rollback.

Exit code: `0` thành công, `1` lỗi deployment, `2` lỗi input/trust,
`3` đã rollback, `130` đã hủy. Không coi rollback là cài đặt thành công.

Xem `BMS_DEPLOY.md` để tạo gói đầy đủ. Kết quả appliance được ghi riêng trong
report deployment; không suy ra thành công từ build hoặc `--help`.

## Cài Sway tùy chọn cho kiosk

```bash
sudo ./install.sh local --deploy-option real --kiosk managed --install-sway
```

`--install-sway` mặc định tắt, dùng được với cả mode `local` và `ssh`.
Cài Sway/Xwayland và dependency từ cache offline trong payload; không cài Chromium.
Kết hợp `--kiosk preserve --install-sway` chỉ bổ sung package, giữ cấu hình kiosk.
Thiếu package offline thì dừng trước activation. Package OS không bị gỡ khi rollback.

Main config `/home/admin/.config/sway/config` include
`/home/admin/.config/sway/config.d/maxiems-kiosk.conf`; block `input type:touch`
ở file include có `calibration_matrix 0 -1 1 1 0 0`. Không thêm bản trùng vào main.

## Cài Chromium tùy chọn

Thêm `--install-chromium` khi target chưa có browser:

```bash
sudo ./install.sh local --deploy-option real --kiosk managed --install-sway --install-chromium
```

Flag độc lập, mặc định tắt; browser dùng được sẽ được giữ nguyên. `snapd`,
XWayland và session dependency cài **online từ APT repositories đã cấu hình trên
target**; Chromium stable tải từ Snap Store. **Target cần Internet cho cả APT
và Snap Store**, không dùng cache offline cho Chromium. Không thêm repository bên thứ ba.
Lỗi cài/seed/network dừng trước activation. Snap đã cài nhưng không dùng được
thì báo lỗi, không refresh. Package/Snap giữ lại khi rollback/uninstall.

## Chế độ kiosk tự kiểm tra

```bash
sudo ./install.sh local --deploy-option real --kiosk auto
```

`auto` lần lượt kiểm tra Sway, Chromium rồi bảo đảm kiosk/autologin/Sway include.
Chỉ bổ sung dependency hoặc tài sản MAXiEMS còn thiếu; kiosk đã đúng không bị
restart thừa. Sway dùng cache offline; Chromium và dependency dùng online APT/
Snap Store trên target. Cần Internet nếu phải cài Chromium. Từ chối file custom
không nhận diện hoặc symlink xung đột. Mặc định vẫn là `managed`; `preserve` và
hai cờ install riêng giữ nguyên nghĩa. Cả mode local và SSH đều hỗ trợ `auto`.
