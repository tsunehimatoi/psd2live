//! A small PNG decoder for the software renderer: non-interlaced images of every color type at 8 bits (16-bit
//! channels keep their high byte; palette and gray also at 1, 2 and 4 bits), into straight RGBA8.

use miniz_oxide::inflate::core::{decompress, inflate_flags, DecompressorOxide, TINFL_LZ_DICT_SIZE};
use miniz_oxide::inflate::TINFLStatus;

/// A decoded image: straight (not premultiplied) RGBA, four bytes a pixel, rows top first.
#[derive(Debug, Clone, PartialEq)]
pub struct Image {
    pub width: u32,
    pub height: u32,
    pub rgba: Vec<u8>,
}

const SIGNATURE: [u8; 8] = [0x89, b'P', b'N', b'G', 0x0D, 0x0A, 0x1A, 0x0A];

fn be32(b: &[u8]) -> u32 {
    u32::from_be_bytes([b[0], b[1], b[2], b[3]])
}

#[inline(always)]
fn avg_u8(a: u8, b: u8) -> u8 {
    // Exact floor((a + b) / 2) without widening to u16.
    (a & b) + ((a ^ b) >> 1)
}

#[inline(always)]
fn paeth(a: u8, b: u8, c: u8) -> u8 {
    let a16 = a as i16;
    let b16 = b as i16;
    let c16 = c as i16;
    let pa_s = b16 - c16;
    let pb_s = a16 - c16;
    let pa = pa_s.abs();
    let pb = pb_s.abs();
    let pc = (pa_s + pb_s).abs();
    let best_d = pb.min(pc);
    let best_v = if pb <= pc { b } else { c };
    if pa <= best_d {
        a
    } else {
        best_v
    }
}

fn unfilter_up(prev: &[u8], cur: &mut [u8]) {
    for (c, &p) in cur.iter_mut().zip(prev.iter()) {
        *c = c.wrapping_add(p);
    }
}

fn unfilter_sub(cur: &mut [u8], step: usize) {
    let len = cur.len();
    if len <= step {
        return;
    }
    match step {
        4 if len % 4 == 0 => {
            let mut a = [cur[0], cur[1], cur[2], cur[3]];
            for px in cur[4..].chunks_exact_mut(4) {
                for k in 0..4 {
                    a[k] = px[k].wrapping_add(a[k]);
                    px[k] = a[k];
                }
            }
        }
        3 if len % 3 == 0 => {
            let mut a = [cur[0], cur[1], cur[2]];
            for px in cur[3..].chunks_exact_mut(3) {
                for k in 0..3 {
                    a[k] = px[k].wrapping_add(a[k]);
                    px[k] = a[k];
                }
            }
        }
        1 => {
            let mut a = cur[0];
            for c in &mut cur[1..] {
                a = c.wrapping_add(a);
                *c = a;
            }
        }
        _ => {
            for x in step..len {
                cur[x] = cur[x].wrapping_add(cur[x - step]);
            }
        }
    }
}

fn unfilter_avg_first(cur: &mut [u8], step: usize) {
    let len = cur.len();
    if len <= step {
        return;
    }
    match step {
        4 if len % 4 == 0 => {
            let mut a = [cur[0], cur[1], cur[2], cur[3]];
            for px in cur[4..].chunks_exact_mut(4) {
                for k in 0..4 {
                    a[k] = px[k].wrapping_add(a[k] >> 1);
                    px[k] = a[k];
                }
            }
        }
        3 if len % 3 == 0 => {
            let mut a = [cur[0], cur[1], cur[2]];
            for px in cur[3..].chunks_exact_mut(3) {
                for k in 0..3 {
                    a[k] = px[k].wrapping_add(a[k] >> 1);
                    px[k] = a[k];
                }
            }
        }
        1 => {
            let mut a = cur[0];
            for c in &mut cur[1..] {
                a = c.wrapping_add(a >> 1);
                *c = a;
            }
        }
        _ => {
            for x in step..len {
                cur[x] = cur[x].wrapping_add(cur[x - step] >> 1);
            }
        }
    }
}

fn unfilter_avg(prev: &[u8], cur: &mut [u8], step: usize) {
    let len = cur.len();
    let first = step.min(len);
    match step {
        4 if len >= 4 && len % 4 == 0 => {
            let mut a = [0u8; 4];
            for k in 0..4 {
                a[k] = cur[k].wrapping_add(prev[k] >> 1);
                cur[k] = a[k];
            }
            for (px, bp) in cur[4..].chunks_exact_mut(4).zip(prev[4..].chunks_exact(4)) {
                for k in 0..4 {
                    a[k] = px[k].wrapping_add(avg_u8(a[k], bp[k]));
                    px[k] = a[k];
                }
            }
        }
        3 if len >= 3 && len % 3 == 0 => {
            let mut a = [0u8; 3];
            for k in 0..3 {
                a[k] = cur[k].wrapping_add(prev[k] >> 1);
                cur[k] = a[k];
            }
            for (px, bp) in cur[3..].chunks_exact_mut(3).zip(prev[3..].chunks_exact(3)) {
                for k in 0..3 {
                    a[k] = px[k].wrapping_add(avg_u8(a[k], bp[k]));
                    px[k] = a[k];
                }
            }
        }
        1 if len >= 1 => {
            let mut a = cur[0].wrapping_add(prev[0] >> 1);
            cur[0] = a;
            for (c, &b) in cur[1..].iter_mut().zip(prev[1..].iter()) {
                a = c.wrapping_add(avg_u8(a, b));
                *c = a;
            }
        }
        _ => {
            for k in 0..first {
                cur[k] = cur[k].wrapping_add(prev[k] >> 1);
            }
            for x in first..len {
                cur[x] = cur[x].wrapping_add(avg_u8(cur[x - step], prev[x]));
            }
        }
    }
}

