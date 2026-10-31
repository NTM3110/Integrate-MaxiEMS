# Handoff tổng thể — Integrate-MaxiEMS

Cập nhật **31/10/2026**, Asia/Ho_Chi_Minh. Đây là điểm bắt đầu để tiếp tục phát triển backend tích hợp và hiểu trạng thái công việc hiện tại. Tài liệu mô tả source cùng bằng chứng đã có; không khẳng định toàn bộ chức năng đã được nghiệm thu trên thiết bị.

## Repository và phạm vi

Workspace trên máy hiện tại: `/home/shou/Documents/ATEnergy/MergeOpenems`.
Backend chính: **`Integrate-MaxiEMS/`**, Git repository riêng, nhánh được xác nhận khi bàn giao: **`bms-implementation`**.

Các commit gần nhất được quan sát:

| Commit | Nội dung |
| --- | --- |
| `c064224` | `build: document and preserve vendored Java dependencies` |
| `cf39c05` | `bms: implement batch acquisition and appliance deployment updates` |
| `f5829ea` | `bms: checkpoint deployment updates and vendor build dependencies` |

Working tree có nhiều thay đổi chưa commit; thời điểm bàn giao có 114 tracked paths thay đổi, chưa tính untracked. Không xem con số này là danh sách staging hoặc trạng thái ổn định cho lần sau. Kiểm diff lại trước mỗi thay đổi/commit.

Các cây liên quan trong workspace cha:

| Cây | Vai trò |
| --- | --- |
| `Integrate-MaxiEMS/` | Backend Java/OSGi, drivers, controllers, dịch vụ, API và deployer hiện hành |
| `maxicom-frontend/` | Frontend BMS Svelte; Git repository riêng |
| `.trellis/` | Task, spec, quyết định và báo cáo kiểm chứng của workspace |
| `docs/deploy-explaination/` | Hướng dẫn target device, file structure và deployment |
| `docs/explanation-guide/` | Renderer/mẫu HTML dùng cho tài liệu giải thích |
| `maxiems/`, `maxicom-bms-svelte/`, `maximuc/` | Các cây khác/đời trước; phải xác định đúng yêu cầu trước khi sửa |

Không áp dụng đường dẫn bundle phẳng hoặc hướng dẫn OpenMUC cũ vào backend hiện hành. Các link đi ra workspace cha trong handoff có thể không tồn tại khi chỉ clone riêng backend.

## Đọc trước khi làm việc

Đọc `AGENTS.md`, `doc/workspace-layout.md`, `apps/README.md`, sau đó README của app cần sửa. Spec hiện hành nằm ở workspace cha `.trellis/spec/integrate-maxiems/backend/` cùng `.trellis/spec/backend/`.

Task đang được tiếp tục trong chat này là **`.trellis/tasks/10-20-bms-alarm-trigger-configuration`**. Đọc `implement.jsonl`/`check.jsonl`, `prd.md`, `design.md`, rồi tài liệu mới nhất. Handoff chi tiết gần nhất: [Alarm/Calibration runtime](../.trellis/tasks/10-20-bms-alarm-trigger-configuration/HANDOFF.md).

Các tài liệu cũ có thể nói tên package hoặc schema trước normalization. Khi mâu thuẫn, đối chiếu source và quyết định user mới nhất; không tự sửa ngược code chỉ để khớp mô tả cũ.

## Cấu trúc source hiện hành

```text
Integrate-MaxiEMS/
├── apps/
│   ├── bms/
│   │   ├── drivers/          Huasu TA/TC và bridge BMS
│   │   ├── controllers/      Calculation, Monitoring, Modbus
│   │   ├── services/         Nghiệp vụ, contracts/models, PostgreSQL
│   │   ├── endpoints/        BMS JSON/WebSocket API
│   │   └── simulator/        Simulator BMS trong workspace
│   ├── ems/                  Controllers/services/inverters/meters/loggers EMS
│   ├── profile-meter/        Meter có current/history/billing/load profile
│   └── shared/               Serial/network/LTE/system/PostgreSQL dùng chung
├── platform/
│   ├── applications/         BMSApp, EdgeApp, BackendApp, BackendEdgeApp
│   ├── protocols/            Bridge dùng chung: Modbus, EDMI, DLMS, IEC...
│   ├── wrappers/             Wrapper thư viện ngoài cho OSGi
│   └── common, edge, backend, devices/
├── cnf/                      Bnd, dependency và Checkstyle
├── tools/
│   ├── workspace/            Discovery và mapping đường dẫn bundle
│   ├── testing/              Runner PostgreSQL disposable
│   └── maxiems-deployer/     Build release, CLI/app, helper và kiosk
├── tests/workspace/          Kiểm cấu trúc source
├── scripts/                  Keyboard/GPIO/Wi-Fi helper
├── config*, data*            Môi trường runtime; kiểm ignore và ownership
└── .bnd-workspace/, generated/, build/   Output/cache/view được tạo khi build
```

