//! The version 2 container and its records, on files assembled here chunk by chunk.

use crate::container::{crc32, f16_to_f32, DEFLATE, HAS_CRC, REQUIRED, ZSTD};
use crate::rig::*;

/// A chunk payload under construction; arrays align relative to its start.
#[derive(Default, Clone)]
struct W(Vec<u8>);

impl W {
    fn u8(mut self, v: u8) -> Self {
        self.0.push(v);
        self
    }
    fn u16(mut self, v: u16) -> Self {
        self.0.extend(v.to_le_bytes());
        self
    }
    fn u32(mut self, v: u32) -> Self {
        self.0.extend(v.to_le_bytes());
        self
    }
    fn i32(self, v: i32) -> Self {
        self.u32(v as u32)
    }
    fn f32(mut self, v: f32) -> Self {
        self.0.extend(v.to_le_bytes());
        self
    }
    fn array(mut self, codec: u8, count: u32, elements: &[u8]) -> Self {
        while self.0.len() % 4 != 0 {
            self.0.push(0);
        }
        self.0.extend([codec, 0, 0, 0]);
        self.u32(count).raw(elements)
    }
    fn floats(self, v: &[f32]) -> Self {
        let bytes: Vec<u8> = v.iter().flat_map(|f| f.to_le_bytes()).collect();
        self.array(0, v.len() as u32, &bytes)
    }
    fn raw(mut self, v: &[u8]) -> Self {
        self.0.extend(v);
        self
    }
}

struct C {
    tag: &'static str,
    version: u16,
    flags: u16,
    data: Vec<u8>,
}

fn chunk(tag: &'static str, data: W) -> C {
    C { tag, version: 1, flags: REQUIRED | HAS_CRC, data: data.0 }
}

fn strings(list: &[&str]) -> W {
    let mut w = W::default().u32(list.len() as u32);
    let mut at = 0;
    w = w.u32(0);
    for s in list {
        at += s.len() as u32;
        w = w.u32(at);
    }
    for s in list {
        w = w.raw(s.as_bytes());
    }
    w
}

/// One mesh "M" (a triangle) under no deformer, one parameter "A".
fn core() -> Vec<C> {
    vec![
        chunk("STRS", strings(&["A", "M"])),
        chunk("CANV", W::default().f32(100.0).f32(80.0).f32(0.0).f32(0.0).f32(-1.0)),
        chunk("PARM", W::default().u32(1).u32(0).u32(0).f32(-1.0).f32(1.0).f32(0.0).u8(0)),
        chunk("DEFM", W::default().u32(0)),
        chunk("PART", W::default().u32(0)),
        chunk("MESH", mesh(W::default().floats(&[0.0, 0.0, 10.0, 0.0, 0.0, 10.0]))),
        chunk("DRAW", W::default().i32(-1).i32(500).u8(0).u8(0).u32(1).u8(1).u32(0)),
    ]
}

/// The mesh table with [positions] already encoded as an array.
fn mesh(positions: W) -> W {
    let head = W::default().u32(1).u32(1).u32(1).i32(-1).u8(0).u8(0).u32(0).u8(4 | 8).i32(-1);
    let positions_bytes = positions.0;
    // Splice the positions array in at its aligned place within this payload.
    let mut w = head;
    while w.0.len() % 4 != 0 {
        w.0.push(0);
    }
    w = w.raw(&positions_bytes);
    w.floats(&[0.0, 0.0, 1.0, 0.0, 0.0, 1.0])
        .array(16, 3, &[0, 0, 1, 0, 2, 0])
        .u16(0xFFFF)
        .u8(0)
        .f32(500.0)
        .f32(1.0)
        .f32(1.0).f32(1.0).f32(1.0)
        .f32(0.0).f32(0.0).f32(0.0)
        .u16(0)
}

fn zlib(data: &[u8]) -> Vec<u8> {
    miniz_oxide::deflate::compress_to_vec_zlib(data, 6)
}

fn zstd(data: &[u8]) -> Vec<u8> {
    ruzstd::encoding::compress_to_vec(data, ruzstd::encoding::CompressionLevel::Fastest)
}

/// A version 2 file of [chunks], each compressed as its flags say.
fn file(chunks: &[C]) -> Vec<u8> {
    let mut out = b"P2LRT\0\0\0".to_vec();
    out.extend(2u16.to_le_bytes());
    out.extend(0u16.to_le_bytes());
    out.extend(0u32.to_le_bytes());
    out.extend((chunks.len() as u32).to_le_bytes());
    out.extend(32u32.to_le_bytes());
    out.extend([0; 8]);
    let table = out.len();
    out.resize(table + chunks.len() * 40, 0);
    for (i, c) in chunks.iter().enumerate() {
        let stored = match (c.flags >> 2) & 3 {
            DEFLATE => zlib(&c.data),
            ZSTD => zstd(&c.data),
            _ => c.data.clone(),
        };
        while out.len() % 16 != 0 {
            out.push(0);
        }
        let at = table + i * 40;
        let mut entry = c.tag.as_bytes().to_vec();
        entry.extend(c.version.to_le_bytes());
        entry.extend(c.flags.to_le_bytes());
        entry.extend((out.len() as u64).to_le_bytes());
        entry.extend((stored.len() as u64).to_le_bytes());
        entry.extend((c.data.len() as u64).to_le_bytes());
        entry.extend(if c.flags & HAS_CRC != 0 { crc32(&stored) } else { 0 }.to_le_bytes());
        entry.extend([0; 4]);
        out[at..at + 40].copy_from_slice(&entry);
        out.extend(stored);
    }
    out
}

