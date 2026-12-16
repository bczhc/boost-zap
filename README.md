# BoostZap

从整蛊电人口香糖中拆下的自耦变压器（蓝色电感），配合ESP32-C6-supermini制作的电击玩具，基于ESP32-C6-Supermini，配套Android 无线控制端。

## 电路原理

单片机控制nmos对电感初级线圈通电，在次级线圈产生的正反激电压（主要是反激电压）可以起到电击的效果。

**硬件拓扑**：耦合电感（自耦升压变压器）初级采用NMOS 低端驱动，栅极直连单片机的GPIO14；次级另一端与VCC (3.3V)之间作为输出端。
- `GPIO14 = 高电平`：NMOS 导通，初级线圈充电储能（充能时间 $t_{on}$ 上限硬限制为 **`1.0 ms`**，防止电感磁芯饱和）。
- `GPIO14 = 低电平`：NMOS 关断，磁场迅速坍缩，在次级感应出高压负反激尖峰。

一个“波形”包含“强度”和“频率”随时间的两个变量（如下图蓝色与橙色所示）。控制栅极高电平时间（电感充能时间，微秒级别）来控制强度，MOS开关频率即为频率。目前的电路，“强度”在固件层上限是1000μs，实际到一个固定值饱和值后体感就无异了，即输出功率达到最大。

电流输出使用2.5mm TS接口，与市面上的电击类产品通用。

## 软件控制

上位机Android程序：<https://github.com/bczhc/boost-zap>，示例截图：

<table>
  <tr>
    <td><img height="400" src="https://image.lceda.cn/pullimage/50vhC1dP8nlX3R6XWLYdQ4CF1CVqwcM9PUzkTXnb.jpeg"/></td>
    <td><img height="400" src="https://image.lceda.cn/pullimage/NdSKK89UUpn0nEloqgSPWNJND3FrtKV80z94n93r.jpeg"/></td>
    <td><img height="400" src="https://image.lceda.cn/pullimage/PWV266tNLnbh8IBAuGV06bBxBoTWEJst4bpmvgAr.jpeg"/></td>
  </tr>
</table>

## 使用方法

给板子USB通电后，默认连接SSID `hotspot1`，密码 `13579000`的2.4G WiFi（在`wifi.toml`中更改，更改后重新烧录esp）。手机处于同一局域网，打开软件显示“已连接”即可操作。

为了安全起见，使用时请：1，USB供电与市电隔离（如使用充电宝）；2，电流勿过心脏、头、颈部。

## 负载特性实测

以下数据均来自示波器测量。

| 负载电阻 ($R$) | 正激峰值 ($V_{\text{high}}$) | 反激峰值 ($V_{\text{low}}$) | GATE脉宽大致饱和值 |
| ---------- | ------------------------ | ----------------------- | ----------- |
| `450 Ω`    | `8.67 V`                 | `-22 V`                 | 880 μs      |
| `2.2 kΩ`   | `21.67 V`                | `-93 V`                 | 700 μs      |
| `10 kΩ`    | `33.3 V`                 | `-171.6 V`              | 550 μs      |

### 2.2kΩ电阻

单次脉冲波形示意：

<img width="500" alt="2.2kΩ 单次脉冲波形" src="https://image.lceda.cn/oshwhub/pullImage/97a8633573d448f485090ecb2fe5dd5e.png" />

能量计算：

1. **正激能量（$E_{\text{fwd}}$，纯锯齿波 / 三角形近似）**

   如图，正激阶段电压从 $v_{\text{high}} = 22\ \text{V}$ 在 $t_{\text{on}} = 700\ \mu\text{s}$ 内近似线性下降至 $0$，负载 $R = 2200\ \Omega$：

   $$v(t) = v_{\text{high}}\left(1 - \frac{t}{t_{\text{on}}}\right), \quad 0 \le t \le t_{\text{on}}$$

   $$E_{\text{fwd}} = \int_0^{t_{\text{on}}} \frac{v(t)^2}{R}\,dt = \frac{v_{\text{high}}^2}{R} \int_0^{t_{\text{on}}} \left(1 - \frac{t}{t_{\text{on}}}\right)^2 dt = \frac{v_{\text{high}}^2 \cdot t_{\text{on}}}{3 R}$$

   代入数值：

   $$E_{\text{fwd}} = \frac{22^2 \times 700 \times 10^{-6}}{3 \times 2200} \approx 51.33\ \mu\text{J}$$

2. **反激能量（$E_{\text{fly}}$，指数衰减模型）**

   如图，关断瞬间反激峰值 $v_{\text{low}} = -93\ \text{V}$，衰减至峰值一半的时间 $t_{50\%} = 58\ \mu\text{s}$。按一阶指数衰减 $v(t) = v_{\text{low}} e^{-t/\tau}$ 建模：

   $$e^{-t_{50\%}/\tau} = \frac{1}{2} \implies \tau = \frac{t_{50\%}}{\ln 2} = \frac{58\ \mu\text{s}}{\ln 2} \approx 83.68\ \mu\text{s}$$

   对反激阶段功率积分：

   $$E_{\text{fly}} = \int_0^{\infty} \frac{v(t)^2}{R}\,dt = \frac{v_{\text{low}}^2}{R} \int_0^{\infty} e^{-2t/\tau}\,dt = \frac{v_{\text{low}}^2 \cdot \tau}{2 R} = \frac{v_{\text{low}}^2 \cdot t_{50\%}}{2 R \ln 2}$$

   代入数值：

   $$E_{\text{fly}} = \frac{(-93)^2 \times 58 \times 10^{-6}}{2 \times 2200 \times \ln 2} \approx 164.48\ \mu\text{J}$$

3. **单脉冲总能量**

   $$E_{\text{total}} = E_{\text{fwd}} + E_{\text{fly}} \approx 51.33 + 164.48 = 215.81\ \mu\text{J} \approx 0.22\ \text{mJ}$$

### 人体皮肤测试，供参考

使用两片5cm\*5cm电极贴片贴在左臂，相距12cm，GATE脉宽调整为700 μs（饱和）。使用的测量拓扑示意图：

![measurement_topology.png](https://image.lceda.cn/oshwhub/pullImage/57698e518271417fa0077acde69fa968.png)

电压与电流波形图：

![body_voltage_current_smoothed.png](https://image.lceda.cn/oshwhub/pullImage/6d6e90db77e64a9baef7ef6480040480.png)

在此配置下，皮肤阻抗特性图：

![2026-12-16_19-05-03.png](https://image.lceda.cn/oshwhub/pullImage/a908a0d200204ce2b77c37e1dd473e45.png)

单次脉冲人体吸收能量：

$$
E = \int_{0}^{1600\,\mu\mathrm{s}} V_{\mathrm{body}}(t)\, I_{\mathrm{body}}(t)\,\mathrm{d}t = 132.7\,\mu\mathrm{J}
$$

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