fn unfilter_paeth(prev: &[u8], cur: &mut [u8], step: usize) {
    let len = cur.len();
    let first = step.min(len);
    match step {
        4 if len >= 4 && len % 4 == 0 => {
            let mut c = [prev[0], prev[1], prev[2], prev[3]];
            let mut a = [0u8; 4];
            for k in 0..4 {
                a[k] = cur[k].wrapping_add(c[k]);
                cur[k] = a[k];
            }
            for (px, bp) in cur[4..].chunks_exact_mut(4).zip(prev[4..].chunks_exact(4)) {
                let b = [bp[0], bp[1], bp[2], bp[3]];
                for k in 0..4 {
                    a[k] = px[k].wrapping_add(paeth(a[k], b[k], c[k]));
                    px[k] = a[k];
                }
                c = b;
            }
        }
        3 if len >= 3 && len % 3 == 0 => {
            let mut c = [prev[0], prev[1], prev[2]];
            let mut a = [0u8; 3];
            for k in 0..3 {
                a[k] = cur[k].wrapping_add(c[k]);
                cur[k] = a[k];
            }
            for (px, bp) in cur[3..].chunks_exact_mut(3).zip(prev[3..].chunks_exact(3)) {
                let b = [bp[0], bp[1], bp[2]];
                for k in 0..3 {
                    a[k] = px[k].wrapping_add(paeth(a[k], b[k], c[k]));
                    px[k] = a[k];
                }
                c = b;
            }
        }
        1 if len >= 1 => {
            let mut c = prev[0];
            let mut a = cur[0].wrapping_add(c);
            cur[0] = a;
            for (cur_b, &b) in cur[1..].iter_mut().zip(prev[1..].iter()) {
                a = cur_b.wrapping_add(paeth(a, b, c));
                *cur_b = a;
                c = b;
            }
        }
        _ => {
            for k in 0..first {
                cur[k] = cur[k].wrapping_add(prev[k]);
            }
            for x in first..len {
                cur[x] = cur[x].wrapping_add(paeth(cur[x - step], prev[x], prev[x - step]));
            }
        }
    }
}

fn unfilter_completed_row(rows: &mut [u8], y: usize, stride: usize, filter: u8, step: usize) {
    if filter == 0 || (y == 0 && filter == 2) {
        return;
    }
    let dst_start = y * stride;
    let (done, rest) = rows.split_at_mut(dst_start);
    let cur = &mut rest[..stride];
    if y == 0 {
        match filter {
            // On y == 0, b == 0 and c == 0, so Paeth(a, 0, 0) == a (identical to Sub).
            1 | 4 => unfilter_sub(cur, step),
            3 => unfilter_avg_first(cur, step),
            _ => {}
        }
    } else {
        let prev = &done[dst_start - stride..dst_start];
        match filter {
            1 => unfilter_sub(cur, step),
            2 => unfilter_up(prev, cur),
            3 => unfilter_avg(prev, cur, step),
            4 => unfilter_paeth(prev, cur, step),
            _ => {}
        }
    }
}

/// Streams zlib-compressed [data] through a 32 KiB sliding window directly into an exact-sized
/// `stride * height` output buffer, stripping each row's filter byte and unfiltering row-by-row
/// in place. Avoids `Vec::resize` capacity overshoot and extra full-image allocations.
fn inflate_and_unfilter(data: &[u8], stride: usize, height: usize, step: usize) -> Option<Vec<u8>> {
    let raw_limit = stride.checked_add(1)?.checked_mul(height)?;
    // RFC 1951 deflate's maximum expansion ratio is ~1032:1 (2 bits per 258-byte match).
    // Reject tiny IDAT payloads claiming huge dimensions before allocating the output buffer.
    if raw_limit > data.len().saturating_mul(1032).saturating_add(1024) {
        return None;
    }
    let out_len = stride.checked_mul(height)?;
    let mut rows = vec![0u8; out_len];
    let mut dict = vec![0u8; TINFL_LZ_DICT_SIZE];
    let mut decomp = Box::<DecompressorOxide>::default();
    let flags = inflate_flags::TINFL_FLAG_PARSE_ZLIB_HEADER;

    let mut input = data;
    let mut dict_ofs = 0usize;
    let mut y = 0usize;
    let mut row_pos: Option<usize> = None;
    let mut cur_filter = 0u8;

    loop {
        let (status, in_consumed, out_consumed) = decompress(&mut decomp, input, &mut dict, dict_ofs, flags);
        input = input.get(in_consumed..)?;
        let mut chunk = &dict[dict_ofs..dict_ofs + out_consumed];
        dict_ofs = (dict_ofs + out_consumed) & (TINFL_LZ_DICT_SIZE - 1);

        while !chunk.is_empty() {
            if y == height {
                // Inflated stream exceeds the declared image dimensions.
                return None;
            }
            if let Some(col) = row_pos {
                let take = (stride - col).min(chunk.len());
                let dst = y * stride + col;
                rows[dst..dst + take].copy_from_slice(&chunk[..take]);
                let next_col = col + take;
                chunk = &chunk[take..];
                if next_col == stride {
                    unfilter_completed_row(&mut rows, y, stride, cur_filter, step);
                    y += 1;
                    row_pos = None;
                } else {
                    row_pos = Some(next_col);
                }
            } else {
                cur_filter = chunk[0];
                if cur_filter > 4 {
                    return None;
                }
                chunk = &chunk[1..];
                row_pos = Some(0);
            }
        }

        match status {
            TINFLStatus::Done => {
                return if y == height && row_pos.is_none() { Some(rows) } else { None };
            }
            TINFLStatus::HasMoreOutput => {
                if in_consumed == 0 && out_consumed == 0 {
                    return None;
                }
            }
            _ => return None,
        }
    }
}

