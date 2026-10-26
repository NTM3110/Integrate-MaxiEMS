# Bộ triển khai BMS trên Ubuntu 24.04

Source hiện tại: `Integrate-MaxiEMS/tools/maxiems-deployer`. Pipeline OpenMUC
ở `MergeOpenems/deploy` và `MergeOpenems/releases` đã deprecated.

## Chuẩn bị một gói phát hành

Máy build Linux x64 cần Java 21, Python 3, Node.js/npm, `jq` và .NET SDK theo
`global.json`. Docker chỉ cần khi phải tạo lại offline package cache. Ubuntu
đích không cần Internet.

```bash
export WORKSPACE='/home/shou/Documents/ATEnergy/MergeOpenems'
export DEPLOYER="$WORKSPACE/Integrate-MaxiEMS/tools/maxiems-deployer"
export UI_DIST="$WORKSPACE/maxicom-frontend/build"
export OFFLINE_CACHE="$DEPLOYER/artifacts/offline-ubuntu-24.04"

cd "$WORKSPACE/maxicom-frontend"
npm run check
npm run build

cd "$OFFLINE_CACHE/arm64"
sha256sum -c SHA256SUMS

cd "$DEPLOYER"
export RELEASE_DIR="$DEPLOYER/artifacts/bms-ubuntu24.04-arm64-$(date -u +%Y%m%d%H%M%S)"
./build-bms-release.sh "$UI_DIST" "$OFFLINE_CACHE" arm64 "$RELEASE_DIR"
cd "$RELEASE_DIR"
sha256sum -c SHA256SUMS
```

Đổi `arm64` thành `amd64` cho máy đích Intel/AMD. Collector chạy container amd64
và chỉ tải `.deb` cho kiến trúc yêu cầu, không cần chạy binary ARM trên máy build.
UI là thư mục đã build có `index.html`; script không sửa source frontend.
Nếu cache chưa có, tạo nó trước bằng
`./collect-offline-packages.sh arm64 ./artifacts/offline-ubuntu-24.04` trong
`$DEPLOYER`. `build-bms-release.sh` resolve/export **BMSApp** bằng Gradle
offline, kiểm thử và publish CLI Linux self-contained, đóng payload và tạo
SHA-256. Khi chỉ đổi frontend/deployer và JAR đã đúng source cần phát hành, có
thể thêm `--reuse-backend` làm argument cuối; thay đổi Java cần full build.

```text
bms-release/
├── install.sh              # entrypoint local/SSH; verifies the whole release
├── uninstall.sh            # gỡ tích hợp dịch vụ ngay trên appliance
├── maxiems-deployer       # CLI + .NET runtime
├── maxiems-local-bootstrap-helper # root-owned only during local install
├── payload.zip           # BMSApp, static UI, helper, unit, nginx, .deb
├── payload.zip.sha256
├── payload.zip.manifest.json
├── release.txt            # lịch sử cộng dồn từ root workspace
├── build-info.txt         # release ID, build UTC, Git revision, payloadHash
├── SHA256SUMS
├── BMS_DEPLOY.md
└── LINUX.md
```

Mỗi payload có manifest/hash riêng. Builder đọc danh mục ZIP và class API trong memory để kiểm tra bundle
BMS/database/REST/NTP, không giải nén toàn bộ JAR ra filesystem. Không copy runtime `config-bms` hoặc dữ
liệu trên máy development vào release. Builder từ chối output đã tồn tại.

Release ID có dạng `<build UTC>-<12 ký tự đầu payloadHash>`. `payloadHash` là
SHA-256 canonical của inventory file đã sort và không gồm `manifest.json`, nên
manifest có thể chứa release ID mà không tự làm thay đổi ID. Xem full hash bằng:

```bash
grep '^# payloadHash:' SHA256SUMS
jq '{releaseId, payloadHash, payloadArchiveSha256}' payload.zip.manifest.json
```

