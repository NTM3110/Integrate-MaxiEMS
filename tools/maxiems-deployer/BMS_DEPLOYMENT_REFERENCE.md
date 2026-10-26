# Tra cứu deployment BMS

Đây là phần tra cứu chi tiết. Nếu mới bắt đầu, đọc
[Giải thích deploy và cách tìm lỗi](BMS_DEPLOYMENT_TROUBLESHOOTING_GUIDE.md)
trước. Các lệnh dưới đây ghi rõ chạy trên **laptop** hay **thiết bị**.

- Đang có lỗi trên terminal: bắt đầu ở mục **1**, sau đó mở report theo mục **5**.
- Muốn biết thiết bị đang chạy bản nào: dùng các lệnh ở mục **6**.
- Muốn hiểu toàn bộ quá trình: đọc mục **2–4**.
- Muốn tìm lỗi về source: đọc ví dụ ở mục **8**.

Muốn build và deploy theo từng lệnh, dùng
[Hướng dẫn tạo release và deploy](BMS_RELEASE_AND_DEPLOY_RUNBOOK.md).
Muốn tra chi tiết kiến trúc, dùng
[Kiến trúc deployment](BMS_DEPLOYMENT_ARCHITECTURE_AND_HANDOFF.md).

## 1. Khi deploy báo lỗi, bắt đầu từ đâu?

Đọc theo thứ tự này:

1. Tìm dòng đầu tiên có dạng `TênBước: Failed`.
2. Trong dòng đó, tìm operation bị lỗi, ví dụ `runtime-config`, `stage`, `status`.
3. Đọc thông báo cụ thể của operation. Một operation có thể trả nhiều dòng;
   dòng đầu có thể chỉ là cảnh báo, còn nguyên nhân dừng nằm ở dòng sau.
4. Đọc kết quả cuối: `Succeeded`, `RolledBack` hay `Failed`.
5. Mở JSON/HTML report được in ở cuối terminal để lưu lại bằng chứng.

Ví dụ lỗi vừa gặp:

```text
ActivateRelease: Failed Deployment helper operation 'runtime-config' failed with exit 65:
Configuration file .../pppoe.service is marked executable. ... Proceeding anyway.
nginx: configuration file ... test is successful
Unknown Sway kiosk include; refusing to replace its launcher
```

Cách đọc:

| Phần trong log | Nghĩa là gì? |
| --- | --- |
| `ActivateRelease` | Đang chuyển sang release mới và áp dụng cấu hình runtime. |
| `runtime-config` | Lệnh đang cài/cập nhật systemd, nginx và kiosk nếu chọn `managed`. |
| `exit 65` | Chương trình con kết thúc với lỗi. Phải đọc thông báo đi kèm để biết nguyên nhân; riêng con số này chưa đủ. |
| `pppoe.service ... Proceeding anyway` | Cảnh báo; chương trình tiếp tục chạy. |
| `nginx ... successful` | Kiểm tra cú pháp nginx đã đạt. |
| `Unknown Sway kiosk include...` | Helper không nhận diện được cấu hình Sway hiện có và dừng trước khi thay launcher. Đây là lỗi chặn lần deploy này. |

Trong trường hợp này, file Sway là cấu hình do release trước của MAXiEMS tạo ra.
Installer thiếu nhánh nhận diện phiên bản system service đó. Đây là lỗi
tương thích khi nâng cấp trong installer; không phải bạn nhập sai cấu hình.

Sau lỗi gốc, terminal còn in nhiều dòng `FailureDiagnostics`. Đó là thông tin
thu thập để kiểm tra thiết bị. Một lỗi xuất hiện trong block này có thể đã có
từ trước và không phải nguyên nhân làm deploy dừng.

## 2. Laptop và thiết bị làm những việc gì?

Trên laptop có ba thành phần:

- **Source code**: nơi sửa frontend, backend, helper và installer.
- **Release folder**: gói đã build, chứa `install.sh`, `maxiems-deployer`,
  `payload.zip`, checksum và `release.txt`.