`settings.gradle` và `tools/workspace/settings-layout.gradle` phát hiện bundle trong `apps/` và `platform/`. Gradle vẫn dùng tên bundle như `:io.openems.edge.bms.service:test`. `.bnd-workspace/` là view Bnd được tạo; sửa source thật trong `apps/`/`platform/`, không sửa output. Tra vị trí cũ bằng `tools/workspace/legacy-paths.json`.

## Kiến trúc BMS và quyền sở hữu

| Bundle | Trách nhiệm |
| --- | --- |
| `io.openems.edge.bms.huasu.ta` / `.tc` | Channels và mapping Modbus cell/string |
| `io.openems.edge.bms.bridge.modbus` | Thu thập batch BMS qua bridge; kiểm source cho topology thực |
| `io.openems.edge.controller.bms` | Controller chạy theo scheduler: calculation, monitoring, projection Modbus |
| `io.openems.edge.bms.service` | Contracts/models, string lifecycle, auth, calibration, alarm, measurement/history, email, migration |
| `io.openems.edge.bms.api` | Endpoint JSON-RPC/WebSocket, auth/parse/response |
| `io.openems.edge.shared.postgresql` | JDBC/Hikari và pool factory; không sở hữu schema BMS |

```text
TA/TC channels
    → Calculation controller → BmsCalculationSnapshot
        ├── Monitoring controller → BmsMonitoringSnapshot
        │       ├── Live API / UI / Modbus
        │       ├── Alarm Processor → DB transaction → GPIO / Email
        │       └── History selector → số đo được chọn theo mục 14
        └── Calibration Worker → checkpoint / selected evidence / kết quả
```

Calculation ở controller, JSON endpoint đọc/orchestrate qua service. String lifecycle tạo/quản lý TA/TC/calculator; controller không tự tạo chúng. Giữ các ID/PID/component name tương thích, kể cả khi Java package thay đổi.

Service package theo `io.openems.edge.bms.service.<feature>.contracts|model|implement`. API/controller chỉ import contracts/models đã export; JDBC/repository ở phần implement private. Không làm service phụ thuộc ngược vào controller hoặc API.

Calculator chính: `apps/bms/controllers/io.openems.edge.controller.bms/src/io/openems/edge/bms/controllers/calculation/ControllerBmsHuasuTcBulkCreatorImpl.java`.

## Snapshot và dữ liệu

`BmsCalculationSnapshot` là kết quả nguyên khối của calculator. Monitoring và Calibration dùng identity nguồn `generation + sequence`; đọc cùng snapshot nhiều lần không tạo mẫu vật lý mới. Monitoring còn có identity publication riêng cho lần công bố; không dùng publication revision để tăng debounce hoặc cộng Ah.

Current phải theo mapping cấu hình. Mặc định POSITIVE nghĩa dương là xả, âm là nạp. Đường đọc Huasu/calculator đã được yêu cầu chia raw cho 10; kiểm actual codec trước khi thay scale simulator. String SoC dùng trung bình; String SoH minimum giữ theo yêu cầu, khác SoH mean của tín hiệu lịch sử mục 14.

Live snapshot ở RAM khác selected history và kết quả bất biến. Không thêm lịch sử mọi poll để tiện readback.

## PostgreSQL, alarm và Calibration hiện tại

BMS sở hữu schema `bms`, bootstrap/migration/repository/transaction. Shared PostgreSQL chỉ cấp pool; provider cấu hình `id=bms` có precedence, PID legacy được giữ tương thích. Không hardcode credential hoặc di chuyển migration sang shared.

Task Alarm đã triển khai typed storage, policy theo string, alarm lifecycle, UI config/history, lịch sử measurement chọn theo mục 14 và email từ committed transitions. Handoff task và báo cáo triển khai là nơi tra acceptance cụ thể; không suy toàn bộ gate đã xong từ việc compile thành công.

Các quyết định quan trọng:

- Không lưu JSON/JSONB/document JSON trong TEXT hoặc generic EAV; API/RAM/SQL projection JSON vẫn hợp lệ.
- Bỏ pipeline `monitoring_raw`, 5m/10m/hourly và history_state; history mới theo mục 14, không append mọi frame hoặc tự thêm retention.
- Giữ PK/FK nghiệp vụ và source identity cần chống replay; bỏ metadata reference/hash lặp đã thống nhất.
- Alarm phân biệt điều kiện tức thời trên Monitoring với occurrence/transition đã debounce và commit trong DB.
- Email dùng committed RAISED/CLEARED và typed delivery queue; SMTP ở ngoài transaction. Không hứa exactly-once delivery.
- API discharge cũ `bms.tools.discharge.*` ngừng ghi, giữ đọc archive. Không phục hồi worker ghi cũ.
- Calibration giữ nguyên lifecycle/guard/formula. Stage/process attempt phân biệt Redo; stage-only không tạo process giả.

**Source mới nhất là schema 14**, sau gộp runtime: **71 bảng, 121 FK, 2 view** đã xác nhận trên DB disposable. Gộp năm checkpoint thường và targets vào `calibration_runtime`; endpoint vào discharge checkpoint; bỏ bảy bảng. Chỉ Discharge giữ frame/cell trước đó để chứng minh cutoff. Non-discharge không persist bộ số đo live mới nhất. Selected evidence/report/10 Ah vẫn giữ.

Xem [kế hoạch runtime](../.trellis/tasks/10-20-bms-alarm-trigger-configuration/runtime-consolidation-plan.html), [cây bảng](../.trellis/tasks/10-20-bms-alarm-trigger-configuration/db-table-tree.html), [report rộng](../.trellis/tasks/10-20-bms-alarm-trigger-configuration/implementation-report.html).

## Meter và shared ngoài BMS

`apps/profile-meter/` có Elster A1700, EDMI, Landis DLMS và dịch vụ Maximeter/energy calculator. Bridge IEC62056-21, EDMI, DLMS nằm trong `platform/protocols/`, sở hữu port/session/worker. Device meter sở hữu workflow/register/OBIS mapping theo model. Không đưa catalog vendor vào bridge generic hoặc mở cùng port bởi nhiều worker.

Shared serial/network/system giữ tương thích PID/package cũ khi cần. Không đổi network backend hoặc chạy import toàn cấu hình chỉ vì chuyển thư mục. `config.manager` import hiện có quyền ADMIN và có thể thay cấu hình rộng; chưa xem là import riêng từng app nếu chưa có filtering tương ứng.

Các task protocol có ngữ cảnh riêng ở workspace cha: `09-22-profile-meter-protocol-architecture`, `09-22-dlms-meter-model-obis-mapping`, `09-22-iec62056-bridge-worker-a1700`. Không coi các task đó đã nghiệm thu phần cứng chỉ từ handoff này.

## Build backend và frontend

Yêu cầu backend: **JDK 21**, Gradle wrapper/Bnd. Dependency Maven khai báo trong `cnf/pom.xml`, `cnf/build.bnd` và wrapper Bnd. Máy clone mới có thể cần mạng tải dependency lần đầu.

Từ root `Integrate-MaxiEMS`, build bundle đã sửa rồi resolve/export BMS riêng:

```bash
bash ./gradlew :io.openems.edge.bms.service:jar :io.openems.edge.bms.api:jar
bash ./gradlew :io.openems.edge.application:resolve.BMSApp
bash ./gradlew :io.openems.edge.application:export.BMSApp --rerun
```

Executable:
`platform/applications/io.openems.edge.application/generated/distributions/executable/BMSApp.jar`.
Resolve/export không thay thế test. Không coi JAR cũ là source mới nếu export bị UP-TO-DATE; kiểm thời điểm/build output. `buildEdge` là runtime Edge tổng quát, khác profile BMSApp.

Frontend BMS tại workspace cha `maxicom-frontend/`:

```bash
npm ci
npm run check
npm run build
npm run dev
```

Chỉ `npm ci` khi cần cài dependencies; kiểm `package.json` trước. Dev thường 5173; `VITE_BMS_WS_PORT` mặc định 8085. Felix Edge thường 8080. Đây là cổng dự kiến, không phải bằng chứng service đang chạy.

Runtime Java cần `-Dfelix.cm.dir` tuyệt đối tới config riêng và `-Dopenems.data.dir` riêng. Đừng chạy hai JVM cùng cache/config/ports. Không start profile thật chỉ để thử UI nếu nó sẽ mở phần cứng hoặc gửi email.

## Clone và JAR cần giữ

Đọc [doc/vendored-jars.md](doc/vendored-jars.md). Bảy JAR đã được theo dõi gồm Gradle wrapper, JSON Logic, RevPi, RXTX, Java-WebSocket binary/source và **`imr-java-client-1.0.0.jar`** cho EDMI. Không bỏ các JAR này theo ignore chung; không commit dependency cache hoặc executable tạo từ build.

