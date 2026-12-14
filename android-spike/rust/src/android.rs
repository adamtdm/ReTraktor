use std::cell::RefCell;
use std::collections::{BTreeMap, BTreeSet};
use std::fmt::Write;
use std::ptr;
use std::sync::{Arc, Mutex};
use std::sync::atomic::{
    AtomicBool, AtomicPtr, AtomicU64,
    Ordering::{AcqRel, Acquire, Relaxed, Release},
};
use std::time::{Duration, Instant};

use cpal::traits::{DeviceTrait, HostTrait, StreamTrait};
use cpal::{BufferSize, Device, ErrorKind, InterfaceType, Stream, StreamConfig};
use jni::EnvUnowned;
use jni::errors::ThrowRuntimeExAndDefault;
use jni::objects::{JObject, JString};
use jni::sys::{jint, jlong};

use crate::measure::{CLICK_FRAMES, RATE, Stats, TONE_FRAMES, Tones, ms};

const CLICK_SLOTS: usize = 128;
static TRIGGER: AtomicU64 = AtomicU64::new(0);

thread_local! {
    // Start, poll and stop run on the same Kotlin audio worker.
    static ACTIVE: RefCell<Option<Active>> = const { RefCell::new(None) };
}

#[derive(Clone, Copy, PartialEq)]
enum Mode {
    Mx2,
    Speaker,
    Click,
}

impl Mode {
    fn label(self) -> &'static str {
        match self {
            Self::Mx2 => "Rust latency MX2",
            Self::Speaker => "Rust latency speaker",
            Self::Click => "Press-to-click",
        }
    }
}

struct Reports {
    summary: AtomicPtr<Stats>,
    clicks: [AtomicU64; CLICK_SLOTS],
    missed_click_reports: AtomicU64,
    xruns: AtomicU64,
    disconnected: AtomicBool,
    rt_denied: AtomicBool,
    failed: Mutex<Option<String>>,
}

impl Reports {
    fn new() -> Self {
        Self {
            summary: AtomicPtr::new(ptr::null_mut()),
            clicks: [const { AtomicU64::new(0) }; CLICK_SLOTS],
            missed_click_reports: AtomicU64::new(0),
            xruns: AtomicU64::new(0),
            disconnected: AtomicBool::new(false),
            rt_denied: AtomicBool::new(false),
            failed: Mutex::new(None),
        }
    }

    fn take_summary(&self) -> Option<Box<Stats>> {
        let raw = self.summary.swap(ptr::null_mut(), AcqRel);
        if raw.is_null() {
            return None;
        }
        // Only the callback publishes a Box and swap transfers ownership exactly once.
        Some(unsafe { Box::from_raw(raw) })
    }
}

impl Drop for Reports {
    fn drop(&mut self) {
        self.take_summary();
    }
}

struct Active {
    stream: Stream,
    reports: Arc<Reports>,
    mode: Mode,
    started: Instant,
    next_click: usize,
}

impl Active {
    fn collect_clicks(&mut self, log: &mut String) {
        loop {
            let value = self.reports.clicks[self.next_click].swap(0, AcqRel);
            if value == 0 {
                break;
            }
            let _ = writeln!(
                log,
                "Press-to-click MIDI receipt → audio callback: {:.3} ms",
                ms(value - 1)
            );
            self.next_click = (self.next_click + 1) % CLICK_SLOTS;
        }
        let missed = self.reports.missed_click_reports.swap(0, Relaxed);
        if missed > 0 {
            let _ = writeln!(log, "Press-to-click dropped {missed} timing records");
        }
    }
}

