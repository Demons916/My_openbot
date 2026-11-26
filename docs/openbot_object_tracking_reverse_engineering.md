# OpenBot 自动物体追踪：从硬件到底层代码的完整逆向分析

分析日期：2026-10-26  
分析工具：REA 6.8.0 + JADX headless MCP 0.7.1  
分析对象：OpenBot Android APK 和 Arduino Nano 固件  
APK：`robot-debug.apk`  
APK SHA-256：`4b902138d4fda87dcecc878b0bee4d038c7e828ef96eb04b8a6458757e9233db`

---

## 0. 先用一句话理解整个系统

OpenBot 自动跟随人的过程是：

```text
手机摄像头拍摄画面
        ↓
Android App 把画面送入 TFLite 目标检测模型
        ↓
模型找出画面中的 person
        ↓
程序根据人在画面中的位置计算左轮和右轮速度
        ↓
Android 通过 USB OTG 把 c左轮,右轮 发送给 Arduino Nano
        ↓
Arduino 固件解析指令并输出 PWM
        ↓
L298N 驱动左右电机
        ↓
小车前进、左转或右转
```

这里最重要的分工是：

```text
手机：摄像头、AI、决策
Arduino Nano：串口、PWM、底层电机控制
L298N：功率放大和电机驱动
```

---

## 1. 硬件层：小车由哪些部分组成

### 1.1 手机

手机承担：

- 摄像头采集；
- Android App 运行；
- TensorFlow Lite 推理；
- 目标位置计算；
- 控制指令生成；
- USB OTG 通信。

所以手机相当于小车的“大脑和眼睛”。

### 1.2 Arduino Nano

Arduino Nano 负责：

- 接收手机发送的串口消息；
- 解析左右轮速度；
- 输出 PWM；
- 可选地读取轮速、超声波、电压等传感器。

它相当于小车的“小脑和脊髓”。

### 1.3 L298N

L298N 负责：

- 接收 Nano 的 PWM；
- 放大控制信号；
- 驱动两个直流电机。

Nano 本身不能直接驱动电机，所以必须使用 L298N。

### 1.4 最小接线

```text
手机 → OTG → Arduino Nano

Nano D5  → L298N IN1
Nano D6  → L298N IN2
Nano D9  → L298N IN3
Nano D10 → L298N IN4
Nano GND → L298N GND

电池正极 → L298N +12V
电池负极 → L298N GND

左电机 → L298N OUT1/OUT2
右电机 → L298N OUT3/OUT4
```

如果只是做摄像头自动跟踪，超声波和轮速传感器不是必需的。

---

## 2. 固件层：Arduino 如何控制小车

固件文件：

```text
E:\arduino\openbot1\OpenBot\firmware\openbot\openbot.ino
```

## 2.1 固件启动初始化

固件的 `setup()` 主要完成：

1. 设置电机引脚为输出；
2. 初始化 L298N；
3. 初始化传感器；
4. 初始化轮速中断；
5. 初始化串口；
6. 初始化可选的 OLED、LED、蓝牙等功能。

对于 DIY Arduino Nano，关键引脚是：

```cpp
PIN_PWM_L1 = 5
PIN_PWM_L2 = 6
PIN_PWM_R1 = 9
PIN_PWM_R2 = 10

PIN_SPEED_LF = 2
PIN_SPEED_RF = 3
PIN_TRIGGER = 12
PIN_ECHO = 11
PIN_VIN = A7
```

## 2.2 固件主循环

`loop()` 每次循环会：

1. 检查串口是否有新消息；
2. 检查手机心跳是否超时；
3. 更新左右电机；
4. 读取电压；
5. 测量超声波；
6. 读取轮速；
7. 更新转向灯；
8. 把传感器数据发回手机。

简化流程：

```text
读取串口
  ↓
解析左右轮控制量
  ↓
调用 update_left_motors()
调用 update_right_motors()
  ↓
输出 PWM
  ↓
读取传感器并回传
```

## 2.3 手机发送的控制消息

手机发送的格式是：