`payloadArchiveSha256` và `payload.zip.sha256` là hash byte của ZIP để kiểm tra
truyền tải; chúng không tham gia release ID. Dòng `# payloadHash:` là comment,
nên `sha256sum -c SHA256SUMS` vẫn hoạt động bình thường.
`release.txt` là lịch sử cộng dồn từ root workspace, hiện đến `v0.0.22`;
file nằm trong payload inventory và được xác minh hash. Manifest format 2 thêm
`releaseVersion` tùy chọn; `releaseId` UTC/hash vẫn là định danh bất biến.
`build-info.txt` chứa bốn dòng metadata kỹ thuật, tạo từ manifest sau khi tính
hash và xác minh inventory. Trên target, cả hai file nằm dưới
`/opt/maxiems/current/`. Bundle cũ giữ metadata trong `release.txt`; builder
kiosk-only hỗ trợ cả hai cách đọc. Git revision là HEAD lúc build; nếu source
chưa commit, `payloadHash` mới nhận diện đúng nội dung artifact.

## Gỡ cài đặt local

Sau khi copy toàn bộ thư mục release lên appliance, chạy tại thư mục đó:

```bash
sudo ./uninstall.sh local
```

Script gỡ các system service do MaxiEMS quản lý, tích hợp kiosk/Sway/bàn phím,
Nginx site và helper. Nó giữ PostgreSQL, ConfigAdmin, dữ liệu đo, tài khoản,
UI, log và `/opt/maxiems/releases` để có thể cài lại. Script từ chối asset
không nhận diện được, như kiosk unit hoặc Nginx site đã bị thay bằng nội dung
khác. Không chạy script để gỡ ứng dụng khác trên cùng thiết bị.

## Log đọc batch BMS

Bridge batch dùng `Response timeout (ms)` mặc định 100 ms cho mỗi lần đọc TA/TC.
Đây vừa là giới hạn chờ phản hồi, vừa là thời gian tối thiểu tính từ lúc
bắt đầu request trước khi chuyển sang module khác, kể cả khi đọc thành công
hay lỗi sớm.
`Extra rest after each read (ms)` mặc định 0; khi đặt lớn hơn 0, worker nghỉ
thêm sau kết quả thành công hoặc lỗi, rồi mới đọc module kế tiếp. Ví dụ timeout
200 ms và rest 20 ms: request hết hạn sau 200 ms, worker chờ thêm 20 ms trước
TA tiếp theo. Rest nhận 0–20000 ms. `Serial & TCP` → `Batch reading settings`
có thể áp dụng cùng hai giá trị này cho PORT1–3; đường serial và baud rate riêng
của từng port được giữ. Cấu hình timeout đã lưu của bridge hiện hữu được giữ
cho đến khi cập nhật. IR scan cũng nhận timeout 10–10000 ms (mặc định 100 ms)
và rest sau từng TA ở mọi loop; khoảng nghỉ 10 giây giữa các loop vẫn giữ.

Trên appliance, log OpenEMS mặc định đi qua console của Log4j2 vào journal của
`maxiems-edge.service`; cấu hình logger còn gửi tới PaxOsgi. Xem bằng
`sudo journalctl --namespace=maxiems-edge -u maxiems-edge.service -f`. File `/var/log/openems` trước đây
chủ yếu dùng cho heap dump, không phải file log đọc TA.

Release mới cũng ghi các dòng `BMS batch read`/`BMS batch cell result` và
`IR scan loop` vào `/var/log/openems/bms-batch.log`. IR Test dùng timeout đọc
phản hồi và nghỉ thêm sau từng kết quả TA. File đang ghi được xoay
ở 10 MB, giữ tối đa 5 bản `.gz`; journal vẫn nhận cùng các dòng đó. IR scan
cho chọn 1–10 lượt, chờ 10 giây giữa lượt; `Missing TA` nghĩa là không có
lượt nào đọc được, còn `Intermittent TA` có cả lượt thành công và lượt lỗi.

