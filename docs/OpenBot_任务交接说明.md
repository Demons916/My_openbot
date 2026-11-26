# OpenBot 目标跟随任务交接说明

更新日期：2026-11-22

项目路径：

```text
E:\arduino\openbot1\OpenBot
```

Git 基线提交：

```text
5e3fecb7 Code fixes after the restructure (#561)
```

本文档供接手的智能体直接继续调试。当前工程包含大量未提交修改，不要回退或覆盖。

## 最新实施状态（2026-11-22 16:08）

- 已保留编码器闭环，并确认固件只在 `ctrl_left == ctrl_right` 时启用同速闭环。
- 最新 Nano 固件已编译通过：`13026` 字节，占程序空间 `42%`。
- Windows 当前未识别到 Nano 串口，`arduino-cli board list` 返回 `No boards found`，因此尚未烧录。
- 最新 APK 已重新编译并成功覆盖安装，包含 `GYRO_YAW_SIGN = -1`、
  摄像头光轴航向、停车后航向保持和独立 `20ms` 控制回路。
- 新增 `FinalHeadingController` 及其 9 项单元测试，测试全部通过。
- 目标位置使用 `30%` 进入、`25%` 释放的框面积迟滞，避免检测框在阈值附近抖动时反复重建目标。
- 到达目标后冻结目标航向；每次陀螺仪纠偏最多 `3°`，不会重新进入视觉大转向。
- 直行、视觉转向终止和停车航向保持已移入独立的 `20ms / 50Hz` 控制线程。
- 视觉推理现在只发布 `STOP / STRAIGHT / TURN / GOAL` 模式、基础左右轮速和目标中心误差。

## 直接接手提示词

```text
请接手 OpenBot 两驱小车目标跟随和航向控制任务。

项目根目录：
E:\arduino\openbot1\OpenBot

先完整阅读：
docs\OpenBot_任务交接说明.md

当前工程有未提交修改，禁止 git reset、checkout 覆盖或删除现有修改。

当前核心问题：
1. 直行仍可能明显跑偏。App 已加入手机 game_rotation_vector 航向 PD 控制，
   直行起步时记录基准，使用帧间隔 dt 修正。
2. 最新 Nano 固件尚未确认烧录。必须重新编译并烧录 Nano。
3. 固件闭环只有在 left/right 命令完全相等时才可做同速平衡，
   不得覆盖陀螺仪产生的有意差速。
4. 最新陀螺仪转向目标符号修复尚未完成长测。
5. 停车后最终航向保持已实现，仍需实车确认低速纠偏量。
6. 当前 Nano 和 ADB 手机均未连接，烧录和 APK 安装等待硬件重新连接。

优先顺序：
1. 保留现有修改。
2. 连接 Nano 后先烧录最新固件。
3. 手机连接确认后进行实车日志验证。
4. 清空手机 files/openbot_run.log。
5. 实车测试直行、左右转向和接近目标停车。
6. 拉取完整日志，验证 Gyro turn target 与 turned 是否同号，
   直行 heading error 是否收敛，串口左右 RPM 是否受控。
7. 检查 Final heading 日志，确认冻结目标不随检测抖动改写，且每次纠偏不超过 3°。
```

---

## 1. 当前目标

手机端 OpenBot 使用横屏摄像头检测 `person`，控制两驱小车完成：

1. 自动接近目标。
2. 直行时通过手机陀螺仪维持航向。
3. 转向时先停车，再严格单轮原地转向。
4. 使用视觉目标角度和陀螺仪实际转角停止转向。
5. 接近目标框大小阈值后停车。
6. 超声波检测距离小于等于 `50cm` 时停车。
7. 最终停车时尽量正对目标，不能明显越过中心。

用户明确不喜欢周期性转向脉冲，要求连续平滑转向。

---

## 2. Codex 工作区注意事项

当前聊天最初绑定的是：

```text
D:\codex\codex-shop
```

该目录不是 Git 仓库，因此 Codex UI 创建 Worktree 分支会失败。

实际代码仓库是：

```text
E:\arduino\openbot1\OpenBot
```