fn read(chunks: &[C]) -> Result<Rig> {
    Rig::read_with(&file(chunks), true)
}

fn error(chunks: &[C]) -> String {
    read(chunks).err().expect("the file should be rejected").0
}

fn with(mut chunks: Vec<C>, tag: &str, f: impl FnOnce(&mut C)) -> Vec<C> {
    f(chunks.iter_mut().find(|c| c.tag == tag).unwrap());
    chunks
}

#[test]
fn a_minimal_file_reads_its_core_chunks() {
    let rig = read(&core()).unwrap();
    assert_eq!(rig.canvas.width, 100.0);
    assert_eq!(rig.canvas.pixels_per_unit, None);
    assert_eq!(rig.parameters[0].id, "A");
    assert_eq!(rig.meshes[0].id, "M");
    assert_eq!(rig.meshes[0].geometry.as_ref().unwrap().indices, vec![0, 1, 2]);
    assert_eq!(rig.meshes[0].geometry.as_ref().unwrap().positions, vec![0.0, 0.0, 10.0, 0.0, 0.0, 10.0]);
    assert!(rig.textures.is_empty() && rig.glues.is_empty() && rig.gui.is_none() && rig.meta.is_empty());
}

#[test]
fn compressed_chunks_read_as_the_same_rig() {
    let plain = read(&core()).unwrap();
    for method in [DEFLATE, ZSTD] {
        let chunks: Vec<C> = core().into_iter().map(|c| C { flags: c.flags | method << 2, ..c }).collect();
        assert_eq!(read(&chunks).unwrap(), plain);
    }
}

#[test]
fn unknown_chunks_are_skipped_unless_required() {
    let mut chunks = core();
    chunks.push(C { tag: "XTRA", version: 1, flags: 0, data: vec![1, 2, 3] });
    chunks.push(C { tag: "lab0", version: 7, flags: HAS_CRC, data: vec![] });
    assert_eq!(read(&chunks).unwrap(), read(&core()).unwrap());
    chunks.push(C { tag: "XREQ", version: 1, flags: REQUIRED, data: vec![] });
    assert!(error(&chunks).contains("requires feature XREQ"));
    // A newer version of a known chunk is as unknown as a new tag.
    let newer = with(core(), "CANV", |c| c.version = 2);
    assert!(error(&newer).contains("requires feature CANV version 2"));
    let mut optional = core();
    optional.push(C { tag: "META", version: 9, flags: 0, data: vec![9] });
    assert!(read(&optional).unwrap().meta.is_empty());
}

#[test]
fn core_chunks_must_be_present_once() {
    let missing: Vec<C> = core().into_iter().filter(|c| c.tag != "DRAW").collect();
    assert!(error(&missing).contains("Missing chunk DRAW"));
    let mut twice = core();
    twice.push(chunk("CANV", W::default().f32(1.0).f32(1.0).f32(0.0).f32(0.0).f32(-1.0)));
    assert!(error(&twice).contains("appears twice"));
}

#[test]
fn records_must_fill_their_chunk_exactly() {
    let long = with(core(), "CANV", |c| c.data.push(0));
    assert!(error(&long).contains("Chunk CANV has 1 bytes"));
    let short = with(core(), "CANV", |c| {
        c.data.pop();
    });
    assert!(error(&short).contains("Truncated"));
}