- **Deployer**: chương trình điều phối quá trình cài đặt, in progress và ghi report.

Trên thiết bị có chương trình BMS đang chạy, cấu hình đang dùng, database và
các helper thực hiện việc cài đặt với quyền root.

```text
LAPTOP                                      THIẾT BỊ

./install.sh ssh
    │ kiểm tra checksum của release
    ▼
maxiems-deployer
    │ kết nối SSH bằng user admin
    │ chuẩn bị tài khoản maxiems-deploy
    │ kết nối lại bằng deploy key
    ├──────────────────────────────────────► helper cài đặt
    │ gửi payload.zip                         │ kiểm tra gói
    │                                         │ tạo release directory
    │                                         │ đổi /opt/maxiems/current
    │                                         │ cấu hình và restart service
    │ kiểm tra API/service                    │
    ◄─────────────────────────────────────────┘
    │
    └─ ghi JSON/HTML report trên laptop
```

`./install.sh local` chạy từ folder đã copy lên thiết bị. Script chuẩn bị
bootstrap SSH loopback tạm rồi gọi cùng deployment engine trên chính thiết bị;
vì thế thứ tự phase, migration, health check và rollback vẫn dùng chung.
Report của local mode nằm trên máy chạy installer, không nằm trên laptop.

Ba thông tin được hỏi ở terminal phục vụ ba việc khác nhau:

| Prompt | Dùng để làm gì? |
| --- | --- |
| `Bootstrap SSH / sudo password` | Đăng nhập bằng user bootstrap, thường là `admin`, và chạy bước chuẩn bị cần sudo. |
| `SSH private-key passphrase` | Mở khóa private key trên máy chạy deployer để kết nối bằng key. |
| `OpenEMS management password` | Đăng nhập API quản trị OpenEMS để kiểm tra và cập nhật component. Đây là credential khác với BMS UI. |

## 3. Từng bước trong terminal làm gì?

`Running` nghĩa là bước đang thực hiện. `Passed` chỉ xác nhận bước đó đạt,
chưa xác nhận toàn bộ deployment thành công.

| Thứ tự | Phase | Công việc | Nếu fail, kiểm tra trước |
| --- | --- | --- | --- |
| 1 | `ValidateInput` | Kiểm tra input và compatibility của payload/component manifest. `install.sh` còn kiểm checksum trước khi gọi CLI. | Path file, `.pub` cạnh key, checksum, CLI có tương thích payload không. |
| 2 | `ConnectBootstrap` | SSH vào thiết bị bằng user đã truyền qua `--user`. | IP, port SSH, user, mật khẩu/key, host trust. |
| 3 | `Preflight` | Kiểm tra điều kiện thiết bị như Ubuntu, architecture và các xung đột được policy kiểm tra. Sai lệch đồng hồ hiện là warning. | Thông báo `Target preflight failed: ...` và từng issue cụ thể. |
| 4 | `ProvisionIdentity` | Cài helper/sudoers, chuẩn bị user `maxiems-deploy`, cài public key cho các bước sau. | Quyền sudo của bootstrap user, file helper và sudoers. |
| 5 | `ReconnectRestricted` | Kết nối lại bằng user `maxiems-deploy` và private key đã cung cấp. | Key có khớp `.pub`, passphrase và trạng thái tài khoản deploy. |
| 6 | `InstallPrerequisites` | Cài các dependency cần thiết từ gói offline theo policy hiện tại. | Log APT/dpkg, package cache, architecture và dung lượng. |
| 7 | `StageRelease` | Mở transaction, snapshot trạng thái cần phục hồi, upload và kiểm tra payload trên thiết bị. | Operation `begin` hay `stage` bị lỗi; transaction cũ còn mở, truyền file, hash, dung lượng. |
| 8 | `VerifyRemotePayload` | Báo hoàn tất kiểm tra remote; phần kiểm tra thực tế đã nằm trong `stage` hoặc xác minh release hiện hữu khi redeploy. | Đọc lỗi ở `StageRelease` nếu quá trình kiểm tra gói dừng tại đó. |
| 9 | `ActivateRelease` | Chuyển `current`, áp dụng runtime config, kiosk, bootstrap OpenEMS và BMS setup. | Operation cụ thể: `activate`, `runtime-config`, `bootstrap-config`, `bms-setup`. |
| 10 | `StartServices` | Restart Edge và reload nginx. | `systemctl status`, `journalctl`, `nginx -t`. |
| 11 | `ConfigureTailscale` | Xử lý cấu hình Tailscale theo request. Có thể không cần thay đổi gì. | Lỗi Tailscale nếu request có sử dụng tính năng này. |
| 12 | `ReconcileComponents` | Đăng nhập OpenEMS, áp dụng component properties được manifest quản lý và đọc lại để xác minh. | Management password, API, component ID/factory và property gây lỗi. |
| 13 | `HealthCheck` | Kiểm tra runtime, UI, BMS readiness, OpenEMS API; kiểm tra bổ sung khi request yêu cầu. Nếu đạt, commit transaction. | Operation/probe nào fail, service, listener, API authentication, schema readiness. |