如需从当前对话创建聊天分支，应选择：

```text
Same directory / 当前目录
```

不要选择 `New worktree`。如果需要真正的 Git worktree，请先把 Codex 项目切换到 `E:\arduino\openbot1\OpenBot`。

---

## 3. 设备和工具

手机：

```text
HUAWEI ALN-AL00
Android 12
ADB serial: LNG0224618006633
```

Android 工具：

```text
JDK: E:\arduino\tools\jdk-17.0.2
Android SDK: E:\arduino\tools\android-sdk
Gradle: E:\arduino\tools\gradle-8.9
ADB: E:\arduino\tools\android-sdk\platform-tools\adb.exe
```

Arduino：

```text
Board: Arduino Nano
FQBN: arduino:avr:nano:cpu=atmega328old
Port: COM6
USB serial chip: FTDI VID_0403 PID_6001
```

Arduino CLI：

```text
E:\arduino\Arduino IDE\resources\app\lib\backend\resources\arduino-cli.exe
```

---

## 4. 当前部署状态

### Android APK

最新 APK 已编译：

```text
E:\arduino\openbot1\OpenBot\robot\android\app\build\outputs\apk\debug\robot-debug.apk
```

安装包信息：

```text
versionName=v0.9.0
versionCode=900
buildTime=2026-11-22 16:06:52
size=63051629 bytes
```

安装结果：`Success`。安装完成后手机 USB 连接断开，因此未能继续读取包版本信息。

### Nano 固件

最新固件已成功编译，但当前没有检测到 Nano 串口，尚未烧录。

最后一次确认成功的烧录早于后续这些修改：

- 直行闭环只在左右命令完全相等时启用。
- 转向增益调整。
- 陀螺仪转向目标符号修复。
- 直行陀螺仪修正上限提高到 `0.50`。
- 转向目标/实际角度的最新日志验证。

接手后必须先重新烧录 Nano，再进行有效测试。

### 当前手机日志

手机内部日志文件：

```text
/data/data/org.openbot.app.robot/files/openbot_run.log
```

最后一次检查时为 `0` 字节，准备用于下一轮测试。

---

## 5. 未提交文件

当前 Git 状态中的重要修改：

```text
 M firmware/openbot/openbot.ino
 M robot/android/app/src/main/AndroidManifest.xml
 M robot/android/app/src/main/java/org/openbot/app/robot/OpenBotApplication.java
 M robot/android/app/src/main/java/org/openbot/app/robot/common/CameraFragment.java
 M robot/android/app/src/main/java/org/openbot/app/robot/env/ImageUtils.java
 M robot/android/app/src/main/java/org/openbot/app/robot/objectNav/ObjectNavFragment.java
 M robot/android/app/src/main/java/org/openbot/app/robot/tracking/MultiBoxTracker.java
 M robot/android/app/src/main/java/org/openbot/app/robot/vehicle/UsbConnection.java
 M robot/android/app/src/main/java/org/openbot/app/robot/vehicle/Vehicle.java
?? docs/openbot_object_tracking_reverse_engineering.md
```

不要使用 `git reset --hard`、`git checkout --` 或覆盖这些文件。

---

## 6. 各文件职责

### AndroidManifest.xml

- 主界面固定为横屏。
- 禁用本地 dummy Firebase 的自动初始化，避免启动崩溃。

### CameraFragment.java

- CameraX 横屏预览。
- 使用真实显示旋转常量，而不是角度值。
- 修复过：

```text
Unsupported surface rotation: 90
```

- PreviewView 使用兼容模式，绑定失败时自动回退分辨率。

### ImageUtils.java

- `getDisplayRotation()` 返回 `Surface.ROTATION_*` 常量。
- `getScreenOrientation()` 返回角度值。

不要再次把角度值直接传给 CameraX `setTargetRotation()`。

### OpenBotApplication.java

- 使用 `RunLogTree` 把 Timber 日志追加到：

```text
files/openbot_run.log
```

- 每次 App 启动会清空旧文件。
- 日志包含 App、视觉、陀螺仪、串口数据和异常。

### UsbConnection.java