/// Decodes [bytes]; `None` for what is not a PNG this decoder reads.
pub fn decode(bytes: &[u8]) -> Option<Image> {
    if bytes.len() < 8 || bytes[..8] != SIGNATURE {
        return None;
    }
    let (mut width, mut height, mut depth, mut color, mut interlace) = (0u32, 0u32, 0u8, 0u8, 0u8);
    let mut palette: Vec<[u8; 4]> = Vec::new();
    let mut transparent: Option<[u16; 3]> = None;
    let mut data = Vec::new();
    let mut at = 8usize;
    while at.saturating_add(8) <= bytes.len() {
        let length = be32(&bytes[at..]) as usize;
        let kind = &bytes[at + 4..at + 8];
        let body_start = at.checked_add(8)?;
        let body_end = body_start.checked_add(length)?;
        let body = bytes.get(body_start..body_end)?;
        match kind {
            b"IHDR" if length >= 13 => {
                (width, height, depth, color, interlace) = (be32(body), be32(&body[4..]), body[8], body[9], body[12]);
            }
            b"PLTE" => palette = body.chunks_exact(3).map(|c| [c[0], c[1], c[2], 255]).collect(),
            b"tRNS" => match color {
                3 => body.iter().zip(palette.iter_mut()).for_each(|(a, p)| p[3] = *a),
                0 if body.len() >= 2 => transparent = Some([u16::from_be_bytes([body[0], body[1]]); 3]),
                2 if body.len() >= 6 => {
                    let s = |i: usize| u16::from_be_bytes([body[i], body[i + 1]]);
                    transparent = Some([s(0), s(2), s(4)]);
                }
                _ => {}
            },
            b"IDAT" => {
                // IHDR comes first. Cap the compressed bytes by the image the header already declared
                // so a chunk cannot allocate an unbounded buffer before inflation.
                if width == 0 || height == 0 || (width as u64) * (height as u64) > (1 << 28) {
                    return None;
                }
                let budget = ((width as u64) * (height as u64) * 8).saturating_add(1024 * 1024) as usize;
                if data.len().saturating_add(body.len()) > budget {
                    return None;
                }
                data.extend_from_slice(body);
            }
            b"IEND" => break,
            _ => {}
        }
        at = body_end.saturating_add(4);
    }
    if width == 0 || height == 0 || interlace != 0 || (width as u64) * (height as u64) > (1 << 28) {
        return None;
    }
    let channels = match color {
        0 | 3 => 1,
        2 => 3,
        4 => 2,
        6 => 4,
        _ => return None,
    };
    let ok_depth = match color {
        0 | 3 => matches!(depth, 1 | 2 | 4 | 8) || (color == 0 && depth == 16),
        _ => matches!(depth, 8 | 16),
    };
    if !ok_depth {
        return None;
    }
    let width_usize = usize::try_from(width).ok()?;
    let height_usize = usize::try_from(height).ok()?;
    let bits = channels * depth as usize;
    let stride_u64 = ((width as u64) * (bits as u64) + 7) / 8;
    let stride = usize::try_from(stride_u64).ok()?;
    let step = ((bits + 7) / 8).max(1);
    let rows = inflate_and_unfilter(&data, stride, height_usize, step)?;
    drop(data);

    let pixel_count = width_usize.checked_mul(height_usize)?;
    let rgba_len = pixel_count.checked_mul(4)?;

    // Fast path: 8-bit RGBA is already exact-sized in `rows` (1x peak memory, len == capacity).
    if color == 6 && depth == 8 {
        debug_assert_eq!(rows.len(), rgba_len);
        debug_assert_eq!(rows.capacity(), rgba_len);
        return Some(Image { width, height, rgba: rows });
    }

    // Fast path: 8-bit RGB without tRNS.
    if color == 2 && depth == 8 && transparent.is_none() {
        let mut rgba = vec![0u8; rgba_len];
        for (src, dst) in rows.chunks_exact(3).zip(rgba.chunks_exact_mut(4)) {
            dst[0] = src[0];
            dst[1] = src[1];
            dst[2] = src[2];
            dst[3] = 255;
        }
        return Some(Image { width, height, rgba });
    }

    // Fast path: 8-bit Grayscale without tRNS.
    if color == 0 && depth == 8 && transparent.is_none() {
        let mut rgba = vec![0u8; rgba_len];
        for (&g, dst) in rows.iter().zip(rgba.chunks_exact_mut(4)) {
            dst[0] = g;
            dst[1] = g;
            dst[2] = g;
            dst[3] = 255;
        }
        return Some(Image { width, height, rgba });
    }

    // Fast path: 8-bit Grayscale + Alpha.
    if color == 4 && depth == 8 {
        let mut rgba = vec![0u8; rgba_len];
        for (src, dst) in rows.chunks_exact(2).zip(rgba.chunks_exact_mut(4)) {
            let g = src[0];
            dst[0] = g;
            dst[1] = g;
            dst[2] = g;
            dst[3] = src[1];
        }
        return Some(Image { width, height, rgba });
    }

    // Fast path: 8-bit Palette (tRNS alpha is already applied to `palette`).
    if color == 3 && depth == 8 {
        let mut rgba = vec![0u8; rgba_len];
        for (&idx, dst) in rows.iter().zip(rgba.chunks_exact_mut(4)) {
            dst.copy_from_slice(palette.get(idx as usize).unwrap_or(&[0, 0, 0, 0]));
        }
        return Some(Image { width, height, rgba });
    }

    let mut rgba = Vec::with_capacity(rgba_len);
    for y in 0..height_usize {
        let row = &rows[y * stride..(y + 1) * stride];
        for x in 0..width_usize {
            // The sample [k] of pixel x: its value at the image's depth and scaled to 8 bits, and its 16-bit value.
            let sample = |k: usize| -> (u8, u16) {
                match depth {
                    8 => (row[x * channels + k], row[x * channels + k] as u16),
                    16 => {
                        let i = (x * channels + k) * 2;
                        (row[i], u16::from_be_bytes([row[i], row[i + 1]]))
                    }
                    d => {
                        let bit = x * d as usize;
                        let v = (row[bit / 8] >> (8 - d as usize - bit % 8)) & ((1u8 << d) - 1);
                        let scaled = if color == 3 { v } else { (v as u16 * 255 / ((1u16 << d) - 1)) as u8 };
                        (scaled, v as u16)
                    }
                }
            };
            let pixel = match color {
                0 => {
                    let (g, raw_sample) = sample(0);
                    [g, g, g, if transparent.is_some_and(|t| t[0] == raw_sample) { 0 } else { 255 }]
                }
                2 => {
                    let (r, g, b) = (sample(0), sample(1), sample(2));
                    let clear = transparent.is_some_and(|t| t == [r.1, g.1, b.1]);
                    [r.0, g.0, b.0, if clear { 0 } else { 255 }]
                }
                3 => *palette.get(sample(0).1 as usize).unwrap_or(&[0, 0, 0, 0]),
                4 => {
                    let (g, a) = (sample(0).0, sample(1).0);
                    [g, g, g, a]
                }
                _ => [sample(0).0, sample(1).0, sample(2).0, sample(3).0],
            };
            rgba.extend_from_slice(&pixel);
        }
    }
    Some(Image { width, height, rgba })
}