## Cài lên thiết bị

Mỗi release có cùng một entrypoint và luôn kiểm tra toàn bộ `SHA256SUMS` trước
khi kết nối hoặc thay đổi máy. Từ máy điều khiển, dùng mode `ssh`:

Ubuntu 24.04 cần SSH và tài khoản bootstrap có sudo. Chuẩn bị một SSH key để
installer tạo user deploy giới hạn; private key nằm trên máy điều khiển.

```bash
export DEPLOY_KEY="$HOME/.local/share/maxiems-deployer/keys/bms-deploy-key"
install -d -m 700 -- "$(dirname -- "$DEPLOY_KEY")"
if [[ ! -e "$DEPLOY_KEY" && ! -e "$DEPLOY_KEY.pub" ]]; then
  ssh-keygen -t ed25519 -f "$DEPLOY_KEY"
fi
ls -l -- "$DEPLOY_KEY" "$DEPLOY_KEY.pub"
chmod 600 "$DEPLOY_KEY"
cd "$RELEASE_DIR"
./install.sh ssh --host 192.168.4.127 --user admin \
  --identity "$DEPLOY_KEY" --deploy-option real --kiosk managed
```

Nếu `ls` báo thiếu một trong hai file, tạo hoặc khôi phục key pair trước khi
chạy `install.sh`; không tạo đè private key đang có.

Nếu release folder đã được copy nguyên vẹn lên appliance, cài trực tiếp bằng:

```bash
cd /path/to/bms-release
sudo ./install.sh local --deploy-option real --kiosk managed
```

Mode `local` không cần deploy key có sẵn. Nó chỉ dùng `127.0.0.1`, cài
`sudo`/OpenSSH từ package offline trong payload khi thiếu, tạo user/key/sudoers
tạm. Drop-in SSH tạm bắt buộc public key, tắt password login và giới hạn key
ở loopback; script dọn drop-in cùng identity ở mọi đường thoát. Authorized key cũ của `maxiems-deploy` được
khôi phục nguyên trạng; trên máy trắng key tạm bị xóa. Local mode không nhận
`--host`, `--user`, `--identity`, `--payload` hoặc `--require-reboot`.

Hai mode đều tự dùng `payload.zip` cạnh script và gọi cùng `DeploymentEngine`.
Fresh install, update, migration, health check và rollback vì vậy có cùng
semantics; Bash không có pipeline migration riêng.

CLI xác nhận fingerprint, hỏi password SSH/sudo và passphrase bằng input ẩn.
Password quản trị **OpenEMS nội bộ** là bắt buộc và không được để trống; giữ
lại để update. Nó độc lập với tài khoản BMS mới `admin/admin`.
Nếu đồng hồ target lệch máy build quá 5 phút, preflight in cảnh báo và ghi vào
report nhưng vẫn tiếp tục nếu các điều kiện khác đạt. Sau deploy hãy kiểm tra
NTP/timezone trên appliance để timestamp của dữ liệu mới chính xác.

Luồng tự động: preflight → identity/helpers → dependency offline → release
transaction → ConfigAdmin → PostgreSQL → backend migration → start services
→ readiness schema/WebSocket/login → commit. Database mặc định `bms`, role
`maxiems_bms`, host `127.0.0.1:5432`; password role sinh riêng trên thiết bị.
Backend tạo toàn bộ bảng bằng `BmsSchema` và `FeatureSchemaMigration`.

Fresh install tạo BMS `admin/admin`, role `PLATFORM_ADMIN`, dùng PBKDF2 hash/salt.
Nó seed ba serial bridge theo profile `real` hoặc `demo`, nhưng không seed
string, cell, asset profile hoặc calibration event.
Update giữ cấu hình và tài khoản đã đổi password. Database/role có sẵn nhưng
không thuộc installer được từ chối, không tự ý nhận quản lý hoặc reset.

## Layout trên thiết bị

