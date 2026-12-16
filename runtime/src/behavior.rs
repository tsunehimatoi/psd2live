//! Procedural behaviors a host switches on: blinking, breathing, gaze toward a target and lip sync.
//! Each drives the parameters of a role the rig declares (EyeBlink, Breath, AngleX, ..., LipSync), on
//! top of whatever clips set, before physics runs.

use crate::rig::Rig;

pub const BLINK: u32 = 1;
pub const BREATH: u32 = 2;
pub const LOOK: u32 = 4;
pub const LIP_SYNC: u32 = 8;

/// A sway on one role: offset and peak as fractions of the range (half range for the angles), and the
/// cycle in seconds, matching Cubism's standard `CubismBreath` (15/8/10/4 at 0.5 weight on ±30/±10 ranges).
const SWAYS: [(&str, f32, f32, f32); 5] = [
    ("AngleX", 0.0, 0.25, 6.5345),
    ("AngleY", 0.0, 8.0 / 60.0, 3.5345),
    ("AngleZ", 0.0, 10.0 / 60.0, 5.5345),
    ("BodyAngleX", 0.0, 0.20, 15.5345),
    ("Breath", 0.5, 0.5, 3.2345),
];

/// How far gaze turns each role, as a fraction of the parameter's half range (30 on AngleX/Y, 10 on
/// BodyAngleX, 1 on EyeBallX/Y, matching Cubism's `LAppModel` look weights); AngleZ follows -x * y.
const LOOKS: [(&str, f32, f32); 5] = [
    ("AngleX", 1.0, 0.0),
    ("AngleY", 0.0, 1.0),
    ("BodyAngleX", 1.0, 0.0),
    ("EyeBallX", 1.0, 0.0),
    ("EyeBallY", 0.0, 1.0),
];

/// How the behaviors move: blink timing in seconds and how strongly breathing and gaze move the head.
#[derive(Debug, Clone, Copy, PartialEq)]
pub struct Settings {
    /// The time between blinks, drawn evenly between these.
    pub blink_interval: (f32, f32),
    /// How long the eyes take to close, stay closed and open again.
    pub blink_closing: f32,
    pub blink_closed: f32,
    pub blink_opening: f32,
    /// Multiplies the breathing sways (1 as they are).
    pub sway: f32,
    /// Multiplies how far gaze turns the head, body and eyes.
    pub look: f32,
    /// Multiplies how quickly gaze follows its target.
    pub look_speed: f32,
}

impl Default for Settings {
    fn default() -> Self {
        Settings { blink_interval: (2.0, 6.0), blink_closing: CLOSING, blink_closed: CLOSED, blink_opening: OPENING, sway: 1.0, look: 1.0, look_speed: 1.0 }
    }
}

#[derive(Debug, Clone)]
pub struct Behaviors {
    pub enabled: u32,
    pub settings: Settings,
    time: f32,
    blink_at: f32,
    blink_start: Option<f32>,
    seed: u32,
    look: (f32, f32),
    look_velocity: (f32, f32),
    target: (f32, f32),
    lip: f32,
}

impl Default for Behaviors {
    fn default() -> Self {
        Behaviors { enabled: BLINK | BREATH, settings: Settings::default(), time: 0.0, blink_at: 2.0, blink_start: None, seed: 0x2545_f491, look: (0.0, 0.0), look_velocity: (0.0, 0.0), target: (0.0, 0.0), lip: 0.0 }
    }
}

const CLOSING: f32 = 0.1;
const CLOSED: f32 = 0.05;
const OPENING: f32 = 0.15;

impl Behaviors {
    /// Reseeds the blink timing, so rigs side by side do not blink together; the next blink comes in 2..6
    /// seconds. Zero takes the default seed.
    pub fn seed(&mut self, seed: u32) {
        self.seed = if seed == 0 { Behaviors::default().seed } else { seed };
        if self.blink_start.is_none() {
            self.blink_at = self.next_blink();
        }
    }

    /// Whether no continuous behavior is actively moving the pose right now.
    pub fn is_settled(&self) -> bool {
        if self.enabled & (BLINK | BREATH) != 0 {
            return false;
        }
        if self.enabled & LOOK != 0 {
            let dx = (self.target.0 - self.look.0).abs();
            let dy = (self.target.1 - self.look.1).abs();
            let vx = self.look_velocity.0.abs();
            let vy = self.look_velocity.1.abs();
            if dx > 1e-4 || dy > 1e-4 || vx > 1e-4 || vy > 1e-4 {
                return false;
            }
        }
        true
    }

    /// When the next blink comes, from now.
    fn next_blink(&mut self) -> f32 {
        let (min, max) = self.settings.blink_interval;
        self.time + min + self.random() * (max - min)
    }

    /// Sets the mouth opening from a block of audio [samples] (-1..1): their root mean square times [gain],
    /// clamped to 0..1; returns it.
    pub fn lip_sync_samples(&mut self, samples: &[f32], gain: f32) -> f32 {
        let finite = samples.iter().filter(|s| s.is_finite());
        let (sum, n) = finite.fold((0.0f64, 0usize), |(sum, n), s| (sum + (*s as f64) * (*s as f64), n + 1));
        let rms = if n == 0 { 0.0 } else { (sum / n as f64).sqrt() as f32 };
        self.lip_sync(rms * if gain.is_finite() { gain } else { 1.0 });
        self.lip
    }

    /// Where to look, each axis -1..1 (x right, y up).
    pub fn look_at(&mut self, x: f32, y: f32) {
        self.target = (x.clamp(-1.0, 1.0), y.clamp(-1.0, 1.0));
    }

