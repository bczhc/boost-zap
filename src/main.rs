#![no_std]
#![no_main]

use core::fmt::Write as _;
use core::net::Ipv4Addr;
use core::sync::atomic::{AtomicBool, AtomicU8, AtomicU16, AtomicU32, Ordering};
use embassy_executor::Spawner;
use embassy_futures::select::{Either, select};
use embassy_net::udp::{PacketMetadata, UdpSocket};
use embassy_net::{IpEndpoint, Runner, StackResources};
use embassy_sync::blocking_mutex::raw::CriticalSectionRawMutex;
use embassy_sync::mutex::Mutex;
use embassy_sync::signal::Signal;
use embassy_time::{Duration, Instant, Timer};
use embedded_io_async::{Read as _, Write as _};
use esp_hal::clock::CpuClock;
use esp_hal::mcpwm::operator::{PwmActions, PwmPinConfig, UpdateAction};
use esp_hal::mcpwm::timer::{CounterDirection, PeriodUpdatingMethod, PwmWorkingMode};
use esp_hal::mcpwm::{McPwm, PeripheralClockConfig};
use esp_hal::peripherals::{GPIO14, MCPWM0, PCR};
use esp_hal::rng::Rng;
use esp_hal::timer::timg::TimerGroup;
use esp_hal::usb::usb_serial_jtag::UsbSerialJtag;
use esp_radio::wifi::{
    AuthenticationMethodConfig, Config as WifiConfig, Interface, WifiController,
    sta::StationConfig,
};
use heapless::{String, Vec};
use keyer_lib::player::{KeyEvent, Player, State as PlayerState};
use static_cell::StaticCell;

#[panic_handler]
fn panic(_: &core::panic::PanicInfo) -> ! {
    loop {}
}

esp_bootloader_esp_idf::esp_app_desc!();

const WIFI_SSID: &str = env!("WIFI_SSID");
const WIFI_PASSWORD: &str = env!("WIFI_PASSWORD");
const UDP_PORT: u16 = 4210;
const BEACON_PORT: u16 = 4211;

/// Hardware MCPWM clock (t_pre = 9 fixed forever -> 160 MHz / 10 = 16 MHz before PCR div):
/// - High-res band (>= 8 Hz): PCR pwm_div_num = 31 (div 32) -> 500 kHz = 2 us/tick! (min 7.63 Hz)
///   Gives 100 smooth hardware steps even when MAX_PULSE_US = 200 us!
/// - Low-freq band (< 8 Hz):  PCR pwm_div_num = 255 (div 256) -> 62.5 kHz = 16 us/tick! (min 0.96 Hz)
/// Switching bands ONLY happens while timer is stopped (GPIO14 guaranteed LOW).
const TIMER_PRESCALER: u8 = 9;
const PCR_DIV_HIRES: u8 = 31; // 2 us/tick (500 kHz)
const PCR_DIV_LOWFREQ: u8 = 255; // 16 us/tick (62.5 kHz)
const HARD_MAX_PULSE_US: u16 = 2000; // Hard inductor saturation limit (2.0 ms)
const MIN_MAX_PULSE_US: u16 = 20;
const MAX_FREQ_HZ: u16 = 400;
const MAX_WAVE_STEPS: usize = 32;
const WAVE_UPDATE_MS: u64 = 5; // 200 Hz silky-smooth envelope & frequency interpolation

/// Morse keying carrier bursts at 60 Hz.
const MORSE_FREQ_MHZ: u32 = 60_000;
const MORSE_MIN_WPM: u8 = 5;
const MORSE_MAX_WPM: u8 = 60;
/// Max user text (ASCII bytes) accepted by the `MORSE` command.
const MORSE_MAX_TEXT: usize = 120;
/// Encoded `.`/`-`/` `/`/` buffer capacity.
const MORSE_CODE_CAP: usize = 1024;
/// `keyer-lib::player::Player` queue holds 128 elements; leave headroom.
const MORSE_MAX_CHUNK_ELEMS: usize = 120;

const ACTIVE_ACTIONS: PwmActions<true> = PwmActions::empty()
    .on_up_counting_timer_equals_zero(UpdateAction::SetHigh)
    .on_up_counting_timer_equals_timestamp(UpdateAction::SetLow)
    .on_up_counting_timer_equals_period(UpdateAction::SetLow);

const SILENT_ACTIONS: PwmActions<true> = PwmActions::empty()
    .on_up_counting_timer_equals_zero(UpdateAction::SetLow)
    .on_up_counting_timer_equals_timestamp(UpdateAction::SetLow)
    .on_up_counting_timer_equals_period(UpdateAction::SetLow);

#[derive(Clone, Copy, Debug)]
struct WaveStep {
    duration_ms: u16,
    freq_start_hz: u16,
    freq_end_hz: u16,
    amp_start: u8, // 0..=100
    amp_end: u8,   // 0..=100
}

#[derive(Clone, Debug)]
enum OutputMode {
    Off,
    Constant,
    Waveform {
        steps: Vec<WaveStep, MAX_WAVE_STEPS>,
        looping: bool,
    },
    Morse {
        code: String<MORSE_CODE_CAP>,
    },
}

struct SharedState {
    mode: OutputMode,
    cur_freq_mhz: u32,
    cur_pulse_us: u16,
    cur_step: u8,
    total_steps: u8,
}

impl SharedState {
    const fn new() -> Self {
        Self {
            mode: OutputMode::Off,
            cur_freq_mhz: 0,
            cur_pulse_us: 0,
            cur_step: 0,
            total_steps: 0,
        }
    }
}

/// Global master intensity scale (0..=100%). Defaults to 1% on boot for safety.
static MASTER_POWER: AtomicU8 = AtomicU8::new(1);
/// Configurable maximum Gate charging pulse width in microseconds (20..=2000 us). Defaults to 200 us.
static MAX_PULSE_US: AtomicU16 = AtomicU16::new(200);
/// Morse keying speed in WPM (5..=60). Defaults to 20.
static MORSE_WPM: AtomicU8 = AtomicU8::new(20);
/// True = perceptual energy-linear mapping (pulse_us ∝ sqrt(strength)), False = raw linear pulse_us.
static ENERGY_LINEAR: AtomicBool = AtomicBool::new(true);
/// Monotonic generation counter incremented on every mode/waveform switch (never by POWER/CURVE).
static WAVE_GEN: AtomicU32 = AtomicU32::new(0);
/// Live constant-mode target frequency in mHz so dragging frequency updates smoothly without stopping MCPWM.
static CONST_FREQ_MHZ: AtomicU32 = AtomicU32::new(0);
/// Current waveform playback position and total cycle duration in ms (0 when not in WAVE mode).
static WAVE_POS_MS: AtomicU32 = AtomicU32::new(0);
static WAVE_TOTAL_MS: AtomicU32 = AtomicU32::new(0);
static STATE: Mutex<CriticalSectionRawMutex, SharedState> = Mutex::new(SharedState::new());
static CONFIG_CHANGED: Signal<CriticalSectionRawMutex, ()> = Signal::new();
static WIFI_STATUS: Mutex<CriticalSectionRawMutex, String<96>> = Mutex::new(String::new());
static IP_PACKED: AtomicU32 = AtomicU32::new(0);