fn devices() -> Result<String, cpal::Error> {
    let host = cpal::default_host();
    let mut log = format!("=== Rust devices ({:?}) ===\n", host.id());
    let mut count = 0;
    for device in host.output_devices()? {
        count += 1;
        let description = device.description()?;
        let _ = writeln!(
            log,
            "{} ({}; {:?})",
            description.name(),
            device.id()?,
            description.interface_type()
        );
        let mut groups = BTreeMap::<_, BTreeSet<_>>::new();
        match device.supported_output_configs() {
            Ok(configs) => {
                for config in configs {
                    groups
                        .entry((
                            config.channels(),
                            config.sample_format().to_string(),
                            format!("{:?}", config.buffer_size()),
                        ))
                        .or_default()
                        .insert((config.min_sample_rate(), config.max_sample_rate()));
                }
            }
            Err(error) => {
                let _ = writeln!(log, "  Config query failed: {error}");
            }
        }
        for ((channels, format, buffer), rates) in groups {
            let rates = rates
                .into_iter()
                .map(|(min, max)| {
                    if min == max {
                        min.to_string()
                    } else {
                        format!("{min}–{max}")
                    }
                })
                .collect::<Vec<_>>()
                .join(", ");
            let _ = writeln!(
                log,
                "  {channels}ch {format}, {rates} Hz, callback buffer {buffer}"
            );
        }
    }
    if count == 0 {
        log.push_str("CPAL reported no output devices");
    }
    Ok(log)
}

fn select_device(mode: Mode) -> Result<(Device, bool), String> {
    let host = cpal::default_host();
    let default = host.default_output_device();
    if mode == Mode::Speaker {
        return default
            .map(|device| (device, false))
            .ok_or("CPAL found no default output".into());
    }

    let mut fallback = None;
    let mut fallback_is_usb = false;
    for device in host.output_devices().map_err(|error| error.to_string())? {
        let Ok(description) = device.description() else {
            continue;
        };
        if description.name().to_ascii_lowercase().contains("mx2") {
            return Ok((device, false));
        }
        let interface = description.interface_type();
        let usb = interface == InterfaceType::Usb;
        // AAudio's synthetic default and built-ins can advertise fallback surround configs.
        if default.as_ref() != Some(&device)
            && interface != InterfaceType::BuiltIn
            && (fallback.is_none() || (usb && !fallback_is_usb))
            && device
                .supported_output_configs()
                .is_ok_and(|mut configs| configs.any(|c| c.channels() == 4))
        {
            fallback = Some(device);
            fallback_is_usb = usb;
        }
    }
    fallback.map(|device| (device, true))
        .ok_or_else(|| "CPAL found neither an MX2 nor a four-channel external output. Tap Rust devices for details.".into())
}

fn open_stream(device: &Device, mode: Mode, config: StreamConfig) -> Result<Active, cpal::Error> {
    let reports = Arc::new(Reports::new());
    let data_reports = Arc::clone(&reports);
    let error_reports = Arc::clone(&reports);
    let channels = usize::from(config.channels);
    let tones = Tones::new();
    let mut stats = (mode != Mode::Click).then(|| Box::new(Stats::default()));
    let mut position = 0;
    let mut drain_until = None;
    let mut click_position = CLICK_FRAMES;
    let mut click_slot = 0;

    let stream = device.build_output_stream(
        config,
        move |data: &mut [f32], info| {
            let timestamp = info.timestamp();
            let callback = timestamp.callback.as_nanos() as u64;
            if data.is_empty() {
                return;
            }

            if mode == Mode::Click {
                let received = TRIGGER.load(Acquire);
                if received != 0
                    && received <= callback
                    && TRIGGER
                        .compare_exchange(received, 0, AcqRel, Relaxed)
                        .is_ok()
                {
                    click_position = 0;
                    let slot = &data_reports.clicks[click_slot];
                    if slot.load(Acquire) == 0 {
                        slot.store(callback - received + 1, Release);
                        click_slot = (click_slot + 1) % CLICK_SLOTS;
                    } else {
                        data_reports.missed_click_reports.fetch_add(1, Relaxed);
                    }
                }

                for frame in data.chunks_exact_mut(channels) {
                    frame.fill(tones.click(click_position));
                    click_position = (click_position + 1).min(CLICK_FRAMES);
                }
                return;
            }

            if let Some(stats) = stats.as_mut().filter(|_| position < TONE_FRAMES) {
                stats.record(
                    data.len() / channels,
                    callback,
                    timestamp.playback.as_nanos() as u64,
                );
            }
            if position < TONE_FRAMES {
                for frame in data.chunks_exact_mut(channels) {
                    tones.render(frame, position);
                    position += 1;
                }
            } else {
                data.fill(0.0);
                if let Some(summary) = stats.as_ref() {
                    let end = *drain_until.get_or_insert_with(|| position + summary.drain_frames());
                    position += data.len() / channels;
                    if position >= end {
                        let completed = stats.take().expect("summary present");
                        data_reports
                            .summary
                            .store(Box::into_raw(completed), Release);
                    }
                }
            }
        },
        move |error| match error.kind() {
            ErrorKind::Xrun => {
                error_reports.xruns.fetch_add(1, Relaxed);
            }
            // LowLatency refused: AAudio still plays (as perf NONE), so note it and carry on.
            ErrorKind::RealtimeDenied => error_reports.rt_denied.store(true, Relaxed),
            ErrorKind::DeviceNotAvailable => error_reports.disconnected.store(true, Relaxed),
            _ => {
                let _ = error_reports.failed.lock().map(|mut f| *f = Some(error.to_string()));
            }
        },
        None,
    )?;
    stream.play()?;
    Ok(Active {
        stream,
        reports,
        mode,
        started: Instant::now(),
        next_click: 0,
    })
}

