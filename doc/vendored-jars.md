# Các JAR cần giữ khi clone backend

Bảy file dưới đây đã được Git theo dõi, bao gồm `imr-java-client-1.0.0.jar`.
Sáu thư viện đã có trong commit `f5829ea`; không cần chép lại từ máy build.
Quy tắc `.gitignore` cho phép chính xác các đường dẫn thư viện này để không
vô tình bỏ sót khi cập nhật hoặc di chuyển dependency.

| Đường dẫn từ root backend | Dung lượng (byte) | Nơi sử dụng |
|---|---:|---|
| `.gradle-wrapper/gradle-wrapper.jar` | 46175 | Gradle launcher (`gradlew` và `build.gradle`). |
| `apps/ems/controllers/io.openems.edge.controller.generic.jsonlogic/lib/json-logic-java-1.0.0.jar` | 54646 | JSON Logic; `bnd.bnd` cùng bundle nhúng trực tiếp. |
| `apps/ems/services/io.openems.edge.io.revpi/lib/librevpi-dio-java.jar` | 53356 | RevPi DIO; `bnd.bnd` cùng bundle nhúng trực tiếp. |
| `platform/protocols/io.openems.edge.bridge.onewire/lib/RXTXcomm.jar` | 60866 | OneWire serial; `bnd.bnd` cùng bundle nhúng trực tiếp. |
| `platform/wrappers/io.openems.wrapper/lib/Java-WebSocket-sources.jar` | 154615 | Source nhúng qua `Java-WebSocket.bnd` (`OSGI-OPT/src`). |
| `platform/wrappers/io.openems.wrapper/lib/Java-WebSocket.jar` | 134880 | WebSocket; `Java-WebSocket.bnd` nhúng trực tiếp. |
| `platform/wrappers/io.openems.wrapper/lib/imr-java-client-1.0.0.jar` | 2807938 | IMR EDMI; `imr-java-client.bnd` tạo wrapper, bridge EDMI dùng wrapper này. |

## Kiểm tra tính toàn vẹn

```text
b3a875ddc1f044746e1b1a55f645584505f4a10438c1afea9f15e92a7c42ec13  .gradle-wrapper/gradle-wrapper.jar
0d284a1021e784022615a1ad942790f0bedd1e7c4c86eb8d961c2095a9c95cfa  apps/ems/controllers/io.openems.edge.controller.generic.jsonlogic/lib/json-logic-java-1.0.0.jar
accc009d2b0fb5a595fd2652ca3e37118d5873a0c9fcec86bf22fc94492a877a  apps/ems/services/io.openems.edge.io.revpi/lib/librevpi-dio-java.jar
fad92a8a2cb110627fb840f160c2576bb64ea27cfacdfd424dec584e8013a23f  platform/protocols/io.openems.edge.bridge.onewire/lib/RXTXcomm.jar
68f57ff63dc6112042242d7cecf9e5e9cbf74708f15089abf3da6220713a1094  platform/wrappers/io.openems.wrapper/lib/Java-WebSocket-sources.jar
aee5857029ebefb8d243080b0550774d559af2db8f0c8cac12a7f0a080c53f37  platform/wrappers/io.openems.wrapper/lib/Java-WebSocket.jar
fabbfa283b1f511e7dedee6e01b32370aceb0a36933044977d4ee2ba894d7665  platform/wrappers/io.openems.wrapper/lib/imr-java-client-1.0.0.jar
```

Kiểm tra ngày 2026-10-26: cả bảy file trong `git archive HEAD` đều là JAR hợp lệ
và có nội dung trùng byte với file trên máy hiện tại. Cả sáu tham chiếu `lib/*.jar`
trong các file Bnd đều có trong bản export chỉ chứa file đã commit.

## Clone từ workspace cha

`Integrate-MaxiEMS` là Git submodule. Khi clone workspace cha, dùng
`git clone --recurse-submodules <repository-url>`. Với bản clone đã có, chạy
`git submodule update --init --recursive` từ root workspace để tải backend
và các JAR theo đúng commit mà workspace ghi nhận.

## Dependency tải khi build

Các thư viện Maven khác được khai báo trong `cnf/pom.xml`, `cnf/build.bnd` và
`platform/wrappers/io.openems.wrapper/bnd.bnd`. Gradle/Bnd tải chúng từ repository
được cấu hình; máy clone mới cần JDK 21 và mạng khi tải dependency lần đầu.
Các index local `cnf/release/index.xml` và `cnf/templates/index.xml` hiện rỗng;
không có JAR riêng bị bỏ sót trong hai repository này.

Không commit `cnf/cache/`, `.gradle/`, `generated/`, executable `build/*.jar`
hoặc cache OSGi trong thư mục dữ liệu runtime. Đây là đầu ra/cache có thể tạo lại.
Kiểm tra inventory không thay thế kiểm thử phần cứng hoặc full build trên máy mới.