#[cfg(test)]
mod tests {
    use super::*;

    /// Simple scalar RFC 2083 Paeth reference.
    fn paeth_ref(a: u8, b: u8, c: u8) -> u8 {
        let (a16, b16, c16) = (a as i16, b as i16, c as i16);
        let p = a16 + b16 - c16;
        let (pa, pb, pc) = ((p - a16).abs(), (p - b16).abs(), (p - c16).abs());
        if pa <= pb && pa <= pc {
            a
        } else if pb <= pc {
            b
        } else {
            c
        }
    }

    /// Simple scalar reference filter (unfiltered rows -> filtered scanlines with filter bytes).
    fn filter_rows_ref(unfiltered: &[u8], stride: usize, height: usize, step: usize, filters: &[u8]) -> Vec<u8> {
        let mut out = Vec::with_capacity((stride + 1) * height);
        for y in 0..height {
            let filter = filters[y];
            out.push(filter);
            let cur = &unfiltered[y * stride..(y + 1) * stride];
            let prev = if y > 0 { &unfiltered[(y - 1) * stride..y * stride] } else { &[][..] };
            for x in 0..stride {
                let a = if x >= step { cur[x - step] } else { 0 };
                let b = if y > 0 { prev[x] } else { 0 };
                let c = if y > 0 && x >= step { prev[x - step] } else { 0 };
                let pred = match filter {
                    0 => 0,
                    1 => a,
                    2 => b,
                    3 => ((a as u16 + b as u16) / 2) as u8,
                    4 => paeth_ref(a, b, c),
                    _ => unreachable!(),
                };
                out.push(cur[x].wrapping_sub(pred));
            }
        }
        out
    }