- Nano 串口数据同时写入 Android Log 和 Timber 文件日志。
- 日志关键字：

```text
Serial data received from USB: w...
Serial data received from USB: s...
```

### Vehicle.java

- 默认速度倍率：`128`。
- 新版 App 心跳会发送 `k87` 开启固件左轮前馈标定。
- 手机端不再重复做 87% 左轮缩放。

### MultiBoxTracker.java

负责视觉框到车辆控制的状态机。

### ObjectNavFragment.java

负责：

- 相机帧推理；
- 视觉控制结果；
- 手机陀螺仪注册和航向控制；
- 最终下发 `Control`；
- 日志文件内容。

### firmware/openbot/openbot.ino

负责：

- Nano 电机 PWM；
- 编码器 RPM；
- 左右速度闭环；
- 声纳停车；
- `k87` 左轮标定协议。

---

## 7. 视觉目标控制状态机

当前 `MultiBoxTracker` 参数：

```java
TURN_TRIGGER_THRESHOLD = 0.20f;
TURN_TARGET_DEADBAND = 0.08f;
GOAL_ALIGN_DEADBAND = 0.10f;
TARGET_BOX_AREA_RATIO = 0.30f;
TARGET_BOX_RELEASE_AREA_RATIO = 0.25f;
AUTO_SPEED_LIMIT = 0.85f;
AUTO_TURN_LIMIT = 0.72f;
TURN_START_LIMIT = 0.55f;
TURN_THROTTLE_SMOOTHING = 0.22f;
TURN_STOP_SETTLE_MS = 300;
CENTER_BRAKE_LOOKAHEAD_SECONDS = 0.35f;
CENTER_BRAKE_HOLD_MS = 250;
TARGET_LOSS_GRACE_MS = 500;
```

主要行为：

1. 目标中心误差超过 `0.20` 开始转向判断。
2. 接近目标时，误差超过 `0.10` 仍需对准。
3. 转向开始前，两轮先输出 `0` 保持 `300ms`。
4. 转向时严格一正一零：

```text
左转：left = positive, right = 0
右转：left = 0, right = positive
```

5. 中途转向目标为中央 `8%` 死区。
6. 目标框面积达到画面面积 `30%` 后锁存目标位置；低于 `25%` 才释放。
7. 预测中心误差将快速越界时提前停车，再重新判断。
8. 单帧检测丢失只停车，不立即清除转向状态；连续丢失超过 `500ms` 才重置。

不要再恢复周期性脉冲转向。用户已明确反对该方案。

---

## 8. 手机陀螺仪航向控制

传感器：

```java
Sensor.TYPE_GAME_ROTATION_VECTOR
```

当前手机采用竖直安装，摄像头朝向车头。航向不是直接取
`orientationAngles[0]`，而是把摄像头光轴投影到水平面：

- 后摄光轴：设备 `-Z`。
- 前摄光轴：设备 `+Z`。
- 用 `atan2(-forwardEast, forwardNorth)` 计算车头航向。
- 右转使航向角减小，与 `GYRO_YAW_SIGN = -1` 保持一致。
- 摄像头接近垂直向下时水平分量过小，该帧不更新航向。

无该传感器时回退：

```java
Sensor.TYPE_ROTATION_VECTOR
```

采样：

```text
SENSOR_DELAY_GAME，约 20ms / 50Hz
```

当前参数：

```java
GYRO_HEADING_DEADBAND_DEG = 1.0f;
GYRO_HEADING_KP = 0.020f;
GYRO_HEADING_KD = 0.0030f;
GYRO_HEADING_KI = 0.005f;
GYRO_HEADING_MAX_DIFF = 0.50f;
STRAIGHT_HEADING_INTERRUPT_GRACE_MS = 700;
GYRO_TURN_MAX_BEARING_DEG = 30.0f;
GYRO_TURN_MIN_BEARING_DEG = 2.0f;
GYRO_TURN_DEADBAND_DEG = 1.2f;
GYRO_TURN_TIMEOUT_MS = 3000;
GYRO_TURN_COOLDOWN_MS = 250;
TARGET_VISIBILITY_GRACE_MS = 500;
GYRO_YAW_SIGN = -1.0f;
FINAL_ALIGN_VISUAL_START_DEADBAND = 0.05f;
FINAL_ALIGN_GYRO_DEADBAND_DEG = 1.5f;
FINAL_ALIGN_MAX_STEP_DEG = 3.0f;
FINAL_ALIGN_SETTLE_MS = 120;
FINAL_ALIGN_STEP_COOLDOWN_MS = 150;
FINAL_ALIGN_TIMEOUT_MS = 500;
FINAL_ALIGN_CONTROL = 0.50f;
```

