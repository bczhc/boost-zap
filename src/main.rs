#![no_std]
#![no_main]

use core::fmt::Write as _;
use core::sync::atomic::{AtomicU32, Ordering};
use embassy_executor::Spawner;
use embassy_futures::join::join;
use embassy_futures::select::{Either, select};
use embassy_rp::bind_interrupts;
use embassy_rp::gpio::{Level, Output};
use embassy_rp::peripherals::USB;
use embassy_rp::usb::{Driver, InterruptHandler};
use embassy_sync::blocking_mutex::raw::CriticalSectionRawMutex;
use embassy_sync::signal::Signal;
use embassy_time::Timer;
use embassy_usb::class::cdc_acm::{CdcAcmClass, State};
use embassy_usb::driver::EndpointError;
use embassy_usb::{Builder, Config};
use heapless::String;
use {defmt_rtt as _, panic_probe as _};

bind_interrupts!(struct Irqs {
    USBCTRL_IRQ => InterruptHandler<USB>;
});

/// Default 100 Hz -> 5000 us high, 5000 us low. 0 means output OFF (low).
static HALF_PERIOD_US: AtomicU32 = AtomicU32::new(5000);
static CONFIG_CHANGED: Signal<CriticalSectionRawMutex, ()> = Signal::new();

#[embassy_executor::task]
async fn zap_task(mut gp1: Output<'static>, mut led: Output<'static>) {
    loop {
        let half_us = HALF_PERIOD_US.load(Ordering::Relaxed);
        if half_us == 0 {
            gp1.set_low();
            led.set_low();
            CONFIG_CHANGED.wait().await;
            continue;
        }

        gp1.set_high();
        led.set_high();
        if let Either::Second(_) =
            select(Timer::after_micros(half_us as u64), CONFIG_CHANGED.wait()).await
        {
            continue;
        }

        gp1.set_low();
        led.set_low();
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

#[embassy_executor::main]
async fn main(spawner: Spawner) {
    let p = embassy_rp::init(Default::default());

    let gp1 = Output::new(p.PIN_1, Level::Low);
    let led = Output::new(p.PIN_25, Level::Low);
    spawner.spawn(zap_task(gp1, led).unwrap());

    let driver = Driver::new(p.USB, Irqs);

    let mut config = Config::new(0xc0de, 0xcafe);
    config.manufacturer = Some("Embassy");
    config.product = Some("Pico Zap");
    config.serial_number = Some("12345678");
    config.max_power = 100;
    config.max_packet_size_0 = 64;

    let mut config_descriptor = [0; 256];
    let mut bos_descriptor = [0; 256];
    let mut msos_descriptor = [0; 256];
    let mut control_buf = [0; 64];
    let mut state = State::new();

    let mut builder = Builder::new(
        driver,
        config,
        &mut config_descriptor,
        &mut bos_descriptor,
        &mut msos_descriptor,
        &mut control_buf,
    );

    let mut class = CdcAcmClass::new(&mut builder, &mut state, 64);
    let mut usb = builder.build();

    let usb_fut = usb.run();
    let serial_fut = async {
        let mut rx_buf = [0u8; 64];
        let mut line_buf = [0u8; 64];
        let mut resp = String::<48>::new();
        loop {
            class.wait_connection().await;
            let mut line_len = 0usize;

            'conn: loop {
                match class.read_packet(&mut rx_buf).await {
                    Ok(n) => {
                        for &b in &rx_buf[..n] {
                            if b == b'\r' || b == b'\n' {
                                if line_len > 0 {
                                    if let Ok(line) = core::str::from_utf8(&line_buf[..line_len]) {
                                        handle_command(line, &mut resp);
                                        if !resp.is_empty()
                                            && matches!(
                                                class.write_packet(resp.as_bytes()).await,
                                                Err(EndpointError::Disabled)
                                            )
                                        {
                                            break 'conn;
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
                    Err(EndpointError::BufferOverflow) => {
                        line_len = 0;
                    }
                    Err(EndpointError::Disabled) => break 'conn,
                }
            }
        }
    };

    join(usb_fut, serial_fut).await;
}