#[test]
fn the_table_rejects_misplaced_chunks() {
    let good = file(&core());
    let patch = |f: &dyn Fn(&mut Vec<u8>)| {
        let mut bytes = good.clone();
        f(&mut bytes);
        Rig::read(&bytes).err().expect("rejected").0
    };
    let offset_of = |bytes: &[u8], i: usize| u64::from_le_bytes(bytes[32 + i * 40 + 8..32 + i * 40 + 16].try_into().unwrap());
    let set_offset = |bytes: &mut Vec<u8>, i: usize, v: u64| bytes[32 + i * 40 + 8..32 + i * 40 + 16].copy_from_slice(&v.to_le_bytes());
    assert!(patch(&|b| { let o = offset_of(b, 1); set_offset(b, 1, o + 4) }).contains("aligned"));
    assert!(patch(&|b| { let o = offset_of(b, 0); set_offset(b, 1, o) }).contains("overlaps"));
    assert!(patch(&|b| set_offset(b, 6, 1 << 40)).contains("outside the file"));
    assert!(patch(&|b| b.extend([0; 16])).contains("Trailing bytes"));
    assert!(patch(&|b| b.push(1)).contains("Trailing bytes"));
    assert!(patch(&|b| b[20] = 40).contains("must follow the header"));
    assert!(patch(&|b| b[16] = 200).contains("Truncated chunk table"));
    assert!(patch(&|b| b[32] = b'-').contains("Invalid chunk tag"));
    assert!(patch(&|b| { b[8] = 3; }).contains("Unsupported .p2lrt version 3"));
    // A byte flipped inside a chunk fails its CRC when asked to check, and reads otherwise.
    let mut flipped = good.clone();
    let canvas = offset_of(&flipped, 1) as usize;
    flipped[canvas] ^= 0x40;
    assert!(Rig::read_with(&flipped, true).err().unwrap().0.contains("fails its CRC"));
    assert!(Rig::read_with(&flipped, false).is_ok());
}

#[test]
fn compression_lengths_and_methods_are_checked() {
    let mut chunks = core();
    chunks[1].flags |= DEFLATE << 2;
    let mut bytes = file(&chunks);
    let raw = 32 + 40 + 24;
    bytes[raw] += 1;
    assert!(Rig::read(&bytes).err().unwrap().0.contains("decompresses to"));
    let mut reserved = file(&core());
    reserved[32 + 40 + 6] |= 3 << 2;
    assert!(Rig::read(&reserved).err().unwrap().0.contains("unknown compression"));
    let mut uneven = file(&core());
    uneven[32 + 40 + 24] += 1;
    assert!(Rig::read(&uneven).err().unwrap().0.contains("lengths differ"));
}

#[test]
fn arrays_decode_every_codec() {
    // Half floats for the positions: 0, 0.5, 10, -2, 65504 (the largest), and the smallest subnormal.
    let halves: [u16; 6] = [0x0000, 0x3800, 0x4900, 0xC000, 0x7BFF, 0x0001];
    let bytes: Vec<u8> = halves.iter().flat_map(|h| h.to_le_bytes()).collect();
    let rig = read(&with(core(), "MESH", |c| c.data = mesh(W::default().array(1, 6, &bytes)).0)).unwrap();
    assert_eq!(rig.meshes[0].geometry.as_ref().unwrap().positions, vec![0.0, 0.5, 10.0, -2.0, 65504.0, 2f32.powi(-24)]);
    let unorm: Vec<u8> = [0u16, 65535, 32768, 0, 0, 65535].iter().flat_map(|h| h.to_le_bytes()).collect();
    let rig = read(&with(core(), "MESH", |c| c.data = mesh(W::default().array(2, 6, &unorm)).0)).unwrap();
    assert_eq!(rig.meshes[0].geometry.as_ref().unwrap().positions[1], 1.0);
    // Infinity is no more allowed as a half than as a float; nor is a codec meant for indices.
    let infinite: Vec<u8> = [0x7C00u16; 6].iter().flat_map(|h| h.to_le_bytes()).collect();
    assert!(error(&with(core(), "MESH", |c| c.data = mesh(W::default().array(1, 6, &infinite)).0)).contains("Non-finite"));
    assert!(error(&with(core(), "MESH", |c| c.data = mesh(W::default().array(16, 6, &infinite)).0)).contains("codec 16"));
    assert_eq!(f16_to_f32(0xBC00), -1.0);
}

#[test]
fn array_padding_must_be_zero() {
    // The parameter table ends unaligned, so a glue table after it would pad; here the mesh table's first
    // array is preceded by padding, which must be zero.
    let chunks = with(core(), "MESH", |c| {
        let at = 4 * 4 + 1 + 1 + 4 + 1 + 4;
        assert_eq!(c.data[at], 0);
        c.data[at] = 7;
    });
    assert!(error(&chunks).contains("Non-zero padding"));
}

#[test]
fn texture_pages_carry_their_kind() {
    let mut chunks = core();
    chunks[0] = chunk("STRS", strings(&["A", "M", "page1.png"]));
    chunks.push(chunk(
        "TEXR",
        W::default().u32(3).u8(0).u32(4).u32(4).array(32, 3, &[1, 2, 3]).u8(1).u32(8).u32(8).array(32, 2, &[9, 9]).u8(2).u32(16).u32(16).u32(2),
    ));
    let rig = read(&chunks).unwrap();
    assert_eq!(rig.textures.iter().map(|t| t.kind).collect::<Vec<_>>(), vec![TextureKind::Png, TextureKind::Ktx2, TextureKind::External]);
    assert_eq!(rig.textures[0].data, vec![1, 2, 3]);
    assert_eq!(rig.textures[2].uri, "page1.png");
    assert!(rig.textures[2].data.is_empty());
}