    /// Simple scalar reference unfilter (filtered scanlines -> unfiltered rows).
    fn unfilter_rows_ref(raw: &[u8], stride: usize, height: usize, step: usize) -> Option<Vec<u8>> {
        if raw.len() < (stride + 1) * height {
            return None;
        }
        let mut rows = vec![0u8; stride * height];
        for y in 0..height {
            let filter = raw[y * (stride + 1)];
            let line = &raw[y * (stride + 1) + 1..(y + 1) * (stride + 1)];
            let (done, rest) = rows.split_at_mut(y * stride);
            let prev = if y > 0 { &done[(y - 1) * stride..] } else { &[][..] };
            let cur = &mut rest[..stride];
            for x in 0..stride {
                let a = if x >= step { cur[x - step] } else { 0 };
                let b = if y > 0 { prev[x] } else { 0 };
                let c = if y > 0 && x >= step { prev[x - step] } else { 0 };
                cur[x] = line[x].wrapping_add(match filter {
                    0 => 0,
                    1 => a,
                    2 => b,
                    3 => ((a as u16 + b as u16) / 2) as u8,
                    4 => paeth_ref(a, b, c),
                    _ => return None,
                });
            }
        }
        Some(rows)
    }

    fn pattern_bytes(len: usize, seed: u64) -> Vec<u8> {
        let mut s = seed ^ 0x9E37_79B9_7F4A_7C15;
        (0..len)
            .map(|_| {
                s = s.wrapping_mul(6364136223846793005).wrapping_add(1442695040888963407);
                (s >> 32) as u8
            })
            .collect()
    }

    /// A PNG of [rows] (filter byte first) at [depth] and [color], stored deflated.
    fn png(width: u32, height: u32, depth: u8, color: u8, rows: &[u8], extra: &[(&[u8; 4], Vec<u8>)]) -> Vec<u8> {
        png_with_interlace(width, height, depth, color, 0, rows, extra)
    }

    fn png_with_interlace(
        width: u32,
        height: u32,
        depth: u8,
        color: u8,
        interlace: u8,
        rows: &[u8],
        extra: &[(&[u8; 4], Vec<u8>)],
    ) -> Vec<u8> {
        fn chunk(out: &mut Vec<u8>, kind: &[u8; 4], body: &[u8]) {
            out.extend((body.len() as u32).to_be_bytes());
            out.extend(kind);
            out.extend(body);
            out.extend(crate::container::crc32(&[&kind[..], body].concat()).to_be_bytes());
        }
        let mut out = SIGNATURE.to_vec();
        let mut ihdr = width.to_be_bytes().to_vec();
        ihdr.extend(height.to_be_bytes());
        ihdr.extend([depth, color, 0, 0, interlace]);
        chunk(&mut out, b"IHDR", &ihdr);
        for (kind, body) in extra {
            chunk(&mut out, kind, body);
        }
        chunk(&mut out, b"IDAT", &miniz_oxide::deflate::compress_to_vec_zlib(rows, 6));
        chunk(&mut out, b"IEND", &[]);
        out
    }

    #[test]
    fn avg_u8_matches_widened_formula_exhaustively() {
        for a in 0..=255u8 {
            for b in 0..=255u8 {
                assert_eq!(avg_u8(a, b), ((a as u16 + b as u16) / 2) as u8, "a={a} b={b}");
            }
        }
    }

    #[test]
    fn paeth_matches_reference_across_domain() {
        let samples: [u8; 16] = [0, 1, 2, 3, 7, 15, 63, 64, 127, 128, 129, 191, 252, 253, 254, 255];
        for &a in &samples {
            for &b in &samples {
                for &c in &samples {
                    assert_eq!(paeth(a, b, c), paeth_ref(a, b, c), "a={a} b={b} c={c}");
                }
            }
        }
        // Exhaustively verify y == 0 (b = c = 0) and x < step (a = c = 0) identities.
        for v in 0..=255u8 {
            assert_eq!(paeth_ref(v, 0, 0), v);
            assert_eq!(paeth_ref(0, v, 0), v);
        }
    }

    #[test]
    fn every_filter_unfilters_to_the_same_pixels() {
        // Two RGBA rows: the first unfiltered, the second Up, Sub, Average and Paeth filtered from the same pixels.
        let first = [10u8, 20, 30, 255, 40, 50, 60, 128];
        let second = [11u8, 22, 33, 200, 44, 55, 66, 100];
        for filter in 0..5u8 {
            let mut line = vec![filter];
            for x in 0..8 {
                let a = if x >= 4 { second[x - 4] } else { 0 };
                let b = first[x];
                let c = if x >= 4 { first[x - 4] } else { 0 };
                let predict = match filter {
                    0 => 0,
                    1 => a,
                    2 => b,
                    3 => ((a as u16 + b as u16) / 2) as u8,
                    _ => paeth_ref(a, b, c),
                };
                line.push(second[x].wrapping_sub(predict));
            }
            let rows = [&[0u8][..], &first, &line].concat();
            let image = decode(&png(2, 2, 8, 6, &rows, &[])).unwrap();
            assert_eq!(image.rgba, [&first[..], &second].concat(), "filter {}", filter);
        }
    }

