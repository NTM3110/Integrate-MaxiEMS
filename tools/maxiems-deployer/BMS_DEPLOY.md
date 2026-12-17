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
export MAXIEMS_KEYBOARD_GESTURE_BINARY="/đường/dẫn/tới/maxiems-keyboard-gesture-arm64"
./build-bms-release.sh "$UI_DIST" "$OFFLINE_CACHE" arm64 "$RELEASE_DIR"
cd "$RELEASE_DIR"
sha256sum -c SHA256SUMS
```

Đổi `arm64` thành `amd64` cho máy đích Intel/AMD. Collector chạy container amd64
và chỉ tải `.deb` cho kiến trúc yêu cầu, không cần chạy binary ARM trên máy build.
UI là thư mục đã build có `index.html`; script không sửa source frontend.
Với ARM64, biên dịch helper từ `scripts/sway-keyboard-gesture/build.sh` bằng
toolchain Wayland cho đích và truyền đường dẫn ELF qua
`MAXIEMS_KEYBOARD_GESTURE_BINARY`. Builder đưa helper vào manifest cùng checksum.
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
`release.txt` là lịch sử cộng dồn từ root workspace, hiện đến `v0.0.25`;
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
Nginx site và helper. Khi dọn bàn phím, script dừng controller và gesture
helper của kiosk rồi xóa FIFO và lock được nhận diện. Nội dung khác trong
thư mục trạng thái được giữ lại. Script giữ PostgreSQL, ConfigAdmin, dữ liệu đo,
tài khoản, UI, log và `/opt/maxiems/releases` để có thể cài lại. Script từ chối asset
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

## Truy vết request và reboot

Quản trị viên có thể bật ghi phương thức JSON-RPC trong **Serial & TCP →
Backend journal limits**. Tùy chọn cập nhật ngay trên backend đang chạy, mặc
định tắt trên thiết bị chưa cấu hình và giữ giá trị đã chọn sau khi khởi động
lại. Log `MAXIEMS_REQUEST_TRACE` ghi
phương thức và giao thức của request JSON-RPC WebSocket/REST và kết nối đến
backend OpenEMS, bỏ qua nội dung request, token và mật khẩu. Mức giữ log và giới hạn tốc độ journal hiện hành
vẫn áp dụng. Tắt tùy chọn sau khi đã thu đủ log chẩn đoán.

Khi quản trị viên gọi `bms.tools.system.reboot`, backend ghi
`MAXIEMS_REBOOT_REQUEST` trước khi gửi lệnh hệ thống, kể cả khi tùy chọn trên
đang tắt. Đường OpenEMS Host dùng cùng marker với
`method=executeSystemRestart type=HARD`. Marker xác nhận backend đã nhận
yêu cầu reboot hợp lệ. Log Linux ghi quá trình reboot thực tế.

Xem trực tiếp trên thiết bị:

```sh
sudo journalctl --namespace=maxiems-edge -u maxiems-edge.service -f -g 'MAXIEMS_(REQUEST_TRACE|REBOOT_REQUEST)'
```

Tìm lại dấu reboot sau khi máy lên:

```sh
sudo journalctl --namespace=maxiems-edge -u maxiems-edge.service -b -1 --no-pager -g MAXIEMS_REBOOT_REQUEST
```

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

### Preflight local và layout legacy (từ v0.0.25)

`install.sh local` chỉ cấp sudo cho verb chính xác
`maxiems-local-bootstrap-helper inspect-installed` để đọc trạng thái trước deploy;
không cấp quyền chạy shell root tùy ý. Helper này phải thuộc cùng release với CLI
và installer. Không trộn CLI mới với payload/helper cũ: kiểm tra compatibility sẽ
từ chối trước kết nối target. Lỗi probe hiển thị exit code và stderr đã giới hạn,
không in nội dung credential.

Layout legacy có config trong `/etc/maxiems/config` nhưng chưa có config managed
được báo rõ tại `Preflight`; không được hiểu là target trắng. Release này không
có luồng tự nhận hoặc migrate database/config legacy. Nếu muốn bỏ dữ liệu cũ,
hãy thực hiện quy trình gỡ và cài mới riêng trước khi chạy installer; không dùng
`--migrate-profile` để thay thế migration layout legacy.

### Mật khẩu OpenEMS do thư mục deploy quản lý (từ v0.0.24)

Gói có file `openems-management-password.txt` cạnh `payload.zip`. Đây là mật
khẩu OpenEMS mong muốn, độc lập với mật khẩu Ubuntu/SSH/sudo và BMS `admin/admin`.
Từ v0.0.43, builder mặc định tạo file với giá trị `admin123`; nhập giá trị này
tại prompt OpenEMS management password để deploy. File riêng được chỉ định lúc
build vẫn có ưu tiên cao hơn mặc định.
File là cấu hình operator có thể sửa, chứa đúng một dòng, quyền `0600`; nó được
cố ý loại khỏi `SHA256SUMS` và payload immutable. Không đưa file này vào Git,
log hoặc report. Các executable/payload còn lại vẫn được kiểm tra checksum.

Khi deploy, nhập ẩn mật khẩu **khớp file này**. CLI so khớp trước khi kết nối
thiết bị: nhập sai dừng ngay, không chạy các phase deploy. Nhập đúng cho phép
helper sudo dừng Edge và đặt `adminPassword`/`adminSalt` theo mật khẩu mới;
không cần nhớ mật khẩu OpenEMS cũ. User/role/cấu hình khác giữ nguyên. Reconcile
và health check dùng chính mật khẩu mới. Rollback khôi phục file `Core/User.config`
đã snapshot và trạng thái service; kiểm tra component trước khi phục hồi credential,
không yêu cầu mật khẩu cũ để xác minh sau rollback.

Để đổi mật khẩu: sửa file bằng editor, chạy `chmod 600 openems-management-password.txt`,
rồi deploy và nhập giá trị mới. Có thể chỉ định file riêng bằng
`--management-password-file /duong/dan/file`. Không truyền mật khẩu trực tiếp
trong argument. Mật khẩu Ubuntu/SSH/sudo vẫn được hệ điều hành kiểm tra độc lập.

Nếu không có file mặc định và không chỉ định file riêng, CLI tương thích luồng
cũ: nhập mật khẩu OpenEMS hiện có, xác thực API trong `Preflight` trước khi
triển khai release. Sai password dừng ngay; API cũ chưa sẵn sàng sẽ fail sau
thời gian chờ giới hạn, không deploy rồi mới rollback. Target mới chưa có config
bỏ qua bước xác thực cũ. Profile `demo`/`real` cũng được kiểm tra tại `Preflight`;
khi đổi profile, truyền cặp `--deploy-option` và `--migrate-profile` tương ứng với hướng chuyển.

Máy build truyền đường dẫn file secret riêng qua `MAXIEMS_MANAGEMENT_PASSWORD_FILE`
khi chạy `build-bms-release.sh`; builder chép nó vào gói với quyền `0600`, thay
cho mặc định công khai `admin123`. Mật khẩu tùy chỉnh không được đưa vào source
hoặc metadata. Giữ gói có secret ở nơi chỉ
operator được phép đọc; khi copy sang target phải giữ quyền file.

CLI xác nhận fingerprint, hỏi password SSH/sudo và passphrase bằng input ẩn.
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
`bootstrap/`, `components/`, `database/bms-schema/`, `remote/` và `prerequisites/`. Cấu hình, database
và cache runtime nằm ngoài release như sơ đồ trên. Release cũ chưa có
`release.txt` thì đọc `manifest.json` thay thế:

```bash
jq '{releaseId, buildTimestampUtc, gitRevision, payloadHash}' /opt/maxiems/current/manifest.json
```

Máy cũ có `openems` home `/var/lib/maxiems` được chấp nhận; installer giữ nguyên
home đó và không mở rộng quyền thư mục để upload. Dữ liệu được giữ khi rollback
release; schema migration chỉ đi tiến, không tự downgrade/xóa database.

### PostgreSQL R3

Payload chứa SQL 001–017 trong `database/bms-schema/`. Khi cài mới hoặc
nâng cấp database R3 được quản lý, helper áp dụng các migration chưa cài
trong một transaction bằng role `maxiems_bms` rồi bật `r3Schema=true`. Lỗi
migration hoàn tác transaction. Migration 017 thêm `deleted_at` cho tài khoản
để giữ liên kết lịch sử sau khi xóa. Nếu cần quay về backend yêu cầu schema
cũ hơn, khôi phục cơ sở dữ liệu từ bản sao có phiên bản tương ứng.

Database legacy có `bms.schema_version` cần chuyển dữ liệu sang R3 trước khi
triển khai bản này. Helper báo lỗi khi gặp schema legacy và giữ dữ liệu hiện có.
Với bản cài mới, tài khoản BMS đầu tiên dùng `admin/admin`. Với database R3
đã có tài khoản, bước nâng cấp giữ mật khẩu và dữ liệu tài khoản đã lưu.

### Modbus Server và RRD4J khi cài hoặc cập nhật

`install.sh` tự kiểm tra Modbus Server trước khi khởi động Edge. Nếu cấu
hình hiện hành sử dụng được, installer giữ nguyên thông số. Nếu chỉ có một
cấu hình legacy sử dụng được, installer chuyển nó sang
`Controller.Bms.ModbusServer`. Nếu thiếu cấu hình hoặc không thể chọn một
cấu hình đáng tin cậy do xung đột, installer tạo mới ở trạng thái tắt.

Installer sao lưu cấu hình của hai factory trong giao dịch và khôi phục bản
sao nếu rollback. Khi chỉnh cấu hình đã lưu, installer giữ thêm một bản sao
riêng tại `/var/lib/maxiems/state/deployments/modbus-backup.*` để phục hồi sau
khi cài lại. Installer bỏ qua `rrd4j0` đã bị xóa trong Felix. Nếu
`rrd4j0` vẫn tồn tại, installer tắt component và chỉ khôi phục trạng thái
bật/tắt trước cập nhật khi cần rollback.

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

Nếu thiếu Sway, chọn `--install-sway` để cài từ cache offline. Nếu thiếu Chromium,
chọn `--install-chromium` để cài Snap stable với Internet trên target.
Không chọn các cờ này thì browser/compositor phải có sẵn. Installer chỉ ghi unit/include khi nội dung đổi. Service active với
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

### Vuốt cạnh dưới ngay trong phiên Sway

Full release ARM64 từ v0.0.47 đóng gói `helpers/maxiems-keyboard-gesture`.
Nâng cấp v0.0.46 bằng `sudo ./install.sh local --deploy-option real --kiosk managed`
trên thiết bị đã chạy profile real. Nếu thiết bị đang dùng demo, giữ
`--deploy-option demo`. Trình cài đặt cập nhật include Sway do MAXiEMS quản lý;
các thiết lập riêng trong file Sway chính được giữ. Gesture bắt đầu từ phiên Sway
kế tiếp. Tùy chọn `--kiosk preserve` giữ nguyên cấu hình Sway hiện hữu.

Để có thời gian thử trên màn hình chào Sway, sau khi nâng cấp hãy tạm dừng
Chromium bằng `sudo systemctl stop maxiems-kiosk.service`. Từ SSH, dùng
`loginctl list-sessions` để tìm phiên `admin` trên `seat0 tty1`, rồi dùng
`sudo loginctl terminate-session <TTY1_SESSION_ID>` để getty tự mở phiên Sway
mới. Trên panel, vuốt một ngón từ cạnh dưới lên rồi thả. Controller trong phiên
Sway mở `wvkbd` qua lệnh cục bộ, nên thao tác này dùng được khi Chromium chưa
chạy. Sau khi thử, chạy `sudo systemctl start maxiems-kiosk.service` để mở lại
Chromium. Nếu đã thêm lệnh khởi động binary thử nghiệm độc lập vào cấu hình
cá nhân trước đó, bỏ lệnh đó để dùng duy nhất helper do release quản lý.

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

Trước khi đổi file, helper kiểm tra marker, credential state được quản lý và các bridge `modbus0..2`. Bắt buộc có `modbus0` và `modbus1`. Mỗi ID hiện có phải có đúng một config thuộc factory legacy `Bridge.Modbus.Serial` hoặc factory batch `Bridge.BmsModbus.Serial`; PID/factory/ID phải khớp. Thiếu bridge bắt buộc, trùng ID, symlink, port demo sai index hoặc cấu hình demo ngoài ownership đều dừng trước khi ghi.

| Bridge | Port demo được chuyển | Port thật mặc định |
|---|---|---|
| `modbus0` | `/dev/ttyBMS1` | `/dev/ttyS1` |
| `modbus1` | `/dev/ttyBMS3` | `/dev/ttyS7` |
| `modbus2` | Cổng trống, `/dev/ttyBMS5` ở bản demo cũ, hoặc chưa tạo | `/dev/ttyS9` |

Nếu đã chuyển từ real, helper lấy đường dẫn cổng thật đã lưu và khôi phục trạng thái bật/tắt của `modbus2`. Khi demo được cài mới và chưa có `modbus2`, helper tạo bridge này khi chuyển sang real. Port vật lý custom dạng `/dev/ttyS<N>`, `/dev/ttyUSB<N>` hoặc `/dev/ttyACM<N>` được giữ nguyên. Path khác, bao gồm alias serial không thuộc allowlist, được từ chối để người vận hành xác minh. Migration không kiểm tra dây nối, danh tính module hay xác nhận dữ liệu thực tế; sau cài đặt phải kiểm tra port và batch acquisition trên target.

Bridge ID, baud/parity/timing/log mode hiện có, strings, tài khoản và mật khẩu BMS UI/PostgreSQL được giữ. Mật khẩu quản trị OpenEMS được đặt theo file deploy khi chọn chế độ managed password như mô tả ở trên. Factory legacy được chuyển sang batch bằng migration factory hiện hành. Marker chỉ ghi `real` sau khi tất cả port đã được ghi atomic thành công. Chạy lại flag trên profile `real` là idempotent nếu cả ba bridge đã dùng port vật lý hợp lệ. Marker không rõ nguồn cần được xác minh trước khi chuyển.

Simulator PTY là process ngoài quyền quản lý của deployer; migration ngắt toàn bộ bridge được quản lý khỏi PTY bằng cách đổi port. Simulator đó có thể vẫn chạy nhưng không cấp dữ liệu cho ba bridge thật. Nếu còn component BMS demo/simulator chạy bên trong OpenEMS, migration từ chối và yêu cầu disable component trước; không âm thầm xóa config.

Transaction deploy snapshot cả profile marker và config bridge legacy/batch trước mutation. Nếu ghi dở thất bại, helper phục hồi các file đã chụp; nếu bước sau của deploy thất bại, transaction ngoài phục hồi marker/config cùng release cũ. PostgreSQL và credentials không bị xóa. Rollback release/config không đồng nghĩa rollback schema PostgreSQL hoặc xóa dữ liệu đo đã ghi sau nâng cấp; downgrade schema cần kế hoạch và backup database riêng.

## Chuyển cài đặt real sang demo hai cổng

Trên target, mở thư mục gói BMS có hỗ trợ migration hai chiều rồi chạy:

```bash
sudo ./install.sh local --deploy-option demo --migrate-profile real-to-demo --kiosk preserve
```

Khi deploy qua SSH, thêm `--deploy-option demo --migrate-profile real-to-demo` vào lệnh deploy. Deployer dừng Edge lúc đổi file cấu hình, giữ nguyên database, tài khoản, ID bridge và thiết lập baud/parity/timing. Bridge `modbus2` được tắt và bỏ đường dẫn cổng trong chế độ demo. Nếu Modbus RTU Server hoặc I/O Module đang bật và giữ cổng, hãy tắt ở UI trước khi chuyển profile.

| String demo | Bridge BMS | Cổng BMS đọc | Cổng simulator |
|---|---|---|---|
| 1 | `modbus0` | `/dev/ttyBMS1` | `/dev/ttyBMS2` |
| 2 | `modbus1` | `/dev/ttyBMS3` | `/dev/ttyBMS4` |

Sau khi chuyển thành công, chạy `sudo ./install.sh` **trong thư mục gói simulator CSV** để cài và khởi động `bms-csv-demo.service`. Service tạo hai cặp PTY và mở lại chúng sau reboot. Khi simulator đã được cài, có thể kiểm tra bằng `systemctl status bms-csv-demo.service` và `ls -l /dev/ttyBMS{1,2,3,4}`. Để nhận số đo, cấu hình hai battery string dùng lần lượt `modbus0` và `modbus1` với baud/parity khớp simulator.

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

Hiện có ba lớp migration: (1) backend nâng schema database theo version/migration feature; (2) deployer chuyển config được quản lý, ví dụ legacy bridge factory hoặc manifest component, theo trạng thái config thực tế; (3) chuyển profile theo hướng chỉ định bởi `demo-to-real` hoặc `real-to-demo`. Không duyệt tất cả release theo thứ tự timestamp và không cần cài lần lượt từng bản trung gian. Mỗi migration phải xác định precondition, ownership, snapshot, idempotence và đường rollback; cấu hình không rõ nguồn bị chặn thay vì đoán.

Deployment report ghi phase và kết quả, còn snapshot transaction giữ marker/config trước thay đổi để phục hồi. Đây là lịch sử deployment, không phải ledger migration schema. Xem báo cáo CLI in ở cuối lần deploy và đọc bản đang active trên target:

```bash
readlink -f /opt/maxiems/current
cat /opt/maxiems/current/build-info.txt
cat /opt/maxiems/current/release.txt
sudo cat /var/lib/maxiems/state/bms/deployment-profile
```

### Tùy chọn cài Sway khi deploy

Release hỗ trợ `--install-sway` cho cả `install.sh local` và `install.sh ssh`.
Mặc định không bật. Ví dụ cài đầy đủ kiosk trên target chưa có Sway:

```bash
sudo ./install.sh local --deploy-option real --kiosk managed --install-sway
```

Flag này cài `sway`, `xwayland`, `dbus-user-session`, `fonts-dejavu-core`
từ cache Ubuntu đã được xác minh trong payload, không tải package qua Internet.
Deployer kiểm tra payload có các package gốc trước khi kết nối target; cache phải
chứa đầy đủ dependency closure do `collect-offline-packages.sh` tạo. Package đã
cài được giữ nguyên; thiếu cache/dependency hoặc apt lỗi thì dừng trước activation.
Package OS đã cài không bị gỡ khi rollback hoặc uninstall.

`--kiosk managed` quản lý autologin/Sway/Chromium kiosk. `--kiosk preserve` giữ
nguyên cấu hình và service kiosk; có thể kết hợp `--install-sway` để chỉ bổ sung
package. Flag không cài Chromium: target vẫn phải có `chromium`,
`chromium-browser` hoặc `/snap/bin/chromium` khi dùng kiosk managed.

Cấu hình cảm ứng được giữ đúng một bản trong
`/home/admin/.config/sway/config.d/maxiems-kiosk.conf`, được include từ
`/home/admin/.config/sway/config`:

```text
input type:touch {
    calibration_matrix 0 -1 1 1 0 0
}
```

Không thêm một block trùng trong file chính. Apply/upgrade giữ include, không
thay cấu hình cá nhân không thuộc ownership của MAXiEMS; preserve không sửa nó.

### Cài logo khởi động

```bash
sudo ./install.sh local --deploy-option real --kiosk managed --install-boot-logos
```

Tùy chọn `--install-boot-logos` cũng dùng được với `install.sh ssh`. Deployer
chép `logo.bmp` và `logo_kernel.bmp` từ payload đã xác minh vào phân vùng đang
mount tại `/boot/firmware`. Tùy chọn này hoạt động độc lập với chế độ kiosk.
Logo được ghi trong giao dịch deploy sau khi kiểm tra ứng dụng đã sẵn sàng.
Rollback trả lại file cũ nếu giao dịch thất bại. Thiết bị đọc logo khi khởi
động lần sau.

### Tùy chọn cài Chromium còn thiếu

```bash
sudo ./install.sh local --deploy-option real --kiosk managed --install-sway --install-chromium
```

`--install-chromium` mặc định tắt và độc lập với `--install-sway`,
`--kiosk managed|preserve`; dùng được với cả `local` và `ssh`.

- Nếu Chromium native đang dùng được: giữ nguyên và không chạy APT. Với Snap
  đang dùng được, chỉ bổ sung XWayland/session dependency nếu còn thiếu; không refresh browser.
- Nếu thiếu browser: cài `snapd` và dependency XWayland/session **online bằng
  APT với repository đã cấu hình trên target**, sau đó chạy cố định
  `snap install chromium --channel=stable`. Không dùng cache offline cho bước Chromium.
- **Target cần Internet tới APT repositories và Snap Store** để tải dependency,
  Chromium và base/content Snap.
  Gói `chromium-browser` của Ubuntu là transition sang Snap; không coi một file
  launcher có sẵn là browser đã cài.
- Cập nhật APT tối đa 120 giây, cài dependency tối đa 300 giây; chờ seed Snap
  tối đa 120 giây, cài Chromium tối đa 600 giây. Lỗi package,
  snapd hoặc mạng thì dừng trước khi activate release. Không thêm repository
  bên thứ ba và không dùng `--classic` hay tắt sandbox.
- Khi dùng Snap, installer đảm bảo `xwayland` và `dbus-user-session` có sẵn dù
  không chọn `--install-sway`; không thay cấu hình kiosk nếu chọn preserve.
- Snap đã cài nhưng không chạy được thì báo lỗi để kiểm tra, không refresh hoặc
  gỡ/cài lại tự động. Package/Snap đã cài không bị xóa khi rollback/uninstall.

Supervisor ưu tiên `/snap/bin/chromium` đã xác minh và dùng profile Snap/X11
hiện có. Browser native dùng `/usr/bin/chromium` hoặc `/usr/bin/chromium-browser`.
Launcher transition không có backend Snap hoạt động bị từ chối.

Nguồn: [Ubuntu Chromium transition](https://ubuntu.com/blog/chromium-in-ubuntu-deb-to-snap-transition),
[hướng dẫn chính thức Snapcraft](https://snapcraft.io/install/chromium/ubuntu).

### Tự kiểm tra và bổ sung kiosk bằng một tùy chọn

```bash
sudo ./install.sh local --deploy-option real --kiosk auto
```

`--kiosk auto` kiểm tra lần lượt **Sway → Chromium → tích hợp kiosk** bằng cùng
pipeline local/SSH hiện có. Không cần thêm hai cờ install riêng:

1. Sway và dependency đã đủ, `sway --version` thành công: bỏ qua. Nếu thiếu,
   cài từ cache offline đã xác minh như `--install-sway`.
2. Chromium native/Snap dùng được: giữ nguyên, không refresh. Nếu thiếu browser
   hoặc runtime Snap: dùng luồng `--install-chromium` **online trên target**;
   cần Internet cho APT repositories hiện có và Snap Store.
3. Đảm bảo unit kiosk, autologin tty1, launcher Sway và include touch do MAXiEMS
   quản lý. Thành phần thiếu được tạo lại; cấu hình đã đúng không bị ghi lại
   trong bước chuẩn bị. File custom không nhận diện hoặc symlink gây xung đột
   vẫn bị từ chối.

Mặc định vẫn là `--kiosk managed` để giữ tương thích; `preserve` vẫn giữ nguyên
kiosk. `auto` được ghi đúng trong report nhưng dùng protocol `managed` hiện có
khi cấu hình target, không thêm một installer/privilege path khác.

| Chọn | Kiểm tra/cài Sway | Kiểm tra/cài Chromium | Cấu hình kiosk |
|---|---|---|---|
| `managed` | Chỉ khi thêm `--install-sway` | Chỉ khi thêm `--install-chromium` | Quản lý |
| `preserve` | Chỉ khi thêm `--install-sway` | Chỉ khi thêm `--install-chromium` | Giữ nguyên |
| `auto` | Tự bảo đảm nếu thiếu | Tự bảo đảm nếu thiếu | Quản lý, tái sử dụng luồng hiện có |

Package/Snap đã cài không bị gỡ khi rollback/uninstall. Snapshot/rollback của
cấu hình kiosk giữ nguyên contract managed; không thay mật khẩu hoặc bỏ qua
bước xác thực/preflight.

### Hình nền Sway của kiosk managed

Gói chứa ảnh gốc `logoAT_1280x800.png` tại
`remote/usr/share/maxiems/`. Sway đọc ảnh qua symlink release hiện hành bằng
`fit` và nền trắng, giữ trọn logo ở các độ phân giải mà không crop. `swaybg`
được cài từ cache ARM64 cùng Sway khi chọn `--install-sway` hoặc `--kiosk auto`.

Với `--kiosk managed` hoặc `--kiosk auto`, sau khi ứng dụng mới sẵn sàng,
deployer reload cấu hình của phiên Sway đang chạy qua IPC của user `admin`
và khởi động lại Chromium kiosk để nạp giao diện mới. Nếu chưa có phiên Sway,
Chromium kiosk chờ phiên đồ họa. `--kiosk preserve` giữ nguyên phiên, cấu hình
và dịch vụ kiosk. Khi rollback, helper khôi phục symlink và include cũ rồi thử
reload Sway. Các dịch vụ khác vẫn được khôi phục nếu bước reload thất bại.
Gói kiosk-only chỉ mang ảnh khi full payload nguồn có cấu hình tham chiếu ảnh;
đường dẫn được đổi sang release standalone để không phụ thuộc full current.