fn stop() -> String {
    ACTIVE.with_borrow_mut(|active| {
        let Some(mut session) = active.take() else {
            return String::new();
        };
        let mut log = String::new();
        if session.mode == Mode::Click {
            session.collect_clicks(&mut log);
            let _ = writeln!(
                log,
                "Press-to-click stopped ({} CPAL xrun notifications)",
                session.reports.xruns.load(Relaxed)
            );
        }
        log
    })
}

fn start(mode: Mode) -> String {
    let mut log = stop();
    TRIGGER.store(0, Release);
    let label = mode.label();
    let (device, fallback) = match select_device(mode) {
        Ok(device) => device,
        Err(error) => {
            let _ = writeln!(log, "{label} failed: {error}");
            return log;
        }
    };
    let _ = writeln!(
        log,
        "=== {label}: {} ({}{}) ===",
        device
            .description()
            .map_or_else(|_| "Unknown output".into(), |d| d.name().to_owned()),
        device
            .id()
            .map_or_else(|_| "unknown ID".into(), |id| id.to_string()),
        if fallback {
            ", four-channel fallback"
        } else {
            ""
        }
    );
    // MX2 at 4ch got perf NONE (~255 ms); test whether stereo gets the fast path.
    let channels = if mode == Mode::Click { 4 } else { 2 };
    for frames in [144, 288, 576] {
        let config = StreamConfig {
            channels,
            sample_rate: RATE,
            buffer_size: BufferSize::Fixed(frames),
        };
        match open_stream(&device, mode, config) {
            Ok(active) => {
                let callback_frames = active
                    .stream
                    .buffer_size()
                    .map_or_else(|e| e.to_string(), |n| format!("{n} frames"));
                let _ = writeln!(
                    log,
                    "{label} opened {channels}ch f32 at {RATE} Hz, Fixed({frames}), CPAL callback size {callback_frames}"
                );
                if mode == Mode::Click {
                    log.push_str("Tap pads. Press Press-to-click again to stop.\n");
                }
                ACTIVE.with_borrow_mut(|slot| *slot = Some(active));
                return log;
            }
            Err(error) => {
                let _ = writeln!(log, "{label} Fixed({frames}) failed: {error}");
            }
        }
    }
    log
}

