#![no_std]
#![no_main]

use core::fmt::Write as _;
use core::sync::atomic::{AtomicU32, Ordering};
use embassy_executor::Spawner;
use embassy_futures::select::{Either, select};
use embassy_sync::blocking_mutex::raw::CriticalSectionRawMutex;
use embassy_sync::signal::Signal;
use embassy_time::Timer;
use embedded_io_async::{Read as _, Write as _};
use esp_hal::clock::CpuClock;
use esp_hal::gpio::{Level, Output, OutputConfig};
use esp_hal::timer::timg::TimerGroup;
use esp_hal::usb::usb_serial_jtag::UsbSerialJtag;
use heapless::String;

#[panic_handler]
fn panic(_: &core::panic::PanicInfo) -> ! {
    loop {}
}

esp_bootloader_esp_idf::esp_app_desc!();

/// Default 100 Hz -> 5000 us high, 5000 us low. 0 means output OFF (low).
static HALF_PERIOD_US: AtomicU32 = AtomicU32::new(5000);
static CONFIG_CHANGED: Signal<CriticalSectionRawMutex, ()> = Signal::new();

#[embassy_executor::task]
async fn zap_task(mut gp1: Output<'static>) {
    loop {
        let half_us = HALF_PERIOD_US.load(Ordering::Relaxed);
        if half_us == 0 {
            gp1.set_low();
            CONFIG_CHANGED.wait().await;
            continue;
        }

        gp1.set_high();
        if let Either::Second(_) =
            select(Timer::after_micros(half_us as u64), CONFIG_CHANGED.wait()).await
        {
            continue;
        }

        gp1.set_low();
        if let Either::Second(_) =
            select(Timer::after_micros(half_us as u64), CONFIG_CHANGED.wait()).await
        {
            continue;
        }
    }
}

fn handle_command(line: &str, out: &mut String<48>) {
    out.clear();
    let cmd = line.trim();
    if cmd.is_empty() {
        return;
    }

    if cmd.eq_ignore_ascii_case("OFF") || cmd.eq_ignore_ascii_case("STOP") {
        HALF_PERIOD_US.store(0, Ordering::Relaxed);
        CONFIG_CHANGED.signal(());
        let _ = out.push_str("OK OFF\r\n");
        return;
    }

    if cmd.eq_ignore_ascii_case("PING") {
        let _ = out.push_str("PONG\r\n");
        return;
    }

    if cmd.eq_ignore_ascii_case("STATUS") {
        let half_us = HALF_PERIOD_US.load(Ordering::Relaxed);
        if half_us == 0 {
            let _ = out.push_str("STATUS OFF\r\n");
        } else {
            let _ = core::write!(out, "STATUS {}us\r\n", half_us);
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
                HALF_PERIOD_US.store(0, Ordering::Relaxed);
                CONFIG_CHANGED.signal(());
                let _ = out.push_str("OK OFF\r\n");
            } else {
                let half_us = (500_000.0_f32 / freq + 0.5) as u32;
                let half_us = half_us.clamp(10, 3_600_000_000);
                HALF_PERIOD_US.store(half_us, Ordering::Relaxed);
                CONFIG_CHANGED.signal(());
                let _ = core::write!(out, "OK {}us\r\n", half_us);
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

    let timg0 = TimerGroup::new(peripherals.TIMG0);
    esp_rtos::start(timg0.timer0, peripherals.FROM_CPU_INTR0);

    let gp1 = Output::new(peripherals.GPIO1, Level::Low, OutputConfig::default());
    spawner.spawn(zap_task(gp1).unwrap());

    let mut usb_serial = UsbSerialJtag::new(peripherals.USB_DEVICE).into_async();

    let mut rx_buf = [0u8; 64];
    let mut line_buf = [0u8; 64];
    let mut line_len = 0usize;
    let mut resp = String::<48>::new();

    loop {
        match usb_serial.read(&mut rx_buf).await {
            Ok(n) => {
                for &b in &rx_buf[..n] {
                    if b == b'\r' || b == b'\n' {
                        if line_len > 0 {
                            if let Ok(line) = core::str::from_utf8(&line_buf[..line_len]) {
                                handle_command(line, &mut resp);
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