```text
c<左轮>,<右轮>\n
```

例如：

```text
c192,128\n
```

固件中的解析函数：

```cpp
void process_ctrl_msg()
```

会把它变成：

```cpp
ctrl_left = 192;
ctrl_right = 128;
```

## 2.4 左右电机 PWM

普通差速小车的控制函数是：

```cpp
void update_left_motors()
void update_right_motors()
```

左轮正转时：

```cpp
analogWrite(PIN_PWM_L1, 0);
analogWrite(PIN_PWM_L2, ctrl_left);
```

右轮正转时类似。

如果速度为零：

```cpp
ctrl_left = 0;
ctrl_right = 0;
```

固件根据 `COAST_MODE` 选择：

- 滑行停止；
- 或主动刹车。

## 2.5 安全心跳

手机定期发送：

```text
h750
```

如果在指定时间内没有新的控制消息，固件会把左右轮速度设为零：

```cpp
ctrl_left = 0;
ctrl_right = 0;
```

这可以避免手机断开后小车失控。

---

## 3. Android 层：App 如何启动并连接 Nano

REA 逆向了 APK 中的：

```text
org.openbot.app.robot.main.MainActivity
```

## 3.1 App 启动流程

`MainActivity.onCreate()` 的主要流程是：

```java
super.onCreate(savedInstanceState);
setContentView(R.layout.activity_main);
```

然后：

```java
this.vehicle = OpenBotApplication.vehicle;
```

这说明车辆对象是在 `OpenBotApplication` 中创建的，并由整个 App 共享。

随后 App 初始化：

- `MainViewModel`；
- 底部导航；
- Navigation Controller；
- USB 广播接收器。

## 3.2 USB 广播处理

REA 逆向出的广播处理逻辑包括：

```text
USB_DEVICE_ATTACHED
USB_DEVICE_DETACHED
UsbConnection.USB_PERMISSION
device.data_received
```

当检测到 USB 设备插入时：

```java
vehicle.connectUsb();
```

当 USB 设备拔出时：

```java
vehicle.disconnectUsb();
```

当收到设备数据时：

```java
viewModel.setDeviceData(intent.getStringExtra(Constants.DATA));
```

因此手机和 Nano 的连接不是普通的“文件传输”，而是 Android USB Host 串口通信。

---

## 4. 摄像头层：画面怎样进入算法

REA 逆向了：

```text
org.openbot.app.robot.common.CameraFragment
```

## 4.1 绑定 CameraX

`CameraFragment.bindCameraUseCases()` 创建：

- Preview；
- ImageAnalysis；
- CameraSelector。

代码中使用：

```java
new Preview.Builder().setTargetAspectRatio(1).build();
```

并根据是否横屏设置预览缩放方式。

然后创建图像分析器：

```java
imageAnalysis.setAnalyzer(
    cameraExecutor,
    image -> analyzeFrame(image)
);
```

最后把预览和分析器绑定到生命周期：

```java
cameraProvider.bindToLifecycle(
    this,
    cameraSelector,
    preview,
    imageAnalysis
);
```

## 4.2 每一帧的处理

REA 逆向出的：

```java
analyzeFrame(ImageProxy image)
```

流程如下：

```java
bitmapBuffer = Bitmap.createBitmap(
    image.getWidth(),
    image.getHeight(),
    Bitmap.Config.ARGB_8888
);

rotationDegrees =
    image.getImageInfo().getRotationDegrees();

converter.yuvToRgb(
    image.getImage(),
    bitmapBuffer
);

WebRtcServer.onLocalPreviewFrame(image);

processFrame(bitmapBuffer, image);

image.close();
```

解释：

1. CameraX 给出的是 YUV 图像；
2. App 将 YUV 转换为 Android `Bitmap`；
3. Bitmap 送入目标检测；
4. 图像还可以送给 WebRTC 预览；
5. 最后必须调用 `image.close()` 释放 CameraX 图像。

---

## 5. 目标检测层：TFLite 如何识别 person

REA 逆向了：