    #[test]
    fn streaming_unfilter_matches_scalar_reference_for_all_steps_and_filters() {
        // Cover steps 1, 2, 3, 4, 6, 8 across widths 1, 2, 5, 17 and multi-row images,
        // including y == 0 with every filter type (0..5) and mixed per-row filters.
        for &step in &[1usize, 2, 3, 4, 6, 8] {
            for &width in &[1usize, 2, 5, 17] {
                let stride = width * step;
                let height = 7usize;
                let pixels = pattern_bytes(stride * height, (step as u64) * 100 + width as u64);

                // Every uniform filter (including y == 0 with Up, Average, Paeth).
                for filter in 0..5u8 {
                    let filters = vec![filter; height];
                    let filtered = filter_rows_ref(&pixels, stride, height, step, &filters);
                    let expected = unfilter_rows_ref(&filtered, stride, height, step).unwrap();
                    assert_eq!(expected, pixels);

                    let compressed = miniz_oxide::deflate::compress_to_vec_zlib(&filtered, 6);
                    let out = inflate_and_unfilter(&compressed, stride, height, step).unwrap();
                    assert_eq!(out.len(), out.capacity());
                    assert_eq!(out, expected, "step={step} width={width} filter={filter}");
                }

                // Mixed filters per row, rotating which filter is on y == 0.
                for start_filter in 0..5u8 {
                    let filters: Vec<u8> = (0..height).map(|y| (start_filter + y as u8) % 5).collect();
                    let filtered = filter_rows_ref(&pixels, stride, height, step, &filters);
                    let expected = unfilter_rows_ref(&filtered, stride, height, step).unwrap();
                    let compressed = miniz_oxide::deflate::compress_to_vec_zlib(&filtered, 6);
                    let out = inflate_and_unfilter(&compressed, stride, height, step).unwrap();
                    assert_eq!(out.len(), out.capacity());
                    assert_eq!(out, expected, "step={step} width={width} start={start_filter}");
                }
            }
        }
    }

    #[test]
    fn rgba8_exact_capacity_for_incompressible_semi_compressible_and_wide_images() {
        // Incompressible 64x64 RGBA8 (random pattern).
        let pixels = pattern_bytes(64 * 64 * 4, 0xCAFE_BABE);
        let filters: Vec<u8> = (0..64).map(|y| (y % 5) as u8).collect();
        let filtered = filter_rows_ref(&pixels, 64 * 4, 64, 4, &filters);
        let img = decode(&png(64, 64, 8, 6, &filtered, &[])).unwrap();
        assert_eq!(img.rgba.len(), img.rgba.capacity(), "incompressible RGBA8 must not overshoot capacity");
        assert_eq!(img.rgba, pixels);

        // Semi-compressible 128x128 RGBA8 (~0.45x compressed ratio, where Vec::resize doubling overshoots ~1.8x).
        let mut semi = vec![0u8; 128 * 128 * 4];
        let noise = pattern_bytes(128 * 128 * 2, 0x1234_5678);
        for (i, px) in semi.chunks_exact_mut(4).enumerate() {
            px[0] = noise[i * 2];
            px[1] = noise[i * 2 + 1];
            px[2] = (i & 0xF) as u8;
            px[3] = 255;
        }
        let filters128: Vec<u8> = (0..128).map(|y| ((y + 3) % 5) as u8).collect();
        let filtered128 = filter_rows_ref(&semi, 128 * 4, 128, 4, &filters128);
        let img128 = decode(&png(128, 128, 8, 6, &filtered128, &[])).unwrap();
        assert_eq!(img128.rgba.len(), img128.rgba.capacity(), "semi-compressible RGBA8 must not overshoot capacity");
        assert_eq!(img128.rgba, semi);

        // Single scanline wider than the 32 KiB inflate window (9000 * 4 = 36,000 bytes/row).
        let wide_w = 9000u32;
        let wide_h = 2u32;
        let wide_pixels = pattern_bytes(wide_w as usize * wide_h as usize * 4, 0xDEAD_BEEF);
        let wide_filtered = filter_rows_ref(&wide_pixels, wide_w as usize * 4, wide_h as usize, 4, &[4, 4]);
        let wide_img = decode(&png(wide_w, wide_h, 8, 6, &wide_filtered, &[])).unwrap();
        assert_eq!(wide_img.rgba.len(), wide_img.rgba.capacity());
        assert_eq!(wide_img.rgba, wide_pixels);

        // Exact 32 KiB inflated stream boundary (1023 + 1 filter byte) * 32 rows == 32,768 bytes.
        let exact32k_pixels = pattern_bytes(1023 * 32, 0x55AA_55AA);
        let exact32k_filtered = filter_rows_ref(&exact32k_pixels, 1023, 32, 1, &[4; 32]);
        assert_eq!(exact32k_filtered.len(), TINFL_LZ_DICT_SIZE);
        let exact32k_img = decode(&png(1023, 32, 8, 0, &exact32k_filtered, &[])).unwrap();
        let expected_exact32k: Vec<u8> = exact32k_pixels.iter().flat_map(|&g| [g, g, g, 255]).collect();
        assert_eq!(exact32k_img.rgba, expected_exact32k);

        // 1 extra trailing byte past the exact 32 KiB boundary must be rejected.
        let mut over32k = exact32k_filtered;
        over32k.push(0);
        assert!(decode(&png(1023, 32, 8, 0, &over32k, &[])).is_none());
    }

