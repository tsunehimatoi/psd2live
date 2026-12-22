//! The warp mapping from a lattice's normalized space to its points' space.
//!
//! Inside the unit square each cell interpolates bilinearly, or as two triangles split along the
//! diagonal from (1, 0) to (0, 1). Outside it the lattice extends over [-2, 3]² through a coarser
//! virtual grid whose extra points follow the lattice's mean affine frame, always interpolated as
//! triangles; beyond that, points follow the affine frame alone.

/// The mean affine frame of a lattice: its corners' centre and the averaged edge vectors.
struct Frame {
    c: [f64; 2],
    ex: [f64; 2],
    ey: [f64; 2],
}

impl Frame {
    fn new(points: &[f32], columns: usize, rows: usize) -> Frame {
        let p = |c: usize, r: usize| {
            let i = (r * (columns + 1) + c) * 2;
            [points[i] as f64, points[i + 1] as f64]
        };
        let (c00, c10, c01, c11) = (p(0, 0), p(columns, 0), p(0, rows), p(columns, rows));
        let mut frame = Frame { c: [0.0; 2], ex: [0.0; 2], ey: [0.0; 2] };
        for k in 0..2 {
            frame.c[k] = (c00[k] + c10[k] + c01[k] + c11[k]) / 4.0;
            frame.ex[k] = ((c10[k] - c00[k]) + (c11[k] - c01[k])) / 2.0;
            frame.ey[k] = ((c01[k] - c00[k]) + (c11[k] - c10[k])) / 2.0;
        }
        frame
    }

    fn at(&self, u: f64, v: f64) -> [f64; 2] {
        [
            self.c[0] + (u - 0.5) * self.ex[0] + (v - 0.5) * self.ey[0],
            self.c[1] + (u - 0.5) * self.ex[1] + (v - 0.5) * self.ey[1],
        ]
    }
}

#[inline(always)]
fn triangle(q00: [f64; 2], q10: [f64; 2], q01: [f64; 2], q11: [f64; 2], s: f64, t: f64) -> [f64; 2] {
    if s + t <= 1.0 {
        [
            q00[0] + s * (q10[0] - q00[0]) + t * (q01[0] - q00[0]),
            q00[1] + s * (q10[1] - q00[1]) + t * (q01[1] - q00[1]),
        ]
    } else {
        let os = 1.0 - s;
        let ot = 1.0 - t;
        [
            q11[0] + os * (q01[0] - q11[0]) + ot * (q10[0] - q11[0]),
            q11[1] + os * (q01[1] - q11[1]) + ot * (q10[1] - q11[1]),
        ]
    }
}

#[inline(always)]
fn bilinear(q00: [f64; 2], q10: [f64; 2], q01: [f64; 2], q11: [f64; 2], s: f64, t: f64) -> [f64; 2] {
    let os = 1.0 - s;
    let ot = 1.0 - t;
    let w00 = os * ot;
    let w10 = s * ot;
    let w01 = os * t;
    let w11 = s * t;
    [
        w00 * q00[0] + w10 * q10[0] + w01 * q01[0] + w11 * q11[0],
        w00 * q00[1] + w10 * q10[1] + w01 * q01[1] + w11 * q11[1],
    ]
}

/// Loads the four `[x, y]` corners of cell `(i, j)` without per-access bounds checks.
///
/// # Safety
/// Caller must guarantee `columns > 0`, `rows > 0`, `i < columns`, `j < rows`,
/// `row_stride == (columns + 1) * 2`, and `pts.len() >= (rows + 1) * row_stride`.
#[inline(always)]
unsafe fn cell_corners_unchecked(
    pts: &[f32],
    row_stride: usize,
    i: usize,
    j: usize,
) -> ([f64; 2], [f64; 2], [f64; 2], [f64; 2]) {
    let base = j * row_stride + i * 2;
    let base_next = base + row_stride;
    (
        [*pts.get_unchecked(base) as f64, *pts.get_unchecked(base + 1) as f64],
        [*pts.get_unchecked(base + 2) as f64, *pts.get_unchecked(base + 3) as f64],
        [*pts.get_unchecked(base_next) as f64, *pts.get_unchecked(base_next + 1) as f64],
        [*pts.get_unchecked(base_next + 2) as f64, *pts.get_unchecked(base_next + 3) as f64],
    )
}

