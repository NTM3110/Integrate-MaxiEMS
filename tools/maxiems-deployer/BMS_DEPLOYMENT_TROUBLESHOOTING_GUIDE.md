# Deploy BMS: hiểu từng bước và biết lỗi nằm ở đâu

Khi deploy báo lỗi, bạn cần biết ba điều: bước nào dừng, vì sao nó dừng,
và sau đó thiết bị đang chạy bản nào. Mình sẽ giải thích bằng chính lần deploy
bị lỗi Sway vừa rồi.

## Khi bạn chạy `install.sh`, chuyện gì xảy ra?

Giả sử bạn đã build xong một release folder trên laptop. Folder này có
`install.sh`, chương trình `maxiems-deployer` và gói `payload.zip`.
Trong ZIP là backend, frontend, helper, cấu hình service và các gói cài offline.

Khi bạn chạy `install.sh ssh`, script kiểm tra checksum của các file trong
release rồi gọi deployer. Deployer kết nối vào thiết bị để cài gói đó.
Mỗi tên như `StageRelease` hoặc `ActivateRelease` trên terminal là một bước
trong quá trình này.

```text
Laptop kiểm tra release
        ↓
Kết nối và chuẩn bị thiết bị
        ↓
Chuyển gói sang thiết bị
        ↓
Áp dụng cấu hình → restart → kiểm tra app
        ↓
Chấp nhận bản mới, hoặc xử lý lỗi và rollback
```

Một dòng `Passed` chỉ nói bước đó đã xong. Bạn cần chờ kết quả cuối
`Succeeded` để biết deployment đã thành công.

## Các bước đó chia thành bốn đoạn

**Đầu tiên, deployer kiểm tra và kết nối.** `ValidateInput` kiểm tra input;
`ConnectBootstrap` đăng nhập bằng user bạn chọn, thường là `admin`;
`Preflight` kiểm tra thiết bị có đáp ứng điều kiện cài đặt không.

Sau đó, `ProvisionIdentity` chuẩn bị helper và tài khoản `maxiems-deploy`.
`ReconnectRestricted` kết nối lại bằng tài khoản đó và deploy key. Vì vậy
đăng nhập SSH ban đầu thành công vẫn chưa đảm bảo lần kết nối bằng deploy key
sau đó thành công.

**Tiếp theo, deployer chuẩn bị và chuyển gói.** `InstallPrerequisites` cài
dependency cần thiết. `StageRelease` mở transaction, lưu trạng thái cần phục hồi,
upload và kiểm tra payload. `VerifyRemotePayload` báo bước kiểm tra gói đã xong.

Ở đây, “transaction” có nghĩa là deployer ghi lại những gì cần khôi phục nếu
cài bản mới thất bại. Nó không phải bản sao của toàn bộ hệ điều hành.

**Đến `ActivateRelease`, deployer chọn bản mới và áp dụng cấu hình.** Nó đổi
symlink `/opt/maxiems/current`, cập nhật runtime config, xử lý kiosk nếu chọn
`managed`, rồi thực hiện bootstrap/setup cần thiết. Bước `StartServices` sau
đó mới restart backend và reload nginx.

**Cuối cùng, deployer kiểm tra bản mới.** `ConfigureTailscale` xử lý yêu cầu
Tailscale nếu có; `ReconcileComponents` cập nhật các component properties mà
release quản lý; `HealthCheck` kiểm tra service và API. Khi đạt, transaction
được commit và CLI báo `Succeeded`.

> **Điểm dễ nhầm:** đổi `/opt/maxiems/current` chưa có nghĩa Java mới đã chạy.
> Nếu lỗi trước `StartServices`, process Java cũ vẫn có thể đang chạy và in log.

## Đọc lỗi Sway vừa rồi như thế nào?

Trong log của bạn có đoạn này:

```text
ActivateRelease: Failed
Deployment helper operation 'runtime-config' failed with exit 65
...
Unknown Sway kiosk include; refusing to replace its launcher
```

Đọc từ trên xuống: deployer đang ở **ActivateRelease**, đang gọi operation
**runtime-config**, và operation đó dừng vì **không nhận diện được Sway include**.

`runtime-config` là một nhóm việc: cập nhật systemd/nginx, rồi cập nhật kiosk
nếu mode là `managed`. Lỗi này nằm ở phần kiosk. File liên quan trên thiết bị là:

```text
/home/admin/.config/sway/config.d/maxiems-kiosk.conf
```

Khi nâng cấp, installer muốn ghi phiên bản mới vào file Sway này. Trước khi ghi,
nó đọc nội dung đang có: nếu file giống bản mới hoặc khớp một kiểu cấu hình
MAXiEMS cũ đã biết, installer mới cho phép thay thế. Việc kiểm tra này tránh
ghi đè một file Sway có lệnh riêng mà operator đã thêm.

Trong lần deploy này, file đang có là kiểu MAXiEMS **system service** đã cài
trước đó: Sway chỉ chạy keyboard controller; service systemd phụ trách mở
Chromium. Nhưng bản installer đang chạy chưa nhận diện kiểu file ấy. Nó tưởng
đây là một cấu hình chưa biết và dừng ở `ActivateRelease` trước khi thay file.
Vậy lỗi nằm ở quy tắc nhận diện của installer, không có nghĩa file Sway bị hỏng
hay Chromium của bản mới đã chạy lỗi. Source installer hiện đã có quy tắc nhận
diện kiểu system service này; cần đóng gói nó vào release mới để thử nâng cấp.