```text
/opt/maxiems/releases/<id>/           # artifact immutable
/opt/maxiems/current                 # symlink release đang chạy
/var/lib/maxiems-deploy/incoming/     # upload riêng, mode 0700
/var/lib/maxiems/shared/config/       # ConfigAdmin dùng chung qua các release
/var/lib/maxiems/state/bms/           # credential DB riêng, root-only
/var/lib/openems/{data,osgi-cache}/
/usr/local/sbin/maxiems-{time,system,network}-helper
/usr/local/sbin/maxiems-{wifi,netcfg}
/etc/sudoers.d/maxiems-deployer
```

Trên thiết bị, xem release đang chạy và cấu trúc file bằng:

```bash
readlink -f /opt/maxiems/current
cat /opt/maxiems/current/build-info.txt
cat /opt/maxiems/current/release.txt
find "$(readlink -f /opt/maxiems/current)" -maxdepth 2 -type f | sort
ls -lah /opt/maxiems/releases
```

Thư mục release chứa `manifest.json`, `release.txt`, `edge/openems.jar`, `ui/`,
`bootstrap/`, `components/`, `remote/` và `prerequisites/`. Cấu hình, database
và cache runtime nằm ngoài release như sơ đồ trên. Release cũ chưa có
`release.txt` thì đọc `manifest.json` thay thế:

```bash
jq '{releaseId, buildTimestampUtc, gitRevision, payloadHash}' /opt/maxiems/current/manifest.json
```

Máy cũ có `openems` home `/var/lib/maxiems` được chấp nhận; installer giữ nguyên
home đó và không mở rộng quyền thư mục để upload. Dữ liệu được giữ khi rollback
release; schema migration chỉ đi tiến, không tự downgrade/xóa database.

## Kiểm tra và truy cập

```bash
systemctl status maxiems-edge nginx postgresql
journalctl --namespace=maxiems-edge -u maxiems-edge -n 100 --no-pager
sudo -u openems sudo -n /usr/local/sbin/maxiems-time-helper status
```

Static UI qua `http://<device-ip>/`. Felix Web Console nghe
`0.0.0.0:8080`; BMS WebSocket nghe `0.0.0.0:8085` và nginx vẫn proxy tại
`/websocket`. Management REST/JSON-RPC `8084` chỉ nghe loopback.
Giá trị BMS `127.0.0.1` trong UI chọn backend trên thiết bị phục vụ web.
Browser gọi same-origin `/websocket`, nginx nối `127.0.0.1:8085` trên thiết bị;
không cần SSH tunnel. Ví dụ mở `http://192.168.4.127` sẽ dùng
`ws://192.168.4.127/websocket`, dù settings vẫn hiển thị `127.0.0.1`.
Development dùng Vite proxy cùng path, target cấu hình bằng `BMS_EDGE_TARGET`.
Địa chỉ explicit khác loopback giữ kết nối trực tiếp tới cổng backend.
Chức năng REST legacy cần kiểm chứng riêng theo endpoint backend thực tế.

## NTP API

- `bms.tools.time.status`: `{ "token": "..." }`, session hợp lệ.
- `bms.tools.time.configure`: `{ "token": "...", "serverIp": "192.168.127.8" }`,
  role `PLATFORM_ADMIN`; chỉ chấp nhận IPv4/IPv6 literal.
- Response: `configuredServer`, `serverName`, `serverAddress`, `synchronized`,
  `ntpServiceActive`, `timezone`, `serviceState`, `error`; thông tin chưa có là null.

Helper ghi `/etc/systemd/timesyncd.conf.d/90-maxiems.conf`, đặt timezone
`Asia/Ho_Chi_Minh`, bật và restart `systemd-timesyncd`. Deploy không tự đổi NTP
server hiện có. Timedatectl/systemd dùng bản có sẵn trên Ubuntu.

## Chromium kiosk trên màn hình thiết bị