```text
org.openbot.app.robot.objectNav.ObjectNavFragment
org.openbot.app.robot.tflite.Detector
org.openbot.app.robot.tflite.DetectorDefault
```

## 5.1 ObjectNavFragment 的入口

`ObjectNavFragment.processFrame()` 是自动跟踪的入口。

REA 逆向出的主流程是：

```java
if (binding == null
    || !binding.autoSwitch.isChecked()
    || computingNetwork) {
    return;
}

computingNetwork = true;

runInBackground(() -> {
    // 裁剪画面
    // 运行 detector.recognizeImage()
    // 过滤置信度
    // tracker.trackResults()
    // tracker.updateTarget()
    // handleDriveCommand(target)
});
```

重要点：

- 只有打开 `Auto Switch` 才会运行跟踪；
- 检测运行在后台线程；
- 使用 `computingNetwork` 防止重复推理；
- 网络关闭时会停止电机。

## 5.2 Detector 的推理流程

REA 逆向出的：

```java
Detector.recognizeImage(Bitmap bitmap, String className)
```

包含四步：

```text
convertBitmapToByteBuffer(bitmap)
        ↓
feedData()
        ↓
runInference()
        ↓
getRecognitions(className)
```

### 第一步：图像转换

```java
convertBitmapToByteBuffer(bitmap);
```

把 Android Bitmap 转换为 TFLite 模型需要的 ByteBuffer 输入。

### 第二步：准备输出数组

`DetectorDefault.feedData()` 创建模型输出：

```java
outputLocations
outputClasses
outputScores
numDetections
```

结构大致是：

```text
outputLocations: [1][检测数量][4]
outputClasses:   [1][检测数量]
outputScores:    [1][检测数量]
numDetections:   [1]
```

### 第三步：运行模型

```java
tflite.runForMultipleInputsOutputs(
    inputArray,
    outputMap
);
```

这一步真正执行 TensorFlow Lite 推理。

### 第四步：解析检测结果

`DetectorDefault.getRecognitions(className)` 遍历检测结果：

```java
int classId = (int) outputClasses[0][i];
int labelId = classId + 1;

if (labels.get(labelId).contentEquals(className)) {
    recognitions.add(...);
}
```

如果用户选择：

```text
person
```

就只保留类别名称为 `person` 的结果。

之后还会调用：

```java
nms(recognitions)
```

NMS 的作用是去除重叠的重复检测框。

## 5.3 当前使用的模型

OpenBot 的 Object Tracking 页面使用检测模型，例如：

```text
MobileNetV1-300
```

APK 中还包含其他 TFLite 模型，例如：

```text
autopilot_float.tflite
navigation.tflite
ssd_mobilenet_v1_1_metadata.tflite
```

但对于“跟随人”来说，主要使用的是目标检测模型，不需要自动驾驶策略模型。

---

## 6. 目标跟踪层：如何根据人的位置计算转向

REA 逆向了：

```text
org.openbot.app.robot.tracking.MultiBoxTracker
```

## 6.1 保存检测结果

`trackResults()` 调用：

```java
processResults(results);
```

`processResults()` 的主要逻辑是：

1. 清空旧的跟踪结果；
2. 检查每个检测框；
3. 丢弃宽或高小于 `MIN_SIZE` 的框；
4. 保存新的检测框；
5. 最多保存固定数量的目标。

REA 逆向出的关键判断：

```java
if (detectionFrameRect.width() < MIN_SIZE
    || detectionFrameRect.height() < MIN_SIZE) {
    // 认为是无效的小框
}
```

当前 `MIN_SIZE` 是：

```java
16.0f
```

需要注意：当前 `updateTarget()` 使用的是：

```java
trackedObjects.get(0)
```

也就是取第一个保存的目标，而不是在 `updateTarget()` 内部再次重新排序。

## 6.2 updateTarget 的核心算法

当前 APK 中的算法可以简化为：

```java
centerX = 目标框中心的横坐标

x_pos_norm = 1 - 2 * centerX / imageWidth

steering = x_pos_norm * STEERING_GAIN
```

