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
    /// The weight it fades in from: what was left of it when it started again, else 0.
    from: f32,
    age: f32,
    /// When fading out: the weight it had when it began to, and the time since.
    fading: Option<(f32, f32)>,
    /// The fade out it started again from, if it did.
    resumed: Option<(f32, f32)>,
}

impl ExpressionPlayer {
    pub fn new() -> ExpressionPlayer {
        ExpressionPlayer::default()
    }

    fn weight(rig: &Rig, e: &Entry) -> f32 {
        let expression = &rig.expressions[e.index];
        let fade = expression.fade_in;
        let weight = e.from + (1.0 - e.from) * if fade > 0.0 { ease(e.age / fade) } else { 1.0 };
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
                let weight = ExpressionPlayer::weight(rig, e);
                // Not risen since it started again, it never came back: the fade out it was in goes on.
                let resumed = e.resumed.filter(|_| weight == e.from);
                e.fading = Some(resumed.unwrap_or((weight, 0.0)));
            }
        }
    }

    fn priority(&self, index: usize) -> u32 {
        self.priority_of(index)
    }

    /// Returns the host priority set for expression [index] (0 until set or out of range).
    pub fn priority_of(&self, index: usize) -> u32 {
        self.priorities.get(index).copied().unwrap_or(0)
    }

    /// Returns the current fade weight 0..1 of expression [index] (0 when inactive, NaN when out of range).
    pub fn weight_of(&self, rig: &Rig, index: usize) -> f32 {
        if index >= rig.expressions.len() {
            return f32::NAN;
        }
        let mut best = 0.0f32;
        for e in &self.entries {
            if e.index == index {
                let w = Self::weight(rig, e).clamp(0.0, 1.0);
                if w > best {
                    best = w;
                }
            }
        }
        best
    }

    /// The newest entry for expression [index], about to start. What is left of it goes on in the new entry, so it
    /// does not sink first. Not when another expression of its priority started after it: going over that one all
    /// at once would jump, so the old entry fades out where it is and the new one fades in from 0.
    fn start(&mut self, rig: &Rig, index: usize) -> Entry {
        let left = self.entries.iter().rposition(|e| e.index == index)
            .filter(|&i| self.entries[i + 1..].iter().all(|e| self.priority(e.index) != self.priority(index)))
            .map(|i| self.entries.remove(i));
        match left {
            // Still playing, or stopped since the last update: it never went, so its fade in goes on.
            Some(e) if e.fading.is_none_or(|(_, time)| time == 0.0) => Entry { fading: None, ..e },
            left => Entry {
                index,
                from: left.map_or(0.0, |e| ExpressionPlayer::weight(rig, &e)),
                age: 0.0,
                fading: None,
                resumed: left.and_then(|e| e.fading),
            },
        }
    }

    /// Plays expression [index] alone (none for `None`), fading out the others.
    pub fn play(&mut self, rig: &Rig, index: Option<usize>) {
        let index = index.filter(|i| *i < rig.expressions.len());
        if index.is_some() && self.active().collect::<Vec<_>>() == [index.unwrap()] {
            return;
        }
        let started = index.map(|i| self.start(rig, i));
        self.fade_out(rig, |_| true);
        self.entries.extend(started);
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
        let started = self.start(rig, index);
        self.entries.push(started);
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