Release BMS quản lý Sway include của user admin tại
/home/admin/.config/sway/config.d/maxiems-kiosk.conf và system service
`maxiems-kiosk.service`. Unit được enable khi boot nhưng chạy bằng user `admin`.
Supervisor chờ Nginx phục vụ static BMS SPA và một socket Wayland an toàn thuộc
`admin`, sau đó mở đúng một Chromium tại http://localhost:80. Khi trang hoặc
Sway session mất, supervisor đóng browser và chờ phục hồi.

Ở mode `managed`, deployer cũng cấu hình `getty@tty1` tự đăng nhập user `admin` và
launcher `/etc/profile.d/90-maxiems-kiosk-sway.sh`. Launcher chỉ start Sway trên
local `/dev/tty1`; SSH session và session đã có `WAYLAND_DISPLAY`/`DISPLAY` không
bị tác động. Nếu tty1 đang có người đăng nhập, cấu hình có hiệu lực sau logout
hoặc reboot. Mode `--kiosk preserve` không thay đổi getty, profile hay Sway.

Cài Sway và Chromium trên thiết bị trước khi deploy; offline cache hiện chưa
chứa chúng. Installer chỉ ghi unit/include khi nội dung đổi. Service active với
unit không đổi không bị restart. Nếu Sway chưa chạy, system service tiếp tục
chờ và tự mở Chromium khi socket Wayland xuất hiện. Launcher Sway cũ chỉ được thay khi nhận diện
đúng command cũ. GNOME entry của MaxiEMS và Firefox autostart cũ chỉ được gỡ
khi nhận diện đúng nội dung; rollback khôi phục chúng.

Kiểm tra trên appliance:

~~~bash
sudo systemctl enable maxiems-kiosk.service
sudo systemctl start maxiems-kiosk.service
sudo systemctl status maxiems-kiosk.service
sudo systemctl status getty@tty1.service
sudo journalctl -u maxiems-kiosk.service -n 80 --no-pager
sudo journalctl -u getty@tty1.service -n 40 --no-pager
cat ~/.config/sway/config.d/maxiems-kiosk.conf
grep maxiems-kiosk.conf ~/.config/sway/config
curl -I http://localhost:80/
~~~

### Bàn phím cảm ứng

Full release chứa `helpers/maxiems-keyboard-controller` và binary ARM64
`helpers/wvkbd-mobintl`. Sway tự start controller; Edge chỉ gửi `normal`,
`dialer` hoặc `hide` qua `/usr/local/sbin/maxiems-keyboard`. Kiểm tra bằng:

~~~bash
ls -l /opt/maxiems/current/helpers/{maxiems-keyboard-controller,wvkbd-mobintl}
sudo -u admin test -p /var/lib/maxiems/kbd/kbd-command
sudo -u openems sudo -n /usr/local/sbin/maxiems-keyboard normal
pgrep -a -u admin 'maxiems-keyboard-controller|wvkbd-mobintl'
~~~

Managed mode tạo `/var/lib/maxiems/kbd` với `root:openems 0770` và thêm `admin`
vào group `openems`; cần logout/reboot để session đã chạy nhận membership mới.
System kiosk dùng `PrivateTmp=false` để Snap Chromium thấy socket Xwayland
`/tmp/.X11-unix`; không đặt `NoNewPrivileges` vì launcher Snap cần privilege
transition trước khi chạy dưới user `admin`.

Nếu vừa hotfix asset cho một Sway session đã chạy, reboot hoặc logout tty1 để
Sway đọc lại lệnh `exec` trong include. Focus input text/password mở layout
normal; input number/tel/inputmode numeric mở dialer.

Có thể áp dụng ngay qua SSH mà không reboot: dùng `loginctl list-sessions` để
chọn session `admin` trên `seat0 tty1`, rồi chạy
`sudo loginctl terminate-session <TTY1_SESSION_ID>`. `getty@tty1` sẽ autologin
và chạy Sway lại. Kiểm tra session mới bằng `loginctl list-sessions`, rồi xem
`sudo journalctl -u maxiems-kiosk.service -n 30 --no-pager` để xác nhận
Chromium mở lại. Không terminate session SSH đang dùng để deploy.
Frontend chỉ gửi yêu cầu mở trong 300 ms sau focus; lệnh mở cùng layout không
restart `wvkbd` đang chạy.