Một số kiểm tra file, host fingerprint và lời nhắc mật khẩu diễn ra trước khi
dòng `ValidateInput: Running` xuất hiện. Nếu CLI dừng sớm, đọc lỗi terminal;
không phải mọi lỗi sớm đều đã có report deployment.

**Đổi `current` chưa có nghĩa Java mới đã chạy.** Trong `ActivateRelease`,
symlink có thể đã trỏ bản mới nhưng process Java cũ chỉ được restart ở
`StartServices`. Vì vậy khi fail trong `ActivateRelease`, log batch của Java
đang chạy không chứng minh release mới hoạt động được.

**HealthCheck đạt cũng chưa chứng minh màn hình đã mở Chromium hoặc touch đúng.**
Những phần này cần kiểm tra process và màn hình thực tế ở mục 7.

## 4. Các file nằm ở đâu?

### Trên laptop

```text
Integrate-MaxiEMS/tools/maxiems-deployer/
├── src/                     C# deployment engine
├── remote/                  helper, unit và template đưa vào payload
├── release/install.sh       source của entrypoint installer
└── artifacts/<release>/
    ├── install.sh
    ├── maxiems-deployer
    ├── payload.zip
    ├── payload.zip.sha256
    ├── payload.zip.manifest.json
    ├── SHA256SUMS
    └── release.txt

~/.local/share/maxiems-deployer/reports/
├── deployment-<id>.json
└── deployment-<id>.html
```

Nếu có đặt `XDG_DATA_HOME`, report nằm trong
`$XDG_DATA_HOME/maxiems-deployer/reports`. Đường dẫn CLI in ở cuối là đường
dẫn cần dùng cho chính lần chạy đó.

### Trên thiết bị