### 直行

- 每次进入新的直行状态时记录当前航向。
- 使用帧间隔 `dt` 计算 PD 修正。
- App 输出左右差速。
- 短暂停车或目标丢帧在 `700ms` 内保留基准。

### 转向

- 视觉中心误差换算为目标角度，最大 `30°`。
- 记录转向开始航向。
- 陀螺仪测量实际转角。
- 达到目标角度、方向错误或超时后停车。
- 转向结束后重新建立直行基准。

### 已经修复的重要符号错误

旧代码：

```java
Math.copySign(bearingDeg * GYRO_YAW_SIGN, centerError);
```

这会让 `GYRO_YAW_SIGN = -1` 无效。现已改为：

```java
Math.copySign(bearingDeg, centerError) * GYRO_YAW_SIGN;
```

接手后必须用新日志确认：

```text
Gyro turn start 的 target 符号
Gyro turn finish 的 turned 符号
```

两者应同号，并且实际转角应逐渐接近目标角度。

### 停车后最终航向保持

`FinalHeadingController` 在目标框面积首次达到 `30%` 时进入目标状态：

1. 用当时的视觉中心误差计算并冻结期望航向。
2. 检测框中心在后续帧轻微抖动时，不改写冻结航向。
3. 先制动 `120ms`，再严格单轮低速连续转动。
4. 单次陀螺仪纠偏最多 `3°`；若总误差更大，分步收敛。
5. 航向误差进入 `1.5°` 死区后保持停车。
6. 目标短暂丢失 `500ms` 内保留冻结航向；框面积低于 `25%` 或持续丢失后退出目标状态。

目标状态激活后，导航层不会再把视觉偏差交给常规大转向状态机。

### 独立 20ms 航向控制回路

视觉推理频率仍由 TFLite 决定，通常约 `7~11Hz`。航向外环不再依附视觉帧：

```text
视觉线程
-> 更新模式：STOP / STRAIGHT / TURN / GOAL
-> 更新基础左右轮速
-> 更新目标中心误差

航向控制线程（20ms / 50Hz）
-> 读取最新手机航向
-> 执行直行 PD / 转向结束判断 / 停车航向保持
-> 发生变化时下发 Control
```

控制线程在左右轮命令变化超过 `0.005` 时立即发送串口命令，并在命令不变时每
`200ms` 重发一次，避免 USB 重连后保持旧状态。界面控制信息最多每 `100ms`
更新一次。视觉结果超过动态超时时间后，控制线程立即归零停车。
日志中的 `Straight heading ... dt` 现在应接近 `0.02`，而不再是视觉帧间隔
`0.08~0.20`。

---

## 9. Nano 固件和闭环控制

当前源码参数：

```cpp
#define COAST_MODE 0
const unsigned int STOP_DISTANCE = 50;
const unsigned long MOTOR_CONTROL_INTERVAL = 100;
const float MOTOR_KP = 1.2f;
const float MOTOR_KI = 0.4f;
const float MOTOR_OUTPUT_LIMIT = 140.0f;
const int MOTOR_OUTPUT_SLEW_PER_CYCLE = 30;
```

左轮静态前馈：

```text
App 心跳发送 k87
固件默认 100，收到 k87 后左轮前馈为 87%
```

闭环特点：

- 编码器采样和串口显示分离。
- 目标 PWM 变化超过限制时清零积分。
- PID 不允许改变电机方向。
- 每个控制周期 PWM 最多改变 `30`。
- 转速为 `0` 时清零 RPM 和编码器计数。

