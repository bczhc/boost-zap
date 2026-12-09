#![no_std]
#![no_main]

use core::fmt::Write as _;
use core::net::Ipv4Addr;
use core::sync::atomic::{AtomicU32, Ordering};
use embassy_executor::Spawner;
use embassy_futures::select::{Either, select};
use embassy_net::udp::{PacketMetadata, UdpSocket};
use embassy_net::{IpEndpoint, Runner, StackResources};
use embassy_sync::blocking_mutex::raw::CriticalSectionRawMutex;
use embassy_sync::mutex::Mutex;
use embassy_sync::signal::Signal;
use embassy_time::{Duration, Timer};
use embedded_io_async::{Read as _, Write as _};
use esp_hal::clock::CpuClock;
use esp_hal::mcpwm::operator::PwmPinConfig;
use esp_hal::mcpwm::timer::PwmWorkingMode;
use esp_hal::mcpwm::{McPwm, PeripheralClockConfig};
use esp_hal::peripherals::{GPIO1, MCPWM0, PCR};
use esp_hal::rng::Rng;
use esp_hal::timer::timg::TimerGroup;
use esp_hal::usb::usb_serial_jtag::UsbSerialJtag;
use esp_radio::wifi::{
    AuthenticationMethodConfig, Config as WifiConfig, Interface, WifiController,
    sta::StationConfig,
};
use heapless::String;
use static_cell::StaticCell;

#[panic_handler]
fn panic(_: &core::panic::PanicInfo) -> ! {
    loop {}
}

esp_bootloader_esp_idf::esp_app_desc!();

const WIFI_SSID: &str = "bczhc2";
const WIFI_PASSWORD: &str = "13579000";
const UDP_PORT: u16 = 4210;
const BEACON_PORT: u16 = 4211;
const PULSE_HIGH_US: u32 = 2000;
const MAX_FREQ_HZ: f32 = 400.0;

/// Frequency in millihertz (mHz). 0 means output OFF (low).
static TARGET_FREQ_MHZ: AtomicU32 = AtomicU32::new(0);
static CONFIG_CHANGED: Signal<CriticalSectionRawMutex, ()> = Signal::new();
static WIFI_STATUS: Mutex<CriticalSectionRawMutex, String<96>> = Mutex::new(String::new());
static IP_PACKED: AtomicU32 = AtomicU32::new(0);

async fn set_wifi_status(msg: &str) {
    let mut s = WIFI_STATUS.lock().await;
    s.clear();
    let _ = s.push_str(msg);
}

/// Hardware MCPWM task: generates an exact 2 ms high pulse at the requested frequency
/// without any CPU/Wi-Fi interrupt jitter.
#[embassy_executor::task]
async fn pwm_task(mcpwm_periph: MCPWM0<'static>, gp1: GPIO1<'static>) {
    // 160 MHz / (159 + 1) = 1 MHz peripheral clock (1 us base tick)
    let clock_cfg = PeripheralClockConfig::with_prescaler(159);
    let mut mcpwm = McPwm::new(mcpwm_periph, clock_cfg);
    // Ensure PCR divider is 1 (pwm_div_num=0) and MCPWM clk_prescale=159 after clock gate is enabled
    unsafe {
        PCR::regs()
            .pwm_clk_conf()
            .modify(|_, w| w.pwm_div_num().bits(0));
        MCPWM0::regs()
            .clk_cfg()
            .write(|w| w.clk_prescale().bits(159));
    }
    mcpwm.operator0.set_timer(&mcpwm.timer0);
    let mut pwm_pin = mcpwm
        .operator0
        .with_pin_a(gp1, PwmPinConfig::UP_ACTIVE_HIGH);
    pwm_pin.set_timestamp(0);

    loop {
        let freq_mhz = TARGET_FREQ_MHZ.load(Ordering::Relaxed);
        if freq_mhz == 0 {
            pwm_pin.set_timestamp(0);
            Timer::after_millis(3).await;
            mcpwm.timer0.stop();
        } else {
            let freq = freq_mhz as f32 / 1000.0;
            let (timer_prescaler, tick_hz, high_ticks) = if freq >= 2.0 {
                // 10 us per tick -> 2 ms = 200 ticks
                (9u8, 100_000.0_f32, 200u16)
            } else {
                // 100 us per tick -> 2 ms = 20 ticks
                (99u8, 10_000.0_f32, 20u16)
            };

            let period_ticks = ((tick_hz / freq + 0.5) as u32)
                .clamp((high_ticks as u32) + 2, u16::MAX as u32 + 1);
            let period = (period_ticks - 1) as u16;

            pwm_pin.set_timestamp(0);
            Timer::after_millis(3).await;
            mcpwm.timer0.stop();
            pwm_pin.set_timestamp(high_ticks);
            let timer_cfg = clock_cfg.timer_clock_with_prescaler(
                period,
                PwmWorkingMode::Increase,
                timer_prescaler,
            );
            mcpwm.timer0.start(timer_cfg);
        }

        CONFIG_CHANGED.wait().await;
    }
}