| Path | Nội dung và ý nghĩa |
| --- | --- |
| `/opt/maxiems/releases/<release-id>/` | Nội dung của một release đã giải nén và kiểm tra. |
| `/opt/maxiems/current` | Symlink trỏ release đang được chọn. |
| `/opt/maxiems/current/release.txt` | Lịch sử phiên bản công khai cộng dồn. |
| `/opt/maxiems/current/build-info.txt` | Release ID, thời gian build UTC, Git revision, payloadHash. |
| `/opt/maxiems/current/edge/openems.jar` | Executable backend của release. |
| `/opt/maxiems/current/ui/` | Frontend static của release. |
| `/var/lib/maxiems/shared/config/` | ConfigAdmin đang dùng, được giữ qua các release. |
| `/etc/systemd/system/maxiems-edge.service` | Unit khởi động backend. |
| `/etc/systemd/system/maxiems-kiosk.service` | System service quản lý Chromium, process chạy bằng user `admin`. |
| `/etc/nginx/sites-available/maxiems` | Cấu hình web server và proxy WebSocket. |
| `/home/admin/.config/sway/config.d/maxiems-kiosk.conf` | Cấu hình Sway do installer kiosk quản lý. |
| `/usr/local/libexec/maxiems-deploy-helper` | Entry point deployment gọi các operation được cho phép. |
| `/usr/local/libexec/maxiems-deploy-ops` | Triển khai transaction và gọi các helper con. |
| `/usr/local/libexec/maxiems-kiosk-ops` | Kiểm tra/cài/cập nhật các asset kiosk. |
| `/usr/local/sbin/` | Entry point runtime như time, network, GPIO helper. |
| `/var/lib/maxiems/state/deployments/<release-id>/` | Trạng thái và snapshot của deployment transaction. |
| `/run/maxiems-deploy-transaction/id` | Release ID của transaction đang mở, nếu có. |

Database và shared config không nằm trong frontend build hoặc trong executable
JAR. Đổi release không có nghĩa tạo lại toàn bộ dữ liệu vận hành.

## 5. Mở report và đọc đúng kết quả cuối

**Chạy trên laptop.** Dùng đường dẫn ở cuối log. Đây là ví dụ report lỗi Sway:

```bash
export REPORT="$HOME/.local/share/maxiems-deployer/reports/deployment-275a39ea51fa4ae6acfa4373c1cf5a68.json"
xdg-open "${REPORT%.json}.html"
```

Đọc phần quan trọng ngay trong terminal, nếu laptop có `jq`:

```bash
jq '{deploymentId, releaseId: .releaseId.value, finalState, rollback}' "$REPORT"
jq -r '.phases[] | select(.outcome == "failed") |
  "Phase: \(.phase)\nTime: \(.startedAt)\nError: \(.operatorMessage)\n"' "$REPORT"
```

Report dùng `activateRelease`, terminal hiển thị `ActivateRelease`; đó là cùng
một phase. `deploymentId` là ID **lần chạy**, còn `releaseId` là ID **gói được
triển khai**. Chạy lại cùng gói có thể tạo deployment ID khác.

| Kết quả | Bạn nên hiểu thế nào? |
| --- | --- |
| `Succeeded` / JSON `succeeded` | Các kiểm tra yêu cầu đã đạt và transaction được commit. |
| `RolledBack` / JSON `rolledBack` | Bản mới không được chấp nhận; deployer báo đã phục hồi trạng thái được quản lý. Đọc `rollback.priorReleaseId` và `priorReleaseRestored`. |
| `Failed` / JSON `failed` | Chưa thể kết luận thiết bị đang chạy bản nào. Có thể fail trước transaction, rollback không hoàn tất, hoặc cố ý giữ bản lỗi để inspect. Đọc report và kiểm tra `current`. |

Trong report lỗi Sway:

```text
releaseId:            20261019070659-b12b5f653ded
finalState:           rolledBack
priorReleaseRestored: true
priorReleaseId:       20261019022028-2c8b51363b12
```

Nghĩa là deploy thử bản `...070659...` thất bại, rồi phục hồi bản `...022028...`.
Tên folder build trên laptop không đủ để biết target đang chạy bản nào.

Rollback chỉ phục hồi các trạng thái mà transaction quản lý. Nó không phải
snapshot toàn bộ hệ điều hành: bootstrap helper/key, package đã cài và schema
migration database không được hiểu là sẽ quay ngược toàn bộ. Schema migration
hiện là forward-only; rollback không drop database để quay về schema cũ.

## 6. Kiểm tra nhanh thiết bị sau một lần deploy lỗi

**Từ laptop**, đăng nhập:

```bash
ssh admin@192.168.4.127
```

**Các lệnh tiếp theo chạy trên thiết bị.**

Xem release đang được chọn và thời gian thiết bị:

```bash
readlink -f /opt/maxiems/current
cat /opt/maxiems/current/build-info.txt
cat /opt/maxiems/current/release.txt
date -Is
```

Xem backend có chạy và được khởi động lúc nào:

```bash
sudo systemctl status maxiems-edge.service --no-pager --full
sudo systemctl show maxiems-edge.service -p MainPID -p ActiveEnterTimestamp -p ExecStart
sudo journalctl -u maxiems-edge.service -n 100 --no-pager
```

`active (running)` chỉ nói process đang sống. API hoặc một bundle BMS bên trong
Java vẫn có thể chưa sẵn sàng. Đọc lỗi cụ thể trong journal và kết quả API probe.

Thu thập bộ chẩn đoán giống deployer:

```bash
sudo /usr/local/libexec/maxiems-deploy-helper diagnostics
```

Lệnh này chỉ đọc trạng thái Edge, journal gần nhất và listener. Nó không restart
service hoặc chạy lại deployment.

Nếu cần xem đúng khoảng thời gian lỗi Sway trong ví dụ:

```bash
sudo journalctl -u maxiems-edge.service \
  --since '2026-10-19 07:10:00 UTC' \
  --until '2026-10-19 07:13:00 UTC' --no-pager
```

Log CLI dùng `+00:00`, trong khi journal thiết bị có thể hiển thị `+07:00`.
`07:11 UTC` và `14:11 +07:00` là cùng thời điểm.

## 7. Chọn nhóm lỗi để kiểm tra sâu hơn

### UI mở được nhưng báo “BMS backend disconnected”

Frontend static và API là hai phần khác nhau. Với cấu hình hiện tại:

```text
Browser → http://IP:80 → nginx → UI static
Browser → ws://IP/websocket → nginx → 127.0.0.1:8085 → BMS API
```

**Trên thiết bị:**

```bash
sudo systemctl status nginx maxiems-edge.service --no-pager
sudo nginx -t
sudo ss -ltnp | grep -E ':(80|8080|8084|8085|502|1502)([[:space:]]|$)'
curl -sS -o /dev/null -w 'UI HTTP status: %{http_code}\n' http://127.0.0.1/
sudo tail -n 60 /var/log/nginx/error.log
sudo journalctl -u maxiems-edge.service -n 100 --no-pager
```

| Cổng | Vai trò |
| --- | --- |
| 80 | nginx phục vụ UI và proxy `/websocket`. |
| 8080 | Felix Web Console. |
| 8085 | BMS WebSocket API. |
| 8084 | Management REST/JSON-RPC, chỉ bind loopback. |
| 502 hoặc 1502 | Modbus Server khi đã được bật và cấu hình dùng cổng đó. Không phải hai cổng luôn cùng mở. |

UI HTTP `200` chỉ xác nhận trang static trả về. Nó không xác nhận đăng nhập
WebSocket. Nếu `8085` không có listener, xem Edge; nếu có nhưng browser không
kết nối, xem nginx proxy và lỗi WebSocket trong browser.

### Kiosk service active nhưng màn hình chưa có Chromium

System service chạy Python supervisor. Supervisor có thể đang chờ Sway session
hoặc trang BMS; trạng thái `active` chưa chứng minh Chromium đã mở.

**Trên thiết bị:**

```bash
sudo systemctl status maxiems-kiosk.service getty@tty1.service --no-pager --full
sudo journalctl -u maxiems-kiosk.service -n 100 --no-pager
pgrep -a -u admin -f 'sway|chromium|maxiems-keyboard-controller|wvkbd-mobintl'
cat /home/admin/.config/sway/config.d/maxiems-kiosk.conf
```

Kiểm tra theo thứ tự: local login → Sway → Chromium → trang BMS → bàn phím.
Dừng ở bước đầu tiên chưa hoạt động để tìm log tương ứng.