/// A lattice ready to map points: its control points in the target space.
pub struct Lattice<'a> {
    pub points: &'a [f32],
    pub columns: usize,
    pub rows: usize,
    pub bilinear: bool,
}

impl Lattice<'_> {
    #[inline(always)]
    fn point(&self, c: usize, r: usize) -> [f64; 2] {
        let i = (r * (self.columns + 1) + c) * 2;
        [self.points[i] as f64, self.points[i + 1] as f64]
    }

    pub fn map(&self, u: f32, v: f32) -> [f32; 2] {
        let p = self.map64(u as f64, v as f64);
        [p[0] as f32, p[1] as f32]
    }

    /// Maps an interleaved `(x, y)` slice in place, hoisting lattice constants and bounds checks once,
    /// using a branch-free interior fast path when all points lie in `[0, 1]^2`, and computing the
    /// exterior affine [`Frame`] at most once otherwise.
    pub fn map_slice(&self, coords: &mut [f32]) {
        let even_len = coords.len() & !1;
        if even_len == 0 {
            return;
        }
        let (columns, rows) = (self.columns, self.rows);
        let cols_p1 = columns.checked_add(1).expect("lattice columns overflow");
        let rows_p1 = rows.checked_add(1).expect("lattice rows overflow");
        let row_stride = cols_p1.checked_mul(2).expect("lattice row stride overflow");
        let expected_len = rows_p1.checked_mul(row_stride).expect("lattice size overflow");
        let pts = self.points;
        assert!(columns > 0 && rows > 0 && pts.len() >= expected_len, "lattice points buffer too small");

        let col_f = columns as f64;
        let row_f = rows as f64;
        let last_col = columns - 1;
        let last_row = rows - 1;
        let coords = &mut coords[..even_len];

        // Fast SIMD-friendly pre-scan: most mesh vertices sit inside the unit square `[0, 1]^2`.
        let all_interior = coords.iter().all(|&c| (0.0..=1.0).contains(&c));

        if all_interior {
            if self.bilinear {
                for pair in coords.chunks_exact_mut(2) {
                    let fx = (pair[0] as f64) * col_f;
                    let fy = (pair[1] as f64) * row_f;
                    let i = (fx as usize).min(last_col);
                    let j = (fy as usize).min(last_row);
                    let (s, t) = (fx - i as f64, fy - j as f64);
                    // SAFETY: `columns > 0`, `rows > 0`, `i <= last_col < columns`, `j <= last_row < rows`,
                    // and `pts.len() >= (rows + 1) * row_stride` was asserted above.
                    let (q00, q10, q01, q11) = unsafe { cell_corners_unchecked(pts, row_stride, i, j) };
                    let p = bilinear(q00, q10, q01, q11, s, t);
                    pair[0] = p[0] as f32;
                    pair[1] = p[1] as f32;
                }
            } else {
                for pair in coords.chunks_exact_mut(2) {
                    let fx = (pair[0] as f64) * col_f;
                    let fy = (pair[1] as f64) * row_f;
                    let i = (fx as usize).min(last_col);
                    let j = (fy as usize).min(last_row);
                    let (s, t) = (fx - i as f64, fy - j as f64);
                    // SAFETY: same bounds invariant asserted above.
                    let (q00, q10, q01, q11) = unsafe { cell_corners_unchecked(pts, row_stride, i, j) };
                    let p = triangle(q00, q10, q01, q11, s, t);
                    pair[0] = p[0] as f32;
                    pair[1] = p[1] as f32;
                }
            }
            return;
        }

        // At least one point lies outside `[0, 1]^2`: precompute `Frame` once up front.
        let frame = Frame::new(pts, columns, rows);
        if self.bilinear {
            for pair in coords.chunks_exact_mut(2) {
                let (u, v) = (pair[0] as f64, pair[1] as f64);
                let p = if (0.0..=1.0).contains(&u) && (0.0..=1.0).contains(&v) {
                    let fx = u * col_f;
                    let fy = v * row_f;
                    let i = (fx as usize).min(last_col);
                    let j = (fy as usize).min(last_row);
                    let (s, t) = (fx - i as f64, fy - j as f64);
                    // SAFETY: same bounds invariant asserted above.
                    let (q00, q10, q01, q11) = unsafe { cell_corners_unchecked(pts, row_stride, i, j) };
                    bilinear(q00, q10, q01, q11, s, t)
                } else {
                    self.map_exterior(u, v, &frame)
                };
                pair[0] = p[0] as f32;
                pair[1] = p[1] as f32;
            }
        } else {
            for pair in coords.chunks_exact_mut(2) {
                let (u, v) = (pair[0] as f64, pair[1] as f64);
                let p = if (0.0..=1.0).contains(&u) && (0.0..=1.0).contains(&v) {
                    let fx = u * col_f;
                    let fy = v * row_f;
                    let i = (fx as usize).min(last_col);
                    let j = (fy as usize).min(last_row);
                    let (s, t) = (fx - i as f64, fy - j as f64);
                    // SAFETY: same bounds invariant asserted above.
                    let (q00, q10, q01, q11) = unsafe { cell_corners_unchecked(pts, row_stride, i, j) };
                    triangle(q00, q10, q01, q11, s, t)
                } else {
                    self.map_exterior(u, v, &frame)
                };
                pair[0] = p[0] as f32;
                pair[1] = p[1] as f32;
            }
        }
    }

    /// [map] without narrowing the result, for measurements between nearby points.
    pub fn map64(&self, u: f64, v: f64) -> [f64; 2] {
        let (columns, rows) = (self.columns, self.rows);
        if (0.0..=1.0).contains(&u) && (0.0..=1.0).contains(&v) {
            let fx = u * columns as f64;
            let fy = v * rows as f64;
            let i = (fx as usize).min(columns - 1);
            let j = (fy as usize).min(rows - 1);
            let (s, t) = (fx - i as f64, fy - j as f64);
            let q = (self.point(i, j), self.point(i + 1, j), self.point(i, j + 1), self.point(i + 1, j + 1));
            return if self.bilinear { bilinear(q.0, q.1, q.2, q.3, s, t) } else { triangle(q.0, q.1, q.2, q.3, s, t) };
        }
        let frame = Frame::new(self.points, columns, rows);
        self.map_exterior(u, v, &frame)
    }

    #[cold]
    fn map_exterior(&self, u: f64, v: f64, frame: &Frame) -> [f64; 2] {
        let (columns, rows) = (self.columns, self.rows);
        if !(-2.0..=3.0).contains(&u) || !(-2.0..=3.0).contains(&v) {
            return frame.at(u, v);
        }
        // Virtual grid lines: -2, the lattice's own lines, then 3.
        let line = |i: usize, n: usize| -> f64 {
            if i == 0 {
                -2.0
            } else if i == n + 2 {
                3.0
            } else {
                (i - 1) as f64 / n as f64
            }
        };
        let cell = |x: f64, n: usize| -> usize {
            if x >= 3.0 {
                return n + 1;
            }
            let mut i = 0;
            while i + 1 < n + 2 && line(i + 1, n) <= x {
                i += 1;
            }
            i
        };
        let (ci, ri) = (cell(u, columns), cell(v, rows));
        let virtual_point = |c: usize, r: usize| -> [f64; 2] {
            if (1..=columns + 1).contains(&c) && (1..=rows + 1).contains(&r) {
                self.point(c - 1, r - 1)
            } else {
                frame.at(line(c, columns), line(r, rows))
            }
        };
        let (u0, u1) = (line(ci, columns), line(ci + 1, columns));
        let (v0, v1) = (line(ri, rows), line(ri + 1, rows));
        let s = (u - u0) / (u1 - u0);
        let t = (v - v0) / (v1 - v0);
        triangle(virtual_point(ci, ri), virtual_point(ci + 1, ri), virtual_point(ci, ri + 1), virtual_point(ci + 1, ri + 1), s, t)
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn an_affine_lattice_maps_affinely_everywhere() {
        // A 2x1 lattice of an affine map: scale 100 x 50, sheared, offset (10, 20).
        let f = |u: f32, v: f32| [10.0 + 100.0 * u + 10.0 * v, 20.0 + 50.0 * v];
        let mut points = Vec::new();
        for r in 0..=1 {
            for c in 0..=2 {
                let p = f(c as f32 / 2.0, r as f32);
                points.extend_from_slice(&p);
            }
        }
        for bilinear in [true, false] {
            let lattice = Lattice { points: &points, columns: 2, rows: 1, bilinear };
            let samples = [(0.3f32, 0.7f32), (-1.0, 0.5), (2.5, -1.5), (5.0, 4.0)];
            let mut batch: Vec<f32> = samples.iter().flat_map(|&(u, v)| [u, v]).collect();
            lattice.map_slice(&mut batch);
            for (idx, &(u, v)) in samples.iter().enumerate() {
                let (got, want) = (lattice.map(u, v), f(u, v));
                assert!((got[0] - want[0]).abs() < 1e-3 && (got[1] - want[1]).abs() < 1e-3, "{:?} vs {:?}", got, want);
                assert_eq!([batch[idx * 2], batch[idx * 2 + 1]], got);
            }
        }
    }

    #[test]
    fn map_slice_matches_map_bit_for_bit_for_interior_and_mixed_slices() {
        // Non-affine distorted 3x4 lattice to exercise interior cells, boundaries, diagonals, and exterior fallback.
        let (cols, rows) = (3usize, 4usize);
        let mut points = Vec::with_capacity((cols + 1) * (rows + 1) * 2);
        for r in 0..=rows {
            for c in 0..=cols {
                let u = c as f32 / cols as f32;
                let v = r as f32 / rows as f32;
                let x = 25.0 + 180.0 * u + 17.0 * (v * std::f32::consts::PI).sin() + 12.0 * u * v;
                let y = -10.0 + 210.0 * v - 14.0 * (u * std::f32::consts::PI).cos() + 9.0 * u * u;
                points.extend_from_slice(&[x, y]);
            }
        }

        let interior_samples: Vec<(f32, f32)> = vec![
            (0.0, 0.0), (1.0, 0.0), (0.0, 1.0), (1.0, 1.0),
            (0.5, 0.5), (1.0 / 3.0, 0.25), (2.0 / 3.0, 0.75),
            (0.11, 0.19), (0.87, 0.93), (0.3333333, 0.7499999),
            (0.49, 0.51), (0.51, 0.49), (0.0001, 0.9999),
        ];
        let mut mixed_samples = interior_samples.clone();
        mixed_samples.extend_from_slice(&[
            (-0.25, 0.5), (1.25, 0.5), (0.5, -1.9), (0.5, 2.9),
            (-2.0, -2.0), (3.0, 3.0), (-4.5, 5.25), (6.0, -3.5),
        ]);

        for bilinear in [true, false] {
            let lattice = Lattice { points: &points, columns: cols, rows, bilinear };
            for samples in [&interior_samples, &mixed_samples] {
                let mut batch: Vec<f32> = samples.iter().flat_map(|&(u, v)| [u, v]).collect();
                lattice.map_slice(&mut batch);
                for (idx, &(u, v)) in samples.iter().enumerate() {
                    let want = lattice.map(u, v);
                    assert_eq!(batch[idx * 2].to_bits(), want[0].to_bits(), "x mismatch at ({u}, {v}) bilinear={bilinear}");
                    assert_eq!(batch[idx * 2 + 1].to_bits(), want[1].to_bits(), "y mismatch at ({u}, {v}) bilinear={bilinear}");
                }
            }
            // Empty and odd-length tail safety.
            let mut empty: [f32; 0] = [];
            lattice.map_slice(&mut empty);
            let mut odd = [0.25f32, 0.75, 42.0];
            lattice.map_slice(&mut odd);
            let want = lattice.map(0.25, 0.75);
            assert_eq!([odd[0].to_bits(), odd[1].to_bits()], [want[0].to_bits(), want[1].to_bits()]);
            assert_eq!(odd[2], 42.0);
        }
    }
}