Khi clone workspace cha, dùng submodule initialization theo tài liệu repository. Backend là repo riêng nên commit backend và cập nhật pointer workspace là hai thao tác cần xác định rõ.

## Kiểm thử và bằng chứng gần nhất

Ưu tiên test đúng bundle/chức năng, không chạy lại toàn workspace để lấp gate không liên quan. Mixed JUnit 4/5 cần runner thực sự nhận test; count 0 hoặc skipped không phải pass.

Từ backend, kiểm cấu trúc:

```bash
python3 -m unittest discover -s tests/workspace -v
```

PG fixtures phải dùng DB disposable. Runner có sẵn:

```bash
python3 tools/testing/run-bms-postgres-tests.py '*TypedCalibrationSchemaPostgresTest'
```

Đọc [tools/testing/README.md](tools/testing/README.md) và runner hiện tại trước khi chạy. Fixtures có thể `DROP SCHEMA bms CASCADE`; **không trỏ `BMS_TEST_POSTGRES_*` vào DB demo/vận hành**. Chạy fixture dùng chung schema tuần tự. Init hook `maxParallelForks=1` cần đặt sau `projectsEvaluated` nếu build ghi đè cấu hình sớm. Chỉ một Gradle execution trên workspace tại một thời điểm.

Bằng chứng đợt runtime ngày 31/10/2026:

| Gate | Kết quả |
| --- | --- |
| Service compile | Đạt |
| PG typed schema + Discharge monitor cuối | 31/31 pass, 0 skipped (19 + 12) |
| FE chọn live/evidence | 5/5 pass |
| FE check/build | 0 lỗi / build đạt; 137 CSS warnings hiện hữu |
| Independent review | Không còn finding trong phạm vi runtime |
| Browser end-to-end/runtime thật | Chưa thực hiện cho đợt runtime này |

Bằng chứng persistent ignored: `data-bms-demo/runtime-verification/test.log`, `summary.json`; summary xác nhận `exitCode=0`, `cleanup=true`. XML cuối ở `.bnd-workspace/io.openems.edge.bms.service/generated/test-reports/test/`. Đừng lấy XML cũ ngày 29/10 từ vị trí output khác làm bằng chứng mới.

Các kết quả test rộng trước đó thuộc snapshot source tương ứng, không chứng minh mọi chức năng trên toàn cây hiện tại. Các failure `DlmsTest.manualCommunicationTest`/`EdmiClientTest` do signature `MeterClient.login()` từng được ghi nhận ở cây cũ `maxiems/`; kiểm lại source cụ thể trước khi áp kết luận sang `Integrate-MaxiEMS`.

## Deployment và release

Pipeline BMS hiện hành thuộc **`tools/maxiems-deployer/`**. Đọc:

- [BMS_RELEASE_AND_DEPLOY_RUNBOOK.md](tools/maxiems-deployer/BMS_RELEASE_AND_DEPLOY_RUNBOOK.md).
- [BMS_DEPLOYMENT_ARCHITECTURE_AND_HANDOFF.md](tools/maxiems-deployer/BMS_DEPLOYMENT_ARCHITECTURE_AND_HANDOFF.md).
- [BMS_DEPLOYMENT_TROUBLESHOOTING_GUIDE.md](tools/maxiems-deployer/BMS_DEPLOYMENT_TROUBLESHOOTING_GUIDE.md).

C# source ở `src/Maxiems.Deployer.Core`, `.Infrastructure`, `.Cli`, `.App`; tests riêng dưới `tests/`. Release builder là `build-bms-release.sh`, installer/uninstaller ở `release/`, remote/bootstrap payload dưới `payload/`. Các script OpenMUC release cũ không đại diện pipeline này.

Release user-facing dùng version notes tích lũy; metadata build/hash dùng nhận diện payload, không thay lịch sử giải thích. Workspace `release.txt` có mục tới v0.0.32 khi bàn giao; đây **không chứng minh schema14/runtime mới đã đóng gói**. Không chỉnh artifact đã phát hành để giả một release mới.

Phải phân biệt Linux SSH/sudo, OpenEMS management, Felix console và BMS user credential. Kiểm auth/preflight/profile migration bằng source hiện hành; không bypass lỗi profile bằng xóa trạng thái mù. Schema14 có contract DROP nên release rollback không tự khôi phục schema13; cần kế hoạch backup/restore phù hợp.

Kiosk có installer/helper/Sway config riêng. User đã yêu cầu chế độ kiểm thành phần thiếu và cài Sway/Chromium/kiosk theo lựa chọn; Chromium nếu thiếu được cài online trên target qua Snap Store, không xây Chromium offline. User cũng yêu cầu touch calibration:

```text
input type:touch {
    calibration_matrix 0 -1 1 1 0 0
}
```

Đây là contract phải giữ khi sửa kiosk. Trạng thái triển khai/chấp nhận của từng option cần đối chiếu code/task deployer; chưa có nghiệm thu target mới trong đợt runtime.

## Môi trường demo trên máy bàn giao

DB demo riêng ở `data-bms-demo/typed-db-20261030`, lần cuối xác nhận **schema13**, loopback `127.0.0.1:55433`, DB `bms_demo_typed`, user `bms_demo`. Credential private, không chép vào handoff. Source schema14 chưa được áp vào DB đó trong đợt này.

Script PG `start.sh`/`stop.sh`/`connect.sh`, app launcher trong `dev-runtime/`. Launcher có thể viết lại ConfigAdmin khi start; đọc trước khi sửa config. Host đã reset trong phiên kiểm thử, vì vậy không khẳng định server còn chạy. Kiểm process/cổng trước khi restart.

Simulator full calibration ngoài repo ở `/home/shou/Documents/ATEnergy/BMS/demo`. Có `democtl` với các mode initial/recovery/discharge. User chốt giữ weak cell cutoff khoảng126,7Ah và tăng plateau Initial Boost60s. Có cảnh báo scale TC simulator so với driver/calculator và chiều NEGATIVE; đọc calibration-demo-guide/stage audit trước khi chạy. Không tự sửa flow hoặc giả process để phù hợp demo. Hai bridge demo là yêu cầu hiện tại, không tạo cổng thứ ba giả.

## Bước tiếp tục và quy tắc bàn giao

Nếu tiếp tục thử runtime mới: đọc handoff task, kiểm trạng thái dev, backup DB demo, build/export backend mới rồi kiểm migration và UI bằng môi trường cô lập đúng mục đích. Không chạy fixture schema-drop trên DB demo. Kiểm browser mới là gate UI thực tế; unit/build không thay thế.

Nếu tiếp tục alarm/email/history: đọc PRD/design/report task rộng; kiểm từng acceptance với source mới nhất. User yêu cầu không cập nhật checklist nữa. Chưa commit/release, chưa archive toàn task.

Nếu commit: xác định phạm vi trong đúng repo, review diff và chỉ stage file được yêu cầu. Không revert unrelated changes, không `git add .`, không commit credential/log/database/cache/generated/packaged release vô tình. Giữ tài liệu dự án mới bằng tiếng Việt.

Handoff này là bản snapshot tổng thể. Quyết định mới sau ngày bàn giao cần được cập nhật vào spec/task chịu trách nhiệm trước khi dựa vào đây để triển khai target.


## Cập nhật commit theo yêu cầu user — 31/10/2026

Sau snapshot bàn giao phía trên, user yêu cầu commit và push backend. Các thay đổi đã được chia thành:

- `68018b2`: BMS typed storage, alarm/history/Email, dung sai điện áp và runtime schema14; kèm runner/test liên quan.
- `7dd171a`: deployer preflight/reinstall/password workflow, optional Sway/Chromium/kiosk và keyboard; kèm helper/packaging tests.
- Handoff này được commit riêng. Các ghi chú “chưa commit” ở phần snapshot/task cũ mô tả thời điểm trước yêu cầu mới này. Frontend và workspace cha là repo riêng, chưa được commit/push trong thao tác backend này.

Remote GitHub được kiểm tra chỉ có `main`; push sẽ tạo nhánh `bms-implementation`. Không force-push hoặc đổi `main`.

Kiểm tra bổ sung trước commit: helper **93/93**, packaging **33/33**, CLI .NET **41/41** đạt. Sửa một fixture packaging để đoạn script trích xuất không chạy lẫn logic retained-release mới.

Lượt .NET solution có **31 lỗi đã đối chiếu không thuộc diff commit**: 18 Core do fixture phase-order có `FailureDiagnostics`, 8 Infrastructure cần `powershell.exe` không có trên Linux, 4 catalog fixture manifest v1 trong khi verifier yêu cầu v2, và 1 test substring shell policy nhận nhầm literal nhận diện legacy `sh -c`. Core tổng 136 (118 pass/18 fail), Infrastructure tổng226 (212 pass/13 fail/1 skip). Không coi solution suite là pass; không sửa các fixture ngoài phạm vi chỉ để có kết quả xanh.

Source/test/doc được commit; runtime, DB, credential, log, artifact và generated output đã được loại khỏi staging. Không có deploy hoặc migration DB demo trong thao tác commit này.