async fn set_wifi_status(msg: &str) {
    let mut s = WIFI_STATUS.lock().await;
    s.clear();
    let _ = s.push_str(msg);
}

fn sqrt_f32(x: f32) -> f32 {
    if x <= 0.0 {
        return 0.0;
    }
    // Fast initial guess via IEEE-754 exponent halving + 5 Newton-Raphson steps (exact for f32)
    let mut y = f32::from_bits((x.to_bits() >> 1) + 0x1fc0_0000);
    for _ in 0..5 {
        y = 0.5 * (y + x / y);
    }
    y
}

fn ln_f32(x: f32) -> f32 {
    if x <= 0.0 {
        return 0.0;
    }
    // Decompose x = m * 2^e with m in [0.7071, 1.4142]
    let bits = x.to_bits();
    let mut exp = ((bits >> 23) & 0xff) as i32 - 127;
    let mut m = f32::from_bits((bits & 0x007f_ffff) | 0x3f80_0000);
    if m > 1.414_213_5 {
        m *= 0.5;
        exp += 1;
    }
    // ln(m) via atanh series: t = (m - 1) / (m + 1), ln(m) = 2*(t + t^3/3 + t^5/5 + t^7/7)
    let t = (m - 1.0) / (m + 1.0);
    let t2 = t * t;
    let ln_m = 2.0 * t * (1.0 + t2 * (1.0 / 3.0 + t2 * (1.0 / 5.0 + t2 * (1.0 / 7.0))));
    ln_m + (exp as f32) * core::f32::consts::LN_2
}

fn exp_f32(x: f32) -> f32 {
    // x = k * ln(2) + r, |r| <= ln(2)/2
    let k = (x * core::f32::consts::LOG2_E + if x >= 0.0 { 0.5 } else { -0.5 }) as i32;
    let r = x - (k as f32) * core::f32::consts::LN_2;
    // 6th-order Taylor polynomial for exp(r)
    let exp_r = 1.0
        + r * (1.0
            + r * (0.5
                + r * ((1.0 / 6.0)
                    + r * ((1.0 / 24.0) + r * ((1.0 / 120.0) + r * (1.0 / 720.0))))));
    let scale_bits = ((k.clamp(-126, 127) + 127) as u32) << 23;
    exp_r * f32::from_bits(scale_bits)
}

/// Perceptually smooth logarithmic frequency interpolation: f0 * (f1 / f0)^frac
fn interp_freq_log(f0: f32, f1: f32, frac: f32) -> f32 {
    if (f1 - f0).abs() < 0.01 || f0 <= 0.0 || f1 <= 0.0 {
        return f0;
    }
    f0 * exp_f32(ln_f32(f1 / f0) * frac)
}

fn build_preset(id: u8) -> Option<Vec<WaveStep, MAX_WAVE_STEPS>> {
    let mut steps = Vec::new();
    match id {
        // 1: Breathing (呼吸起伏)
        1 => {
            let _ = steps.push(WaveStep { duration_ms: 1500, freq_start_hz: 60, freq_end_hz: 60, amp_start: 0, amp_end: 100 });
            let _ = steps.push(WaveStep { duration_ms: 1500, freq_start_hz: 60, freq_end_hz: 60, amp_start: 100, amp_end: 0 });
            let _ = steps.push(WaveStep { duration_ms: 500, freq_start_hz: 60, freq_end_hz: 60, amp_start: 0, amp_end: 0 });
        }
        // 2: Tide / Wave (潮汐海浪)
        2 => {
            let _ = steps.push(WaveStep { duration_ms: 2200, freq_start_hz: 12, freq_end_hz: 110, amp_start: 15, amp_end: 100 });
            let _ = steps.push(WaveStep { duration_ms: 2200, freq_start_hz: 110, freq_end_hz: 12, amp_start: 100, amp_end: 15 });
        }
        // 3: Heartbeat (心跳双击)
        3 => {
            let _ = steps.push(WaveStep { duration_ms: 110, freq_start_hz: 35, freq_end_hz: 35, amp_start: 75, amp_end: 75 });
            let _ = steps.push(WaveStep { duration_ms: 120, freq_start_hz: 35, freq_end_hz: 35, amp_start: 0, amp_end: 0 });
            let _ = steps.push(WaveStep { duration_ms: 150, freq_start_hz: 35, freq_end_hz: 35, amp_start: 100, amp_end: 100 });
            let _ = steps.push(WaveStep { duration_ms: 620, freq_start_hz: 35, freq_end_hz: 35, amp_start: 0, amp_end: 0 });
        }
        // 4: Step Tapping (阶梯敲击)
        4 => {
            let _ = steps.push(WaveStep { duration_ms: 1000, freq_start_hz: 4, freq_end_hz: 4, amp_start: 85, amp_end: 85 });
            let _ = steps.push(WaveStep { duration_ms: 1000, freq_start_hz: 12, freq_end_hz: 12, amp_start: 90, amp_end: 90 });
            let _ = steps.push(WaveStep { duration_ms: 1000, freq_start_hz: 28, freq_end_hz: 28, amp_start: 95, amp_end: 95 });
            let _ = steps.push(WaveStep { duration_ms: 450, freq_start_hz: 10, freq_end_hz: 10, amp_start: 0, amp_end: 0 });
        }
        // 5: Sawtooth Surge (锯齿攀升)
        5 => {
            let _ = steps.push(WaveStep { duration_ms: 1800, freq_start_hz: 15, freq_end_hz: 180, amp_start: 10, amp_end: 100 });
            let _ = steps.push(WaveStep { duration_ms: 400, freq_start_hz: 15, freq_end_hz: 15, amp_start: 0, amp_end: 0 });
        }
        // 6: Massage (揉捏按摩)
        6 => {
            let _ = steps.push(WaveStep { duration_ms: 1600, freq_start_hz: 25, freq_end_hz: 75, amp_start: 35, amp_end: 90 });
            let _ = steps.push(WaveStep { duration_ms: 700, freq_start_hz: 75, freq_end_hz: 75, amp_start: 90, amp_end: 90 });
            let _ = steps.push(WaveStep { duration_ms: 1600, freq_start_hz: 75, freq_end_hz: 25, amp_start: 90, amp_end: 35 });
            let _ = steps.push(WaveStep { duration_ms: 350, freq_start_hz: 25, freq_end_hz: 25, amp_start: 0, amp_end: 0 });
        }
        // 7: Raindrops (雨滴连弹)
        7 => {
            let _ = steps.push(WaveStep { duration_ms: 90, freq_start_hz: 50, freq_end_hz: 50, amp_start: 65, amp_end: 65 });
            let _ = steps.push(WaveStep { duration_ms: 140, freq_start_hz: 50, freq_end_hz: 50, amp_start: 0, amp_end: 0 });
            let _ = steps.push(WaveStep { duration_ms: 70, freq_start_hz: 80, freq_end_hz: 80, amp_start: 85, amp_end: 85 });
            let _ = steps.push(WaveStep { duration_ms: 90, freq_start_hz: 80, freq_end_hz: 80, amp_start: 0, amp_end: 0 });
            let _ = steps.push(WaveStep { duration_ms: 120, freq_start_hz: 65, freq_end_hz: 65, amp_start: 100, amp_end: 100 });
            let _ = steps.push(WaveStep { duration_ms: 280, freq_start_hz: 50, freq_end_hz: 50, amp_start: 0, amp_end: 0 });
        }
        // 8: Flutter (微颤酥麻)
        8 => {
            let _ = steps.push(WaveStep { duration_ms: 350, freq_start_hz: 90, freq_end_hz: 150, amp_start: 55, amp_end: 95 });
            let _ = steps.push(WaveStep { duration_ms: 350, freq_start_hz: 150, freq_end_hz: 90, amp_start: 95, amp_end: 55 });
        }
        _ => return None,
    }
    Some(steps)
}