Với kiosk system service hiện tại, dùng `sudo systemctl status
maxiems-kiosk.service`. Lệnh `systemctl --user ...` kiểm tra một namespace
khác và có thể chỉ thấy unit cũ hoặc báo không có unit.

### `MODE_NOT_GPIO` trong log alarm

Backend đang yêu cầu ghi alarm ra IO nhưng GPIO helper đọc lại mode hiện tại
và trả rằng cổng chưa ở mode GPIO. Xem mode trong Maintenance → GPIO Alarm và
việc cổng có đang dùng cho UART hay không trước khi đổi mode.

Lỗi này không đồng nghĩa TA/TC ngừng được đọc. Trong log Sway vừa rồi,
`success=111 failed=0` và `snapshot published` cho thấy dữ liệu vẫn được thu
thập, còn ghi alarm ra IO không được xác nhận. Không tự đổi UART sang GPIO chỉ
vì nhìn thấy dòng lỗi, vì thiết bị có thể đang dùng UART đó.

### `StageRelease ... operation 'begin' failed`

Có thể còn một transaction mở từ lần giữ release lỗi để inspect. **Trên thiết bị:**

```bash
sudo cat /run/maxiems-deploy-transaction/id
```

Nếu file không có, nguyên nhân cần được tìm trong thông báo `begin` và report;
không tự kết luận đây luôn là lỗi lock.

Nếu có, lấy đúng ID đó, đối chiếu report trước rồi kiểm tra:

```bash
export FAILED_RELEASE='ID_LAY_TU_FILE_VA_REPORT'
sudo /usr/local/libexec/maxiems-deploy-helper transaction-status "$FAILED_RELEASE"
```

Nếu đó là transaction bạn giữ lại để inspect và đã quyết định quay về bản cũ,
lệnh sau **thay đổi trạng thái thiết bị**:

```bash
cd /
sudo /usr/local/libexec/maxiems-deploy-helper rollback "$FAILED_RELEASE"
readlink -f /opt/maxiems/current
```

Không xóa lock bằng tay hoặc chỉ đổi symlink `current`: cách đó bỏ qua việc
phục hồi service/config nằm trong transaction.

Rollback thủ công bằng helper chỉ phục hồi release, service và các file đã
được helper snapshot. Nó không gọi bước restore/verify component qua OpenEMS
API của C# recovery. Nếu lần deploy đã đổi component ở `ReconcileComponents`,
cần kiểm tra riêng cấu hình component đó sau rollback thủ công.

## 8. Trace từ lỗi terminal về đúng source code

Bạn chỉ cần phần này khi muốn biết chính xác lệnh nào phát ra lỗi.

Ví dụ Sway có đường đi như sau:

```text
DeploymentEngine.cs: ActivateRelease
    → RunAsync("runtime-config", ["managed"])
    → sudo /usr/local/libexec/maxiems-deploy-helper runtime-config managed
    → maxiems-deploy-ops: nhánh runtime-config
        ├─ gọi maxiems-runtime-config-ops: systemd/nginx
        └─ gọi maxiems-kiosk-ops: kiểm tra Sway include
    → exit 65 + "Unknown Sway kiosk include..."
    → CLI đánh dấu ActivateRelease Failed
    → lấy FailureDiagnostics
    → rollback + ghi report
```

**Trên laptop**, tìm nguyên văn dòng lỗi trong source:

```bash
cd /home/shou/Documents/ATEnergy/MergeOpenems/Integrate-MaxiEMS/tools/maxiems-deployer
rg -n -F 'Unknown Sway kiosk include' remote src
rg -n -F 'runtime-config' remote/usr/local/libexec src/Maxiems.Deployer.Infrastructure/Deployment
```