#[test]
fn the_parameter_panel_and_information_read_back() {
    let mut chunks = core();
    chunks[0] = chunk("STRS", strings(&["A", "M", "G", "Face", "generator", "test"]));
    let node = |w: W, kind: u8, label: u8, parameter: i32, id: u32, name: u32, argb: u32, children: u32| {
        w.u8(kind).u8(1).u8(label).u8(0).i32(parameter).u32(id).u32(name).u32(u32::MAX).u32(argb).u32(children)
    };
    let gui = W::default().u32(1).u32(0).floats(&[-1.0, 0.0, 1.0]).u32(1).u32(0).u32(0).u32(2);
    let gui = node(gui, 1, 2, -1, 2, 3, 0xFF00FF00, 1);
    let gui = node(gui, 0, 0, 0, u32::MAX, u32::MAX, 0, 0);
    chunks.push(C { flags: HAS_CRC, ..chunk("PGUI", gui.clone()) });
    chunks.push(C { flags: 0, ..chunk("META", W::default().u32(1).u32(4).u32(5)) });
    let rig = read(&chunks).unwrap();
    let g = rig.gui.unwrap();
    assert_eq!(g.snaps, vec![(0, vec![-1.0, 0.0, 1.0])]);
    assert_eq!(g.joysticks, vec![(0, 0)]);
    assert_eq!(g.nodes[0].label, GuiLabel::Custom(0xFF00FF00));
    assert_eq!((g.nodes[0].name.as_str(), g.nodes[0].children, g.nodes[1].parameter), ("Face", 1, Some(0)));
    assert_eq!(rig.meta, vec![("generator".to_string(), "test".to_string())]);
    // A group that claims more children than follow it is rejected.
    let mut broken = gui.0.clone();
    let children = broken.len() - 28 - 4;
    broken[children] = 2;
    chunks.retain(|c| c.tag != "PGUI");
    chunks.push(C { flags: 0, ..chunk("PGUI", W(broken)) });
    assert!(error(&chunks).contains("missing children"));
}

#[test]
fn a_pose_switches_parts_and_fades_their_meshes() {
    use crate::pose::PosePlayer;
    // Two parts: the first holds the mesh, the second nothing; one pose group switching between them.
    let part = |w: W, mesh: bool| {
        let w = w.u32(0).u32(0).u8(1).u8(0).i32(500);
        let w = if mesh { w.u32(1).u8(1).u32(0) } else { w.u32(0) };
        w.u8(0).u8(0).u8(0).u32(0).u32(0).u8(0).f32(1.0).f32(1.0).f32(1.0).f32(1.0).f32(0.0).f32(0.0).f32(0.0).u16(0)
    };
    let mut chunks = with(core(), "PART", |c| c.data = part(part(W::default().u32(2), true), false).0);
    chunks.push(C { flags: 0, ..chunk("POSE", W::default().f32(0.5).u32(1).u32(2).u32(0).u32(0).u32(1).u32(0)) });
    let rig = read(&chunks).unwrap();
    assert_eq!(rig.poses.len(), 1);
    assert_eq!(rig.pose_fade_in, 0.5);
    let mut evaluator = crate::eval::Evaluator::new();
    let mut poses = PosePlayer::new(&rig);
    let opacity = |poses: &PosePlayer, evaluator: &mut crate::eval::Evaluator| {
        evaluator.evaluate(&rig, &[0.0]);
        poses.apply(&rig, &mut evaluator.pose);
        evaluator.pose.opacity[0]
    };
    // The first part shows: its mesh draws at full opacity.
    assert_eq!(opacity(&poses, &mut evaluator), 1.0);
    assert!(poses.show(&rig, 0, 1));
    assert!(!poses.show(&rig, 0, 2));
    poses.update(&rig, 0.1);
    let fading = opacity(&poses, &mut evaluator);
    assert!(fading < 1.0 && fading > 0.0, "{}", fading);
    for _ in 0..10 {
        poses.update(&rig, 0.1);
    }
    assert_eq!(opacity(&poses, &mut evaluator), 0.0);
    assert_eq!(poses.part_opacity(1), 1.0);
    assert_eq!(poses.shown(0), Some(1));
}

