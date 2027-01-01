//! Expressions: a few parameters added to, multiplied into or overwriting the motion's values, faded in and
//! out as Cubism's exp3 expressions are. Several may play at once, applied by priority, then oldest first.

use crate::rig::Rig;

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Blend {
    Add,
    Multiply,
    Overwrite,
}

#[derive(Debug, Clone, PartialEq)]
pub struct Expression {
    pub id: String,
    pub name: String,
    pub fade_in: f32,
    pub fade_out: f32,
    pub parameters: Vec<(usize, Blend, f32)>,
}

fn ease(x: f32) -> f32 {
    let x = x.clamp(0.0, 1.0);
    0.5 - 0.5 * (x * std::f32::consts::PI).cos()
}

/// Applies [e] over [values] at [weight] 0..1.
pub fn apply(e: &Expression, weight: f32, values: &mut [f32]) {
    for &(p, blend, v) in &e.parameters {
        let value = &mut values[p];
        *value = match blend {
            Blend::Add => *value + v * weight,
            Blend::Multiply => *value * (1.0 + (v - 1.0) * weight),
            Blend::Overwrite => *value * (1.0 - weight) + v * weight,
        };
    }
}

/// The expressions playing, each fading in when it starts and out when it stops, applied from the lowest
/// priority to the highest and oldest first at equal ones.
#[derive(Debug, Default, Clone)]
pub struct ExpressionPlayer {
    /// Oldest first, whatever their priorities.
    entries: Vec<Entry>,
    /// Per expression, playing or not; those past the end have priority 0.
    priorities: Vec<u32>,
    /// Reusable scratch of [update]: the entries in the order they apply, rebuilt by every call.
    order: Vec<usize>,
}

#[derive(Debug, Clone, Copy)]
struct Entry {
    index: usize,
    age: f32,
    /// When fading out: the weight it had when it began to, and the time since.
    fading: Option<(f32, f32)>,
}

impl ExpressionPlayer {
    pub fn new() -> ExpressionPlayer {
        ExpressionPlayer::default()
    }

    fn weight(rig: &Rig, e: &Entry) -> f32 {
        let expression = &rig.expressions[e.index];
        let fade = expression.fade_in;
        let weight = if fade > 0.0 { ease(e.age / fade) } else { 1.0 };
        match e.fading {
            None => weight,
            Some((start, time)) => {
                let fade = expression.fade_out;
                start * (1.0 - if fade > 0.0 { ease(time / fade) } else { 1.0 })
            }
        }
    }

    /// Fades out the playing entries [which] picks.
    fn fade_out(&mut self, rig: &Rig, which: impl Fn(usize) -> bool) {
        for e in &mut self.entries {
            if e.fading.is_none() && which(e.index) {
                e.fading = Some((ExpressionPlayer::weight(rig, e), 0.0));
            }
        }
    }

    /// Plays expression [index] alone (none for `None`), fading out the others.
    pub fn play(&mut self, rig: &Rig, index: Option<usize>) {
        let index = index.filter(|i| *i < rig.expressions.len());
        if index.is_some() && self.active().collect::<Vec<_>>() == [index.unwrap()] {
            return;
        }
        self.fade_out(rig, |_| true);
        if let Some(i) = index {
            self.entries.push(Entry { index: i, age: 0.0, fading: None });
        }
    }

    /// Sets the priority of expression [index], 0 until then: the higher it is, the later the expression applies.
    /// Entries already playing or fading out move with it and keep their fades. False when there is no such
    /// expression.
    pub fn set_priority(&mut self, rig: &Rig, index: usize, priority: u32) -> bool {
        if index >= rig.expressions.len() {
            return false;
        }
        if index >= self.priorities.len() {
            self.priorities.resize(rig.expressions.len(), 0);
        }
        self.priorities[index] = priority;
        true
    }

    /// Adds expression [index] to those playing; false when there is no such expression or it already plays.
    pub fn add(&mut self, rig: &Rig, index: usize) -> bool {
        if index >= rig.expressions.len() || self.active().any(|i| i == index) {
            return false;
        }
        self.entries.push(Entry { index, age: 0.0, fading: None });
        true
    }

    /// Fades expression [index] out, leaving the others; false when it is not playing.
    pub fn remove(&mut self, rig: &Rig, index: usize) -> bool {
        let playing = self.active().any(|i| i == index);
        self.fade_out(rig, |i| i == index);
        playing
    }

    /// The expressions playing and not fading out, oldest first.
    pub fn active(&self) -> impl Iterator<Item = usize> + '_ {
        self.entries.iter().filter(|e| e.fading.is_none()).map(|e| e.index)
    }

    /// True when any active or still-weighted expression explicitly closes or holds an `EyeBlink` parameter
    /// (preventing procedural auto-blink from fighting closed-eye / happy-squint expressions).
    pub fn inhibits_eye_blink(&self, rig: &Rig, blink_params: &[usize]) -> bool {
        if blink_params.is_empty() || self.entries.is_empty() {
            return false;
        }
        for e in &self.entries {
            if Self::weight(rig, e) <= 0.05 {
                continue;
            }
            let expr = &rig.expressions[e.index];
            for &(p, blend, v) in &expr.parameters {
                if !blink_params.contains(&p) {
                    continue;
                }
                let closes = match blend {
                    Blend::Overwrite => v < 0.75,
                    Blend::Multiply => v < 0.75,
                    Blend::Add => v < -0.25,
                };
                if closes {
                    return true;
                }
            }
        }
        false
    }

    /// The newest expression playing.
    pub fn playing(&self) -> Option<usize> {
        self.active().last()
    }

    /// Advances by [dt] seconds and applies the expressions over [values].
    pub fn update(&mut self, rig: &Rig, dt: f32, values: &mut [f32]) {
        let dt = dt.max(0.0);
        for e in &mut self.entries {
            e.age += dt;
            if let Some((_, time)) = &mut e.fading {
                *time += dt;
            }
        }
        self.entries.retain(|e| e.fading.is_none() || ExpressionPlayer::weight(rig, e) > 0.0);
        let (entries, priorities) = (&self.entries, &self.priorities);
        self.order.clear();
        self.order.extend(0..entries.len());
        self.order.sort_unstable_by_key(|&i| (priorities.get(entries[i].index).copied().unwrap_or(0), i));
        for e in self.order.iter().map(|&i| &entries[i]) {
            apply(&rig.expressions[e.index], ExpressionPlayer::weight(rig, e), values);
        }
    }
}