    /// The mouth opening 0..1, from the host's audio.
    pub fn lip_sync(&mut self, level: f32) {
        self.lip = if level.is_finite() { level.clamp(0.0, 1.0) } else { 0.0 };
    }

    fn random(&mut self) -> f32 {
        self.seed ^= self.seed << 13;
        self.seed ^= self.seed >> 17;
        self.seed ^= self.seed << 5;
        (self.seed >> 8) as f32 / (1u32 << 24) as f32
    }

    /// How open the eyes are now, 0..1.
    fn eyes(&mut self) -> f32 {
        if self.blink_start.is_none() && self.time >= self.blink_at {
            self.blink_start = Some(self.time);
        }
        let Some(start) = self.blink_start else { return 1.0 };
        let t = self.time - start;
        let (closing, closed, opening) = (self.settings.blink_closing, self.settings.blink_closed, self.settings.blink_opening);
        if t < closing {
            1.0 - t / closing
        } else if t < closing + closed {
            0.0
        } else if t < closing + closed + opening {
            (t - closing - closed) / opening
        } else {
            self.blink_start = None;
            // The next blink in 2..6 seconds unless the settings say otherwise.
            self.blink_at = self.next_blink();
            1.0
        }
    }

    pub fn update(&mut self, rig: &Rig, dt: f32, values: &mut [f32]) {
        self.update_with_clip_blink(rig, dt, values, false);
    }

    /// Seconds until the next scheduled procedural blink event, or `None` when blinking is off or inhibited.
    pub fn next_blink_in(&self, blink_inhibited: bool) -> Option<f32> {
        if self.enabled & BLINK == 0 || blink_inhibited {
            return None;
        }
        if self.blink_start.is_some() {
            return Some(0.0);
        }
        Some((self.blink_at - self.time).max(0.0))
    }

    /// Advances procedural behaviors, skipping procedural eye-blinking while an active clip or expression
    /// inhibits `EyeBlink`, and attenuating head gaze when base motion already rotates the head strongly.
    pub fn update_with_clip_blink(&mut self, rig: &Rig, dt: f32, values: &mut [f32], blink_inhibited: bool) {
        let dt = if dt.is_finite() { dt.clamp(0.0, 1.0) } else { 0.0 };
        self.time += dt;
        fn roles<'a>(rig: &'a Rig, name: &'a str) -> impl Iterator<Item = usize> + 'a {
            rig.roles.iter().filter(move |r| r.role == name).flat_map(|r| r.parameters.iter().copied())
        }
        if self.enabled & BLINK != 0 && !blink_inhibited {
            let open = self.eyes();
            for p in roles(rig, "EyeBlink") {
                values[p] *= open;
            }
        }
        if self.enabled & BREATH != 0 {
            for (role, offset, peak, cycle) in SWAYS {
                let wave = (self.time * std::f32::consts::TAU / cycle).sin() * self.settings.sway;
                for p in roles(rig, role) {
                    let param = &rig.parameters[p];
                    let span = param.max - param.min;
                    if role == "Breath" {
                        // Breathing sets its parameter across the range; the sways add to the pose.
                        values[p] = param.min + (offset + peak * wave) * span;
                    } else {
                        values[p] += (offset + peak * wave) * span * 0.5;
                    }
                }
            }
        }
        if self.enabled & LOOK != 0 {
            // A critically damped follow, settling in about a third of a second.
            let k = 120.0f32 * self.settings.look_speed * self.settings.look_speed;
            let d = 2.0 * k.sqrt();
            for (pos, vel, target) in [(&mut self.look.0, &mut self.look_velocity.0, self.target.0), (&mut self.look.1, &mut self.look_velocity.1, self.target.1)] {
                let mut remaining = dt;
                while remaining > 0.0 {
                    let h = remaining.min(1.0 / 120.0);
                    *vel += ((target - *pos) * k - *vel * d) * h;
                    *pos += *vel * h;
                    remaining -= h;
                }
            }
            // Attenuate head gaze addition when base motion already rotates the head near its limits.
            let mut head_turn = 0.0f32;
            for role in ["AngleX", "AngleY"] {
                for p in roles(rig, role) {
                    let param = &rig.parameters[p];
                    let half = (param.max - param.min) * 0.5;
                    if half > 1e-4 {
                        head_turn = head_turn.max(((values[p] - param.default).abs() / half).clamp(0.0, 1.0));
                    }
                }
            }
            let head_gaze_scale = 1.0 - 0.75 * ((head_turn - 0.5).max(0.0) * 2.0).clamp(0.0, 1.0);
            let (x, y) = (self.look.0 * self.settings.look, self.look.1 * self.settings.look);
            for (role, gx, gy) in LOOKS {
                let scale = if role == "AngleX" || role == "AngleY" || role == "BodyAngleX" {
                    head_gaze_scale
                } else {
                    1.0
                };
                for p in roles(rig, role) {
                    values[p] += half_range(rig, p, (gx * x + gy * y) * scale);
                }
            }
            for p in roles(rig, "AngleZ") {
                values[p] += half_range(rig, p, -x * y * head_gaze_scale);
            }
        }
        if self.enabled & LIP_SYNC != 0 {
            for p in roles(rig, "LipSync") {
                let param = &rig.parameters[p];
                values[p] = values[p].max(param.min + (param.max - param.min) * self.lip);
            }
        }
    }
}

/// [fraction] of the way from the default toward the parameter's end in that direction.
fn half_range(rig: &Rig, p: usize, fraction: f32) -> f32 {
    let param = &rig.parameters[p];
    if fraction >= 0.0 {
        (param.max - param.default) * fraction
    } else {
        (param.default - param.min) * fraction
    }
}