闭环优先级修改：

```cpp
bool straight_command = ctrl_left == ctrl_right;
```

含义：

- 只有左右命令完全相等时，才用两侧平均 RPM 做同速直行平衡。
- 只要 App 的陀螺仪产生左右差速，固件就把它视为有意差速，不会强行拉平。

这个修改必须烧录 Nano 后才会生效。

---

## 10. 声纳

声纳已启用：

```text
Trigger -> D12
Echo -> D11
```

停车阈值：

```cpp
STOP_DISTANCE = 50cm
```

满足以下条件立即清零左右控制：

```cpp
distance_estimate <= 50 &&
(ctrl_left > 0 || ctrl_right > 0)
```

倒车不受声纳停车限制。

---

## 11. 构建和安装

### Android

```powershell
$env:JAVA_HOME = 'E:\arduino\tools\jdk-17.0.2'
$env:ANDROID_HOME = 'E:\arduino\tools\android-sdk'
$env:ANDROID_SDK_ROOT = $env:ANDROID_HOME
$env:GRADLE_USER_HOME = 'C:\Users\Lenovo\.gradle'

cd E:\arduino\openbot1\OpenBot\robot\android
& 'E:\arduino\tools\gradle-8.9\bin\gradle.bat' :robot:assembleDebug --offline
```

APK：

```text
E:\arduino\openbot1\OpenBot\robot\android\app\build\outputs\apk\debug\robot-debug.apk
```

安装：

```powershell
& 'E:\arduino\tools\android-sdk\platform-tools\adb.exe' `
  -s LNG0224618006633 install -r `
  'E:\arduino\openbot1\OpenBot\robot\android\app\build\outputs\apk\debug\robot-debug.apk'
```

### Nano

```powershell
cd E:\arduino\openbot1\OpenBot

& 'E:\arduino\Arduino IDE\resources\app\lib\backend\resources\arduino-cli.exe' `
  compile --fqbn arduino:avr:nano:cpu=atmega328old firmware\openbot

& 'E:\arduino\Arduino IDE\resources\app\lib\backend\resources\arduino-cli.exe' `
  upload -p COM6 --fqbn arduino:avr:nano:cpu=atmega328old firmware\openbot
```

如果 COM6 被占用：

1. 关闭 Arduino IDE 串口监视器。
2. 确认没有 `serial-monitor.exe` 占用 COM6。
3. 再执行 upload。

---

## 12. 日志采集

### 手机日志文件

App 内部文件：

```text
files/openbot_run.log
```

拉取完整日志：

```powershell
& 'E:\arduino\tools\android-sdk\platform-tools\adb.exe' `
  -s LNG0224618006633 exec-out `
  run-as org.openbot.app.robot cat files/openbot_run.log `
  | Set-Content -Path 'D:\codex\codex-shop\openbot_run_latest.log' -Encoding utf8
```

清空日志：

```powershell
& 'E:\arduino\tools\android-sdk\platform-tools\adb.exe' `
  -s LNG0224618006633 shell am force-stop org.openbot.app.robot

& 'E:\arduino\tools\android-sdk\platform-tools\adb.exe' `
  -s LNG0224618006633 shell run-as org.openbot.app.robot `
  truncate -s 0 files/openbot_run.log
```

### 关键日志

```text
Tracking target:
Straight heading baseline:
Straight heading:
Gyro turn start:
Gyro turn finish:
Final heading align start:
Final heading hold correction start:
Final heading align finish:
Serial data received from USB: w...
Serial data received from USB: s...
```

### 历史日志结论

在修复符号错误前，日志中多次出现：

```text
Gyro turn start: error=+0.316 target=+9.5 deg
Gyro turn finish: turned=-5.7 deg target=+14.9 deg
```

目标和实际转角频繁反号，证明原转向符号路径错误。

也已观察到：

```text
Straight heading: error=8.0 correction=0.100
```

说明旧的最大修正量经常饱和。当前已提高到 `0.50`。

最新符号修复后尚未完成一次足够长的实机日志验证。

---

## 13. 当前已知问题