#[test]
fn expressions_hit_areas_and_user_data_read_back_and_work() {
    use crate::expression::{apply, Blend, Expression, ExpressionPlayer};
    let mut chunks = core();
    chunks[0] = chunk("STRS", strings(&["A", "M", "smile", "Smile", "HitAreaHead", "Head", "{\"tag\":1}"]));
    chunks.push(C { flags: 0, ..chunk("EXPR", W::default().u32(1).u32(2).u32(3).f32(0.5).f32(1.0).u32(1).u32(0).u8(2).f32(0.75)) });
    chunks.push(C { flags: 0, ..chunk("HITA", W::default().u32(1).u32(4).u32(5).u32(1).u32(0)) });
    chunks.push(C { flags: 0, ..chunk("UDAT", W::default().u32(1).u8(0).u32(0).u32(6)) });
    let mut rig = read(&chunks).unwrap();
    let e = &rig.expressions[0];
    assert_eq!((e.id.as_str(), e.fade_in, e.fade_out), ("smile", 0.5, 1.0));
    assert_eq!(e.parameters, vec![(0, Blend::Overwrite, 0.75)]);
    assert_eq!(rig.hit_areas, vec![("HitAreaHead".to_string(), "Head".to_string(), vec![0])]);
    assert_eq!(rig.user_data, vec![(0, "{\"tag\":1}".to_string())]);

    // The triangle (0, 0), (10, 0), (0, 10) is the head: inside it hits, beside it does not.
    let mut evaluator = crate::eval::Evaluator::new();
    let pose = evaluator.evaluate(&rig, &[0.0]);
    assert_eq!(crate::eval::hit_area_at(&rig, pose, 2.0, 2.0), Some(0));
    assert_eq!(crate::eval::hit_area_at(&rig, pose, 9.0, 9.0), None);

    // Each blend at full weight over 0.8: add 0.5, multiply by 0.5, overwrite with 0.5.
    let with = |blend, value| Expression { id: "x".into(), name: "x".into(), fade_in: 0.5, fade_out: 0.5, parameters: vec![(0, blend, value)] };
    for (blend, want) in [(Blend::Add, 1.3), (Blend::Multiply, 0.4), (Blend::Overwrite, 0.5)] {
        let mut values = [0.8f32];
        apply(&with(blend, 0.5), 1.0, &mut values);
        assert!((values[0] - want).abs() < 1e-6, "{:?}", blend);
    }
    // Fading in, switching (the first fades out as the second fades in) and stopping.
    rig.expressions = vec![with(Blend::Add, 1.0), with(Blend::Add, -1.0)];
    let mut player = ExpressionPlayer::new();
    let step = |player: &mut ExpressionPlayer, rig: &Rig, dt: f32| { let mut v = [0.0f32]; player.update(rig, dt, &mut v); v[0] };
    player.play(&rig, Some(0));
    assert!(step(&mut player, &rig, 0.25) > 0.4);
    assert!(step(&mut player, &rig, 0.25) > 0.999);
    player.play(&rig, Some(1));
    assert!(step(&mut player, &rig, 0.25).abs() < 0.01);
    assert!((step(&mut player, &rig, 0.5) + 1.0).abs() < 1e-3);
    player.play(&rig, None);
    assert!(step(&mut player, &rig, 1.0).abs() < 1e-6);
    assert_eq!(player.playing(), None);
}

/// A one-clip CLIP chunk: clip "c" (string 2), looping over a second, holding parameter A at 0.5.
fn one_clip() -> C {
    C { flags: 0, ..chunk("CLIP", W::default().u32(1).u32(2).u32(2).u32(2).f32(1.0).f32(30.0).u8(1).f32(-1.0).f32(-1.0)
        .u32(1).u32(0).f32(0.0).f32(0.5).u32(1).u8(0).f32(1.0).f32(0.5)) }
}

#[test]
fn clip_extensions_read_back_events_target_curves_and_fades() {
    let mut chunks = core();
    chunks[0] = chunk("STRS", strings(&["A", "M", "c", "hello", "bye"]));
    chunks.push(one_clip());
    // Two events, a rig opacity curve held at 0.5 with its own fades, and a fade-in of 0.2 for the clip's curve.
    let cext = W::default().u32(1).u32(0)
        .u32(2).f32(0.25).u32(3).f32(0.75).u32(4)
        .u32(1).u8(2).i32(-1).f32(0.3).f32(-1.0).f32(0.0).f32(0.5).u32(0)
        .u32(1).u32(0).f32(0.2).f32(-1.0);
    chunks.push(C { flags: 0, ..chunk("CEXT", cext) });
    let rig = read(&chunks).unwrap();
    let extras = &rig.clips[0].extras;
    assert_eq!(extras.events, vec![(0.25, "hello".to_string()), (0.75, "bye".to_string())]);
    assert_eq!(extras.curves.len(), 1);
    assert_eq!((extras.curves[0].target, extras.curves[0].fade_in, extras.curves[0].fade_out), (CurveTarget::ModelOpacity, Some(0.3), None));
    assert_eq!(extras.fades, vec![(0, Some(0.2), None)]);

    // Events out of order, a part the rig does not have and a curve the clip does not have are refused.
    let refuse = |cext: W| {
        let mut chunks = core_with_clip();
        chunks.push(C { flags: 0, ..chunk("CEXT", cext) });
        error(&chunks)
    };
    assert!(refuse(W::default().u32(1).u32(0).u32(2).f32(0.5).u32(3).f32(0.25).u32(4).u32(0).u32(0)).contains("order"));
    assert!(refuse(W::default().u32(1).u32(0).u32(0).u32(1).u8(1).i32(0).f32(-1.0).f32(-1.0).f32(0.0).f32(1.0).u32(0).u32(0)).contains("part"));
    assert!(refuse(W::default().u32(1).u32(0).u32(0).u32(0).u32(1).u32(3).f32(0.1).f32(0.1)).contains("clip curve"));
    // Without the chunk, a runtime that does not know it plays the clip's parameter curves alone.
    assert_eq!(read(&core_with_clip()).unwrap().clips[0].extras, ClipExtras::default());
}

