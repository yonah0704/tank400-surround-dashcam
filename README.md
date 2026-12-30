<div align="center">

# 坦克400环视行车记录仪及千里眼

**四路鱼眼环视实时显示 · 面向坦克400 Hi4-T 车机的自研开源项目**

[![License: PolyForm Noncommercial 1.0.0](https://img.shields.io/badge/License-PolyForm%20Noncommercial%201.0.0-red)](LICENSE)
[![Platform](https://img.shields.io/badge/platform-Android%20Car%20Head%20Unit-blue)](#运行环境)
[![API](https://img.shields.io/badge/API-21%2B%20%7C%20target%2028-green)](#构建)
[![Version](https://img.shields.io/badge/version-v0.3-blue)](../../releases)

</div>

---

> ## ⚠️ 许可声明：禁止商用
>
> 本项目**不采用 MIT 许可，也不采用任何允许商用的许可**，而是采用专为软件设计的
> **PolyForm Noncommercial License 1.0.0**（见 [LICENSE](LICENSE)、[NOTICE.md](NOTICE.md)）。
> 仅供**个人学习、技术研究、非营利技术交流及本人自有车辆使用**，**禁止任何形式的商业用途**
> （销售、付费服务、集成进收费产品/固件、营利性主体经营使用等）。
> 商业用途须事先取得版权持有人书面许可。

## 项目简介

这是一个面向 **坦克400 Hi4-T（2023/2024/2025 款）** 车机的自研项目，目标是打通原车四路鱼眼相机，
实现环视显示、行车记录与远程查看（千里眼）。

**当前阶段（v0.3）已完成「环视」部分**：车机端 Android 应用 `com.car.fisheye` 通过
RTP/UDP 接收 QNX 侧四路 1280×960 鱼眼相机编码的 H.264，硬解后四路同屏显示，
支持点击画面放大单路、底部按钮选路。四路全部起来后稳定 29–30fps，画面无明显延时。

「行车记录仪」与「千里眼」为**规划中的后续阶段**，尚未实现，详见[路线图](#路线图与已知问题)。

> **免责声明**：本项目用于**个人自有车辆的技术研究**。代码中涉及的车内服务地址、
> 组件名与配置均来自对本人车辆的观察，与任何汽车厂商无关，也不代表官方接口。
> 请勿用于违反当地法律法规或影响行车安全的场景；改装车机系统有风险，自行承担。

## 运行环境

| 项目 | 说明 |
|------|------|
| 目标车机 | 坦克400 Hi4-T，Android 车机（QNX + Android 双系统架构） |
| 显示可用区 | 2736×980（左侧 144、顶部 100 留给车机状态栏与 dock），应用不使用全屏/沉浸式 |
| 摄像头 | QNX 侧输入 4..7，四路 1280×960，30fps，H.264 2Mbps |
| 传输 | RTP/UDP 46001..46004，QNX → Android 内网 `193.18.1.200` → `193.18.1.201` |
| 解码 | Android `MediaCodec` H.264 硬解 + `SurfaceView`（SurfaceFlinger 独立合成） |
| 构建 | Android SDK build-tools 28.0.3 / android-28 / JDK 17，无 Gradle、无第三方依赖 |

## 链路

```
QNX: camcorder -n VCAP_ENCODE -s 1 -c /tmp/fe_N.cfg   (每路一个进程, 输入 4..7, 30fps, 2Mbps, RTP_H264)
        └─ RTP/UDP 46001..46004 ─▶ 车机 App: DatagramSocket 收包 → FU-A 重组 NAL
             └─ MediaCodec H.264 硬解 → SurfaceView（四路同屏 / 点击单路放大）
```
- QNX telnet `193.18.1.200:23`（root 无密码）由 App 内 `Qnx.java` 管理：启动时先清掉所有历史
  camcorder，再逐路拉起（间隔 2.2s，避免抢 Vcap）；某路 5s 无包会自动重拉。
- 单路模式会把其余 3 路置为 `GONE`（Surface 销毁、解码器释放），返回四路后自动重建解码器
  并等待下一个关键帧再送解码。

## 版本与修复记录

### v0.3（2026-12-30）

1. **修复画面花块 / 卡顿的根因（PPS 截取错误）**：RTP 配置包里的 PPS 实际只有 4 字节
   `68ce06fa`，后面是填充字节；早期代码盲目截取 10 字节做 `csd-1`，把垃圾字节拼进 PPS，
   导致 OMX 解码器每个 P 帧解码出错（花块 + 错误掩盖拖慢 → 卡顿）。
   现固定使用核对过的 `SPS = 67428020da01401e6806d0a135`（13 字节）、`PPS = 68ce06fa`（4 字节）。
   证据链：车机实收码流落盘 → Mac 离线解码 IDR 正常、P 帧全部 BadData → 换正确 PPS 后 P 帧全部通过。
   实机四路花块消失、恢复流畅。
2. **不遮挡车机系统栏**：去掉全屏/沉浸式标志，App 内容只落在可用区内；自带顶部状态条
   与底部 5 个按钮（四路 / 通道1..4）各占一行，互不重叠。
3. **流畅度**：四路改用 `SurfaceView`（不再由单 UI 线程重绘 4 个 TextureView）；
   状态条文字仅变化时刷新；调试抓图只在显式 `--ez dump true` 时执行，正常运行无抓屏开销。
4. **健壮性**：解码器新建/换 Surface/丢包后 `needKey=true`，丢弃非关键帧直到下一个 IDR；
   启动前先清理历史 camcorder；逐路重试间隔缩短。

完整记录见 [CHANGELOG.md](CHANGELOG.md)。

## 安装与使用

从 [Releases](../../releases) 下载 `tank400-surround-dashcam-v0.3.apk` 并安装：

```bash
adb install -r tank400-surround-dashcam-v0.3.apk
adb shell am start -n com.car.fisheye/.MainActivity
```

- 四路同屏为默认视图；点击任一画面进入单路放大，再点一次返回四路；也可用底部按钮切换。
- 顶部状态条显示每路帧率与丢帧数（`29fps d0` 之类）。

### 调试

```bash
adb shell am start -n com.car.fisheye/.MainActivity --ez dump true
# 15s 后分 3 次抓图（每次间隔 8s）
adb shell am start -n com.car.fisheye/.MainActivity --ez manual true --ei mode 2  # 不拉起 QNX、单路通道2
adb logcat -s Fisheye
```
调试抓图保存在 `/sdcard/Android/data/com.car.fisheye/files/`：`screen.png`（合成视图）、
`sv0..3.png`（每路原始）；dump 模式下第 2 路还会落一份实收码流 `stream_ch2.h264` 供离线比对。

## 构建

```bash
cd app && ./build.sh
# 产物 out/fisheye-v<versionName>.apk；首次运行自动生成 out/fisheye.keystore（本地签名，不入库）
```
依赖 `~/.local/opt/android-sdk`（build-tools 28.0.3、platforms android-28）与
`~/.local/opt/jdk17`。无 Gradle、无网络依赖、无第三方库。

## 目录结构

```
.
├── LICENSE                       # PolyForm Noncommercial 1.0.0 官方全文 + 许可方声明
├── NOTICE.md                     # 非商用与免责声明
├── CHANGELOG.md
├── README.md
└── app/
    ├── AndroidManifest.xml
    ├── build.sh                   # aapt2 + javac + d8 + zipalign + apksigner
    ├── res/values/strings.xml
    └── src/com/car/fisheye/
        ├── MainActivity.java      # 四路接收/解码/渲染/UI/状态看护
        └── Qnx.java               # QNX telnet 执行器与 camcorder 启动命令
```

## 路线图与已知问题

**下一阶段（优先）**

- [ ] **优化进入 App 后的首屏加载速度**：目前四路需逐路拉起 QNX camcorder 并等待首个 IDR，
      首屏出图偏慢；四路全部显示后已很流畅、几乎看不出延时。
- [ ] **修复通道1 / 通道2 单路放大时的画面遮挡**：四宫格与其余通道正常，仅这两路点开后有遮挡。

**后续**

- [ ] 路试：四路同步性、高速/换挡时是否断流（App 可加帧计数/断流日志）
- [ ] 外置存储卡路径确认；录像封装规格、触发条件、分段与循环覆盖策略（行车记录仪）
- [ ] 远程查看链路（千里眼）
- [ ] 界面美化与车辆信号叠加（时间/车速/档位/转向/刹车/油门）

## 许可

**PolyForm Noncommercial License 1.0.0**，Copyright (c) 2026 张云浩 (yonah0704)。
详见 [LICENSE](LICENSE)（官方英文原文 + 中文说明）与 [NOTICE.md](NOTICE.md)。

- **本项目不使用 MIT 许可**：标准 MIT 明文包含 "and/or sell copies"（销售）授权，
  法律上无法禁止商用，因此已完全弃用。
- 任何非商业目的均为被允许的目的；明确允许个人研究、学习、爱好项目，以及慈善、
  教育、公共研究、政府机构等非营利组织使用；**禁止任何商业用途**。
- 分发时必须随附本许可条款（或官方 URL）及全部 `Required Notice:` 行；
  修改与衍生作品同样仅限非商业目的，且不得再许可或转让本许可。
- 违反条款且书面通知后 32 天内未纠正的，所有许可立即终止。
- 商业用途须事先取得版权持有人（GitHub: yonah0704）**书面许可**，沉默或默示均不构成许可。

GitHub 的许可自动识别会显示 Other / NOASSERTION，这是预期结果，不表示本项目无许可。