#[embassy_executor::task]
async fn wifi_task(mut controller: WifiController<'static>) {
    let station_config = WifiConfig::Station(
        StationConfig::default()
            .with_ssid(WIFI_SSID.try_into().unwrap())
            .with_authentication(AuthenticationMethodConfig::Wpa2Personal(
                WIFI_PASSWORD.try_into().unwrap(),
            )),
    );
    if let Err(e) = controller.set_config(&station_config) {
        let mut msg = String::<96>::new();
        let _ = core::write!(msg, "set_config err: {:?}", e);
        set_wifi_status(&msg).await;
        return;
    }

    loop {
        set_wifi_status("connecting...").await;
        match controller.connect_async().await {
            Ok(_) => {
                set_wifi_status("connected (waiting DHCP)").await;
                let res = controller.wait_for_disconnect_async().await;
                IP_PACKED.store(0, Ordering::Relaxed);
                let mut msg = String::<96>::new();
                let _ = core::write!(msg, "disconnected: {:?}", res);
                set_wifi_status(&msg).await;
            }
            Err(e) => {
                IP_PACKED.store(0, Ordering::Relaxed);
                let mut msg = String::<96>::new();
                let _ = core::write!(msg, "connect err: {:?}", e);
                set_wifi_status(&msg).await;
                Timer::after_secs(2).await;
            }
        }
        Timer::after_millis(500).await;
    }
}

#[embassy_executor::task]
async fn net_task(mut runner: Runner<'static, Interface>) {
    runner.run().await
}

