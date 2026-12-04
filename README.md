# LaserTVRemote — 把手机变成“指哪打哪”的指向电视遥控器

一套基于空间姿态指向与触控分离架构的跨屏遥控工程实现。采用 **“手腕自由指向 + 触屏瞬间锁点 + 单点屏幕=点击 + 滑动屏幕=在所指坐标处滑动”** 的直觉交互模型，配合 **12 字节 UDP 裸包局域网直连** 或 **蓝牙 BLE HID 免安装伪装鼠标**，在智能电视上实现延迟低于 15ms 的“指哪打哪”盲操体验。

---

## 核心操作逻辑与三重无感校准架构

### 1. 指点与触控解耦（对准即所指，触屏即所控）
- **自由隔空指向（无需按住屏幕）**：拿起手机对准电视，100Hz 陀螺仪姿态积分（融合横滚角 Roll 正交解耦与 `1€ Filter` 自适应防抖）实时驱动电视上的激光点移动。
- **触屏锚点锁定（`lockAnchorOnTouchDown`）**：当大拇指接触手机屏幕的瞬间（`ACTION_DOWN`），系统自动从 `ClickFreezeBuffer` 提取 **80ms 前手部尚未施力时的稳定坐标 `(anchorX, anchorY)` 并立即锁定光标**。手指在屏幕上按压或搓动时，机身伴随的微小晃动不会导致瞄准点偏移半毫米。
- **单点屏幕 = 点击（Tap to Click）**：手指轻点抬起（位移 ≤ 36px），直接在锁定的 `(anchorX, anchorY)` 处触发点击。
- **滑动屏幕 = 在指定坐标滑动（Slide at Aimed Coordinate）**：先将激光点对准电视上的目标区域（例如某一行海报列表、短视频流或底部的视频播放进度条），随后大拇指在手机触控板上向任意方向滑动，电视端严格以你刚才对准的 `(anchorX, anchorY)` 为起点，沿手指滑动矢量 `(ΔX, ΔY)` 注入真实的 `GestureDescription` 滑动轨迹。

### 2. 陀螺仪漂移怎么校准？—— 三重零负担校准机制
因为纯惯性传感器没有物理摄像头看着电视，长时间大幅挥手或换姿势坐卧后，「手机物理朝向」与「电视屏幕中心」会产生角度偏移。本工程内置了三层互补的无感校准机制：
1. **边缘推挤自动校准（Edge-Push Auto-Clamping，最自然的动态校准）**：
   当你觉得手机指正中但光标偏左时，无需按任何校准键，只需顺手把光标继续往电视左边框外“多推一点”。由于电视屏幕坐标被限制在 `[0..1920, 0..1080]`，光标会被边框挡住，而你多推的这部分手腕偏角会被底层积分器自动吃掉（抵消累积误差），再往回拉时方向就自动回正了。
2. **平放休眠、拿起自动归零（Pick-up Auto-Recenter）**：
   当传感器检测到手机被平放在茶几或沙发扶手上静止超过 2.8 秒（角速度 `< 0.015 rad/s`），激光点自动隐身休眠；当你再次拿起手机指向电视（角速度突破唤醒阈值）的那一刻，系统自动以你拿起时的自然朝向作为电视正中心 `(960, 540)`。
3. **一键瞬时居中（One-Tap Instant Recenter）**：
   在盲操触控板顶部配有大尺寸「🎯 一键居中校准」按钮。任何时候换了个躺姿，只需把手机随手对准电视大致中心点按一下，1 毫秒内即可完成中心对齐。

---

## 仓库目录结构

```text
LaserTVRemote/
├── .github/workflows/android-build.yml  # GitHub Actions 云端自动编译双端 APK 流水线
├── settings.gradle.kts                  # 多模块 Gradle 工程配置
├── build.gradle.kts                     # 根工程构建配置 (Kotlin 1.9.22 / AGP 8.3)
├── protocol-core/                       # 跨端共享核心数学库与二进制通信协议 (纯 Kotlin JVM)
│   └── src/main/kotlin/com/laserremote/protocol/
│       ├── LaserPacketCodec.kt          # 12字节 Little-Endian UDP 高频坐标编解码器 (含序列号防乱序)
│       ├── OneEuroFilter.kt             # 1€ Filter 自适应低通滤波器 + 非线性动态角速度增益曲线
│       ├── ClickFreezeBuffer.kt         # 触屏前 80ms 环形坐标回滚缓冲区 (解决手指触屏瞬间机身抖动)
│       └── ReliableControlMessage.kt    # TCP 可靠控制协议 (点击/定点滑动/按键/焦点磁吸震动/输入框唤醒)
├── mobile-app/                          # Android 手机发射端 App
│   └── src/main/java/com/laserremote/mobile/
│       ├── sensor/ImuAirMouseEngine.kt         # 自由空间指向 + 触屏锚点锁定 + 边缘推挤/静置拿起校准
│       ├── vision/CameraHomographyTracker.kt   # 可选进阶：后置摄像头识别电视四角 3x3 单应性矩阵绝对指向
│       ├── ble/BleHidMouseController.kt        # 免安装模式：通过 BluetoothHidDevice 伪装为标准蓝牙空中鼠标
│       ├── net/UdpTcpNetworkClient.kt          # mDNS (_laserremote._udp) 零配置发现 + UDP/TCP 双通道客户端
│       ├── ui/LaserTouchpadView.kt             # 全屏盲操触控板 (单点=点击瞄准点 / 滑动=在瞄准点滑动)
│       └── MainActivity.kt                     # 手机端主界面 (含一键居中校准与双模切换)
├── tv-receiver/                         # Android TV 电视接收端 App
│   └── src/main/java/com/laserremote/tv/
│       ├── overlay/LaserOverlayView.kt         # Choreographer 60Hz VSync 对齐的呼吸激光点、拖尾与点击波纹
│       ├── service/LaserAccessibilityService.kt# 全局无障碍悬浮窗 + dispatchGesture 跨App点击与定点滑动注入
│       └── TvSetupActivity.kt                  # 电视端引导页 (显示本机 IP 与一键开启无障碍权限)
├── web-simulator/                       # 免编译浏览器交互仿真沙盒
│   └── index.html                       # 在线体验“自由对准 -> 单点点击 / 滑动定点拖动进度条与海报墙 + 三重校准”
└── tools/
    └── udp_tv_debug_bridge.py           # Python 局域网 UDP/TCP 抓包调试器 & 免装 App 的 ADB 电视注入桥接脚本
```

---

## 使用 GitHub Actions 云端自动打包 APK

1. 在 GitHub 新建仓库并将解压后的 `LaserTVRemote` 目录推送上去：
   ```bash
   cd LaserTVRemote
   git init
   git add .
   git commit -m "feat: point-and-tap / targeted-slide remote with GitHub Actions builder"
   git branch -M main
   git remote add origin https://github.com/<你的用户名>/<你的仓库名>.git
   git push -u origin main
   ```
2. 进入 GitHub 仓库的 **Actions** 页面，等待 `Build LaserTVRemote APKs` 运行完毕，即可在底部 **Artifacts** 下载：
   - `LaserTVRemote-Mobile-Transmitter-APK`（手机发射端安装包）
   - `LaserTVRemote-TV-Receiver-APK`（电视接收端安装包）