fn core_with_clip() -> Vec<C> {
    let mut chunks = core();
    chunks[0] = chunk("STRS", strings(&["A", "M", "c", "hello", "bye"]));
    chunks.push(one_clip());
    chunks
}

#[test]
fn physics_version_2_carries_vertical_travel() {
    // One group: parameter A drives the root's vertical travel; one segment; the output reads its angle.
    let mut chunks = core();
    chunks[0] = chunk("STRS", strings(&["A", "M", "g"]));
    let phys = W::default().f32(0.0).u32(1).u32(2).u32(2)
        .u32(1).u32(0).f32(100.0).u8(2).u8(0)
        .u32(1).u32(0).u32(1).f32(1.0).f32(100.0).u8(1).u8(0)
        .u32(1).f32(10.0).f32(1.0).f32(1.0).f32(1.0)
        .f32(-10.0).f32(0.0).f32(10.0).f32(-10.0).f32(0.0).f32(10.0);
    chunks.push(C { version: 2, ..chunk("PHYS", phys) });
    let rig = read(&chunks).unwrap();
    assert_eq!(rig.physics[0].inputs[0].source, PhysicsSource::Y);
    // A version 1 runtime is told it needs the newer chunk.
    let mut v3 = chunks;
    v3.last_mut().unwrap().version = 3;
    assert!(error(&v3).contains("PHYS"));
}

#[test]
fn physics_chunk_accepts_out_of_range_output_vertex_and_zero_segments() {
    let mut chunks = core();
    chunks[0] = chunk("STRS", strings(&["A", "M", "g"]));
    // Group with 0 segments and an output targeting vertex 3 (past the tip), as Cubism allows.
    let phys = W::default().f32(0.0).u32(1).u32(2).u32(2)
        .u32(1).u32(0).f32(100.0).u8(1).u8(0)
        .u32(1).u32(0).u32(3).f32(1.0).f32(100.0).u8(1).u8(0)
        .u32(0)
        .f32(0.0).f32(0.0).f32(0.0).f32(0.0).f32(0.0).f32(0.0);
    chunks.push(C { version: 2, ..chunk("PHYS", phys) });
    let rig = read(&chunks).unwrap();
    assert_eq!(rig.physics.len(), 1);
    assert!(rig.physics[0].segments.is_empty());
    assert_eq!(rig.physics[0].outputs[0].vertex, 3);
}

pub(crate) fn sample_v2_bytes() -> Vec<u8> {
    file(&core())
}