fn parse_wave_steps(spec: &str) -> Result<Vec<WaveStep, MAX_WAVE_STEPS>, ()> {
    let mut steps = Vec::new();
    for seg in spec.split(';') {
        let seg = seg.trim();
        if seg.is_empty() {
            continue;
        }
        let mut parts = seg.split(',');
        let dur: u16 = parts.next().ok_or(())?.trim().parse().map_err(|_| ())?;
        let f0: u16 = parts.next().ok_or(())?.trim().parse().map_err(|_| ())?;
        let f1: u16 = parts.next().ok_or(())?.trim().parse().map_err(|_| ())?;
        let a0: u8 = parts.next().ok_or(())?.trim().parse().map_err(|_| ())?;
        let a1: u8 = parts.next().ok_or(())?.trim().parse().map_err(|_| ())?;
        if parts.next().is_some() {
            return Err(());
        }
        let step = WaveStep {
            duration_ms: dur.clamp(25, 60_000),
            freq_start_hz: f0.clamp(1, MAX_FREQ_HZ),
            freq_end_hz: f1.clamp(1, MAX_FREQ_HZ),
            amp_start: a0.min(100),
            amp_end: a1.min(100),
        };
        if steps.push(step).is_err() {
            return Err(());
        }
    }
    if steps.is_empty() {
        return Err(());
    }
    Ok(steps)
}

/// Maps one ASCII character to its International Morse Code symbols.
/// `/` is reserved as a word separator and is not mapped here.
fn morse_for_ascii(byte: u8) -> Option<&'static str> {
    Some(match byte.to_ascii_uppercase() {
        b'A' => ".-",
        b'B' => "-...",
        b'C' => "-.-.",
        b'D' => "-..",
        b'E' => ".",
        b'F' => "..-.",
        b'G' => "--.",
        b'H' => "....",
        b'I' => "..",
        b'J' => ".---",
        b'K' => "-.-",
        b'L' => ".-..",
        b'M' => "--",
        b'N' => "-.",
        b'O' => "---",
        b'P' => ".--.",
        b'Q' => "--.-",
        b'R' => ".-.",
        b'S' => "...",
        b'T' => "-",
        b'U' => "..-",
        b'V' => "...-",
        b'W' => ".--",
        b'X' => "-..-",
        b'Y' => "-.--",
        b'Z' => "--..",
        b'0' => "-----",
        b'1' => ".----",
        b'2' => "..---",
        b'3' => "...--",
        b'4' => "....-",
        b'5' => ".....",
        b'6' => "-....",
        b'7' => "--...",
        b'8' => "---..",
        b'9' => "----.",
        b'.' => ".-.-.-",
        b',' => "--..--",
        b'?' => "..--..",
        b'\'' => ".----.",
        b'!' => "-.-.--",
        b'(' => "-.--.",
        b')' => "-.--.-",
        b'&' => ".-...",
        b':' => "---...",
        b';' => "-.-.-.",
        b'=' => "-...-",
        b'+' => ".-.-.",
        b'-' => "-....-",
        b'_' => "..--.-",
        b'"' => ".-..-.",
        b'$' => "...-..-",
        b'@' => ".--.-.",
        _ => return None,
    })
}

/// Converts plain text to the `.`/`-` code accepted by `keyer_lib::player::Player`.
/// Letters are separated by `' '` (3 units) and words by `'/'` (7 units).
/// Characters without a Morse representation are ignored.
fn text_to_morse(text: &str) -> Option<String<MORSE_CODE_CAP>> {
    let mut code = String::<MORSE_CODE_CAP>::new();
    let mut pending_gap: Option<char> = None;
    for byte in text.bytes() {
        if byte == b' ' || byte == b'\t' || byte == b'/' {
            pending_gap = Some('/');
            continue;
        }
        let Some(tokens) = morse_for_ascii(byte) else {
            continue;
        };
        if !code.is_empty() {
            code.push(pending_gap.take().unwrap_or(' ')).ok()?;
        }
        code.push_str(tokens).ok()?;
        pending_gap = Some(' ');
    }
    if code.is_empty() { None } else { Some(code) }
}

/// Chooses the end of the next player chunk. A chunk must never end with a
/// separator (the player would stall in a spacing state), so the cut is always
/// placed right after a letter's last `.`/`-`.
fn next_morse_chunk_end(code: &[u8], start: usize) -> usize {
    let mut count = 0usize;
    let mut i = start;
    let mut last_letter_end = start;
    while i < code.len() && count < MORSE_MAX_CHUNK_ELEMS {
        let byte = code[i];
        count += 1;
        i += 1;
        if (byte == b'.' || byte == b'-')
            && (i == code.len() || code[i] == b' ' || code[i] == b'/')
        {
            last_letter_end = i;
        }
    }
    if last_letter_end > start { last_letter_end } else { i }
}