Các dòng `pppoe.service ... Proceeding anyway` phía trên là cảnh báo;
dòng `nginx ... test is successful` nói kiểm tra nginx đã đạt. Chúng không phải
nguyên nhân làm lần deploy này dừng.

Sau lỗi còn có block `FailureDiagnostics`, trong đó có log đọc 111 component
thành công và cảnh báo `MODE_NOT_GPIO`. Đây là log thu thập từ app đang chạy.
Nó giúp kiểm tra thiết bị, nhưng không thay đổi nguyên nhân lỗi Sway ở trên.

## Sau lỗi, thiết bị còn chạy bản nào?

Nhìn kết quả cuối terminal. Với lần này, deployer báo:

```text
Rollback: RolledBack
Release and managed component state rolled back and verified.
```

Nghĩa là bản mới không được chấp nhận và deployer báo đã phục hồi trạng thái
được quản lý. Report xác nhận bản thử deploy là `20261019070659-b12b5f653ded`,
còn bản được phục hồi là `20261019022028-2c8b51363b12`.

Để kiểm tra tại thiết bị, SSH vào rồi chạy hai lệnh sau.

<div class="command" data-host="Thiết bị · sau khi SSH" markdown="1">

```bash
readlink -f /opt/maxiems/current
cat /opt/maxiems/current/release.txt
```

</div>

Lệnh đầu cho biết folder đang được chọn. Lệnh thứ hai cho biết release ID,
thời gian build và hash. Sau rollback của ví dụ, bạn cần thấy ID của bản cũ.
Nếu kết quả khác, giữ lại output và kiểm tra report trước khi deploy tiếp.

Nếu kết quả cuối chỉ là `Failed`, chưa thể kết luận máy đang chạy bản nào.
Cần đọc thông tin rollback trong report và kiểm tra `current` như trên.

## Mở report để không phải tìm lại cả terminal

Report nằm trên **máy chạy deployer**. Với SSH deploy từ laptop, đó là laptop;
với local install, đó là thiết bị. CLI in đường dẫn JSON và HTML ở cuối lần chạy.

Ví dụ này dùng đúng report lỗi Sway. Bạn có thể mở bản HTML để đọc:

<div class="command" data-host="Laptop" markdown="1">

```bash
export REPORT="$HOME/.local/share/maxiems-deployer/reports/deployment-275a39ea51fa4ae6acfa4373c1cf5a68.json"
xdg-open "${REPORT%.json}.html"
```

</div>

Khi xem một lần deploy khác, thay đường dẫn bằng report mà lần đó in ra.
Trong report, tìm phase `failed`, đọc `operatorMessage`, rồi đọc `finalState`
và `rollback`. `deploymentId` là ID lần chạy; `releaseId` là ID gói được cài.

<details markdown="1">
<summary>Muốn đọc phần quan trọng bằng terminal thay vì mở HTML</summary>

Laptop cần có `jq`. Dùng biến `REPORT` đã đặt ở trên:

```bash
jq '{releaseId: .releaseId.value, finalState, rollback}' "$REPORT"
jq -r '.phases[] | select(.outcome == "failed") |
  "Phase: \(.phase)\nError: \(.operatorMessage)\n"' "$REPORT"
```

Report viết `activateRelease`, terminal viết `ActivateRelease`; đó là cùng bước.

</details>

## Khi cần xem app trên thiết bị, bắt đầu bằng hai lệnh

Sau khi biết lỗi nằm ở đâu, mới mở log service liên quan. Với backend BMS:

<div class="command" data-host="Thiết bị · sau khi SSH" markdown="1">

```bash
sudo systemctl status maxiems-edge.service --no-pager --full
sudo journalctl -u maxiems-edge.service -n 100 --no-pager
```

</div>

Lệnh đầu cho biết process có sống không và chạy từ lúc nào. Lệnh thứ hai
hiện log gần nhất. Nếu thời điểm bắt đầu service có trước lần deploy lỗi,
đừng coi log đó là bằng chứng backend mới đã được khởi động.

Với lỗi màn hình/kiosk, thay `maxiems-edge.service` bằng
`maxiems-kiosk.service`. Kiosk hiện là **system service**, nên dùng
`sudo systemctl`, không dùng `systemctl --user` để kiểm tra service này.

> **`active` chưa đủ:** backend có thể sống nhưng API chưa sẵn sàng;
> kiosk supervisor có thể sống nhưng đang chờ Sway hoặc trang BMS.
> Cần đọc log và kiểm tra chức năng thực tế.

## Khi cần đi sâu hơn

Bạn không cần đọc hết source để tìm lỗi. Giữ lại bốn thứ: **release ID,
dòng `Failed`, thông báo operation, và kết quả rollback**. Từ đó mới chọn
đúng file hoặc service để kiểm tra.

[Phần tra cứu chi tiết](BMS_DEPLOYMENT_REFERENCE.md) có danh sách phase và path,
lệnh kiểm tra WebSocket/kiosk/GPIO, cách tìm thông báo lỗi trong source,
và cách xử lý transaction còn mở.

Trong đó có một giới hạn cần nhớ: rollback không quay ngược toàn bộ máy và
database. `--keep-failed-release` cũng chỉ áp dụng cho trường hợp HealthCheck
thỏa điều kiện, không giữ bản lỗi Sway ở `ActivateRelease`.

Muốn thực hiện một lần build/deploy mới, quay lại
[guide thao tác](BMS_RELEASE_AND_DEPLOY_RUNBOOK.md).