    #[test]
    fn decode_all_8bit_color_types_and_filters_matches_reference() {
        // (color, step): Gray8 (0,1), GrayAlpha8 (4,2), RGB8 (2,3), RGBA8 (6,4)
        for &(color, step) in &[(0u8, 1usize), (4, 2), (2, 3), (6, 4)] {
            for &width in &[1u32, 2, 7, 13] {
                let height = 6u32;
                let stride = width as usize * step;
                let raw_pixels = pattern_bytes(stride * height as usize, (color as u64) * 31 + width as u64);
                let expected_rgba: Vec<u8> = match color {
                    0 => raw_pixels.iter().flat_map(|&g| [g, g, g, 255]).collect(),
                    4 => raw_pixels.chunks_exact(2).flat_map(|p| [p[0], p[0], p[0], p[1]]).collect(),
                    2 => raw_pixels.chunks_exact(3).flat_map(|p| [p[0], p[1], p[2], 255]).collect(),
                    6 => raw_pixels.clone(),
                    _ => unreachable!(),
                };
                for first_filter in 0..5u8 {
                    let filters: Vec<u8> = (0..height as usize)
                        .map(|y| (first_filter + y as u8) % 5)
                        .collect();
                    let filtered = filter_rows_ref(&raw_pixels, stride, height as usize, step, &filters);
                    let encoded = png(width, height, 8, color, &filtered, &[]);
                    let decoded = decode(&encoded).unwrap();
                    assert_eq!(decoded.width, width);
                    assert_eq!(decoded.height, height);
                    assert_eq!(
                        decoded.rgba, expected_rgba,
                        "color={color} width={width} first_filter={first_filter}"
                    );
                }
            }
        }
    }

    #[test]
    fn sub_byte_and_16bit_depths_with_trns_and_palette() {
        // 1-bit grayscale (5 pixels -> stride 1 with 3 padding bits), 2 rows with Paeth on row 0 and Average on row 1.
        let gray1_pixels = [0b1011_0000u8, 0b0100_1000u8];
        let gray1_filtered = filter_rows_ref(&gray1_pixels, 1, 2, 1, &[4, 3]);
        let img = decode(&png(5, 2, 1, 0, &gray1_filtered, &[])).unwrap();
        assert_eq!(
            img.rgba,
            [
                255, 255, 255, 255, 0, 0, 0, 255, 255, 255, 255, 255, 255, 255, 255, 255, 0, 0, 0, 255, // row 0
                0, 0, 0, 255, 255, 255, 255, 255, 0, 0, 0, 255, 0, 0, 0, 255, 255, 255, 255, 255, // row 1
            ]
        );

        // 4-bit grayscale with tRNS on value 5 (scaled = 5*255/15 = 85).
        let gray4 = filter_rows_ref(&[0x05u8, 0xF0], 2, 1, 1, &[1]);
        let img = decode(&png(3, 1, 4, 0, &gray4, &[(b"tRNS", vec![0, 5])])).unwrap();
        assert_eq!(img.rgba, [0, 0, 0, 255, 85, 85, 85, 0, 255, 255, 255, 255]);

        // 8-bit grayscale with tRNS.
        let gray8 = filter_rows_ref(&[10, 20, 30, 20], 2, 2, 1, &[2, 4]);
        let img = decode(&png(2, 2, 8, 0, &gray8, &[(b"tRNS", vec![0, 20])])).unwrap();
        assert_eq!(
            img.rgba,
            [10, 10, 10, 255, 20, 20, 20, 0, 30, 30, 30, 255, 20, 20, 20, 0]
        );

        // 8-bit RGB with tRNS (must bypass non-tRNS fast path and clear matching pixel).
        let rgb8 = filter_rows_ref(&[1, 2, 3, 4, 5, 6, 7, 8, 9, 4, 5, 6], 6, 2, 3, &[3, 4]);
        let img = decode(&png(2, 2, 8, 2, &rgb8, &[(b"tRNS", vec![0, 4, 0, 5, 0, 6])])).unwrap();
        assert_eq!(img.rgba, [1, 2, 3, 255, 4, 5, 6, 0, 7, 8, 9, 255, 4, 5, 6, 0]);

        // 8-bit Palette with tRNS and out-of-range palette index fallback to transparent black.
        let pal8 = filter_rows_ref(&[0, 1, 2, 9], 2, 2, 1, &[1, 4]);
        let img = decode(&png(
            2,
            2,
            8,
            3,
            &pal8,
            &[(b"PLTE", vec![10, 20, 30, 40, 50, 60, 70, 80, 90]), (b"tRNS", vec![255, 128])],
        ))
        .unwrap();
        assert_eq!(img.rgba, [10, 20, 30, 255, 40, 50, 60, 128, 70, 80, 90, 255, 0, 0, 0, 0]);

        // 16-bit RGBA (step = 8) across 2 rows with Paeth.
        let rgba16 = [
            10, 1, 20, 2, 30, 3, 40, 4, 50, 5, 60, 6, 70, 7, 80, 8, // row 0
            90, 9, 100, 10, 110, 11, 120, 12, 130, 13, 140, 14, 150, 15, 160, 16, // row 1
        ];
        let rgba16_filtered = filter_rows_ref(&rgba16, 16, 2, 8, &[1, 4]);
        let img = decode(&png(2, 2, 16, 6, &rgba16_filtered, &[])).unwrap();
        assert_eq!(img.rgba, [10, 20, 30, 40, 50, 60, 70, 80, 90, 100, 110, 120, 130, 140, 150, 160]);

        // 16-bit RGB (step = 6) with tRNS matching full 16-bit sample.
        let rgb16 = [1, 2, 3, 4, 5, 6, 1, 99, 3, 4, 5, 6];
        let rgb16_filtered = filter_rows_ref(&rgb16, 12, 1, 6, &[1]);
        let img = decode(&png(2, 1, 16, 2, &rgb16_filtered, &[(b"tRNS", vec![1, 2, 3, 4, 5, 6])])).unwrap();
        assert_eq!(img.rgba, [1, 3, 5, 0, 1, 3, 5, 255]);

        // 16-bit GrayAlpha (step = 4).
        let ga16 = [11, 22, 33, 44, 55, 66, 77, 88];
        let ga16_filtered = filter_rows_ref(&ga16, 4, 2, 4, &[3, 4]);
        let img = decode(&png(1, 2, 16, 4, &ga16_filtered, &[])).unwrap();
        assert_eq!(img.rgba, [11, 11, 11, 33, 55, 55, 55, 77]);
    }