fn strength_to_pulse_us(eff_pct: f32, max_pulse_us: u16, energy_linear: bool) -> u32 {
    if eff_pct <= 0.0 || max_pulse_us == 0 {
        return 0;
    }
    let norm = (eff_pct / 100.0).clamp(0.0, 1.0);
    let mapped = if energy_linear { sqrt_f32(norm) } else { norm };
    let cap = max_pulse_us.clamp(MIN_MAX_PULSE_US, HARD_MAX_PULSE_US) as f32;
    (mapped * cap + 0.5) as u32
}

/// Returns (pcr_div, period_reg, high_ticks, actual_pulse_us)
fn calc_pwm_params(
    freq_mhz: u32,
    amp_pct: u8,
    master_pct: u8,
    max_pulse_us: u16,
    energy_linear: bool,
) -> (u8, u16, u16, u16) {
    let eff_pct = (amp_pct as f32) * (master_pct as f32) / 100.0;
    if freq_mhz == 0 || eff_pct <= 0.0 {
        return (PCR_DIV_HIRES, 499, 0, 0);
    }

    let freq = (freq_mhz as f32 / 1000.0).clamp(1.0, MAX_FREQ_HZ as f32);
    let (pcr_div, tick_hz, tick_us) = if freq >= 8.0 {
        (PCR_DIV_HIRES, 500_000.0_f32, 2u32)
    } else {
        (PCR_DIV_LOWFREQ, 62_500.0_f32, 16u32)
    };

    let period_ticks = ((tick_hz / freq + 0.5) as u32).clamp(10, u16::MAX as u32 + 1);
    let period = (period_ticks - 1) as u16;

    let target_us = strength_to_pulse_us(eff_pct, max_pulse_us, energy_linear);
    let mut raw_ticks = (target_us + tick_us / 2) / tick_us;
    if target_us > 0 && raw_ticks == 0 {
        raw_ticks = 1;
    }

    // Hard safety limits: <= 2000 us AND <= 80% duty cycle
    let max_safe_ticks = ((period_ticks * 8) / 10).min((HARD_MAX_PULSE_US as u32) / tick_us);
    let high_ticks = raw_ticks.min(max_safe_ticks) as u16;
    let actual_us = (high_ticks as u32 * tick_us) as u16;
    (pcr_div, period, high_ticks, actual_us)
}

async fn stop_pwm_safely(
    timer0: &mut esp_hal::mcpwm::timer::Timer<0, MCPWM0<'static>>,
    pwm_pin: &mut esp_hal::mcpwm::operator::PwmPin<'static, MCPWM0<'static>, 0, true>,
    timer_running: &mut bool,
) {
    if *timer_running {
        // Keep UTEA=SetLow active so any in-progress <=2ms pulse finishes cleanly,
        // while UTEZ=SetLow prevents any new pulse from starting.
        pwm_pin.set_actions(SILENT_ACTIONS);
        pwm_pin.set_timestamp(0);
        Timer::after_millis(3).await;
        timer0.stop();
        *timer_running = false;
    } else {
        pwm_pin.set_actions(SILENT_ACTIONS);
        pwm_pin.set_timestamp(0);
    }
}