## Kết quả kiểm thử

Test tự động Java/API/helper, CLI, Core/Infrastructure và builder chạy riêng.
Các test PowerShell packaging cũ cần Windows; Linux dùng test Python builder.
Readiness deployment kiểm tra schema1–8 và login/token/role/logout khi password
mặc định còn được giữ; update password đã đổi không thử/reset `admin/admin`.
Chỉ đánh dấu appliance đạt khi có report `Succeeded`; `RolledBack` không phải
cài đặt thành công. Chưa thử đổi WAN, NTP server hoặc reboot thì ghi rõ trong
biên bản thiết bị, không suy diễn từ unit test.

## Bằng chứng thử nghiệm 2026-10-01

Trên Ubuntu24.04 ARM64 `192.168.4.127`, release
`20260930033422-df55dca98fbb` đạt `Succeeded`. Backend/nginx/PostgreSQL active,
UI HTTP200, schema1–8, BMS admin login/token/logout và string list rỗng đạt.
NTP status qua nginx trả synchronized=true, error=null. Giữ server/timezone cũ;
chưa thử configure NTP/WAN/Wi-Fi hoặc reboot thiết bị. Frontend source không sửa.

## Chuyển cài đặt demo sang thiết bị thật

Không cần uninstall hoặc xóa database. Gói phát hành có migration profile cho phép đổi có chủ đích từ `demo` sang `real`. Lệnh này chỉ có trong gói được build sau thay đổi migration; các gói đã phát hành trước đó không tự có thêm flag.

Trên target, mở đúng thư mục gói mới rồi chạy:

```bash
sudo ./install.sh local --deploy-option real --migrate-profile demo-to-real --kiosk preserve
```

Installer local chuyển nguyên flag sang CLI. Nếu deploy qua SSH, thêm cùng cặp `--deploy-option real --migrate-profile demo-to-real` vào lệnh `maxiems-deployer deploy` hiện có. `--deploy-option real` đơn lẻ vẫn bị chặn nếu marker đang là `demo`. Không xóa hay sửa tay `/var/lib/maxiems/state/bms/deployment-profile` để vượt kiểm tra.

Trước khi đổi file, helper kiểm tra marker, credential state được quản lý và toàn bộ ba bridge `modbus0..2`. Mỗi ID phải có đúng một config thuộc factory legacy `Bridge.Modbus.Serial` hoặc factory batch `Bridge.BmsModbus.Serial`; PID/factory/ID phải khớp. Thiếu bridge, duplicate, symlink, port demo sai index hoặc cấu hình demo ngoài ownership đều dừng trước khi ghi.

| Bridge | Port demo được chuyển | Port thật mặc định |
|---|---|---|
| `modbus0` | `/dev/ttyBMS1` | `/dev/ttyS1` |
| `modbus1` | `/dev/ttyBMS3` | `/dev/ttyS7` |
| `modbus2` | `/dev/ttyBMS5` | `/dev/ttyS9` |

Port vật lý custom dạng `/dev/ttyS<N>`, `/dev/ttyUSB<N>` hoặc `/dev/ttyACM<N>` được giữ nguyên. Path khác, bao gồm alias serial không thuộc allowlist, được từ chối để người vận hành xác minh. Migration không kiểm tra dây nối, danh tính module hay xác nhận dữ liệu thực tế; sau cài đặt phải kiểm tra port và batch acquisition trên target.

Bridge ID, baud/parity/timing/log mode hiện có, strings, tài khoản, mật khẩu và PostgreSQL được giữ. Factory legacy được chuyển sang batch bằng migration factory hiện hành. Marker chỉ ghi `real` sau khi tất cả port đã được ghi atomic thành công. Chạy lại flag trên profile `real` là idempotent nếu cả ba bridge đã dùng port vật lý hợp lệ. Chuyển `real` sang `demo` và marker không rõ nguồn không được hỗ trợ.

