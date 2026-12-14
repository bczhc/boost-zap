# BoostZap

基于 **ESP32-C6-Supermini**（Rust `esp-hal` + `esp-rtos` / Embassy）的可编程升压脉冲发生器，配套 **Android 无线控制端**（Material 3 深色界面 + 实时波形画布 + 积木式波形编排器）。

---

## 电路与工作原理

- **硬件拓扑**：耦合电感（自耦升压变压器）初级采用 **NMOS 低端驱动**，栅极（Gate）直连 ESP32-C6 的 **`GPIO14`**；次级另一端与 `VCC (3.3V)` 之间作为输出端。
  - `GPIO14 = 高电平`：NMOS 导通，初级线圈充电储能（充能时间 $t_{on}$ 上限硬限制为 **`1.0 ms`**，防止电感磁芯饱和）。
  - `GPIO14 = 低电平`：NMOS 关断，磁场迅速坍缩，在次级感应出高压负反激尖峰。

---

## 项目结构

```text
boost-zap/
├── src/main.rs          # ESP32-C6 固件（MCPWM 硬件波形引擎 + Wi-Fi UDP + USB Serial/JTAG）
├── Cargo.toml           # Rust 嵌入式工程配置（esp-hal + esp-rtos + esp-radio + embassy-net）
├── .cargo/config.toml   # riscv32imac-unknown-none-elf 目标与 espflash 烧录配置
├── zap_gui.py           # PC 端 Tkinter + PySerial 调试界面（支持 HiDPI --scale）
└── android/             # 配套 Android 无线控制 App（Kotlin + Material 3）
```

---

## 固件编译与烧录（ESP32-C6）

插上 ESP32-C6 的原生 USB 口（`/dev/ttyACM0`），执行：

```bash
cd ~/code/boost-zap
cargo run
```

> 首次编译会从 GitHub 拉取 [`keyer-lib`](https://github.com/bczhc/cw-keyer)（摩斯电码播放器），之后即可离线构建。

> **Wi-Fi 配置**：首次编译前先复制 [wifi.toml.example](wifi.toml.example) 为 `wifi.toml`（已加入 `.gitignore` 不会提交密码），在其中填写你的 **2.4 GHz** 热点 `ssid` 与 `password`；`build.rs` 会在编译时自动读取并注入固件。ESP32-C6 仅支持 2.4 GHz 频段。

---

## 通信协议（UDP `4210` & USB 串口通用）

每条指令以换行符 `\n` 结尾，支持以下文本命令：

| 指令 | 说明 | 示例 |
| --- | --- | --- |
| `PING` | 连通性检测，返回 `PONG` | `PING` |
| `STATUS` | 查询当前模式、总强度、频率、实时充能脉宽与步进 | `STATUS` |
| `OFF` / `STOP` | 紧急停止输出（`GPIO14` 归零） | `OFF` |
| `POWER <0..100>` / `P <0..100>` | 实时设置全局总强度上限（按当前满档脉宽与曲线映射） | `POWER 40` |
| `MAXPULSE <20..1000>` / `MAX` | 设置 `100%` 强度对应的最大 Gate 充能脉宽（默认 `200 μs`，硬上限 `1000 μs`） | `MAXPULSE 200` |
| `CURVE ENERGY\|LINEAR` | 切换体感映射曲线：`ENERGY`（能量线性 $\sqrt{E}$，默认）/ `LINEAR`（脉宽线性） | `CURVE ENERGY` |
| `<hz>` / `FREQ <hz>` | 恒定频率输出（`0.8 ~ 400 Hz`，`0` 为停止） | `100` / `FREQ 60` |
| `PRESET <1..8>` | 启动内置 8 款经典波形（呼吸/潮汐/心跳/敲击/锯齿/按摩/雨滴/微颤） | `PRESET 1` |
| `WAVE <段1>;<段2>;...` | 下发自定义可编程波形并循环播放（最多 32 段） | `WAVE 1500,60,60,0,100;1500,60,60,100,0` |
| `WAVE_ONCE <段1>;...` | 下发自定义波形并单次播放，结束后自动 `OFF` | `WAVE_ONCE 500,40,80,20,100` |
| `MORSE <文本>` | 将英文/数字/常用符号转为摩斯电码，按当前 `WPM`（默认 `20`）与 `60 Hz` 电脉冲 keying（实时 `POWER`/`MAXPULSE`/`CURVE` 生效，`OFF` 立即停止） | `MORSE SOS` |
| `WPM <5..60>` | 设置摩斯 keying 速度（对下一条 `MORSE` 生效） | `WPM 25` |
| `WIFI` | 查询 Wi-Fi 连接状态与 DHCP IP | `WIFI` |
| `DBG`（仅串口） | 查看 MCPWM 硬件分频寄存器与 `100 ms` 实时计数 | `DBG` |

- **波形段格式**：`<时长ms>,<起频Hz>,<止频Hz>,<起强%>,<止强%>`（每段内部按 `200 Hz` 平滑插值，频率采用对数倍频程插值，强度支持能量线性 $\sqrt{E}$ 映射）。
- **局域网自动发现**：ESP32-C6 联网后每 `2 秒` 向 `255.255.255.255:4211` 发送 `BOOSTZAP ...` UDP 信标；同时手机 App 会在启动或点击扫描时向热点 `/24` 网段广播与单播 `PING`，解决手机热点重启后网段/IP 变动的问题。

---

## 配套 Android App

### 构建与安装

```bash
cd ~/code/boost-zap/android
./gradlew assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

### 功能亮点
- **常驻顶部栏**：实时连接状态胶囊（点按扫描/手动填 IP）、新手原理「说明」弹窗、红色「紧急停止」按钮。
- **总强度上限控制**：实时百分比滑块 + `-5% / -1% / +1% / +5%` 微调，同步展示 Gate 充能微秒数与相对反激能量百分比。
- **实时波形画布**：青色渐变强度包络 + 橙色虚线频率曲线 + 播放时红色动态进度指针。
- **摩斯电码**：长按波形库中的「摩斯 SOS」进入输入页，输入英文/数字/符号并拖动滑块选择 `5 ~ 60 WPM`，一键电击发送（`60 Hz`），随时「停止输出」，离开页面自动停止。
- **三页签模式**：
  - **波形库**：6 款内置经典波形 + 本地持久化保存的自定义波形（长按可删除）。
  - **波形编排**：一键拼接 `+ 渐强 / + 渐弱 / + 恒定 / + 停顿 / + 变频加速` 积木段，点击段落使用滑块直观调整时长、频率（附体感提示）与强度。
  - **单频测试**：`1 ~ 400 Hz` 连续滑块与常用频率快捷按钮。
- **固定高度可折叠日志**：默认折叠，展开为 `140dp` 内部独立滚动框，不撑长页面。

---

## PC 端串口调试 GUI

```bash
cd ~/code/boost-zap
./zap_gui.py --scale 2.0   # HiDPI 屏幕可通过 --scale 调整缩放倍数
```

---

## 安全提示

- 高压反激升压电路存在电击与过流风险，调试时务必先从低强度（如 `10% ~ 30%`）或空载/接示波器测试开始。
- 固件层已做最大 `1000 μs` 脉宽与 `80%` 占空比硬限制，请勿在未评估电感饱和电流的情况下盲目调高脉宽上限。