/// Hardware MCPWM engine: drives GPIO14 with exact hardware pulse widths (0..=MAX_PULSE_US)
/// and runs programmable multi-segment Coyote-style waveforms with zero Wi-Fi jitter.
#[embassy_executor::task]
async fn pwm_task(mcpwm_periph: MCPWM0<'static>, gp14: GPIO14<'static>) {
    let clock_cfg = PeripheralClockConfig::with_prescaler(0);
    let mut mcpwm = McPwm::new(mcpwm_periph, clock_cfg);
    unsafe {
        PCR::regs()
            .pwm_clk_conf()
            .modify(|_, w| w.pwm_div_num().bits(PCR_DIV_HIRES));
        MCPWM0::regs()
            .clk_cfg()
            .write(|w| w.clk_prescale().bits(0));
    }
    mcpwm.operator0.set_timer(&mcpwm.timer0);
    let mut pwm_pin = mcpwm
        .operator0
        .with_pin_a(gp14, PwmPinConfig::UP_ACTIVE_HIGH);
    pwm_pin.set_actions(SILENT_ACTIONS);
    pwm_pin.set_timestamp(0);

    let mut timer_running = false;
    let mut cur_pcr_div = PCR_DIV_HIRES;

    loop {
        let my_gen = WAVE_GEN.load(Ordering::Acquire);
        let mode = {
            let st = STATE.lock().await;
            st.mode.clone()
        };

        match mode {
            OutputMode::Off => {
                WAVE_POS_MS.store(0, Ordering::Relaxed);
                WAVE_TOTAL_MS.store(0, Ordering::Relaxed);
                stop_pwm_safely(&mut mcpwm.timer0, &mut pwm_pin, &mut timer_running).await;
                {
                    let mut st = STATE.lock().await;
                    st.cur_freq_mhz = 0;
                    st.cur_pulse_us = 0;
                    st.cur_step = 0;
                    st.total_steps = 0;
                }
                if WAVE_GEN.load(Ordering::Acquire) == my_gen {
                    CONFIG_CHANGED.wait().await;
                }
            }
            OutputMode::Constant => {
                WAVE_POS_MS.store(0, Ordering::Relaxed);
                WAVE_TOTAL_MS.store(0, Ordering::Relaxed);
                stop_pwm_safely(&mut mcpwm.timer0, &mut pwm_pin, &mut timer_running).await;

                loop {
                    if WAVE_GEN.load(Ordering::Acquire) != my_gen {
                        break;
                    }
                    let freq_mhz = CONST_FREQ_MHZ.load(Ordering::Relaxed);
                    let master = MASTER_POWER.load(Ordering::Relaxed);
                    let max_us = MAX_PULSE_US.load(Ordering::Relaxed);
                    let energy_linear = ENERGY_LINEAR.load(Ordering::Relaxed);
                    let (pcr_div, period, high_ticks, actual_us) =
                        calc_pwm_params(freq_mhz, 100, master, max_us, energy_linear);
                    apply_pwm(
                        &mut mcpwm.timer0,
                        &mut pwm_pin,
                        &clock_cfg,
                        pcr_div,
                        period,
                        high_ticks,
                        &mut timer_running,
                        &mut cur_pcr_div,
                    )
                    .await;
                    {
                        let mut st = STATE.lock().await;
                        st.cur_freq_mhz = if high_ticks > 0 { freq_mhz } else { 0 };
                        st.cur_pulse_us = actual_us;
                        st.cur_step = 0;
                        st.total_steps = 0;
                    }
                    if WAVE_GEN.load(Ordering::Acquire) != my_gen {
                        break;
                    }
                    CONFIG_CHANGED.wait().await;
                }
            }
            OutputMode::Waveform { steps, looping } => {
                stop_pwm_safely(&mut mcpwm.timer0, &mut pwm_pin, &mut timer_running).await;

                let total_steps = steps.len() as u8;
                let total_dur_ms: u32 = steps
                    .iter()
                    .map(|s| s.duration_ms as u32)
                    .sum::<u32>()
                    .max(1);
                let wave_origin = Instant::now();
                WAVE_TOTAL_MS.store(total_dur_ms, Ordering::Relaxed);
                WAVE_POS_MS.store(0, Ordering::Relaxed);

                'wave: loop {
                    if WAVE_GEN.load(Ordering::Acquire) != my_gen {
                        break 'wave;
                    }

                    // Anchor to absolute wave_origin so stop_pwm_safely (3ms) and Wi-Fi
                    // IRQ wakeups NEVER accumulate phase drift across segments or cycles.
                    let total_elapsed = wave_origin.elapsed().as_millis();
                    if !looping && total_elapsed >= total_dur_ms as u64 {
                        {
                            let mut st = STATE.lock().await;
                            if WAVE_GEN.load(Ordering::Acquire) == my_gen {
                                st.mode = OutputMode::Off;
                            }
                        }
                        break 'wave;
                    }

                    let pos_ms = if looping {
                        (total_elapsed % (total_dur_ms as u64)) as u32
                    } else {
                        total_elapsed as u32
                    };
                    WAVE_POS_MS.store(pos_ms, Ordering::Relaxed);

                    let mut step_idx: usize = 0;
                    let mut in_step_ms: u32 = pos_ms;
                    for (idx, s) in steps.iter().enumerate() {
                        let d = s.duration_ms as u32;
                        if in_step_ms < d || idx + 1 == steps.len() {
                            step_idx = idx;
                            break;
                        }
                        in_step_ms -= d;
                    }

                    let step = steps[step_idx];
                    let dur_ms = (step.duration_ms as u32).max(1);
                    let elapsed_ms = in_step_ms.min(dur_ms);

                    let frac = (elapsed_ms as f32) / (dur_ms as f32);
                    let f0 = step.freq_start_hz as f32;
                    let f1 = step.freq_end_hz as f32;
                    let freq = interp_freq_log(f0, f1, frac);
                    let freq_mhz = (freq * 1000.0 + 0.5) as u32;

                    let a0 = step.amp_start as f32;
                    let a1 = step.amp_end as f32;
                    let amp = (a0 + (a1 - a0) * frac + 0.5) as u8;

                    let master = MASTER_POWER.load(Ordering::Relaxed);
                    let max_us = MAX_PULSE_US.load(Ordering::Relaxed);
                    let energy_linear = ENERGY_LINEAR.load(Ordering::Relaxed);
                    let (pcr_div, period, high_ticks, actual_us) =
                        calc_pwm_params(freq_mhz, amp, master, max_us, energy_linear);

                    apply_pwm(
                        &mut mcpwm.timer0,
                        &mut pwm_pin,
                        &clock_cfg,
                        pcr_div,
                        period,
                        high_ticks,
                        &mut timer_running,
                        &mut cur_pcr_div,
                    )
                    .await;

                    {
                        let mut st = STATE.lock().await;
                        st.cur_freq_mhz = if high_ticks > 0 { freq_mhz } else { 0 };
                        st.cur_pulse_us = actual_us;
                        st.cur_step = (step_idx + 1) as u8;
                        st.total_steps = total_steps;
                    }

                    if WAVE_GEN.load(Ordering::Acquire) != my_gen {
                        break 'wave;
                    }

                    let remain_ms = (dur_ms - elapsed_ms).max(1) as u64;
                    let wait_ms = remain_ms.min(WAVE_UPDATE_MS);
                    if let Either::Second(_) =
                        select(Timer::after_millis(wait_ms), CONFIG_CHANGED.wait()).await
                    {
                        if WAVE_GEN.load(Ordering::Acquire) != my_gen {
                            break 'wave;
                        }
                    }
                }
                WAVE_POS_MS.store(0, Ordering::Relaxed);
                WAVE_TOTAL_MS.store(0, Ordering::Relaxed);
            }
            OutputMode::Morse { code } => {
                WAVE_POS_MS.store(0, Ordering::Relaxed);
                WAVE_TOTAL_MS.store(0, Ordering::Relaxed);
                stop_pwm_safely(&mut mcpwm.timer0, &mut pwm_pin, &mut timer_running).await;

                let mut player = Player::new(MORSE_WPM.load(Ordering::Relaxed) as f64);
                let mut pos: usize = 0;
                let mut chunk_active = false;
                let mut finished = false;

                {
                    let mut st = STATE.lock().await;
                    st.cur_freq_mhz = MORSE_FREQ_MHZ;
                    st.cur_pulse_us = strength_to_pulse_us(
                        MASTER_POWER.load(Ordering::Relaxed) as f32,
                        MAX_PULSE_US.load(Ordering::Relaxed),
                        ENERGY_LINEAR.load(Ordering::Relaxed),
                    ) as u16;
                    st.cur_step = 0;
                    st.total_steps = 0;
                }

                'morse: loop {
                    if WAVE_GEN.load(Ordering::Acquire) != my_gen {
                        break 'morse;
                    }

                    // The player's queue is fixed-size and drained as it plays, so feed
                    // the message in letter-aligned chunks whenever it goes idle.
                    if !chunk_active {
                        if pos >= code.len() {
                            finished = true;
                            break 'morse;
                        }
                        let end = next_morse_chunk_end(code.as_bytes(), pos);
                        if end <= pos {
                            finished = true;
                            break 'morse;
                        }
                        player.set_code(&code[pos..end]);
                        pos = end;
                        chunk_active = true;
                    }

                    let now = Instant::now().as_micros();
                    if let Some(event) = player.tick(now) {
                        match event {
                            KeyEvent::On => {
                                let master = MASTER_POWER.load(Ordering::Relaxed);
                                let max_us = MAX_PULSE_US.load(Ordering::Relaxed);
                                let energy_linear = ENERGY_LINEAR.load(Ordering::Relaxed);
                                let (pcr_div, period, high_ticks, actual_us) = calc_pwm_params(
                                    MORSE_FREQ_MHZ,
                                    100,
                                    master,
                                    max_us,
                                    energy_linear,
                                );
                                apply_pwm(
                                    &mut mcpwm.timer0,
                                    &mut pwm_pin,
                                    &clock_cfg,
                                    pcr_div,
                                    period,
                                    high_ticks,
                                    &mut timer_running,
                                    &mut cur_pcr_div,
                                )
                                .await;
                                {
                                    let mut st = STATE.lock().await;
                                    st.cur_freq_mhz = MORSE_FREQ_MHZ;
                                    st.cur_pulse_us = actual_us;
                                }
                            }
                            KeyEvent::Off => {
                                stop_pwm_safely(
                                    &mut mcpwm.timer0,
                                    &mut pwm_pin,
                                    &mut timer_running,
                                )
                                .await;
                            }
                        }
                    }

                    if matches!(player.state(), PlayerState::Idle) {
                        chunk_active = false;
                    }

                    // 1 ms polling keeps 60 WPM (20 ms unit) timing tight.
                    Timer::after_millis(1).await;
                }

                stop_pwm_safely(&mut mcpwm.timer0, &mut pwm_pin, &mut timer_running).await;
                if finished {
                    let mut st = STATE.lock().await;
                    if WAVE_GEN.load(Ordering::Acquire) == my_gen {
                        st.mode = OutputMode::Off;
                        st.cur_freq_mhz = 0;
                        st.cur_pulse_us = 0;
                        st.cur_step = 0;
                        st.total_steps = 0;
                    }
                }
            }
        }
    }
}