#[embassy_executor::task]
async fn usb_serial_task(mut usb_serial: UsbSerialJtag<'static, esp_hal::Async>) {
    let mut rx_buf = [0u8; 64];
    let mut line_buf = [0u8; 64];
    let mut line_len = 0usize;
    let mut resp = String::<128>::new();

    loop {
        match usb_serial.read(&mut rx_buf).await {
            Ok(n) => {
                for &b in &rx_buf[..n] {
                    if b == b'\r' || b == b'\n' {
                        if line_len > 0 {
                            if let Ok(line) = core::str::from_utf8(&line_buf[..line_len]) {
                                if line.trim().eq_ignore_ascii_case("WIFI") {
                                    resp.clear();
                                    let st = WIFI_STATUS.lock().await;
                                    let ip = IP_PACKED.load(Ordering::Relaxed);
                                    if ip == 0 {
                                        let _ =
                                            core::write!(resp, "WIFI {} (no IP)\r\n", st.as_str());
                                    } else {
                                        let oct = ip.to_be_bytes();
                                        let _ = core::write!(
                                            resp,
                                            "WIFI {} IP={}.{}.{}.{}\r\n",
                                            st.as_str(),
                                            oct[0],
                                            oct[1],
                                            oct[2],
                                            oct[3]
                                        );
                                    }
                                } else if line.trim().eq_ignore_ascii_case("DBG") {
                                    resp.clear();
                                    let pcr = PCR::regs().pwm_clk_conf().read();
                                    let clk = MCPWM0::regs().clk_cfg().read().clk_prescale().bits();
                                    let cfg0 = MCPWM0::regs().timer(0).cfg0().read();
                                    let t0 = MCPWM0::regs().timer(0).status().read().value().bits();
                                    Timer::after_millis(100).await;
                                    let t1 = MCPWM0::regs().timer(0).status().read().value().bits();
                                    let _ = core::write!(
                                        resp,
                                        "DBG sel={} div={} en={} clk_pre={} t_pre={} per={} t0={} t1={}\r\n",
                                        pcr.pwm_clkm_sel().bits(),
                                        pcr.pwm_div_num().bits(),
                                        pcr.pwm_clkm_en().bit_is_set(),
                                        clk,
                                        cfg0.prescale().bits(),
                                        cfg0.period().bits(),
                                        t0,
                                        t1
                                    );
                                } else {
                                    handle_command(line, &mut resp);
                                }
                                if !resp.is_empty() {
                                    let _ = usb_serial.write_all(resp.as_bytes()).await;
                                    let _ = usb_serial.flush().await;
                                }
                            }
                            line_len = 0;
                        }
                    } else if line_len < line_buf.len() {
                        line_buf[line_len] = b;
                        line_len += 1;
                    }
                }
            }
            Err(_) => {
                line_len = 0;
                Timer::after_millis(10).await;
            }
        }
    }
}

fn handle_command(line: &str, out: &mut String<128>) {
    out.clear();
    let cmd = line.trim();
    if cmd.is_empty() {
        return;
    }

    if cmd.eq_ignore_ascii_case("OFF") || cmd.eq_ignore_ascii_case("STOP") {
        TARGET_FREQ_MHZ.store(0, Ordering::Relaxed);
        CONFIG_CHANGED.signal(());
        let _ = out.push_str("OK OFF\r\n");
        return;
    }

    if cmd.eq_ignore_ascii_case("PING") {
        let _ = out.push_str("PONG\r\n");
        return;
    }

    if cmd.eq_ignore_ascii_case("STATUS") {
        let freq_mhz = TARGET_FREQ_MHZ.load(Ordering::Relaxed);
        if freq_mhz == 0 {
            let _ = out.push_str("STATUS OFF\r\n");
        } else {
            let hz_int = freq_mhz / 1000;
            let hz_frac = freq_mhz % 1000;
            let _ = core::write!(
                out,
                "STATUS {}.{:03}Hz (pulse={}us)\r\n",
                hz_int,
                hz_frac,
                PULSE_HIGH_US
            );
        }
        return;
    }

    let freq_str = if let Some(rest) = cmd.strip_prefix("FREQ ") {
        rest.trim()
    } else if let Some(rest) = cmd.strip_prefix("freq ") {
        rest.trim()
    } else if let Some(rest) = cmd.strip_prefix("F ") {
        rest.trim()
    } else if let Some(rest) = cmd.strip_prefix("f ") {
        rest.trim()
    } else {
        cmd
    };

    match freq_str.parse::<f32>() {
        Ok(freq) if freq.is_finite() && freq >= 0.0 => {
            if freq == 0.0 {
                TARGET_FREQ_MHZ.store(0, Ordering::Relaxed);
                CONFIG_CHANGED.signal(());
                let _ = out.push_str("OK OFF\r\n");
            } else if freq > MAX_FREQ_HZ {
                let _ = out.push_str("ERR max 400Hz\r\n");
            } else {
                let freq_mhz = ((freq * 1000.0) + 0.5) as u32;
                let freq_mhz = freq_mhz.clamp(200, 400_000);
                TARGET_FREQ_MHZ.store(freq_mhz, Ordering::Relaxed);
                CONFIG_CHANGED.signal(());
                let hz_int = freq_mhz / 1000;
                let hz_frac = freq_mhz % 1000;
                let _ = core::write!(
                    out,
                    "OK {}.{:03}Hz (pulse={}us)\r\n",
                    hz_int,
                    hz_frac,
                    PULSE_HIGH_US
                );
            }
        }
        _ => {
            let _ = out.push_str("ERR\r\n");
        }
    }
}

