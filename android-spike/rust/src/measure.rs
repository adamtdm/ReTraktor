use std::f32::consts::TAU;

pub const RATE: u32 = 48_000;
pub const TONE_FRAMES: usize = RATE as usize * 4;
pub const CLICK_FRAMES: usize = RATE as usize / 100;
const TONE_PERIOD: usize = 1200;

#[derive(Default)]
pub struct Stats {
    previous: Option<(u64, usize)>,
    gap_sum: u64,
    gap_max: u64,
    long_gaps: u64,
    latency_sum: u64,
    latency_max: u64,
    latency_count: u64,
    frames_min: usize,
    frames_max: usize,
    callbacks: u64,
}

impl Stats {
    pub fn record(&mut self, frames: usize, callback: u64, playback: u64) {
        if let Some((previous, previous_frames)) = self.previous.replace((callback, frames)) {
            let gap = callback.saturating_sub(previous);
            let expected = previous_frames as u64 * 1_000_000_000 / u64::from(RATE);
            self.gap_sum += gap;
            self.gap_max = self.gap_max.max(gap);
            self.long_gaps += u64::from(gap > expected * 2);
        } else {
            self.frames_min = frames;
        }
        self.frames_min = self.frames_min.min(frames);
        self.frames_max = self.frames_max.max(frames);
        self.callbacks += 1;

        // shortcut: CPAL substitutes now() if AAudio has no timestamp, use raw AAudio for validity.
        let latency = playback.saturating_sub(callback);
        if latency >= 100_000 {
            self.latency_count += 1;
            self.latency_sum += latency;
            self.latency_max = self.latency_max.max(latency);
        }
    }

    pub fn report(&self) -> String {
        let intervals = self.callbacks.saturating_sub(1);
        let gap = if intervals == 0 {
            "unavailable".to_owned()
        } else {
            format!(
                "mean {:.3} ms, worst {:.3} ms",
                ms(self.gap_sum) / intervals as f64,
                ms(self.gap_max)
            )
        };
        let latency = if self.latency_count == 0 {
            "unavailable".to_owned()
        } else {
            format!(
                "mean {:.3} ms, max {:.3} ms",
                ms(self.latency_sum) / self.latency_count as f64,
                ms(self.latency_max)
            )
        };
        format!(
            "{} callbacks, frames/callback {}–{}\nCallback interval: {gap}, {} gaps >2× expected (probable underruns)\nOutput latency (playback − callback): {latency}, {}/{} timestamps usable (offset ≥0.1 ms)",
            self.callbacks,
            self.frames_min,
            self.frames_max,
            self.long_gaps,
            self.latency_count,
            self.callbacks
        )
    }

    pub fn drain_frames(&self) -> usize {
        // Leave time for queued audio to play before closing the stream.
        (self.latency_max as f64 * f64::from(RATE) / 1e9) as usize + RATE as usize / 2
    }
}

pub fn ms(nanos: u64) -> f64 {
    nanos as f64 / 1_000_000.0
}

pub struct Tones {
    low: [f32; TONE_PERIOD],
    high: [f32; TONE_PERIOD],
    click: [f32; CLICK_FRAMES],
}

impl Tones {
    pub fn new() -> Self {
        fn tone(frame: usize, hz: f32) -> f32 {
            0.25 * (TAU * hz * frame as f32 / RATE as f32).sin()
        }

        Self {
            low: std::array::from_fn(|i| tone(i, 440.0)),
            high: std::array::from_fn(|i| tone(i, 880.0)),
            click: std::array::from_fn(|i| {
                tone(i, 1000.0) * (1.0 - i as f32 / CLICK_FRAMES as f32)
            }),
        }
    }

    pub fn render(&self, frame: &mut [f32], position: usize) {
        if position >= TONE_FRAMES {
            frame.fill(0.0);
            return;
        }
        let index = position % TONE_PERIOD;
        if frame.len() == 2 {
            frame[0] = self.low[index];
            frame[1] = self.high[index];
        } else if position < TONE_FRAMES / 2 {
            frame[..2].fill(self.low[index]);
            frame[2..].fill(0.0);
        } else {
            frame[..2].fill(0.0);
            frame[2..].fill(self.high[index]);
        }
    }

    pub fn click(&self, position: usize) -> f32 {
        self.click.get(position).copied().unwrap_or(0.0)
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn measures_frames_gaps_and_valid_timestamp_offsets() {
        let mut stats = Stats::default();
        stats.record(144, 0, 1_000);
        stats.record(288, 3_000_000, 18_000_000);
        stats.record(144, 16_000_000, 33_000_000);
        assert_eq!((stats.frames_min, stats.frames_max), (144, 288));
        assert_eq!((stats.gap_sum, stats.gap_max), (16_000_000, 13_000_000));
        assert_eq!(stats.long_gaps, 1);
        assert_eq!((stats.latency_sum, stats.latency_count), (32_000_000, 2));
        assert!(stats.report().contains("mean 16.000 ms, max 17.000 ms"));
        assert!(stats.drain_frames() > RATE as usize / 2);
    }

    #[test]
    fn routes_tones_and_ends_click_after_ten_ms() {
        let tones = Tones::new();
        let mut usb = [0.0; 4];
        tones.render(&mut usb, 1);
        assert_eq!(usb, [tones.low[1], tones.low[1], 0.0, 0.0]);
        tones.render(&mut usb, TONE_FRAMES / 2 + 1);
        assert_eq!(usb, [0.0, 0.0, tones.high[1], tones.high[1]]);
        tones.render(&mut usb, TONE_FRAMES);
        assert_eq!(usb, [0.0; 4]);

        let mut stereo = [0.0; 2];
        tones.render(&mut stereo, 1);
        assert_eq!(stereo, [tones.low[1], tones.high[1]]);
        assert_ne!(tones.click(CLICK_FRAMES - 1), 0.0);
        assert_eq!(tones.click(CLICK_FRAMES), 0.0);
    }
}