#[test]
fn legacy_v2_glue_chunk_lifts_chain_dynamic_intensity_and_self_mesh_at_load_time() {
    // Parameters: 0="Move" (0..1), 1="Gate" (0..1).
    // Deformer 0="R_B" (rotation translating B along +X by 40*Move).
    // Meshes:
    //   0="A" (no parent), 3 vertices: (0,0), (10,0), (0,10)
    //   1="B" (parent=R_B), 3 vertices: (20,0), (30,0), (20,10)
    //   2="C" (no parent, local offsets on Move shifting v0 by (0,+20) and v1 by (+10,0)), 3 vertices: (40,0), (50,0), (40,10)
    // Historical GLUE chunk:
    //   G0: A <-> B, pair (0,0) wA=0.3, wB=0.5, static intensity=0.25 (ignored because dynamic GlueIntensity track is present: Gate 0->0, 1->1)
    //   G1: B <-> C, pair (0,0) wB=0.4, wC=0.6, static intensity=0.8 (no dynamic track) -> forms chain A <-> B <-> C
    //   G2: C <-> C (mesh_a == mesh_b), pair (1,0) wA=0.5, wB=0.0, static intensity=1.0
    let mut w_str = strings(&["Move", "Gate", "R_B", "A", "B", "C", "G0", "G1", "G2"]);
    let _ = &mut w_str;

    let parm = W::default()
        .u32(2)
        // Move
        .u32(0).u32(0).f32(0.0).f32(1.0).f32(0.0).u8(0)
        // Gate
        .u32(1).u32(1).f32(0.0).f32(1.0).f32(1.0).u8(0);

    // Deformer 0: Rotation R_B, keyed on Move [0, 1] -> (0,0) to (40,0).
    let defm = W::default()
        .u32(1)
        .u8(1) // Rotation
        .u32(2) // id = "R_B"
        .i32(-1) // parent = None
        .i32(-1) // part = None
        .u8(1 | 2) // visible | enabled
        .f32(1.0) // opacity
        .f32(1.0).f32(1.0).f32(1.0) // multiply
        .f32(0.0).f32(0.0).f32(0.0) // screen
        .f32(0.0) // base_angle
        // pivot grid: 1 axis (param 0, 2 keys: 0.0, 1.0), 2 cells
        .u16(1)
        .u32(0).floats(&[0.0, 1.0])
        .u32(2)
        .u16(0).f32(0.0).f32(0.0).f32(0.0).f32(1.0)
        .u16(1).f32(40.0).f32(0.0).f32(0.0).f32(1.0)
        .u8(0) // channels
        .u16(0); // shapes

    let append_mesh = |mut w: W, str_idx: u32, parent: i32, positions: &[f32], with_c_offsets: bool| -> W {
        w = w.u32(str_idx).u32(str_idx).i32(parent).u8(0).u8(0).u32(0).u8(4 | 8).i32(-1);
        w = w.floats(positions)
            .floats(&[0.0, 0.0, 1.0, 0.0, 0.0, 1.0])
            .array(16, 3, &[0, 0, 1, 0, 2, 0]);
        if with_c_offsets {
            // 1 axis (param 0, keys [0, 1]), 2 cells
            w = w.u16(1)
                .u32(0).floats(&[0.0, 1.0])
                .u32(2)
                .u16(0).floats(&[0.0, 0.0, 0.0, 0.0, 0.0, 0.0])
                .u16(1).floats(&[0.0, 20.0, 10.0, 0.0, 0.0, 0.0]);
        } else {
            w = w.u16(0xFFFF);
        }
        w.u8(0) // channels
            .f32(500.0).f32(1.0)
            .f32(1.0).f32(1.0).f32(1.0)
            .f32(0.0).f32(0.0).f32(0.0)
            .u16(0) // shapes
    };

    let mut meshes_w = W::default().u32(3);
    meshes_w = append_mesh(meshes_w, 3, -1, &[0.0, 0.0, 10.0, 0.0, 0.0, 10.0], false);
    meshes_w = append_mesh(meshes_w, 4, 0, &[20.0, 0.0, 30.0, 0.0, 20.0, 10.0], false);
    meshes_w = append_mesh(meshes_w, 5, -1, &[40.0, 0.0, 50.0, 0.0, 40.0, 10.0], true);

    let draw = W::default()
        .i32(-1).i32(500).u8(0).u8(0)
        .u32(3).u8(1).u32(0).u8(1).u32(1).u8(1).u32(2);

    // GLUE chunk: 3 glues
    let glue = W::default()
        .u32(3)
        // G0: A(0) <-> B(1), intensity=0.25 (overridden by GlueIntensity channel 6 on Gate[0,1] -> [0,1])
        .u32(6).u32(0).u32(1).f32(0.25)
        .u32(1).u32(0).u32(0).f32(0.3).f32(0.5)
        .u8(1) // 1 channel
        .u8(6) // Channel::GlueIntensity
        .u8(0) // Scalar
        .u16(1).u32(1).floats(&[0.0, 1.0])
        .u32(2)
        .u16(0).f32(0.0)
        .u16(1).f32(1.0)
        // G1: B(1) <-> C(2), intensity=0.8, static
        .u32(7).u32(1).u32(2).f32(0.8)
        .u32(1).u32(0).u32(0).f32(0.4).f32(0.6)
        .u8(0)
        // G2: C(2) <-> C(2), pair (1, 0), wA=0.5, wB=0.0, intensity=1.0
        .u32(8).u32(2).u32(2).f32(1.0)
        .u32(1).u32(1).u32(0).f32(0.5).f32(0.0)
        .u8(0);

    let chunks = vec![
        chunk("STRS", w_str),
        chunk("CANV", W::default().f32(100.0).f32(100.0).f32(0.0).f32(0.0).f32(-1.0)),
        chunk("PARM", parm),
        chunk("DEFM", defm),
        chunk("PART", W::default().u32(0)),
        chunk("MESH", meshes_w),
        chunk("DRAW", draw),
        chunk("GLUE", glue),
    ];

    let rig = read(&chunks).unwrap();
    assert!(rig.glues.is_empty(), "legacy GLUE chunk must be lifted and cleared at load time");
    assert!(!rig.meshes[0].influences.is_empty());
    assert!(!rig.meshes[1].influences.is_empty());
    assert!(!rig.meshes[2].influences.is_empty());

    let mut ev = crate::eval::Evaluator::new();
    for &(mv, gate) in &[(0.0f32, 0.0f32), (1.0, 0.0), (1.0, 0.5), (1.0, 1.0), (0.5, 0.75)] {
        let pose = ev.evaluate(&rig, &[mv, gate]);

        // Sequential reference computation of G0 -> G1 -> G2:
        let mut a0 = [0.0f32, 0.0];
        let mut b0 = [20.0 + 40.0 * mv, 0.0];
        let mut c0 = [40.0, 20.0 * mv];
        let mut c1 = [50.0 + 10.0 * mv, 0.0];

        // G0: intensity = gate (NOT 0.25 * gate)
        let (pa, pb) = (a0, b0);
        for k in 0..2 {
            a0[k] = pa[k] + (pb[k] - pa[k]) * 0.3 * gate;
            b0[k] = pb[k] + (pa[k] - pb[k]) * 0.5 * gate;
        }
        // G1: intensity = 0.8
        let (pb, pc) = (b0, c0);
        for k in 0..2 {
            b0[k] = pb[k] + (pc[k] - pb[k]) * 0.4 * 0.8;
            c0[k] = pc[k] + (pb[k] - pc[k]) * 0.6 * 0.8;
        }
        // G2: C.v1 follows C.v0 with weight 0.5
        for k in 0..2 {
            c1[k] = c1[k] + (c0[k] - c1[k]) * 0.5;
        }

        for k in 0..2 {
            assert!((pose.vertices[0][k] - a0[k]).abs() < 1e-4, "A.v0[{k}] at ({mv},{gate}): got {} want {}", pose.vertices[0][k], a0[k]);
            assert!((pose.vertices[1][k] - b0[k]).abs() < 1e-4, "B.v0[{k}] at ({mv},{gate}): got {} want {}", pose.vertices[1][k], b0[k]);
            assert!((pose.vertices[2][k] - c0[k]).abs() < 1e-4, "C.v0[{k}] at ({mv},{gate}): got {} want {}", pose.vertices[2][k], c0[k]);
            assert!((pose.vertices[2][2 + k] - c1[k]).abs() < 1e-4, "C.v1[{k}] at ({mv},{gate}): got {} want {}", pose.vertices[2][2 + k], c1[k]);
        }
    }
}