fn poll() -> Option<String> {
    ACTIVE.with_borrow_mut(|active| {
        let session = active.as_mut()?;
        let mut log = String::new();
        let label = session.mode.label();

        if session.mode == Mode::Click {
            session.collect_clicks(&mut log);
        }
        if session.reports.rt_denied.swap(false, Relaxed) {
            let _ = writeln!(log, "{label}: LowLatency mode denied, running as perf NONE");
        }
        let failed = session.reports.failed.lock().ok().and_then(|f| f.clone());
        if session.reports.disconnected.load(Relaxed) || failed.is_some() {
            let reason = if session.reports.disconnected.load(Relaxed) {
                "output disconnected".to_owned()
            } else {
                format!("AAudio stream error: {}", failed.unwrap_or_default())
            };
            let _ = writeln!(log, "{label} stopped: {reason}");
        } else if let Some(summary) = session.reports.take_summary() {
            let _ = writeln!(
                log,
                "{label} results ({} CPAL xrun notifications)\n{}",
                session.reports.xruns.load(Relaxed),
                summary.report()
            );
        } else if session.mode != Mode::Click && session.started.elapsed() > Duration::from_secs(10)
        {
            let _ = writeln!(
                log,
                "{label} timed out waiting for the four-second tone to finish"
            );
        } else {
            return Some(log);
        }
        *active = None;
        Some(log)
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_retraktor_spike_RustAudio_nativeInit<'local>(
    mut env: EnvUnowned<'local>,
    _this: JObject<'local>,
    context: JObject<'local>,
) {
    env.with_env(|env| -> jni::errors::Result<()> {
        let vm = env.get_java_vm()?;
        let context = env.new_global_ref(&context)?;
        // Kotlin calls init once per process with the application context.
        unsafe {
            ndk_context::initialize_android_context(vm.get_raw().cast(), context.as_raw().cast());
        }
        // ndk-context and CPAL use the reference for the lifetime of this app process.
        std::mem::forget(context);
        Ok(())
    })
    .resolve::<ThrowRuntimeExAndDefault>();
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_retraktor_spike_RustAudio_nativeDevices<'local>(
    mut env: EnvUnowned<'local>,
    _this: JObject<'local>,
) -> JString<'local> {
    env.with_env(|env| {
        JString::from_str(
            env,
            devices().unwrap_or_else(|e| format!("Rust devices failed: {e}")),
        )
    })
    .resolve::<ThrowRuntimeExAndDefault>()
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_retraktor_spike_RustAudio_nativeStart<'local>(
    mut env: EnvUnowned<'local>,
    _this: JObject<'local>,
    mode: jint,
) -> JString<'local> {
    env.with_env(|env| {
        let log = match mode {
            0 => start(Mode::Mx2),
            1 => start(Mode::Speaker),
            2 => {
                let clicking = ACTIVE
                    .with_borrow(|active| active.as_ref().is_some_and(|s| s.mode == Mode::Click));
                if clicking { stop() } else { start(Mode::Click) }
            }
            _ => "Unknown Rust audio test".into(),
        };
        JString::from_str(env, log)
    })
    .resolve::<ThrowRuntimeExAndDefault>()
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_retraktor_spike_RustAudio_nativePoll<'local>(
    mut env: EnvUnowned<'local>,
    _this: JObject<'local>,
) -> JString<'local> {
    env.with_env(|env| match poll() {
        Some(log) => JString::from_str(env, log),
        None => Ok(JString::null()),
    })
    .resolve::<ThrowRuntimeExAndDefault>()
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_retraktor_spike_RustAudio_nativeStop<'local>(
    mut env: EnvUnowned<'local>,
    _this: JObject<'local>,
) -> JString<'local> {
    env.with_env(|env| JString::from_str(env, stop()))
        .resolve::<ThrowRuntimeExAndDefault>()
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_retraktor_spike_RustAudio_trigger(
    _env: EnvUnowned<'_>,
    _this: JObject<'_>,
    received_nanos: jlong,
) {
    // shortcut: one pending click per callback, use a MIDI event queue if every CC must sound.
    if received_nanos > 0 {
        TRIGGER.fetch_max(received_nanos as u64, Release);
    }
}