Simulator PTY là process ngoài quyền quản lý của deployer; migration ngắt toàn bộ bridge được quản lý khỏi PTY bằng cách đổi port. Simulator đó có thể vẫn chạy nhưng không cấp dữ liệu cho ba bridge thật. Nếu còn component BMS demo/simulator chạy bên trong OpenEMS, migration từ chối và yêu cầu disable component trước; không âm thầm xóa config.

Transaction deploy snapshot cả profile marker và config bridge legacy/batch trước mutation. Nếu ghi dở thất bại, helper phục hồi các file đã chụp; nếu bước sau của deploy thất bại, transaction ngoài phục hồi marker/config cùng release cũ. PostgreSQL và credentials không bị xóa. Rollback release/config không đồng nghĩa rollback schema PostgreSQL hoặc xóa dữ liệu đo đã ghi sau nâng cấp; downgrade schema cần kế hoạch và backup database riêng.

## Release được đánh số và quản lý migration thế nào?

`releaseId` hiện có dạng `YYYYMMDDHHMMSS-<12 ký tự hash>`. Phần thời gian là **UTC lúc build**, không phải giờ local và không phải số phiên bản schema. Ví dụ `20261020040824-6509d8be90a6` được build lúc `2026-10-20T04:08:24Z` và có prefix canonical payload hash `6509d8be90a6`.

| Metadata | Ý nghĩa và cách dùng |
|---|---|
| `releaseId` | Tên deployment bất biến và thư mục `/opt/maxiems/releases/<releaseId>`; `current` trỏ đến bản đang chạy. Không dùng như semver hay khóa quyết định migration. |
| `buildTimestampUtc` | Thời điểm build UTC đầy đủ. Tên thư mục gói dễ đọc do người build đặt; không phải nguồn xác định bản đang chạy. |
| `payloadHash` | SHA-256 của danh sách file được sắp theo path, mỗi entry gồm path, length và SHA-256 nội dung. Canonical payload hash khác SHA-256 của archive ZIP. Prefix 12 ký tự được đưa vào release ID; full hash được dùng để verify/reuse payload. |
| `gitRevision` | HEAD Git tại lúc build, phục vụ truy vết nguồn. Workspace có thể chứa thay đổi chưa commit nên field này không chứng minh source sạch hoặc nội dung giống commit; payload hash xác định nội dung artifact. |
| `bms.schema_version` | Phiên bản schema PostgreSQL, do migration backend quản lý riêng. Không lấy ngày release hoặc hash để chạy SQL. |
| `deployment-profile` | Trạng thái cấu hình appliance `demo`/`real`. Chỉ đổi bằng migration profile được operator chọn rõ. |

Hiện có ba lớp migration: (1) backend nâng schema database theo version/migration feature; (2) deployer chuyển config được quản lý, ví dụ legacy bridge factory hoặc manifest component, theo trạng thái config thực tế; (3) chuyển profile bằng operation đóng `demo-to-real`. Không duyệt tất cả release theo thứ tự timestamp và không cần cài lần lượt từng bản trung gian. Mỗi migration phải xác định precondition, ownership, snapshot, idempotence và đường rollback; cấu hình không rõ nguồn bị chặn thay vì đoán.

Deployment report ghi phase và kết quả, còn snapshot transaction giữ marker/config trước thay đổi để phục hồi. Đây là lịch sử deployment, không phải ledger migration schema. Xem báo cáo CLI in ở cuối lần deploy và đọc bản đang active trên target:

```bash
readlink -f /opt/maxiems/current
cat /opt/maxiems/current/build-info.txt
cat /opt/maxiems/current/release.txt
sudo cat /var/lib/maxiems/state/bms/deployment-profile
```