#[test]
fn legacy_v1_glue_table_lifts_at_load_time() {
    let v1_str = |w: W, s: &str| -> W { w.u32(s.len() as u32).raw(s.as_bytes()) };
    let v1_floats = |mut w: W, vals: &[f32]| -> W {
        w = w.u32(vals.len() as u32);
        for &v in vals {
            w = w.f32(v);
        }
        w
    };
    let v1_indices = |mut w: W, vals: &[u32]| -> W {
        w = w.u32(vals.len() as u32);
        for &v in vals {
            w = w.u32(v);
        }
        w
    };

    let mut w = W::default().raw(b"P2LRT\0\0\0").u32(1);
    // Canvas
    w = w.f32(100.0).f32(100.0).f32(0.0).f32(0.0).f32(-1.0);
    // Parameters: 0
    w = w.u32(0);
    // Deformers: 0
    w = w.u32(0);
    // Parts: 0
    w = w.u32(0);
    // Meshes: 2 (A at x=0, B at x=20)
    w = w.u32(2);
    for (name, x0) in [("A", 0.0f32), ("B", 20.0f32)] {
        w = v1_str(w, name);
        w = v1_str(w, name);
        w = w.i32(-1).u8(0).u8(0).u32(0).u8(4 | 8).i32(-1);
        w = v1_floats(w, &[x0, 0.0, x0 + 10.0, 0.0, x0, 10.0]);
        w = v1_floats(w, &[0.0, 0.0, 1.0, 0.0, 0.0, 1.0]);
        w = v1_indices(w, &[0, 1, 2]);
        w = w.u16(0xFFFF).u8(0).f32(500.0).f32(1.0)
            .f32(1.0).f32(1.0).f32(1.0)
            .f32(0.0).f32(0.0).f32(0.0)
            .u16(0);
    }
    // Glues: 1 (A.v0 <-> B.v0, wA=0.25, wB=0.75, intensity=1.0)
    w = w.u32(1);
    w = v1_str(w, "G_v1");
    w = w.u32(0).u32(1).f32(1.0)
        .u32(1).u32(0).u32(0).f32(0.25).f32(0.75)
        .u8(0);
    // Render root
    w = w.i32(-1).i32(500).u8(0).u8(0).u32(2).u8(1).u32(0).u8(1).u32(1);
    // Textures: 0, Physics: fps=0 + 0 groups, Clips: 0, Roles: 0
    w = w.u32(0).f32(0.0).u32(0).u32(0).u32(0);

    let rig = Rig::read(&w.0).unwrap();
    assert!(rig.glues.is_empty());
    let mut ev = crate::eval::Evaluator::new();
    let pose = ev.evaluate(&rig, &[]);
    assert!((pose.vertices[0][0] - 5.0).abs() < 1e-4, "A.v0.x = {}", pose.vertices[0][0]);
    assert!((pose.vertices[1][0] - 5.0).abs() < 1e-4, "B.v0.x = {}", pose.vertices[1][0]);
}