然后加入死区：

```java
if (Math.abs(steering) < 0.10f) {
    steering = 0;
}
```

再进行平滑：

```java
smoothedSteering +=
    (steering - smoothedSteering) * 0.35f;
```

根据转向值生成左右轮速度：

```java
if (steering < 0) {
    leftControl = 1.0f;
    rightControl = steering + 1.0f;
} else {
    leftControl = 1.0f - steering;
    rightControl = 1.0f;
}
```

最后限制自动跟随速度：

```java
leftControl *= 0.75f;
rightControl *= 0.75f;
```

## 6.3 人的位置如何影响转向

### 人在画面中间

```text
centerX 接近中心
steering 接近 0
左轮速度 = 右轮速度
小车直行
```

### 人在画面左侧

```text
centerX 较小
steering < 0
左轮快，右轮慢
小车向左转
```

### 人在画面右侧

```text
centerX 较大
steering > 0
左轮慢，右轮快
小车向右转
```

## 6.4 Dynamic Speed

如果开启 Dynamic Speed，程序会计算：

```java
scaleFactor =
    1 - boundingBoxArea / frameArea
```

含义是：

- 人离得远：边界框小，速度较大；
- 人离得近：边界框大，速度减小；
- 人非常近：

```java
leftControl = 0;
rightControl = 0;
```

小车停车。

## 6.5 当前已加入的防过冲参数

当前 APK 中存在：

```java
STEERING_GAIN = 0.55
STEERING_DEAD_ZONE = 0.10
STEERING_SMOOTHING = 0.35
AUTO_SPEED_LIMIT = 0.75
```

这些参数的作用是：

- `STEERING_GAIN`：降低转向强度；
- `STEERING_DEAD_ZONE`：目标接近中间时不再转向；
- `STEERING_SMOOTHING`：防止转向量突变；
- `AUTO_SPEED_LIMIT`：降低自动跟随的最大速度。

如果仍然过冲，可以继续降低：

```java
STEERING_GAIN
```

或提高：

```java
STEERING_DEAD_ZONE
```

---

## 7. 控制下发层：Android 如何把速度发给 Nano

REA 逆向了：

```text
org.openbot.app.robot.objectNav.ObjectNavFragment.handleDriveCommand
org.openbot.app.robot.vehicle.Vehicle
org.openbot.app.robot.vehicle.UsbConnection
```

## 7.1 ObjectNavFragment 下发控制

```java
protected void handleDriveCommand(Control control) {
    vehicle.setControl(control);
}
```

`Control` 对象内部保存：

```java
left
right
```

范围是：

```text
-1.0 到 1.0
```

## 7.2 Vehicle 缩放控制值

`Vehicle.setControl()`：

```java
this.control = control;
sendControl();
```

左右速度计算：

```java
getLeftSpeed() =
    control.getLeft() * speedMultiplier;

getRightSpeed() =
    control.getRight() * speedMultiplier;
```

`speedMultiplier` 当前默认是：

```java
192
```

因此：

```text
控制值 1.0 × 192 = 192
控制值 0.5 × 192 = 96
```

## 7.3 生成串口字符串

`Vehicle.sendControl()`：

```java
int left = (int) getLeftSpeed();
int right = (int) getRightSpeed();

sendStringToDevice(
    String.format(
        Locale.US,
        "c%d,%d\n",
        left,
        right
    )
);
```

例如：

```text
c192,96
```

## 7.4 USB 串口发送

`Vehicle.sendStringToDevice()` 根据连接方式选择：

```java
if (connectionType == "USB") {
    usbConnection.send(message);
} else if (connectionType == "Bluetooth") {
    sendStringToBle(message);
}
```

USB 模式下：

```java
UsbConnection.send(msg)
```

会执行：

```java
serialDevice.write(
    msg.getBytes(StandardCharsets.UTF_8)
);
```

REA 逆向出的串口配置是：

```java
serialDevice.setBaudRate(baudRate);
serialDevice.setDataBits(8);
serialDevice.setStopBits(1);
serialDevice.setParity(0);
serialDevice.setFlowControl(0);
```