### 13.1 最终停车航向保持已实现，待实车调参

`FinalHeadingController` 已实现：

```text
视觉判定到达目标
-> 冻结期望航向
-> 刹车 120ms
-> 陀螺仪误差 > 1.5° 时单轮低速纠偏
-> 每次最多转 3°
-> 误差 <= 1.5° 时保持停车
```

框面积使用 `30%` 进入、`25%` 释放的迟滞，短暂检测抖动不会重建基准。
如果实车发现 `0.50` 的低速控制量过小或过大，只调整
`FinalHeadingController.ALIGN_CONTROL`，不要恢复视觉大转向。

### 13.2 最新固件尚未烧录

不要根据当前 App 日志直接判断闭环优先级修改是否有效。

必须先烧录：

- `straight_command = ctrl_left == ctrl_right`
- 最新 `STOP_DISTANCE`
- 最新转向和闭环参数

### 13.3 最新符号修复尚未长测

`GYRO_YAW_SIGN = -1` 和 `Math.copySign` 修复已在源码中，但还需要新日志确认：

```text
target 与 turned 同号
```

### 13.4 视觉检测存在间歇丢失

日志里会短暂出现：

```text
Tracking target: center=0.000 left=0.00 right=0.00
```

当前有 `500ms` 目标丢失宽限和 `700ms` 直行基准中断宽限。不要把这些短暂零值直接当作真实中心。

### 13.5 无线 ADB在华为手机上不稳定

执行：

```text
adb tcpip 5555
```

再关闭 USB 数据功能时，华为可能重启 ADB 服务，导致无线端口拒绝连接。

可靠测试方式：

1. 手机写本地 `openbot_run.log`。
2. 测试完成后重新插 USB。
3. 用 `run-as` 拉取日志。

---

## 14. 推荐接手顺序

1. 打开 `E:\arduino\openbot1\OpenBot`。
2. 先检查 Git 状态，保留所有现有未提交修改。
3. 连接 Nano，重新编译并烧录最新固件。
4. 连接手机，运行最新 APK 并采集实车日志。
5. 清空 `openbot_run.log`。
6. 进行三项测试：
   - 空旷地面直行 5 米。
   - 人物从中心偏左、偏右各测试一次。
   - 接近目标框 `30%` 面积测试最终停车和对准。
7. 拉取完整日志。
8. 检查：
   - `target` 和 `turned` 是否同号；
   - 直行期间 `Straight heading` 是否收敛；
   - `Serial data ... w` 左右 RPM 是否在闭环后接近；
   - 最终停车时视觉中心误差是否接近 0。
9. 如果最终朝向偏差仍大，实现“停车后最终航向保持”。
10. 如果闭环和陀螺仪相互干扰，增加 A/B 开关：

```cpp
#define ENABLE_WHEEL_CLOSED_LOOP 1
```

先测试 `0` 的纯陀螺仪航向外环，再测试 `1` 的级联控制。

---

## 15. 验收标准

### 直行

- 3~5 米直线偏差尽量小于车宽。
- 陀螺仪修正日志出现，且误差逐步减小。
- 闭环不应把陀螺仪产生的差速重新拉平。

### 转向

- 内侧轮严格为 `0`。
- 转向方向与视觉目标一致。
- `Gyro turn finish` 的 `turned` 与 `target` 同号。
- 不出现连续 180° 扫转。
- 最终视觉中心误差接近 `0.08` 死区。

### 停车

- 框面积达到阈值后及时停车。
- 50cm 声纳保护生效。
- 最终朝向不越过目标中心。
- 停车后不会因为旧帧继续移动。

---

## 16. 禁止事项

- 不要修改 `E:\arduino\nixiang\openbot-re\source` 并期望它进入 APK。
- 不要把屏幕角度 `90` 直接传给 CameraX `setTargetRotation()`。
- 不要恢复转向脉冲控制。
- 不要在未烧录固件的情况下判断闭环优先级修改已经生效。
- 不要回退或删除当前未提交修改。
- 不要把 `D:\codex\codex-shop` 当作 Git 仓库创建 worktree 分支。