    #[test]
    fn palettes_gray_and_rgb_become_rgba() {
        // A 2-bit palette with a transparent entry.
        let image = decode(&png(2, 1, 2, 3, &[0, 0b0001_0000], &[(b"PLTE", vec![1, 2, 3, 4, 5, 6]), (b"tRNS", vec![255, 0])])).unwrap();
        assert_eq!(image.rgba, [1, 2, 3, 255, 4, 5, 6, 0]);
        let gray = decode(&png(1, 1, 8, 4, &[0, 100, 50], &[])).unwrap();
        assert_eq!(gray.rgba, [100, 100, 100, 50]);
        let rgb = decode(&png(1, 1, 16, 2, &[0, 1, 2, 3, 4, 5, 6], &[])).unwrap();
        assert_eq!(rgb.rgba, [1, 3, 5, 255]);
        assert!(decode(b"not a png").is_none());
    }

    #[test]
    fn rejects_invalid_interlaced_and_oversized_inputs() {
        // Invalid filter byte (5).
        assert!(decode(&png(1, 1, 8, 6, &[5, 1, 2, 3, 4], &[])).is_none());
        // Interlaced PNG (interlace == 1).
        assert!(decode(&png_with_interlace(1, 1, 8, 6, 1, &[0, 1, 2, 3, 4], &[])).is_none());
        // Invalid depth for RGB (4-bit).
        assert!(decode(&png(1, 1, 4, 2, &[0, 0, 0], &[])).is_none());
        // Invalid depth for Palette (16-bit).
        assert!(decode(&png(1, 1, 16, 3, &[0, 0, 0], &[])).is_none());
        // Invalid color type (1).
        assert!(decode(&png(1, 1, 8, 1, &[0, 0], &[])).is_none());
        // Zero dimensions.
        assert!(decode(&png(0, 1, 8, 6, &[], &[])).is_none());
        assert!(decode(&png(1, 0, 8, 6, &[], &[])).is_none());
        // Pixel count > 1 << 28.
        assert!(decode(&png(65536, 4097, 8, 6, &[], &[])).is_none());
        // Huge declared dimensions with tiny IDAT (must be rejected before allocating pixel buffer).
        assert!(decode(&png(16384, 16384, 8, 6, &[0, 1, 2, 3, 4], &[])).is_none());
        // Truncated scanline payload.
        assert!(decode(&png(2, 2, 8, 6, &[0, 1, 2, 3, 4], &[])).is_none());
    }

    #[test]
    fn inflated_idat_cannot_exceed_the_image() {
        // A 1x1 header whose IDAT inflates far past one scanline. The decoder must refuse it.
        let compressed = miniz_oxide::deflate::compress_to_vec_zlib(&vec![0u8; 64 * 1024], 9);
        let mut bytes = SIGNATURE.to_vec();
        let mut ihdr = 1u32.to_be_bytes().to_vec();
        ihdr.extend(1u32.to_be_bytes());
        ihdr.extend([8, 6, 0, 0, 0]);
        fn chunk(out: &mut Vec<u8>, kind: &[u8; 4], body: &[u8]) {
            out.extend((body.len() as u32).to_be_bytes());
            out.extend(kind);
            out.extend(body);
            out.extend(crate::container::crc32(&[&kind[..], body].concat()).to_be_bytes());
        }
        chunk(&mut bytes, b"IHDR", &ihdr);
        chunk(&mut bytes, b"IDAT", &compressed);
        chunk(&mut bytes, b"IEND", &[]);
        assert!(decode(&bytes).is_none());
    }
}