也就是常见的：

```text
8N1
```

串口配置。

---

## 8. 完整追踪链路汇总

把所有层次连接起来：

```text
CameraX ImageProxy
    ↓
CameraFragment.analyzeFrame()
    ↓
YUV → RGB Bitmap
    ↓
ObjectNavFragment.processFrame()
    ↓
Detector.recognizeImage()
    ↓
TFLite 模型输出 person 框
    ↓
MultiBoxTracker.trackResults()
    ↓
MultiBoxTracker.updateTarget()
    ↓
Control(left, right)
    ↓
Vehicle.setControl()
    ↓
Vehicle.sendControl()
    ↓
" c192,96\n "
    ↓
UsbConnection.send()
    ↓
USB OTG
    ↓
Arduino Serial
    ↓
process_ctrl_msg()
    ↓
update_left_motors()
update_right_motors()
    ↓
PWM
    ↓
L298N
    ↓
左右电机
```

---

## 9. 为什么需要调整转向算法

原始 OpenBot 的跟踪算法根据目标中心位置直接生成较大的左右轮差异。

这会导致：

- 目标稍微偏左，小车就明显转向；
- 电机有惯性；
- 手机检测存在帧延迟；
- 目标框中心可能抖动；
- 小车转过头以后，目标又跑到另一侧；
- 形成来回摆动。

因此加入了：

```text
转向增益
中心死区
转向平滑
自动速度限制
```

这相当于一个非常简化的比例控制加低通滤波：

```text
原始位置误差
    ↓
比例增益
    ↓
死区过滤
    ↓
低通平滑
    ↓
左右轮差速
```

---

## 10. 传感器在追踪中的作用

### 10.1 超声波

超声波不是摄像头跟踪的必要条件，但可以用于：

- 防止小车撞到人；
- 近距离障碍物停车；
- 提高安全性。

固件中启用：

```cpp
HAS_SONAR = 1
```

然后连接：

```text
HC-SR04 VCC → Nano 5V
HC-SR04 GND → Nano GND
HC-SR04 Trig → D12
HC-SR04 Echo → D11
```

### 10.2 轮速传感器

轮速传感器不是自动跟踪的必要条件，但可以用于：

- 显示左右轮 RPM；
- 判断电机是否真的转动；
- 后续做闭环速度控制。

DIY Nano 默认左轮使用 D2，右轮使用 D3。

### 10.3 电池电压

电池电压用于：

- App 电量显示；
- 低电量提醒；
- 防止电池过放。

使用电阻分压后接到 A7。

---

## 11. 当前遇到的问题与逆向定位

## 11.1 左轮轮速没有数据

REA/源码检查表明，轮速逻辑存在于：

```text
update_speed_lf()
update_speed_rf()
send_wheel_reading()
```

代码本身没有发现明显错误。

更可能的原因是：

- 左传感器没有接 Nano D2；
- 传感器没有5V；
- 编码盘没有安装或没有对准；
- 左电机没有实际转动；
- 使用了不兼容的传感器输出。

## 11.2 小车前进方向相反

这通常是电机极性问题。

解决方法：

```text
左电机在 OUT1/OUT2 上两根线互换
右电机在 OUT3/OUT4 上两根线互换
```

## 11.3 跟踪左右方向相反

如果 Free Roam 手动方向正常，只是自动跟踪方向相反，应使用：

```text
Mirror Control
```

它的作用是交换左右轮控制值。

## 11.4 转向过冲

当前 APK 已加入：

```java
STEERING_GAIN = 0.55
STEERING_DEAD_ZONE = 0.10
STEERING_SMOOTHING = 0.35
AUTO_SPEED_LIMIT = 0.75
```

如果仍然过冲，可以继续减小转向增益。

## 11.5 App 启动崩溃

REA 和手机 logcat 共同定位到：

```text
FirebaseInitProvider
Please set a valid API key
```

APK 中包含：

```text
assets/google-services.json
```

内容是仓库自带的 dummy placeholder：