#[esp_rtos::main]
async fn main(spawner: Spawner) {
    let config = esp_hal::Config::default().with_cpu_clock(CpuClock::max());
    let peripherals = esp_hal::init(config);

    esp_alloc::heap_allocator!(size: 72 * 1024);

    let timg0 = TimerGroup::new(peripherals.TIMG0);
    esp_rtos::start(timg0.timer0, peripherals.FROM_CPU_INTR0);

    spawner
        .spawn(pwm_task(peripherals.MCPWM0, peripherals.GPIO1).unwrap());

    let usb_serial = UsbSerialJtag::new(peripherals.USB_DEVICE).into_async();
    spawner.spawn(usb_serial_task(usb_serial).unwrap());

    let controller = WifiController::new(peripherals.WIFI, Default::default()).unwrap();
    let sta_if = Interface::station();
    spawner.spawn(wifi_task(controller).unwrap());

    let rng = Rng::new();
    let seed = ((rng.random() as u64) << 32) | (rng.random() as u64);

    static RESOURCES: StaticCell<StackResources<3>> = StaticCell::new();
    let (stack, runner) = embassy_net::new(
        sta_if,
        embassy_net::Config::dhcpv4(Default::default()),
        RESOURCES.init(StackResources::new()),
        seed,
    );
    spawner.spawn(net_task(runner).unwrap());

    let mut rx_meta = [PacketMetadata::EMPTY; 4];
    let mut rx_buf = [0u8; 512];
    let mut tx_meta = [PacketMetadata::EMPTY; 4];
    let mut tx_buf = [0u8; 512];
    let mut socket = UdpSocket::new(stack, &mut rx_meta, &mut rx_buf, &mut tx_meta, &mut tx_buf);
    socket.bind(UDP_PORT).unwrap();

    let mut pkt_buf = [0u8; 128];
    let mut resp = String::<128>::new();
    let mut beacon = String::<48>::new();
    let beacon_ep = IpEndpoint::new(Ipv4Addr::BROADCAST.into(), BEACON_PORT);

    loop {
        if let Some(cfg) = stack.config_v4() {
            let ip_u32 = u32::from_be_bytes(cfg.address.address().octets());
            IP_PACKED.store(ip_u32, Ordering::Relaxed);
        }
        match select(
            socket.recv_from(&mut pkt_buf),
            Timer::after(Duration::from_secs(2)),
        )
        .await
        {
            Either::First(Ok((n, meta))) => {
                if let Ok(text) = core::str::from_utf8(&pkt_buf[..n]) {
                    for line in text.lines() {
                        handle_command(line, &mut resp);
                        if !resp.is_empty() {
                            let _ = socket.send_to(resp.as_bytes(), meta.endpoint).await;
                        }
                    }
                }
            }
            Either::First(Err(_)) => {
                Timer::after_millis(50).await;
            }
            Either::Second(_) => {
                if stack.is_config_up() {
                    beacon.clear();
                    let freq_mhz = TARGET_FREQ_MHZ.load(Ordering::Relaxed);
                    if freq_mhz == 0 {
                        let _ = beacon.push_str("BOOSTZAP OFF\n");
                    } else {
                        let _ = core::write!(
                            beacon,
                            "BOOSTZAP {}.{:03}Hz\n",
                            freq_mhz / 1000,
                            freq_mhz % 1000
                        );
                    }
                    let _ = socket.send_to(beacon.as_bytes(), beacon_ep).await;
                }
            }
        }
    }
}