| Muốn tìm gì? | File source để bắt đầu |
| --- | --- |
| Thứ tự phase, activate/start/health/failure | `src/Maxiems.Deployer.Infrastructure/Deployment/DeploymentEngine.cs` |
| Kết nối SSH và bootstrap | `src/Maxiems.Deployer.Infrastructure/Deployment/SshBootstrapSession.cs` |
| CLI option, default kiosk mode | `src/Maxiems.Deployer.Cli/CliOptions.cs` |
| Helper operation nào được chấp nhận | `remote/usr/local/libexec/maxiems-deploy-helper` |
| `begin`, `stage`, `activate`, `rollback` | `remote/usr/local/libexec/maxiems-deploy-ops` |
| Runtime unit/nginx | `remote/usr/local/libexec/maxiems-runtime-config-ops` |
| Sway/kiosk upgrade | `remote/usr/local/libexec/maxiems-kiosk-ops` |
| BMS database/profile bootstrap | `remote/usr/local/libexec/maxiems-bms-setup` |
| Restore và xác minh sau lỗi | `src/Maxiems.Deployer.Infrastructure/Deployment/DeploymentFailureRecovery.cs` |

**Source vừa sửa có thể khác payload đã build.** Deployer lấy helper từ ZIP
được truyền vào. Sửa file trong repository không làm `payload.zip` cũ thay đổi.

Kiểm tra một file nhỏ ngay trong gói đã deploy; không cần giải nén backend JAR:

```bash
export RELEASE_DIR='/duong/dan/toi/folder/release-can-kiem-tra'
cat "$RELEASE_DIR/release.txt"
unzip -p "$RELEASE_DIR/payload.zip" remote/usr/local/libexec/maxiems-kiosk-ops |
  grep -n -F 'Unknown Sway kiosk include'
unzip -p "$RELEASE_DIR/payload.zip" remote/etc/sway/maxiems-kiosk.conf
```

Đối chiếu với file thực tế **trên thiết bị**:

```bash
sudo cat /home/admin/.config/sway/config.d/maxiems-kiosk.conf
sudo grep -n -F 'Unknown Sway kiosk include' /usr/local/libexec/maxiems-kiosk-ops
```

Helper bootstrap dưới `/usr/local/libexec` có thể đã được cập nhật trước khi
release bị rollback. Vì vậy cần đọc cả helper đã cài và release ID; không suy
ra phiên bản helper chỉ từ `/opt/maxiems/current`.

## 9. Khi nào dùng `--keep-failed-release`?

Dùng khi cần giữ bản mới để kiểm tra **lỗi HealthCheck**. Khi điều kiện giữ
release được thỏa mãn, CLI kết thúc `Failed`, bản mới vẫn active và transaction
còn mở. Sau khi inspect, rollback transaction đó trước deploy lần tiếp theo.

Option này không bỏ qua mọi rollback. Nó không giữ bản bị lỗi tại
`ActivateRelease`, nên không giải quyết lỗi Sway trong ví dụ.

`--kiosk preserve` có nghĩa installer giữ kiosk do thiết bị tự quản lý.
Nó không phải cách sửa mặc định cho lỗi nâng cấp kiosk MAXiEMS; trường hợp
installer không nhận diện asset của chính release cũ cần sửa compatibility.

## 10. Gửi những gì để người khác hỗ trợ trace?

Bạn chỉ cần gửi:

1. Lệnh deploy đã chạy và `release.txt` của gói đó.
2. Dòng `Phase: Failed` cùng toàn bộ thông báo operation đi kèm.
3. Block `FailureDiagnostics`, kết quả cuối và JSON report.
4. Kết quả `readlink -f /opt/maxiems/current` trên thiết bị sau khi deploy kết thúc.
5. Nếu lỗi liên quan màn hình: kiosk journal và nội dung Sway include.

Không cần gửi private key, mật khẩu hoặc file chứa database credentials.
Report đã có cơ chế che secret; vẫn kiểm tra nội dung trước khi chia sẻ ngoài nhóm.

Tài liệu được đối chiếu với deployment engine hiện tại và report
`deployment-275a39ea51fa4ae6acfa4373c1cf5a68` ngày 2026-10-19.