async fn apply_pwm(
    timer0: &mut esp_hal::mcpwm::timer::Timer<0, MCPWM0<'static>>,
    pwm_pin: &mut esp_hal::mcpwm::operator::PwmPin<'static, MCPWM0<'static>, 0, true>,
    clock_cfg: &PeripheralClockConfig,
    pcr_div: u8,
    period: u16,
    high_ticks: u16,
    timer_running: &mut bool,
    cur_pcr_div: &mut u8,
) {
    if high_ticks == 0 {
        stop_pwm_safely(timer0, pwm_pin, timer_running).await;
        return;
    }

    // If switching between high-res (2us) and low-freq (16us) clock bands, stop cleanly first
    // so PCR clock divider is never modified mid-pulse.
    if *timer_running && *cur_pcr_div != pcr_div {
        stop_pwm_safely(timer0, pwm_pin, timer_running).await;
    }

    if !*timer_running {
        if *cur_pcr_div != pcr_div {
            unsafe {
                PCR::regs()
                    .pwm_clk_conf()
                    .modify(|_, w| w.pwm_div_num().bits(pcr_div));
            }
            *cur_pcr_div = pcr_div;
        }
        pwm_pin.set_actions(ACTIVE_ACTIONS);
        pwm_pin.set_timestamp(high_ticks);
        let timer_cfg = clock_cfg
            .timer_clock_with_prescaler(period, PwmWorkingMode::Increase, TIMER_PRESCALER)
            .with_period_updating_method(PeriodUpdatingMethod::Immediately);
        timer0.set_counter(0, CounterDirection::Increasing);
        timer0.start(timer_cfg);
        *timer_running = true;
        return;
    }

    // Already running in same clock band: seamless shadow update on TEZ
    pwm_pin.set_timestamp(high_ticks);
    unsafe {
        MCPWM0::regs().timer(0).cfg0().write(|w| {
            w.prescale().bits(TIMER_PRESCALER);
            w.period().bits(period);
            w.period_upmethod().bits(1) // TimerEqualsZero
        });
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
    let mut rx_buf = [0u8; 128];
    let mut line_buf = [0u8; 1024];
    let mut line_len = 0usize;
    let mut resp = String::<160>::new();

    loop {
        match usb_serial.read(&mut rx_buf).await {
            Ok(n) => {
                for &b in &rx_buf[..n] {
                    if b == b'\r' || b == b'\n' {
                        if line_len > 0 {
                            if let Ok(line) = core::str::from_utf8(&line_buf[..line_len]) {
                                handle_command(line, true, &mut resp).await;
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

async fn handle_command(line: &str, allow_dbg: bool, out: &mut String<160>) {
    out.clear();
    let cmd = line.trim();
    if cmd.is_empty() {
        return;
    }

    if cmd.eq_ignore_ascii_case("OFF") || cmd.eq_ignore_ascii_case("STOP") {
        {
            let mut st = STATE.lock().await;
            st.mode = OutputMode::Off;
            st.cur_step = 0;
        }
        WAVE_GEN.fetch_add(1, Ordering::AcqRel);
        CONFIG_CHANGED.signal(());
        let _ = out.push_str("OK OFF\r\n");
        return;
    }

    if cmd.eq_ignore_ascii_case("PING") {
        let _ = out.push_str("PONG\r\n");
        return;
    }

    if cmd.eq_ignore_ascii_case("WIFI") {
        let st = WIFI_STATUS.lock().await;
        let ip = IP_PACKED.load(Ordering::Relaxed);
        if ip == 0 {
            let _ = core::write!(out, "WIFI {} (no IP)\r\n", st.as_str());
        } else {
            let oct = ip.to_be_bytes();
            let _ = core::write!(
                out,
                "WIFI {} IP={}.{}.{}.{}\r\n",
                st.as_str(),
                oct[0],
                oct[1],
                oct[2],
                oct[3]
            );
        }
        return;
    }

    if allow_dbg && cmd.eq_ignore_ascii_case("DBG") {
        let pcr = PCR::regs().pwm_clk_conf().read();
        let clk = MCPWM0::regs().clk_cfg().read().clk_prescale().bits();
        let cfg0 = MCPWM0::regs().timer(0).cfg0().read();
        let t0 = MCPWM0::regs().timer(0).status().read().value().bits();
        Timer::after_millis(100).await;
        let t1 = MCPWM0::regs().timer(0).status().read().value().bits();
        let _ = core::write!(
            out,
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
        return;
    }

    if cmd.eq_ignore_ascii_case("STATUS") {
        let master = MASTER_POWER.load(Ordering::Relaxed);
        let max_us = MAX_PULSE_US.load(Ordering::Relaxed);
        let curve = if ENERGY_LINEAR.load(Ordering::Relaxed) {
            "ENERGY"
        } else {
            "LINEAR"
        };
        let st = STATE.lock().await;
        let mode_str = match st.mode {
            OutputMode::Off => "OFF",
            OutputMode::Constant => "CONST",
            OutputMode::Waveform { .. } => "WAVE",
            OutputMode::Morse { .. } => "MORSE",
        };
        let wave_total = WAVE_TOTAL_MS.load(Ordering::Relaxed);
        let wave_pos = WAVE_POS_MS.load(Ordering::Relaxed);
        if wave_total > 0 {
            let _ = core::write!(
                out,
                "STATUS mode={} wpm={} power={}% max={}us curve={} freq={}.{:01}Hz pulse={}us step={}/{} pos={}/{}ms\r\n",
                mode_str,
                MORSE_WPM.load(Ordering::Relaxed),
                master,
                max_us,
                curve,
                st.cur_freq_mhz / 1000,
                (st.cur_freq_mhz % 1000) / 100,
                st.cur_pulse_us,
                st.cur_step,
                st.total_steps,
                wave_pos,
                wave_total
            );
        } else {
            let _ = core::write!(
                out,
                "STATUS mode={} wpm={} power={}% max={}us curve={} freq={}.{:01}Hz pulse={}us step={}/{}\r\n",
                mode_str,
                MORSE_WPM.load(Ordering::Relaxed),
                master,
                max_us,
                curve,
                st.cur_freq_mhz / 1000,
                (st.cur_freq_mhz % 1000) / 100,
                st.cur_pulse_us,
                st.cur_step,
                st.total_steps
            );
        }
        return;
    }

    // WPM <5..60> — set Morse keying speed (applies to the next MORSE message)
    if let Some(rest) = strip_prefix_ci(cmd, "WPM ") {
        match rest.trim().parse::<u8>() {
            Ok(w) if (MORSE_MIN_WPM..=MORSE_MAX_WPM).contains(&w) => {
                MORSE_WPM.store(w, Ordering::Relaxed);
                let _ = core::write!(out, "OK WPM {}\r\n", w);
            }
            _ => {
                let _ = core::write!(
                    out,
                    "ERR wpm {}..{}\r\n",
                    MORSE_MIN_WPM,
                    MORSE_MAX_WPM
                );
            }
        }
        return;
    }

    // MORSE <text> — key arbitrary ASCII text as International Morse Code (60 Hz carrier)
    if let Some(rest) = strip_prefix_ci(cmd, "MORSE ") {
        let text = rest.trim();
        if text.is_empty() || text.len() > MORSE_MAX_TEXT {
            let _ = core::write!(out, "ERR morse text 1..={} chars\r\n", MORSE_MAX_TEXT);
            return;
        }
        match text_to_morse(text) {
            Some(code) => {
                let letters = text
                    .bytes()
                    .filter(|b| !b.is_ascii_whitespace() && *b != b'/')
                    .count();
                {
                    let mut st = STATE.lock().await;
                    st.mode = OutputMode::Morse { code };
                    st.cur_step = 0;
                }
                WAVE_GEN.fetch_add(1, Ordering::AcqRel);
                CONFIG_CHANGED.signal(());
                let _ = core::write!(out, "OK MORSE {} chars\r\n", letters);
            }
            None => {
                let _ = out.push_str("ERR morse no encodable text\r\n");
            }
        }
        return;
    }

    // MAXPULSE <20..2000> or MAX <20..2000>
    if let Some(rest) = strip_prefix_ci(cmd, "MAXPULSE ").or_else(|| strip_prefix_ci(cmd, "MAX ")) {
        match rest.trim().parse::<u16>() {
            Ok(us) if (MIN_MAX_PULSE_US..=HARD_MAX_PULSE_US).contains(&us) => {
                MAX_PULSE_US.store(us, Ordering::Relaxed);
                CONFIG_CHANGED.signal(());
                let _ = core::write!(out, "OK MAXPULSE {}us\r\n", us);
            }
            _ => {
                let _ = core::write!(
                    out,
                    "ERR maxpulse {}..{}us\r\n",
                    MIN_MAX_PULSE_US,
                    HARD_MAX_PULSE_US
                );
            }
        }
        return;
    }

    // CURVE ENERGY | LINEAR
    if let Some(rest) = strip_prefix_ci(cmd, "CURVE ") {
        let mode = rest.trim();
        if mode.eq_ignore_ascii_case("ENERGY") || mode.eq_ignore_ascii_case("SQRT") {
            ENERGY_LINEAR.store(true, Ordering::Relaxed);
            CONFIG_CHANGED.signal(());
            let _ = out.push_str("OK CURVE ENERGY\r\n");
        } else if mode.eq_ignore_ascii_case("LINEAR") || mode.eq_ignore_ascii_case("PULSE") {
            ENERGY_LINEAR.store(false, Ordering::Relaxed);
            CONFIG_CHANGED.signal(());
            let _ = out.push_str("OK CURVE LINEAR\r\n");
        } else {
            let _ = out.push_str("ERR curve ENERGY|LINEAR\r\n");
        }
        return;
    }

    // POWER <0..100> or P <0..100>
    if let Some(rest) = strip_prefix_ci(cmd, "POWER ").or_else(|| strip_prefix_ci(cmd, "P ")) {
        match rest.trim().parse::<u8>() {
            Ok(p) if p <= 100 => {
                MASTER_POWER.store(p, Ordering::Relaxed);
                CONFIG_CHANGED.signal(());
                let max_us = MAX_PULSE_US.load(Ordering::Relaxed);
                let energy_linear = ENERGY_LINEAR.load(Ordering::Relaxed);
                let eff_us = strength_to_pulse_us(p as f32, max_us, energy_linear);
                let _ = core::write!(out, "OK POWER {}% ({}us / max {}us)\r\n", p, eff_us, max_us);
            }
            _ => {
                let _ = out.push_str("ERR power 0..100\r\n");
            }
        }
        return;
    }

    // PRESET <1..8>
    if let Some(rest) = strip_prefix_ci(cmd, "PRESET ") {
        match rest.trim().parse::<u8>().ok().and_then(build_preset) {
            Some(steps) => {
                let n = steps.len();
                {
                    let mut st = STATE.lock().await;
                    st.mode = OutputMode::Waveform {
                        steps,
                        looping: true,
                    };
                    st.cur_step = 0;
                }
                WAVE_GEN.fetch_add(1, Ordering::AcqRel);
                CONFIG_CHANGED.signal(());
                let _ = core::write!(out, "OK PRESET {} steps\r\n", n);
            }
            None => {
                let _ = out.push_str("ERR preset 1..8\r\n");
            }
        }
        return;
    }

    // WAVE <dur,f0,f1,a0,a1;...> or WAVE_ONCE <...>
    if let Some((spec, looping)) = strip_prefix_ci(cmd, "WAVE_ONCE ")
        .map(|s| (s, false))
        .or_else(|| strip_prefix_ci(cmd, "WAVE ").map(|s| (s, true)))
    {
        match parse_wave_steps(spec) {
            Ok(steps) => {
                let n = steps.len();
                {
                    let mut st = STATE.lock().await;
                    st.mode = OutputMode::Waveform { steps, looping };
                    st.cur_step = 0;
                }
                WAVE_GEN.fetch_add(1, Ordering::AcqRel);
                CONFIG_CHANGED.signal(());
                let _ = core::write!(
                    out,
                    "OK {} {} steps\r\n",
                    if looping { "WAVE" } else { "WAVE_ONCE" },
                    n
                );
            }
            Err(_) => {
                let _ = out.push_str("ERR wave format\r\n");
            }
        }
        return;
    }

    // Constant frequency: FREQ <hz>, F <hz>, or raw <hz>
    let freq_str = strip_prefix_ci(cmd, "FREQ ")
        .or_else(|| strip_prefix_ci(cmd, "F "))
        .unwrap_or(cmd)
        .trim();

    match freq_str.parse::<f32>() {
        Ok(freq) if freq.is_finite() && freq >= 0.0 => {
            if freq == 0.0 {
                {
                    let mut st = STATE.lock().await;
                    st.mode = OutputMode::Off;
                    st.cur_step = 0;
                }
                WAVE_GEN.fetch_add(1, Ordering::AcqRel);
                CONFIG_CHANGED.signal(());
                let _ = out.push_str("OK OFF\r\n");
            } else if freq > MAX_FREQ_HZ as f32 {
                let _ = out.push_str("ERR max 400Hz\r\n");
            } else {
                let freq_mhz = ((freq * 1000.0) + 0.5) as u32;
                let freq_mhz = freq_mhz.clamp(800, (MAX_FREQ_HZ as u32) * 1000);
                CONST_FREQ_MHZ.store(freq_mhz, Ordering::Relaxed);
                let already_const = {
                    let mut st = STATE.lock().await;
                    let was_const = matches!(st.mode, OutputMode::Constant);
                    st.mode = OutputMode::Constant;
                    st.cur_step = 0;
                    was_const
                };
                if !already_const {
                    WAVE_GEN.fetch_add(1, Ordering::AcqRel);
                }
                CONFIG_CHANGED.signal(());
                let master = MASTER_POWER.load(Ordering::Relaxed);
                let max_us = MAX_PULSE_US.load(Ordering::Relaxed);
                let energy_linear = ENERGY_LINEAR.load(Ordering::Relaxed);
                let (_, _, _, actual_us) =
                    calc_pwm_params(freq_mhz, 100, master, max_us, energy_linear);
                let _ = core::write!(
                    out,
                    "OK {}.{:01}Hz (power={}% pulse={}us)\r\n",
                    freq_mhz / 1000,
                    (freq_mhz % 1000) / 100,
                    master,
                    actual_us
                );
            }
        }
        _ => {
            let _ = out.push_str("ERR\r\n");
        }
    }
}

fn strip_prefix_ci<'a>(s: &'a str, prefix: &str) -> Option<&'a str> {
    if s.len() >= prefix.len() && s[..prefix.len()].eq_ignore_ascii_case(prefix) {
        Some(&s[prefix.len()..])
    } else {
        None
    }
}

#[esp_rtos::main]
async fn main(spawner: Spawner) {
    let config = esp_hal::Config::default().with_cpu_clock(CpuClock::max());
    let peripherals = esp_hal::init(config);

    esp_alloc::heap_allocator!(size: 72 * 1024);

    let timg0 = TimerGroup::new(peripherals.TIMG0);
    esp_rtos::start(timg0.timer0, peripherals.FROM_CPU_INTR0);

    spawner.spawn(pwm_task(peripherals.MCPWM0, peripherals.GPIO14).unwrap());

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
    let mut rx_buf = [0u8; 1024];
    let mut tx_meta = [PacketMetadata::EMPTY; 4];
    let mut tx_buf = [0u8; 512];
    let mut socket = UdpSocket::new(stack, &mut rx_meta, &mut rx_buf, &mut tx_meta, &mut tx_buf);
    socket.bind(UDP_PORT).unwrap();

    let mut pkt_buf = [0u8; 1024];
    let mut resp = String::<160>::new();
    let mut beacon = String::<96>::new();
    let beacon_ep = IpEndpoint::new(Ipv4Addr::BROADCAST.into(), BEACON_PORT);

    loop {
        if let Some(cfg) = stack.config_v4() {
            let ip_u32 = u32::from_be_bytes(cfg.address.address().octets());
            IP_PACKED.store(ip_u32, Ordering::Relaxed);
        }
        let beacon_interval = if WAVE_TOTAL_MS.load(Ordering::Relaxed) > 0 {
            Duration::from_millis(500)
        } else {
            Duration::from_secs(2)
        };
        match select(
            socket.recv_from(&mut pkt_buf),
            Timer::after(beacon_interval),
        )
        .await
        {
            Either::First(Ok((n, meta))) => {
                if let Ok(text) = core::str::from_utf8(&pkt_buf[..n]) {
                    for line in text.lines() {
                        handle_command(line, false, &mut resp).await;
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
                    let master = MASTER_POWER.load(Ordering::Relaxed);
                    let wave_total = WAVE_TOTAL_MS.load(Ordering::Relaxed);
                    let wave_pos = WAVE_POS_MS.load(Ordering::Relaxed);
                    let st = STATE.lock().await;
                    let mode_str = match st.mode {
                        OutputMode::Off => "OFF",
                        OutputMode::Constant => "CONST",
                        OutputMode::Waveform { .. } => "WAVE",
                        OutputMode::Morse { .. } => "MORSE",
                    };
                    if wave_total > 0 {
                        let _ = core::write!(
                            beacon,
                            "BOOSTZAP {} P={} F={}.{:01}Hz {}us W={} POS={}/{}\n",
                            mode_str,
                            master,
                            st.cur_freq_mhz / 1000,
                            (st.cur_freq_mhz % 1000) / 100,
                            st.cur_pulse_us,
                            MORSE_WPM.load(Ordering::Relaxed),
                            wave_pos,
                            wave_total
                        );
                    } else {
                        let _ = core::write!(
                            beacon,
                            "BOOSTZAP {} P={} F={}.{:01}Hz {}us W={}\n",
                            mode_str,
                            master,
                            st.cur_freq_mhz / 1000,
                            (st.cur_freq_mhz % 1000) / 100,
                            st.cur_pulse_us,
                            MORSE_WPM.load(Ordering::Relaxed)
                        );
                    }
                    let _ = socket.send_to(beacon.as_bytes(), beacon_ep).await;
                }
            }
        }
    }
}