```json
"project_id": "example-project"
"current_key": "AIzaSyDUMMYDUMMYDUMMYDUMMYDUMMYDUMMYD"
```

这个 API key 是无效的占位值。

Firebase 的：

```java
FirebaseApp.initializeApp(getContext())
```

在 App 启动阶段被调用，因此导致 App 无法打开。

我已经在 Android Manifest 中禁用了 Firebase 自动初始化：

```xml
<provider
    android:name="com.google.firebase.provider.FirebaseInitProvider"
    android:authorities="${applicationId}.firebaseinitprovider"
    android:enabled="false"
    android:exported="false"
    tools:node="merge" />
```

这样本地目标跟踪功能可以不依赖 Firebase 启动。

---

## 12. 实际调试顺序

### 第一步：验证硬件

1. 手机通过 OTG 连接 Nano；
2. 电池连接 L298N；
3. Nano GND 与 L298N GND 相连；
4. 确认 D5/D6/D9/D10 接线正确。

### 第二步：验证手动控制

进入 Free Roam：

- 前进；
- 后退；
- 左转；
- 右转。

### 第三步：验证方向

如果手动方向错误，先修电机接线，不要调跟踪算法。

### 第四步：进入 Object Tracking

设置：

```text
Model: MobileNetV1-300
Object: person
Device: CPU
Dynamic Speed: ON
Speed: Slow
Confidence: 50%
```

### 第五步：验证目标框

画面中应能看到 person 的检测框。

### 第六步：验证跟随

让目标分别位于：

- 画面中间；
- 画面左侧；
- 画面右侧。

观察小车是否按预期转向。

### 第七步：调整参数

如果转向过猛：

```java
STEERING_GAIN = 0.40
```

如果目标在中间仍持续转向：

```java
STEERING_DEAD_ZONE = 0.15
```

如果转向太迟钝：

```java
STEERING_GAIN = 0.70
STEERING_DEAD_ZONE = 0.05
```

---

## 13. REA 证据文件

主要证据文件：

```text
E:\arduino\tools\openbot-apk-evidence-fixed.json
E:\arduino\tools\openbot-camerafragment-class.json
E:\arduino\tools\openbot-camera-bind.json
E:\arduino\tools\openbot-camera-analyze.json
E:\arduino\tools\openbot-detector-class.json
E:\arduino\tools\openbot-detector-recognize.json
E:\arduino\tools\openbot-detectordefault-feed.json
E:\arduino\tools\openbot-detectordefault-run.json
E:\arduino\tools\openbot-detectordefault-getrec.json
E:\arduino\tools\openbot-objectnav-class.json
E:\arduino\tools\openbot-process-frame-fixed.json
E:\arduino\tools\openbot-multibox-class.json
E:\arduino\tools\openbot-track-results.json
E:\arduino\tools\openbot-process-results.json
E:\arduino\tools\openbot-update-target-fixed.json
E:\arduino\tools\openbot-vehicle-class.json
E:\arduino\tools\openbot-set-control-control.json
E:\arduino\tools\openbot-left-speed.json
E:\arduino\tools\openbot-right-speed.json
E:\arduino\tools\openbot-send-string.json
E:\arduino\tools\openbot-send-control-fixed.json
E:\arduino\tools\openbot-usbconnection-class.json
E:\arduino\tools\openbot-usb-start.json
E:\arduino\tools\openbot-usb-send-fixed.json
```

这些 JSON 文件包含：

- APK SHA-256；
- JADX 版本；
- 类和方法清单；
- 反编译后的 Java 方法体；
- Manifest；
- 权限；
- 组件；
- 分析限制。

---

## 14. 重要限制

本文档属于：

```text
静态逆向分析 + 本地源码交叉验证
```

REA 可以证明 APK 中存在哪些类、方法、常量和 Manifest 组件，但不能完全证明：

- 所有反射调用；
- 动态加载；
- 真实运行时性能；
- 所有网络行为；
- 不同手机上的摄像头表现。

因此，实际小车落地测试仍然是必要的。