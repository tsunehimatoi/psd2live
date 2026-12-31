//! End-to-end tests for the `cubism-host` layer using a clean-room synthetic mock `Live2DCubismCore`
//! shared library compiled on the fly during `cargo test`. MIT License.

use crate::ffi::*;
use std::ffi::{CStr, CString};
use std::fs;
use std::path::PathBuf;
use std::process::Command;
use std::ptr;
use std::sync::{Mutex, OnceLock};

fn core_test_lock() -> std::sync::MutexGuard<'static, ()> {
    static LOCK: OnceLock<Mutex<()>> = OnceLock::new();
    LOCK.get_or_init(|| Mutex::new(())).lock().unwrap()
}

fn mock_core_library() -> PathBuf {
    static LIB_PATH: OnceLock<PathBuf> = OnceLock::new();
    LIB_PATH
        .get_or_init(|| {
            if let Ok(prebuilt) = std::env::var("P2L_TEST_MOCK_CUBISM_CORE") {
                let p = PathBuf::from(prebuilt);
                if p.is_file() {
                    return p;
                }
            }
            let dir = std::env::temp_dir().join(format!("p2l_mock_cubism_core_{}", std::process::id()));
            let _ = fs::create_dir_all(&dir);
            let src = dir.join("mock_core.rs");
            let lib_name = if cfg!(target_os = "windows") {
                "Live2DCubismCore.dll"
            } else if cfg!(target_os = "macos") {
                "libLive2DCubismCore.dylib"
            } else {
                "libLive2DCubismCore.so"
            };
            let out = dir.join(lib_name);
            fs::write(&src, MOCK_CORE_SOURCE).expect("write mock_core.rs");
            let rustc = std::env::var("RUSTC").unwrap_or_else(|_| "rustc".to_string());
            let status = Command::new(rustc)
                .arg("--edition=2021")
                .arg("--crate-type=cdylib")
                .arg("-O")
                .arg(&src)
                .arg("-o")
                .arg(&out)
                .status()
                .expect("invoke rustc for mock Live2DCubismCore");
            assert!(status.success(), "rustc failed to build mock Live2DCubismCore");
            out
        })
        .clone()
}

const MOCK_CORE_SOURCE: &str = r#"
use std::ffi::{c_char, c_void};

#[repr(C)]
struct MockModel {
    params: [f32; 3],
    part_ops: [f32; 2],
    verts0: [[f32; 2]; 3],
    verts1: [[f32; 2]; 3],
    vert_ptrs: [*const [f32; 2]; 2],
    dyn_flags: [u8; 2],
    draw_orders: [i32; 2],
    render_orders: [i32; 3],
    opacities: [f32; 2],
    off_opacities: [f32; 1],
}

static P0: &[u8] = b"ParamAngleX\0";
static P1: &[u8] = b"ParamEyeLOpen\0";
static P2: &[u8] = b"ParamHairFront\0";
static mut PARAM_IDS: [*const c_char; 3] = [
    P0.as_ptr() as *const c_char,
    P1.as_ptr() as *const c_char,
    P2.as_ptr() as *const c_char,
];
static PARAM_MINS: [f32; 3] = [-30.0, 0.0, -1.0];
static PARAM_MAXS: [f32; 3] = [30.0, 1.0, 1.0];
static PARAM_DEFS: [f32; 3] = [0.0, 1.0, 0.0];
static PARAM_TYPES: [i32; 3] = [0, 0, 1];
static PARAM_REPEATS: [i32; 3] = [1, 0, 0];

static PART0: &[u8] = b"PartRoot\0";
static PART1: &[u8] = b"PartOffscreen\0";
static mut PART_IDS: [*const c_char; 2] = [
    PART0.as_ptr() as *const c_char,
    PART1.as_ptr() as *const c_char,
];
static PART_PARENTS: [i32; 2] = [-1, 0];

static MESH0: &[u8] = b"ArtMeshBg\0";
static MESH1: &[u8] = b"ArtMeshHair\0";
static mut MESH_IDS: [*const c_char; 2] = [
    MESH0.as_ptr() as *const c_char,
    MESH1.as_ptr() as *const c_char,
];
static CONST_FLAGS: [u8; 2] = [4, 0]; // mesh0 double-sided, mesh1 culled
static TEX_INDICES: [i32; 2] = [0, 0];
static MASK_COUNTS: [i32; 2] = [0, 0];
static mut MASK_PTRS: [*const i32; 2] = [std::ptr::null(), std::ptr::null()];
static VCOUNTS: [i32; 2] = [3, 3];
static UVS0: [[f32; 2]; 3] = [[0.0, 1.0], [1.0, 1.0], [0.0, 0.0]];
static mut UV_PTRS: [*const [f32; 2]; 2] = [UVS0.as_ptr(), UVS0.as_ptr()];
static ICOUNTS: [i32; 2] = [3, 3];
static INDICES0: [u16; 3] = [0, 1, 2];
static mut IDX_PTRS: [*const u16; 2] = [INDICES0.as_ptr(), INDICES0.as_ptr()];
static MUL_COLORS: [[f32; 4]; 2] = [[1.0, 1.0, 1.0, 1.0], [0.9, 0.8, 1.0, 1.0]];
static SCR_COLORS: [[f32; 4]; 2] = [[0.0, 0.0, 0.0, 0.0], [0.1, 0.0, 0.0, 0.0]];
static MESH_PARENTS: [i32; 2] = [0, 1];
static MESH_BLENDS: [i32; 2] = [0, (1 << 8) | 10]; // mesh0 Normal/Over, mesh1 Screen(10)/Atop(1)

static OFF_OWNERS: [i32; 1] = [1];
static OFF_FLAGS: [u8; 1] = [0];
static OFF_BLENDS: [i32; 1] = [12]; // Overlay
static OFF_MASK_COUNTS: [i32; 1] = [0];
static mut OFF_MASKS: [*const i32; 1] = [std::ptr::null()];

#[no_mangle]
pub unsafe extern "system" fn csmGetVersion() -> u32 { 0x0503_0000 }
#[no_mangle]
pub unsafe extern "system" fn csmGetLatestMocVersion() -> u32 { 6 }
#[no_mangle]
pub unsafe extern "system" fn csmGetMocVersion(moc: *const c_void, _size: u32) -> u32 {
    *(moc as *const u8).add(4) as u32
}
#[no_mangle]
pub unsafe extern "system" fn csmHasMocConsistency(address: *mut c_void, size: u32) -> i32 {
    if address.is_null() || size < 64 || (address as usize) % 64 != 0 { return 0; }
    let b = std::slice::from_raw_parts(address as *const u8, 4);
    if b == b"MOC3" { 1 } else { 0 }
}
#[no_mangle]
pub unsafe extern "system" fn csmReviveMocInPlace(address: *mut c_void, size: u32) -> *mut c_void {
    if csmHasMocConsistency(address, size) != 0 { address } else { std::ptr::null_mut() }
}
#[no_mangle]
pub unsafe extern "system" fn csmGetSizeofModel(_moc: *const c_void) -> u32 {
    std::mem::size_of::<MockModel>() as u32
}
#[no_mangle]
pub unsafe extern "system" fn csmInitializeModelInPlace(_moc: *const c_void, address: *mut c_void, size: u32) -> *mut c_void {
    if address.is_null() || (address as usize) % 16 != 0 || (size as usize) < std::mem::size_of::<MockModel>() {
        return std::ptr::null_mut();
    }
    let m = &mut *(address as *mut MockModel);
    m.params = [0.0, 1.0, 0.0];
    m.part_ops = [1.0, 1.0];
    m.verts0 = [[-0.5, 0.5], [0.5, 0.5], [-0.5, -0.5]];
    m.verts1 = [[0.0, 1.0], [1.0, 1.0], [0.0, 0.0]];
    m.vert_ptrs = [m.verts0.as_ptr(), m.verts1.as_ptr()];
    m.dyn_flags = [1, 1];
    m.draw_orders = [100, 200];
    m.render_orders = [0, 1, 2]; // mesh0 first, then mesh1 inside offscreen0 (composited at rank 2)
    m.opacities = [1.0, 1.0];
    m.off_opacities = [1.0];
    address
}
#[no_mangle]
pub unsafe extern "system" fn csmUpdateModel(model: *mut c_void) {
    let m = &mut *(model as *mut MockModel);
    m.vert_ptrs = [m.verts0.as_ptr(), m.verts1.as_ptr()];
    let shift = m.params[0] * 0.01 + m.params[2] * 0.1;
    m.verts1[0] = [shift, 1.0];
    m.verts1[1] = [1.0 + shift, 1.0];
    m.verts1[2] = [shift, 0.0];
    m.opacities[0] = m.part_ops[0];
    m.opacities[1] = (m.part_ops[0] * m.part_ops[1] * m.params[1]).clamp(0.0, 1.0);
    m.off_opacities[0] = m.part_ops[1];
    m.dyn_flags[0] = if m.opacities[0] > 0.0 { 1 } else { 0 };
    m.dyn_flags[1] = if m.opacities[1] > 0.0 { 1 } else { 0 };
}
#[no_mangle]
pub unsafe extern "system" fn csmReadCanvasInfo(_m: *const c_void, size: *mut [f32; 2], origin: *mut [f32; 2], ppu: *mut f32) {
    *size = [200.0, 400.0];
    *origin = [100.0, 200.0];
    *ppu = 100.0;
}
#[no_mangle] pub unsafe extern "system" fn csmGetParameterCount(_m: *const c_void) -> i32 { 3 }
#[no_mangle] pub unsafe extern "system" fn csmGetParameterIds(_m: *const c_void) -> *const *const c_char { std::ptr::addr_of!(PARAM_IDS) as *const _ }
#[no_mangle] pub unsafe extern "system" fn csmGetParameterTypes(_m: *const c_void) -> *const i32 { PARAM_TYPES.as_ptr() }
#[no_mangle] pub unsafe extern "system" fn csmGetParameterMinimumValues(_m: *const c_void) -> *const f32 { PARAM_MINS.as_ptr() }
#[no_mangle] pub unsafe extern "system" fn csmGetParameterMaximumValues(_m: *const c_void) -> *const f32 { PARAM_MAXS.as_ptr() }
#[no_mangle] pub unsafe extern "system" fn csmGetParameterDefaultValues(_m: *const c_void) -> *const f32 { PARAM_DEFS.as_ptr() }
#[no_mangle] pub unsafe extern "system" fn csmGetParameterValues(m: *mut c_void) -> *mut f32 { (*(m as *mut MockModel)).params.as_mut_ptr() }
#[no_mangle] pub unsafe extern "system" fn csmGetParameterRepeats(_m: *const c_void) -> *const i32 { PARAM_REPEATS.as_ptr() }
#[no_mangle] pub unsafe extern "system" fn csmGetPartCount(_m: *const c_void) -> i32 { 2 }
#[no_mangle] pub unsafe extern "system" fn csmGetPartIds(_m: *const c_void) -> *const *const c_char { std::ptr::addr_of!(PART_IDS) as *const _ }
#[no_mangle] pub unsafe extern "system" fn csmGetPartOpacities(m: *mut c_void) -> *mut f32 { (*(m as *mut MockModel)).part_ops.as_mut_ptr() }
#[no_mangle] pub unsafe extern "system" fn csmGetPartParentPartIndices(_m: *const c_void) -> *const i32 { PART_PARENTS.as_ptr() }
#[no_mangle] pub unsafe extern "system" fn csmGetDrawableCount(_m: *const c_void) -> i32 { 2 }
#[no_mangle] pub unsafe extern "system" fn csmGetDrawableIds(_m: *const c_void) -> *const *const c_char { std::ptr::addr_of!(MESH_IDS) as *const _ }
#[no_mangle] pub unsafe extern "system" fn csmGetDrawableConstantFlags(_m: *const c_void) -> *const u8 { CONST_FLAGS.as_ptr() }
#[no_mangle] pub unsafe extern "system" fn csmGetDrawableDynamicFlags(m: *const c_void) -> *const u8 { (*(m as *const MockModel)).dyn_flags.as_ptr() }
#[no_mangle] pub unsafe extern "system" fn csmGetDrawableTextureIndices(_m: *const c_void) -> *const i32 { TEX_INDICES.as_ptr() }
#[no_mangle] pub unsafe extern "system" fn csmGetDrawableDrawOrders(m: *const c_void) -> *const i32 { (*(m as *const MockModel)).draw_orders.as_ptr() }
#[no_mangle] pub unsafe extern "system" fn csmGetRenderOrders(m: *const c_void) -> *const i32 { (*(m as *const MockModel)).render_orders.as_ptr() }
#[no_mangle] pub unsafe extern "system" fn csmGetDrawableOpacities(m: *const c_void) -> *const f32 { (*(m as *const MockModel)).opacities.as_ptr() }
#[no_mangle] pub unsafe extern "system" fn csmGetDrawableMaskCounts(_m: *const c_void) -> *const i32 { MASK_COUNTS.as_ptr() }
#[no_mangle] pub unsafe extern "system" fn csmGetDrawableMasks(_m: *const c_void) -> *const *const i32 { std::ptr::addr_of!(MASK_PTRS) as *const _ }
#[no_mangle] pub unsafe extern "system" fn csmGetDrawableVertexCounts(_m: *const c_void) -> *const i32 { VCOUNTS.as_ptr() }
#[no_mangle] pub unsafe extern "system" fn csmGetDrawableVertexPositions(m: *const c_void) -> *const *const [f32; 2] { (*(m as *const MockModel)).vert_ptrs.as_ptr() }
#[no_mangle] pub unsafe extern "system" fn csmGetDrawableVertexUvs(_m: *const c_void) -> *const *const [f32; 2] { std::ptr::addr_of!(UV_PTRS) as *const _ }
#[no_mangle] pub unsafe extern "system" fn csmGetDrawableIndexCounts(_m: *const c_void) -> *const i32 { ICOUNTS.as_ptr() }
#[no_mangle] pub unsafe extern "system" fn csmGetDrawableIndices(_m: *const c_void) -> *const *const u16 { std::ptr::addr_of!(IDX_PTRS) as *const _ }
#[no_mangle] pub unsafe extern "system" fn csmGetDrawableMultiplyColors(_m: *const c_void) -> *const [f32; 4] { MUL_COLORS.as_ptr() }
#[no_mangle] pub unsafe extern "system" fn csmGetDrawableScreenColors(_m: *const c_void) -> *const [f32; 4] { SCR_COLORS.as_ptr() }
#[no_mangle] pub unsafe extern "system" fn csmGetDrawableParentPartIndices(_m: *const c_void) -> *const i32 { MESH_PARENTS.as_ptr() }
#[no_mangle] pub unsafe extern "system" fn csmGetDrawableBlendModes(_m: *const c_void) -> *const i32 { MESH_BLENDS.as_ptr() }
#[no_mangle] pub unsafe extern "system" fn csmResetDrawableDynamicFlags(_m: *mut c_void) {}
#[no_mangle] pub unsafe extern "system" fn csmGetOffscreenCount(_m: *const c_void) -> i32 { 1 }
#[no_mangle] pub unsafe extern "system" fn csmGetOffscreenOwnerIndices(_m: *const c_void) -> *const i32 { OFF_OWNERS.as_ptr() }
#[no_mangle] pub unsafe extern "system" fn csmGetOffscreenConstantFlags(_m: *const c_void) -> *const u8 { OFF_FLAGS.as_ptr() }
#[no_mangle] pub unsafe extern "system" fn csmGetOffscreenBlendModes(_m: *const c_void) -> *const i32 { OFF_BLENDS.as_ptr() }
#[no_mangle] pub unsafe extern "system" fn csmGetOffscreenMaskCounts(_m: *const c_void) -> *const i32 { OFF_MASK_COUNTS.as_ptr() }
#[no_mangle] pub unsafe extern "system" fn csmGetOffscreenMasks(_m: *const c_void) -> *const *const i32 { std::ptr::addr_of!(OFF_MASKS) as *const _ }
#[no_mangle] pub unsafe extern "system" fn csmGetOffscreenOpacities(m: *const c_void) -> *const f32 { (*(m as *const MockModel)).off_opacities.as_ptr() }
#[no_mangle] pub unsafe extern "system" fn csmGetOffscreenMultiplyColors(_m: *const c_void) -> *const [f32; 4] { MUL_COLORS.as_ptr() }
#[no_mangle] pub unsafe extern "system" fn csmGetOffscreenScreenColors(_m: *const c_void) -> *const [f32; 4] { SCR_COLORS.as_ptr() }
"#;

fn synthetic_moc3() -> Vec<u8> {
    let mut bytes = vec![0u8; 128];
    bytes[..4].copy_from_slice(b"MOC3");
    bytes[4] = 6; // Cubism 5.3 moc version
    bytes
}

fn tiny_png_2x2() -> Vec<u8> {
    // Valid 1x1 solid red RGBA8 PNG
    let raw = [0u8, 255, 40, 80, 255]; // filter 0 + 1 RGBA pixel
    let idat = miniz_oxide::deflate::compress_to_vec_zlib(&raw, 6);
    let mut png = Vec::from(&b"\x89PNG\r\n\x1a\n"[..]);
    fn push_chunk(out: &mut Vec<u8>, tag: &[u8; 4], body: &[u8]) {
        out.extend_from_slice(&(body.len() as u32).to_be_bytes());
        out.extend_from_slice(tag);
        out.extend_from_slice(body);
        out.extend_from_slice(&0u32.to_be_bytes()); // CRC ignored by runtime png decoder
    }
    let mut ihdr = Vec::new();
    ihdr.extend_from_slice(&1u32.to_be_bytes());
    ihdr.extend_from_slice(&1u32.to_be_bytes());
    ihdr.extend_from_slice(&[8, 6, 0, 0, 0]);
    push_chunk(&mut png, b"IHDR", &ihdr);
    push_chunk(&mut png, b"IDAT", &idat);
    push_chunk(&mut png, b"IEND", &[]);
    png
}

fn build_stored_zip(entries: &[(&str, &[u8])]) -> Vec<u8> {
    let mut out = Vec::new();
    let mut central = Vec::new();
    for &(name, data) in entries {
        let name_bytes = name.as_bytes();
        let local_offset = out.len() as u32;
        let len = data.len() as u32;

        // Local file header (method 0 = Stored)
        out.extend_from_slice(b"PK\x03\x04");
        out.extend_from_slice(&20u16.to_le_bytes()); // version needed
        out.extend_from_slice(&0u16.to_le_bytes()); // flags
        out.extend_from_slice(&0u16.to_le_bytes()); // method = stored
        out.extend_from_slice(&0u32.to_le_bytes()); // mod time + date
        out.extend_from_slice(&0u32.to_le_bytes()); // crc32
        out.extend_from_slice(&len.to_le_bytes()); // compressed size
        out.extend_from_slice(&len.to_le_bytes()); // uncompressed size
        out.extend_from_slice(&(name_bytes.len() as u16).to_le_bytes());
        out.extend_from_slice(&0u16.to_le_bytes()); // extra len
        out.extend_from_slice(name_bytes);
        out.extend_from_slice(data);

        // Central directory header
        central.extend_from_slice(b"PK\x01\x02");
        central.extend_from_slice(&20u16.to_le_bytes()); // version made by
        central.extend_from_slice(&20u16.to_le_bytes()); // version needed
        central.extend_from_slice(&0u16.to_le_bytes()); // flags
        central.extend_from_slice(&0u16.to_le_bytes()); // method = stored
        central.extend_from_slice(&0u32.to_le_bytes()); // mod time + date
        central.extend_from_slice(&0u32.to_le_bytes()); // crc32
        central.extend_from_slice(&len.to_le_bytes());
        central.extend_from_slice(&len.to_le_bytes());
        central.extend_from_slice(&(name_bytes.len() as u16).to_le_bytes());
        central.extend_from_slice(&0u16.to_le_bytes()); // extra len
        central.extend_from_slice(&0u16.to_le_bytes()); // comment len
        central.extend_from_slice(&0u16.to_le_bytes()); // disk start
        central.extend_from_slice(&0u16.to_le_bytes()); // internal attr
        central.extend_from_slice(&0u32.to_le_bytes()); // external attr
        central.extend_from_slice(&local_offset.to_le_bytes());
        central.extend_from_slice(name_bytes);
    }
    let cd_offset = out.len() as u32;
    let cd_size = central.len() as u32;
    let count = entries.len() as u16;
    out.extend_from_slice(&central);
    out.extend_from_slice(b"PK\x05\x06");
    out.extend_from_slice(&0u16.to_le_bytes()); // disk num
    out.extend_from_slice(&0u16.to_le_bytes()); // cd disk
    out.extend_from_slice(&count.to_le_bytes());
    out.extend_from_slice(&count.to_le_bytes());
    out.extend_from_slice(&cd_size.to_le_bytes());
    out.extend_from_slice(&cd_offset.to_le_bytes());
    out.extend_from_slice(&0u16.to_le_bytes()); // comment len
    out
}

fn build_cubism_zip_bundle() -> Vec<u8> {
    let manifest = br#"{
        "Version": 3,
        "FileReferences": {
            "Moc": "hero.moc3",
            "Textures": ["textures/page0.png"],
            "DisplayInfo": "hero.cdi3.json",
            "Physics": "hero.physics3.json",
            "Pose": "hero.pose3.json",
            "UserData": "hero.userdata3.json",
            "Expressions": [{"Name": "Smile", "File": "exp/smile.exp3.json"}],
            "Motions": {
                "Idle": [{"File": "motions/idle.motion3.json", "FadeInTime": 0.0, "FadeOutTime": 0.0, "Sound": "voice/hi.wav"}]
            }
        },
        "Groups": [
            {"Target": "Parameter", "Name": "EyeBlink", "Ids": ["ParamEyeLOpen"]}
        ],
        "HitAreas": [
            {"Id": "ArtMeshBg", "Name": "Body"}
        ],
        "Layout": {
            "Width": 1.8,
            "CenterY": -0.1
        }
    }"#;
    let cdi3 = br#"{
        "Version": 3,
        "Parameters": [{"Id": "ParamAngleX", "GroupId": "GrpHead", "Name": "Head X"}],
        "ParameterGroups": [{"Id": "GrpHead", "GroupId": "", "Name": "Head"}],
        "Parts": [{"Id": "PartOffscreen", "Name": "Hair Group"}],
        "CombinedParameters": [["ParamAngleX", "ParamEyeLOpen"]]
    }"#;
    let physics3 = br#"{
        "Version": 3,
        "Meta": {"Fps": 60.0, "EffectiveForces": {"Wind": {"X": 0.0, "Y": 0.0}}},
        "PhysicsSettings": [{
            "Id": "PhysHair",
            "Input": [{"Source": {"Target": "Parameter", "Id": "ParamAngleX"}, "Weight": 100.0, "Type": "X", "Reflect": false}],
            "Output": [{"Destination": {"Target": "Parameter", "Id": "ParamHairFront"}, "VertexIndex": 1, "Scale": 1.5, "Weight": 100.0, "Type": "Angle", "Reflect": false}],
            "Vertices": [
                {"Position": {"X": 0.0, "Y": 0.0}, "Mobility": 1.0, "Delay": 1.0, "Acceleration": 1.0, "Radius": 0.0},
                {"Position": {"X": 0.0, "Y": 5.0}, "Mobility": 0.9, "Delay": 0.8, "Acceleration": 1.2, "Radius": 5.0}
            ],
            "Normalization": {
                "Position": {"Minimum": -10.0, "Default": 0.0, "Maximum": 10.0},
                "Angle": {"Minimum": -10.0, "Default": 0.0, "Maximum": 10.0}
            }
        }]
    }"#;
    let pose3 = br#"{"Type": "Live2D Pose", "FadeInTime": 0.25, "Groups": [[{"Id": "PartOffscreen", "Link": []}]]}"#;
    let userdata3 = br#"{"Version": 3, "Meta": {}, "UserData": [{"Target": "ArtMesh", "Id": "ArtMeshHair", "Value": "glossy"}]}"#;
    let exp3 = br#"{"Type": "Live2D Expression", "FadeInTime": 0.0, "FadeOutTime": 0.0, "Parameters": [{"Id": "ParamAngleX", "Value": 15.0, "Blend": "Add"}]}"#;
    let motion3 = br#"{
        "Version": 3,
        "Meta": {"Duration": 1.0, "Fps": 30.0, "Loop": false},
        "Curves": [
            {"Target": "Parameter", "Id": "ParamAngleX", "Segments": [0.0, 0.0, 0, 1.0, 20.0]}
        ],
        "UserData": [{"Time": 0.5, "Value": "sparkle"}]
    }"#;

    let moc = synthetic_moc3();
    let png = tiny_png_2x2();
    let assets: Vec<(&str, &[u8])> = vec![
        ("hero.model3.json", manifest),
        ("hero.moc3", &moc),
        ("textures/page0.png", &png),
        ("hero.cdi3.json", cdi3),
        ("hero.physics3.json", physics3),
        ("hero.pose3.json", pose3),
        ("hero.userdata3.json", userdata3),
        ("exp/smile.exp3.json", exp3),
        ("motions/idle.motion3.json", motion3),
    ];

    build_stored_zip(&assets)
}

#[test]
fn unified_abi_loads_and_evaluates_cubism_moc3_and_bundles_with_full_capabilities() {
    let _guard = core_test_lock();
    assert!(p2l_cubism_host_enabled());
    let lib = mock_core_library();
    let c_lib = CString::new(lib.to_str().unwrap()).unwrap();
    let mut err = [0i8; 256];
    unsafe {
        assert!(p2l_set_cubism_core(c_lib.as_ptr(), err.as_mut_ptr() as *mut _, err.len()));
        assert_eq!(p2l_cubism_core_version(), 0x0503_0000);

        // 1. Auto-detect raw .moc3 through p2l_rig_load with zero caller changes!
        let moc = synthetic_moc3();
        let raw_rig = p2l_rig_load(moc.as_ptr(), moc.len(), err.as_mut_ptr() as *mut _, err.len());
        assert!(!raw_rig.is_null());
        assert_eq!(p2l_model_kind(raw_rig), MODEL_CUBISM);
        assert_eq!(p2l_moc_version(raw_rig), 6);
        assert_eq!(p2l_parameter_count(raw_rig), 3);
        assert_eq!(p2l_parameter_flags(raw_rig, 0), PARAMETER_REPEAT);
        assert_eq!(p2l_parameter_flags(raw_rig, 2), PARAMETER_BLEND_SHAPE);
        p2l_rig_free(raw_rig);

        // 2. Auto-detect full .zip Cubism 5.3 bundle through p2l_model_load!
        let bundle = build_cubism_zip_bundle();
        let model = p2l_model_load(bundle.as_ptr(), bundle.len(), 0, err.as_mut_ptr() as *mut _, err.len());
        assert!(!model.is_null());
        let rig = p2l_rig_create(model, err.as_mut_ptr() as *mut _, err.len());
        p2l_model_free(model);
        assert!(!rig.is_null());

        assert_eq!(p2l_model_kind(rig), MODEL_CUBISM);
        let (mut w, mut h) = (0.0f32, 0.0f32);
        p2l_canvas(rig, &mut w, &mut h);
        assert_eq!((w, h), (200.0, 400.0));

        // Verify .cdi3.json display names & combined parameter joysticks
        assert_eq!(CStr::from_ptr(p2l_parameter_name(rig, 0)).to_str().unwrap(), "Head X");
        assert_eq!(CStr::from_ptr(p2l_part_name(rig, 1)).to_str().unwrap(), "Hair Group");
        let mut joy = [0u32; 2];
        assert_eq!(p2l_gui_joysticks(rig, joy.as_mut_ptr(), 1), 1);
        assert_eq!(joy, [0, 1]);

        // Verify coordinate transform: origin=(100,200), ppu=100, mesh1 v0=(0, 1.0) -> (100, 100)
        let v1 = std::slice::from_raw_parts(p2l_mesh_vertices(rig, 1), 6);
        assert!((v1[0] - 100.0).abs() < 1e-4 && (v1[1] - 100.0).abs() < 1e-4);
        // UVs: (0, 1) -> (0, 0), (0, 0) -> (0, 1)
        let uv1 = std::slice::from_raw_parts(p2l_mesh_uvs(rig, 1), 6);
        assert!((uv1[1] - 0.0).abs() < 1e-4 && (uv1[5] - 1.0).abs() < 1e-4);

        // Verify Core 5.3 blend modes & offscreen isolated group render commands!
        let mut culling = false;
        assert_eq!(p2l_mesh_blend(rig, 1, &mut culling), 10); // Screen
        assert!(culling);
        assert_eq!(p2l_mesh_alpha_blend(rig, 1), 1); // Atop
        let mut cmds = [0i32; 8];
        let cmd_count = p2l_render_commands(rig, cmds.as_mut_ptr(), 8) as usize;
        assert_eq!(&cmds[..cmd_count], &[0, -2 - 1, 1, -1]);

        // Verify userdata3, hit area, layout, motion group lookup, sound & events!
        assert_eq!(CStr::from_ptr(p2l_mesh_user_data(rig, 1)).to_str().unwrap(), "glossy");
        assert_eq!(p2l_hit_test(rig, 75.0, 175.0), 0);
        assert_eq!(p2l_layout_count(rig), 2);
        let mut lv = 0.0f32;
        let lk = CStr::from_ptr(p2l_layout(rig, 0, &mut lv)).to_str().unwrap();
        assert_eq!(lk, "Width");
        assert!((lv - 1.8).abs() < 1e-4);

        let idle = CString::new("Idle").unwrap();
        assert_eq!(p2l_group_clip_count(rig, idle.as_ptr()), 1);
        let clip_idx = p2l_group_clip(rig, idle.as_ptr(), 0);
        assert_eq!(clip_idx, 0);
        assert_eq!(CStr::from_ptr(p2l_clip_sound(rig, 0)).to_str().unwrap(), "voice/hi.wav");

        p2l_behaviors(rig, 0);
        p2l_play(rig, clip_idx);
        p2l_update(rig, 0.6);
        assert_eq!(p2l_event_count(rig), 1);
        assert_eq!(CStr::from_ptr(p2l_event(rig, 0, ptr::null_mut(), ptr::null_mut(), ptr::null_mut())).to_str().unwrap(), "sparkle");
        // Motion drove ParamAngleX -> physics drove ParamHairFront -> deformed ArtMeshHair x shifted right!
        let v1_after = std::slice::from_raw_parts(p2l_mesh_vertices(rig, 1), 6);
        assert!(v1_after[0] > 105.0, "expected deformed vertex > 105, got {}", v1_after[0]);

        // Verify software renderer works out-of-the-box on the Cubism model!
        let mut rgba = vec![0u8; 32 * 64 * 4];
        assert!(p2l_render(rig, rgba.as_mut_ptr(), 32, 64, ptr::null(), 1));
        assert!(rgba.chunks_exact(4).any(|px| px[3] > 0), "rendered image should contain non-transparent pixels");

        p2l_rig_free(rig);
    }
}

fn build_wasm_descriptor() -> Vec<u8> {
    let mut out = Vec::new();
    let push_u8 = |out: &mut Vec<u8>, v: u8| out.push(v);
    let push_u16 = |out: &mut Vec<u8>, v: u16| out.extend_from_slice(&v.to_le_bytes());
    let push_i32 = |out: &mut Vec<u8>, v: i32| out.extend_from_slice(&v.to_le_bytes());
    let push_u32 = |out: &mut Vec<u8>, v: u32| out.extend_from_slice(&v.to_le_bytes());
    let push_f32 = |out: &mut Vec<u8>, v: f32| out.extend_from_slice(&v.to_le_bytes());
    let push_str = |out: &mut Vec<u8>, s: &str| {
        push_u32(out, s.len() as u32);
        out.extend_from_slice(s.as_bytes());
    };

    // Canvas: 200x400, origin (100, 200), ppu 100
    for v in [200.0f32, 400.0, 100.0, 200.0, 100.0] {
        push_f32(&mut out, v);
    }
    // 1 parameter: ParamAngleX [-30, 30, 0]
    push_u32(&mut out, 1);
    push_str(&mut out, "ParamAngleX");
    push_i32(&mut out, 0);
    push_f32(&mut out, -30.0);
    push_f32(&mut out, 30.0);
    push_f32(&mut out, 0.0);
    push_i32(&mut out, 0);

    // 2 parts: PartArmA, PartArmB (both default opacity 1.0 in moc, switched by pose3.json)
    push_u32(&mut out, 2);
    for pid in ["PartArmA", "PartArmB"] {
        push_str(&mut out, pid);
        push_f32(&mut out, 1.0);
        push_i32(&mut out, -1);
        push_i32(&mut out, -1);
    }

    // 2 drawables: MeshArmA (parent part 0), MeshArmB (parent part 1)
    push_u32(&mut out, 2);
    for (m, did) in ["MeshArmA", "MeshArmB"].iter().enumerate() {
        push_str(&mut out, did);
        push_u8(&mut out, 4); // double-sided
        push_u8(&mut out, 1); // visible
        push_i32(&mut out, 0); // texture 0
        push_i32(&mut out, (m as i32 + 1) * 100);
        push_f32(&mut out, 1.0);
        push_i32(&mut out, m as i32); // parent part
        push_i32(&mut out, 0); // Normal blend
        for c in [1.0f32, 1.0, 1.0, 1.0, 0.0, 0.0, 0.0, 0.0] {
            push_f32(&mut out, c);
        }
        push_u32(&mut out, 0); // 0 masks
        push_u32(&mut out, 3); // 3 vertices
        for uv in [0.0f32, 0.0, 1.0, 0.0, 0.0, 1.0] {
            push_f32(&mut out, uv);
        }
        push_u32(&mut out, 3); // 3 indices
        for idx in [0u16, 1, 2] {
            push_u16(&mut out, idx);
        }
    }
    // Initial positions flat (2 * 3 * 2 = 12 floats)
    for pos in [0.0f32, 0.0, 0.5, 0.0, 0.0, 0.5, 0.0, 0.0, 0.5, 0.0, 0.0, 0.5] {
        push_f32(&mut out, pos);
    }
    // 0 offscreens
    push_u32(&mut out, 0);
    // render orders for 2 units
    push_i32(&mut out, 0);
    push_i32(&mut out, 1);
    out
}

#[test]
fn wasm_bridge_two_phase_update_preserves_animated_state_and_frees_failed_templates() {
    use crate::cubism::wasm_core::*;
    let _guard = core_test_lock();

    let desc = build_wasm_descriptor();
    unsafe {
        // 1. Early failure before csm_revive_moc_in_place must release pending template cleanly.
        let tid_fail = p2l_wasm_register_moc3(desc.as_ptr(), desc.len(), 0x0503_0000);
        assert_ne!(tid_fail, 0);
        assert_eq!(registry_counts().0, 1);
        assert_eq!(registry_counts().2, Some(tid_fail));
        let bad = b"PKcorrupt_zip_payload";
        let mut err = [0i8; 256];
        let failed = p2l_rig_load(bad.as_ptr(), bad.len(), err.as_mut_ptr() as *mut _, err.len());
        assert!(failed.is_null());
        p2l_wasm_free_template(tid_fail);
        assert_eq!(registry_counts(), (0, 0, None));

        // 2. Build a Stored .zip bundle with pose3.json (hiding PartArmB at frame 0) and a motion driving
        //    both ParamAngleX -> 24.0 and Target:"Model" Id:"Opacity" -> 0.4.
        let manifest = br#"{
            "Version": 3,
            "FileReferences": {
                "Moc": "m.moc3",
                "Pose": "m.pose3.json",
                "Motions": {
                    "Tap": [{"File": "tap.motion3.json", "FadeInTime": 0.0, "FadeOutTime": 0.0}]
                }
            }
        }"#;
        let pose3 = br#"{"Type": "Live2D Pose", "FadeInTime": 0.2, "Groups": [[{"Id": "PartArmA", "Link": []}, {"Id": "PartArmB", "Link": []}]]}"#;
        let motion3 = br#"{
            "Version": 3,
            "Meta": {"Duration": 1.0, "Fps": 30.0, "Loop": true},
            "Curves": [
                {"Target": "Parameter", "Id": "ParamAngleX", "Segments": [0.0, 24.0, 0, 1.0, 24.0]},
                {"Target": "Model", "Id": "Opacity", "Segments": [0.0, 0.4, 0, 1.0, 0.4]}
            ]
        }"#;
        let moc = synthetic_moc3();
        let assets: Vec<(&str, &[u8])> = vec![
            ("m.model3.json", manifest),
            ("m.moc3", &moc),
            ("m.pose3.json", pose3),
            ("tap.motion3.json", motion3),
        ];
        let zip_bytes = build_stored_zip(&assets);

        let tid = p2l_wasm_register_moc3(desc.as_ptr(), desc.len(), 0x0503_0000);
        assert_ne!(tid, 0);
        let rig = p2l_rig_load(zip_bytes.as_ptr(), zip_bytes.len(), err.as_mut_ptr() as *mut _, err.len());
        assert!(!rig.is_null());
        let iid = p2l_wasm_last_instance();
        assert_ne!(iid, 0);
        let mut ptrs = [0usize; 12];
        assert_eq!(p2l_wasm_instance_buffers(iid, ptrs.as_mut_ptr()), 6);

        // Simulate JS syncStep right after bindInstance: PosePlayer already zeroed PartArmB (part 1) at frame 0!
        let part_ops = std::slice::from_raw_parts(ptrs[1] as *const f32, 2);
        assert_eq!(part_ops[0], 1.0);
        assert_eq!(part_ops[1], 0.0, "pose3.json second entry should be 0.0 at frame 0");
        let draw_ops = std::slice::from_raw_parts_mut(ptrs[5] as *mut f32, 2);
        let dyn_flags = std::slice::from_raw_parts_mut(ptrs[2] as *mut u8, 2);
        draw_ops[0] = part_ops[0];
        draw_ops[1] = part_ops[1];
        dyn_flags[0] = if draw_ops[0] > 0.0 { 1 } else { 0 };
        dyn_flags[1] = if draw_ops[1] > 0.0 { 1 } else { 0 };
        p2l_wasm_commit(rig);
        assert_eq!(p2l_mesh_opacity(rig, 0), 1.0);
        assert_eq!(p2l_mesh_opacity(rig, 1), 0.0);

        // Play Tap motion and run two-phase WASM update: animated current & Model Opacity must survive commit!
        p2l_behaviors(rig, 0);
        p2l_play(rig, 0);
        p2l_wasm_prepare_update(rig, 0.25, STAGE_ALL);
        let param_buf = std::slice::from_raw_parts(ptrs[0] as *const f32, 1);
        assert!((param_buf[0] - 24.0).abs() < 1e-4, "expected ParamAngleX=24 in WASM buffer, got {}", param_buf[0]);
        // Simulate Core updating vertex 0 x by param_buf[0] * 0.01 = 0.24 -> canvas 100 + 24 = 124
        let pos_flat = std::slice::from_raw_parts_mut(ptrs[11] as *mut f32, 12);
        pos_flat[0] = param_buf[0] * 0.01;
        draw_ops[0] = 1.0;
        dyn_flags[0] = 1;
        p2l_wasm_commit(rig);

        assert!((*p2l_parameter_current(rig) - 24.0).abs() < 1e-4, "p2l_wasm_commit must preserve animated parameter_current");
        assert!((p2l_opacity(rig) - 0.4).abs() < 1e-4, "p2l_wasm_commit must preserve Model Opacity curve");
        assert!((p2l_mesh_opacity(rig, 0) - 0.4).abs() < 1e-4, "mesh opacity must include Model Opacity curve");
        let v0 = std::slice::from_raw_parts(p2l_mesh_vertices(rig, 0), 6);
        assert!((v0[0] - 124.0).abs() < 1e-4);

        p2l_rig_free(rig);
        p2l_wasm_free_instance(iid);
        p2l_wasm_free_template(tid);
        assert_eq!(registry_counts(), (0, 0, None));
    }
}

#[test]
fn loader_normalizes_clip_expression_hit_area_ids_blend_fallbacks_and_dynamic_hit_tests() {
    use crate::cubism::core::{CSM_BLEND_ADDITIVE, CSM_BLEND_MULTIPLICATIVE, CSM_IS_DOUBLE_SIDED};
    use crate::cubism::loader::decode_blend_word;
    use crate::cubism::wasm_core::*;
    let _guard = core_test_lock();

    // 1. decode_blend_word falls back to const_flags when packed <= 0
    assert_eq!(decode_blend_word(0, CSM_BLEND_ADDITIVE), (1, 0));
    assert_eq!(decode_blend_word(0, CSM_BLEND_MULTIPLICATIVE | CSM_IS_DOUBLE_SIDED), (2, 0));
    assert_eq!(decode_blend_word(0, CSM_IS_DOUBLE_SIDED), (0, 0));
    assert_eq!(decode_blend_word((1 << 8) | 10, CSM_BLEND_ADDITIVE), (10, 1));

    // 2. Build descriptor where MeshArmB starts invisible at frame 0 (init_dyn_flags[1] = 0, opacity = 0)
    //    and verify that once activated dynamically, p2l_hit_test hits it and returns logical HitArea Name!
    let mut desc = Vec::new();
    let push_u8 = |out: &mut Vec<u8>, v: u8| out.push(v);
    let push_u16 = |out: &mut Vec<u8>, v: u16| out.extend_from_slice(&v.to_le_bytes());
    let push_i32 = |out: &mut Vec<u8>, v: i32| out.extend_from_slice(&v.to_le_bytes());
    let push_u32 = |out: &mut Vec<u8>, v: u32| out.extend_from_slice(&v.to_le_bytes());
    let push_f32 = |out: &mut Vec<u8>, v: f32| out.extend_from_slice(&v.to_le_bytes());
    let push_str = |out: &mut Vec<u8>, s: &str| {
        push_u32(out, s.len() as u32);
        out.extend_from_slice(s.as_bytes());
    };
    for v in [200.0f32, 400.0, 100.0, 200.0, 100.0] {
        push_f32(&mut desc, v);
    }
    push_u32(&mut desc, 1);
    push_str(&mut desc, "ParamAngleX");
    push_i32(&mut desc, 0);
    push_f32(&mut desc, -30.0);
    push_f32(&mut desc, 30.0);
    push_f32(&mut desc, 0.0);
    push_i32(&mut desc, 0);

    push_u32(&mut desc, 1);
    push_str(&mut desc, "PartRoot");
    push_f32(&mut desc, 1.0);
    push_i32(&mut desc, -1);
    push_i32(&mut desc, -1);

    push_u32(&mut desc, 2);
    for (m, (did, init_vis, init_op)) in [("ArtMeshBase", 1u8, 1.0f32), ("ArtMeshHiddenProp", 0u8, 0.0f32)].iter().enumerate() {
        push_str(&mut desc, did);
        push_u8(&mut desc, 4 | if m == 1 { CSM_BLEND_ADDITIVE } else { 0 });
        push_u8(&mut desc, *init_vis);
        push_i32(&mut desc, 0);
        push_i32(&mut desc, (m as i32 + 1) * 100);
        push_f32(&mut desc, *init_op);
        push_i32(&mut desc, 0);
        push_i32(&mut desc, 0); // packed == 0 -> m==1 must decode CSM_BLEND_ADDITIVE (1)!
        for c in [1.0f32, 1.0, 1.0, 1.0, 0.0, 0.0, 0.0, 0.0] {
            push_f32(&mut desc, c);
        }
        push_u32(&mut desc, 0);
        push_u32(&mut desc, 3);
        for uv in [0.0f32, 0.0, 1.0, 0.0, 0.0, 1.0] {
            push_f32(&mut desc, uv);
        }
        push_u32(&mut desc, 3);
        for idx in [0u16, 1, 2] {
            push_u16(&mut desc, idx);
        }
    }
    // Mesh 0 covers [0..0.5, 0..0.5] -> canvas x in [100..150], y in [150..200]
    // Mesh 1 covers [-0.5..0, -0.5..0] -> canvas x in [50..100], y in [200..250]
    for pos in [
        0.0f32, 0.0, 0.5, 0.0, 0.0, 0.5,
        -0.5, 0.0, 0.0, 0.0, -0.5, -0.5,
    ] {
        push_f32(&mut desc, pos);
    }
    push_u32(&mut desc, 0);
    push_i32(&mut desc, 0);
    push_i32(&mut desc, 1);

    let manifest = br#"{
        "Version": 3,
        "FileReferences": {
            "Moc": "hero.moc3",
            "Expressions": [
                {"Name": "smile.exp3.json", "File": "expressions/smile.exp3.json"},
                {"Name": "", "File": "expressions/hero.angry.exp3.json"}
            ],
            "Motions": {
                "Idle": [{"File": "motions/idle.motion3.json"}],
                "TapBody": [
                    {"File": "motions/tap1.motion3.json"},
                    {"File": "motions/tap2.motion3.json"}
                ]
            }
        },
        "HitAreas": [
            {"Id": "ArtMeshBase", "Name": "Body"},
            {"Id": "ArtMeshHiddenProp", "Name": "Prop"},
            {"Id": "ArtMeshBase", "Name": "Body"}
        ]
    }"#;
    let exp3 = br#"{"Type": "Live2D Expression", "FadeInTime": 0.0, "FadeOutTime": 0.0, "Parameters": [{"Id": "ParamAngleX", "Value": 10.0, "Blend": "Add"}]}"#;
    let motion3 = br#"{"Version": 3, "Meta": {"Duration": 1.0, "Fps": 30.0, "Loop": true}, "Curves": []}"#;
    let moc = synthetic_moc3();
    let assets: Vec<(&str, &[u8])> = vec![
        ("hero.model3.json", manifest),
        ("hero.moc3", &moc),
        ("expressions/smile.exp3.json", exp3),
        ("expressions/hero.angry.exp3.json", exp3),
        ("motions/idle.motion3.json", motion3),
        ("motions/tap1.motion3.json", motion3),
        ("motions/tap2.motion3.json", motion3),
    ];
    let zip_bytes = build_stored_zip(&assets);

    unsafe {
        let tid = p2l_wasm_register_moc3(desc.as_ptr(), desc.len(), 0x0503_0000);
        let mut err = [0i8; 256];
        let rig = p2l_rig_load(zip_bytes.as_ptr(), zip_bytes.len(), err.as_mut_ptr() as *mut _, err.len());
        assert!(!rig.is_null());
        let iid = p2l_wasm_last_instance();
        let mut ptrs = [0usize; 12];
        p2l_wasm_instance_buffers(iid, ptrs.as_mut_ptr());

        // packed==0 + CSM_BLEND_ADDITIVE decoded as additive blend (1)
        assert_eq!(p2l_mesh_blend(rig, 1, ptr::null_mut()), 1);

        // Clean expression IDs ("smile", "angry") while keeping raw Name ("smile.exp3.json")
        assert_eq!(p2l_expression_count(rig), 2);
        assert_eq!(CStr::from_ptr(p2l_expression_id(rig, 0)).to_str().unwrap(), "smile");
        assert_eq!(CStr::from_ptr(p2l_expression_name(rig, 0)).to_str().unwrap(), "smile.exp3.json");
        assert_eq!(CStr::from_ptr(p2l_expression_id(rig, 1)).to_str().unwrap(), "angry");

        // Single-entry group "Idle" -> "Idle"; multi-entry group "TapBody" -> "TapBody_0", "TapBody_1"
        let clip_ids: Vec<String> = (0..p2l_clip_count(rig))
            .map(|i| CStr::from_ptr(p2l_clip_id(rig, i)).to_str().unwrap().to_string())
            .collect();
        assert!(clip_ids.contains(&"Idle".to_string()), "got {:?}", clip_ids);
        assert!(clip_ids.contains(&"TapBody_0".to_string()), "got {:?}", clip_ids);
        assert!(clip_ids.contains(&"TapBody_1".to_string()), "got {:?}", clip_ids);

        // HitAreas use logical Name ("Body", "Prop") and deduplicate merged entries
        assert_eq!(p2l_hit_area_count(rig), 2);
        assert_eq!(CStr::from_ptr(p2l_hit_area_id(rig, 0)).to_str().unwrap(), "Body");
        assert_eq!(CStr::from_ptr(p2l_hit_area_id(rig, 1)).to_str().unwrap(), "Prop");

        // At frame 0, Prop (mesh 1) is hidden -> hit_test at (85, 210) misses (-1)
        assert_eq!(p2l_hit_test(rig, 85.0, 210.0), -1);
        // Dynamically activate Prop (mesh 1) -> hit_test at (85, 210) now hits Prop (index 1)!
        let dyn_flags = std::slice::from_raw_parts_mut(ptrs[2] as *mut u8, 2);
        let draw_ops = std::slice::from_raw_parts_mut(ptrs[5] as *mut f32, 2);
        dyn_flags[1] = 1;
        draw_ops[1] = 1.0;
        p2l_wasm_commit(rig);
        assert_eq!(p2l_hit_test(rig, 85.0, 210.0), 1);

        p2l_rig_free(rig);
        p2l_wasm_free_instance(iid);
        p2l_wasm_free_template(tid);
    }
}

#[test]
fn disk_bundle_resolves_nested_runtime_manifest_and_parent_relative_assets() {
    let _guard = core_test_lock();
    let lib = mock_core_library();
    let c_lib = CString::new(lib.to_str().unwrap()).unwrap();
    let mut err = [0i8; 512];

    let root = std::env::temp_dir().join(format!("p2l_cubism_subdir_test_{}", std::process::id()));
    let _ = fs::remove_dir_all(&root);
    fs::create_dir_all(root.join("runtime")).unwrap();
    fs::create_dir_all(root.join("moc")).unwrap();
    fs::create_dir_all(root.join("textures")).unwrap();

    let manifest = br#"{
        "Version": 3,
        "FileReferences": {
            "Moc": "../moc/hero.moc3",
            "Textures": ["../textures/page0.png"]
        }
    }"#;
    let manifest_file = root.join("runtime/hero.model3.json");
    fs::write(&manifest_file, manifest).unwrap();
    fs::write(root.join("moc/hero.moc3"), synthetic_moc3()).unwrap();
    fs::write(root.join("textures/page0.png"), tiny_png_2x2()).unwrap();

    unsafe {
        assert!(p2l_set_cubism_core(c_lib.as_ptr(), err.as_mut_ptr() as *mut _, err.len()));

        // 1. Load from top-level model directory (must discover runtime/hero.model3.json recursively)
        let c_dir = CString::new(root.to_str().unwrap()).unwrap();
        let rig_dir = p2l_rig_load_file(c_dir.as_ptr(), 0, err.as_mut_ptr() as *mut _, err.len());
        assert!(
            !rig_dir.is_null(),
            "dir load failed: {}",
            CStr::from_ptr(err.as_ptr() as *const _).to_string_lossy()
        );
        assert_eq!(p2l_model_kind(rig_dir), MODEL_CUBISM);
        let mut png_len = 0usize;
        assert!(!p2l_texture_png(rig_dir, 0, &mut png_len, ptr::null_mut(), ptr::null_mut()).is_null());
        assert!(png_len > 0);
        p2l_rig_free(rig_dir);

        // 2. Load directly from runtime/hero.model3.json file path (must infer ancestor package root for ../moc & ../textures)
        let c_file = CString::new(manifest_file.to_str().unwrap()).unwrap();
        let rig_file = p2l_rig_load_file(c_file.as_ptr(), 0, err.as_mut_ptr() as *mut _, err.len());
        assert!(
            !rig_file.is_null(),
            "manifest file load failed: {}",
            CStr::from_ptr(err.as_ptr() as *const _).to_string_lossy()
        );
        assert_eq!(p2l_model_kind(rig_file), MODEL_CUBISM);
        png_len = 0;
        assert!(!p2l_texture_png(rig_file, 0, &mut png_len, ptr::null_mut(), ptr::null_mut()).is_null());
        assert!(png_len > 0);
        p2l_rig_free(rig_file);
    }
    let _ = fs::remove_dir_all(&root);
}

#[test]
fn cjk_utf8_expression_and_motion_names_never_panic_on_char_boundaries() {
    use super::loader::clean_expression_id;

    // "微笑" is 6 UTF-8 bytes ('微' = 0..3, '笑' = 3..6); 6 - ".json".len() == 1 (inside '微').
    assert_eq!(clean_expression_id("微笑", "expressions/smile.exp3.json", "hero", 0), "微笑");
    assert_eq!(clean_expression_id("微笑.json", "", "hero", 0), "微笑");
    assert_eq!(clean_expression_id("微笑.EXP3.JSON", "", "hero", 0), "微笑");
    // Prefix length 5 ("hero1") lands inside a 2-char CJK stem ("微笑开心" = 12 bytes, index 5 is inside '笑').
    assert_eq!(clean_expression_id("", "expressions/微笑开心.exp3.json", "hero1", 1), "微笑开心");
    assert_eq!(clean_expression_id("", "expressions/角色.微笑.exp3.json", "角色", 2), "微笑");
    assert_eq!(clean_expression_id("微", "", "ab", 3), "微");
}

#[test]
fn prepare_inputs_passes_finite_repeating_parameters_directly_and_defaults_non_finite() {
    use crate::cubism::wasm_core::*;
    let _guard = core_test_lock();

    // Build a minimal WASM descriptor with 2 parameters:
    //   0: ParamRepeat [-30, 30], default 5, repeat = 1
    //   1: ParamPlain  [0, 1],    default 0.5, repeat = 0
    let mut desc = Vec::new();
    let push_u8 = |out: &mut Vec<u8>, v: u8| out.push(v);
    let push_u16 = |out: &mut Vec<u8>, v: u16| out.extend_from_slice(&v.to_le_bytes());
    let push_i32 = |out: &mut Vec<u8>, v: i32| out.extend_from_slice(&v.to_le_bytes());
    let push_u32 = |out: &mut Vec<u8>, v: u32| out.extend_from_slice(&v.to_le_bytes());
    let push_f32 = |out: &mut Vec<u8>, v: f32| out.extend_from_slice(&v.to_le_bytes());
    let push_str = |out: &mut Vec<u8>, s: &str| {
        push_u32(out, s.len() as u32);
        out.extend_from_slice(s.as_bytes());
    };

    for v in [200.0f32, 200.0, 100.0, 100.0, 100.0] {
        push_f32(&mut desc, v);
    }
    push_u32(&mut desc, 2);
    push_str(&mut desc, "ParamRepeat");
    push_i32(&mut desc, 0);
    push_f32(&mut desc, -30.0);
    push_f32(&mut desc, 30.0);
    push_f32(&mut desc, 5.0);
    push_i32(&mut desc, 1); // repeat = true

    push_str(&mut desc, "ParamPlain");
    push_i32(&mut desc, 0);
    push_f32(&mut desc, 0.0);
    push_f32(&mut desc, 1.0);
    push_f32(&mut desc, 0.5);
    push_i32(&mut desc, 0); // repeat = false

    push_u32(&mut desc, 1);
    push_str(&mut desc, "PartRoot");
    push_f32(&mut desc, 1.0);
    push_i32(&mut desc, -1);
    push_i32(&mut desc, -1);

    push_u32(&mut desc, 1);
    push_str(&mut desc, "Mesh0");
    push_u8(&mut desc, 4);
    push_u8(&mut desc, 1);
    push_i32(&mut desc, 0);
    push_i32(&mut desc, 500);
    push_f32(&mut desc, 1.0);
    push_i32(&mut desc, 0);
    push_i32(&mut desc, 0);
    for c in [1.0f32, 1.0, 1.0, 1.0, 0.0, 0.0, 0.0, 0.0] {
        push_f32(&mut desc, c);
    }
    push_u32(&mut desc, 0);
    push_u32(&mut desc, 3);
    for uv in [0.0f32, 0.0, 1.0, 0.0, 0.0, 1.0] {
        push_f32(&mut desc, uv);
    }
    push_u32(&mut desc, 3);
    for idx in [0u16, 1, 2] {
        push_u16(&mut desc, idx);
    }
    for pos in [0.0f32, 0.0, 0.5, 0.0, 0.0, 0.5] {
        push_f32(&mut desc, pos);
    }
    push_u32(&mut desc, 0);
    push_i32(&mut desc, 0);

    let moc = synthetic_moc3();
    unsafe {
        let tid = p2l_wasm_register_moc3(desc.as_ptr(), desc.len(), 0x0503_0000);
        assert_ne!(tid, 0);
        let mut err = [0i8; 256];
        let rig = p2l_rig_load(moc.as_ptr(), moc.len(), err.as_mut_ptr() as *mut _, err.len());
        assert!(!rig.is_null());
        let iid = p2l_wasm_last_instance();
        let mut ptrs = [0usize; 12];
        assert_eq!(p2l_wasm_instance_buffers(iid, ptrs.as_mut_ptr()), 3);

        p2l_behaviors(rig, 0);

        // Finite values on repeating (including upper boundary 30.0 and out-of-range 45.0 / -45.0)
        // and non-repeating parameters must pass straight through without host pre-wrapping/clamping.
        for (p0, p1) in [(30.0f32, 0.25f32), (45.0, 1.5), (-45.0, -0.5)] {
            p2l_set_parameter(rig, 0, p0);
            p2l_set_parameter(rig, 1, p1);
            p2l_wasm_prepare_update(rig, 0.0, STAGE_ALL);
            let param_buf = std::slice::from_raw_parts(ptrs[0] as *const f32, 2);
            assert_eq!(param_buf[0], p0, "repeating param must pass through unmodified");
            assert_eq!(param_buf[1], p1, "finite param must pass through unmodified");
        }

        // Non-finite values must fall back to the parameter's default.
        for (p0, p1) in [(f32::NAN, f32::INFINITY), (f32::NEG_INFINITY, f32::NAN)] {
            p2l_set_parameter(rig, 0, p0);
            p2l_set_parameter(rig, 1, p1);
            p2l_wasm_prepare_update(rig, 0.0, STAGE_ALL);
            let param_buf = std::slice::from_raw_parts(ptrs[0] as *const f32, 2);
            assert_eq!(param_buf[0], 5.0, "non-finite repeating param must fall back to default");
            assert_eq!(param_buf[1], 0.5, "non-finite plain param must fall back to default");
        }

        p2l_rig_free(rig);
        p2l_wasm_free_instance(iid);
        p2l_wasm_free_template(tid);
        assert_eq!(registry_counts(), (0, 0, None));
    }
}

#[test]
fn load_moc3_file_discovers_sibling_manifest_and_bare_companions() {
    let _guard = core_test_lock();
    let core_lib = mock_core_library();
    let lib_c = CString::new(core_lib.to_string_lossy().as_ref()).unwrap();
    let mut err = [0i8; 256];
    assert!(unsafe { p2l_set_cubism_core(lib_c.as_ptr(), err.as_mut_ptr() as *mut _, err.len()) });

    let base = std::env::temp_dir().join(format!("p2l_moc3_companion_test_{}", std::process::id()));
    let _ = fs::remove_dir_all(&base);

    // Case 1: Opening `hero.moc3` directly when sibling `hero.model3.json` exists must load its manifest & textures.
    let dir1 = base.join("with_manifest");
    fs::create_dir_all(dir1.join("hero.2048")).unwrap();
    fs::write(dir1.join("hero.moc3"), synthetic_moc3()).unwrap();
    fs::write(dir1.join("hero.2048/texture_00.png"), tiny_png_2x2()).unwrap();
    fs::write(
        dir1.join("hero.cdi3.json"),
        r#"{"Version":3,"Parameters":[{"Id":"ParamAngleX","GroupId":"","Name":"Head Turn"}],"ParameterGroups":[],"Parts":[]}"#,
    )
    .unwrap();
    fs::write(
        dir1.join("hero.model3.json"),
        r#"{"Version":3,"FileReferences":{"Moc":"hero.moc3","Textures":["hero.2048/texture_00.png"],"DisplayInfo":"hero.cdi3.json"}}"#,
    )
    .unwrap();

    let moc1 = CString::new(dir1.join("hero.moc3").to_string_lossy().as_ref()).unwrap();
    let rig1 = unsafe { p2l_rig_load_file(moc1.as_ptr(), 0, err.as_mut_ptr() as *mut _, err.len()) };
    assert!(!rig1.is_null(), "opening hero.moc3 with sibling manifest failed");
    unsafe {
        assert_eq!(p2l_texture_count(rig1), 1);
        let mut len = 0usize;
        let mut w = 0u32;
        let mut h = 0u32;
        let png_ptr = p2l_texture_png(rig1, 0, &mut len, &mut w, &mut h);
        assert!(!png_ptr.is_null() && len > 0 && w == 1 && h == 1);
        let pname = CStr::from_ptr(p2l_parameter_name(rig1, 0)).to_str().unwrap();
        assert_eq!(pname, "Head Turn");
        p2l_rig_free(rig1);
    }

    // Case 2: Opening bare `solo.moc3` with NO `.model3.json` must auto-discover `solo.2048/texture_00.png` + `.cdi3.json`.
    let dir2 = base.join("bare_moc3");
    fs::create_dir_all(dir2.join("solo.2048")).unwrap();
    fs::write(dir2.join("solo.moc3"), synthetic_moc3()).unwrap();
    fs::write(dir2.join("solo.2048/texture_00.png"), tiny_png_2x2()).unwrap();
    fs::write(
        dir2.join("solo.cdi3.json"),
        r#"{"Version":3,"Parameters":[{"Id":"ParamAngleX","GroupId":"","Name":"Bare Turn"}],"ParameterGroups":[],"Parts":[]}"#,
    )
    .unwrap();

    let moc2 = CString::new(dir2.join("solo.moc3").to_string_lossy().as_ref()).unwrap();
    let rig2 = unsafe { p2l_rig_load_file(moc2.as_ptr(), 0, err.as_mut_ptr() as *mut _, err.len()) };
    assert!(!rig2.is_null(), "opening bare solo.moc3 failed");
    unsafe {
        assert_eq!(p2l_texture_count(rig2), 1);
        let mut len = 0usize;
        let mut w = 0u32;
        let mut h = 0u32;
        let png_ptr = p2l_texture_png(rig2, 0, &mut len, &mut w, &mut h);
        assert!(!png_ptr.is_null() && len > 0 && w == 1 && h == 1);
        let pname = CStr::from_ptr(p2l_parameter_name(rig2, 0)).to_str().unwrap();
        assert_eq!(pname, "Bare Turn");
        p2l_rig_free(rig2);
    }

    let _ = fs::remove_dir_all(&base);
}

#[test]
fn utf8_texture_sort_key_and_multi_res_dir_selection() {
    use super::loader::{discover_moc_textures, texture_sort_key};

    // 1. Multibyte UTF-8 filenames with trailing digits must extract numeric suffixes cleanly without slicing inside a char.
    assert_eq!(texture_sort_key("hero.2048/贴图01.png").0, 1);
    assert_eq!(texture_sort_key("hero.2048/贴图02.png").0, 2);
    assert_eq!(texture_sort_key("hero.2048/贴图10.png").0, 10);
    assert_eq!(texture_sort_key("hero.2048/贴图.png").0, u32::MAX);
    assert_eq!(texture_sort_key("02.png").0, 2);

    let utf8_files = vec![
        "hero.2048/贴图10.png".to_string(),
        "hero.2048/贴图02.png".to_string(),
        "hero.2048/贴图01.png".to_string(),
    ];
    assert_eq!(
        discover_moc_textures(&utf8_files, "", "hero", false),
        vec![
            "hero.2048/贴图01.png".to_string(),
            "hero.2048/贴图02.png".to_string(),
            "hero.2048/贴图10.png".to_string(),
        ]
    );

    // 2. Multi-resolution tier0 directories (`hero.1024` + `hero.2048`) must choose only the single highest-resolution dir.
    let multi_res = vec![
        "hero.1024/texture_00.png".to_string(),
        "hero.1024/texture_01.png".to_string(),
        "hero.2048/texture_00.png".to_string(),
        "hero.2048/texture_01.png".to_string(),
    ];
    assert_eq!(
        discover_moc_textures(&multi_res, "", "hero", false),
        vec![
            "hero.2048/texture_00.png".to_string(),
            "hero.2048/texture_01.png".to_string(),
        ]
    );

    // 3. Tier1 directories must also avoid interleaving across directories and prefer `textures/` over arbitrary dirs.
    let multi_tier1 = vec![
        "alt/texture_00.png".to_string(),
        "alt/texture_01.png".to_string(),
        "textures/texture_01.png".to_string(),
        "textures/texture_00.png".to_string(),
    ];
    assert_eq!(
        discover_moc_textures(&multi_tier1, "", "hero", false),
        vec![
            "textures/texture_00.png".to_string(),
            "textures/texture_01.png".to_string(),
        ]
    );
}

#[test]
fn bare_moc3_in_multi_model_folder_isolates_companion_assets() {
    let _guard = core_test_lock();
    let core_lib = mock_core_library();
    let lib_c = CString::new(core_lib.to_string_lossy().as_ref()).unwrap();
    let mut err = [0i8; 256];
    assert!(unsafe { p2l_set_cubism_core(lib_c.as_ptr(), err.as_mut_ptr() as *mut _, err.len()) });

    let dir = std::env::temp_dir().join(format!("p2l_multi_model_isolation_{}", std::process::id()));
    let _ = fs::remove_dir_all(&dir);
    fs::create_dir_all(dir.join("hero.1024")).unwrap();
    fs::create_dir_all(dir.join("hero.2048")).unwrap();
    fs::create_dir_all(dir.join("villain.2048")).unwrap();
    fs::create_dir_all(dir.join("textures")).unwrap();
    fs::create_dir_all(dir.join("expressions")).unwrap();
    fs::create_dir_all(dir.join("motions")).unwrap();

    let png_small = tiny_png_2x2();
    // Give hero.2048 two pages (texture_00 + texture_01) and hero.1024 only one page so selection is observable.
    fs::write(dir.join("hero.moc3"), synthetic_moc3()).unwrap();
    fs::write(dir.join("hero.1024/texture_00.png"), &png_small).unwrap();
    fs::write(dir.join("hero.2048/texture_00.png"), &png_small).unwrap();
    fs::write(dir.join("hero.2048/texture_01.png"), &png_small).unwrap();
    fs::write(
        dir.join("hero.cdi3.json"),
        r#"{"Version":3,"Parameters":[{"Id":"ParamAngleX","GroupId":"","Name":"Hero Turn"}],"ParameterGroups":[],"Parts":[]}"#,
    )
    .unwrap();
    fs::write(
        dir.join("expressions/hero.smile.exp3.json"),
        r#"{"Type":"Live2D Expression","FadeInTime":0.0,"FadeOutTime":0.0,"Parameters":[{"Id":"ParamAngleX","Value":5.0,"Blend":"Add"}]}"#,
    )
    .unwrap();
    fs::write(
        dir.join("motions/hero_idle.motion3.json"),
        r#"{"Version":3,"Meta":{"Duration":1.0,"Fps":30.0,"Loop":true},"Curves":[]}"#,
    )
    .unwrap();

    // Unrelated second model in the same folder
    fs::write(dir.join("villain.moc3"), synthetic_moc3()).unwrap();
    fs::write(
        dir.join("villain.model3.json"),
        r#"{"Version":3,"FileReferences":{"Moc":"villain.moc3","Textures":["villain.2048/texture_00.png"]}}"#,
    )
    .unwrap();
    fs::write(dir.join("villain.2048/texture_00.png"), &png_small).unwrap();
    fs::write(
        dir.join("villain.cdi3.json"),
        r#"{"Version":3,"Parameters":[{"Id":"ParamAngleX","GroupId":"","Name":"Villain Turn"}],"ParameterGroups":[],"Parts":[]}"#,
    )
    .unwrap();
    fs::write(
        dir.join("expressions/villain.angry.exp3.json"),
        r#"{"Type":"Live2D Expression","FadeInTime":0.0,"FadeOutTime":0.0,"Parameters":[{"Id":"ParamAngleX","Value":-5.0,"Blend":"Add"}]}"#,
    )
    .unwrap();
    fs::write(
        dir.join("expressions/shared.exp3.json"),
        r#"{"Type":"Live2D Expression","FadeInTime":0.0,"FadeOutTime":0.0,"Parameters":[{"Id":"ParamAngleX","Value":1.0,"Blend":"Add"}]}"#,
    )
    .unwrap();
    fs::write(
        dir.join("motions/villain_wave.motion3.json"),
        r#"{"Version":3,"Meta":{"Duration":1.0,"Fps":30.0,"Loop":false},"Curves":[]}"#,
    )
    .unwrap();
    fs::write(dir.join("textures/texture_00.png"), &png_small).unwrap();

    // Third bare model with no matching companion assets at all
    fs::write(dir.join("lone.moc3"), synthetic_moc3()).unwrap();

    unsafe {
        // 1. Opening `hero.moc3` gets only `hero.2048` (2 pages, not interleaved with `hero.1024` or `villain.2048`),
        //    `hero.cdi3.json`, `hero.smile.exp3.json`, and `hero_idle.motion3.json`.
        let hero_c = CString::new(dir.join("hero.moc3").to_string_lossy().as_ref()).unwrap();
        let hero_rig = p2l_rig_load_file(hero_c.as_ptr(), 0, err.as_mut_ptr() as *mut _, err.len());
        assert!(!hero_rig.is_null(), "opening hero.moc3 failed");
        assert_eq!(p2l_texture_count(hero_rig), 2, "expected only hero.2048's 2 textures");
        assert_eq!(
            CStr::from_ptr(p2l_parameter_name(hero_rig, 0)).to_str().unwrap(),
            "Hero Turn"
        );
        assert_eq!(p2l_expression_count(hero_rig), 1);
        assert_eq!(
            CStr::from_ptr(p2l_expression_id(hero_rig, 0)).to_str().unwrap(),
            "smile"
        );
        assert_eq!(p2l_clip_count(hero_rig), 1);
        assert_eq!(
            CStr::from_ptr(p2l_clip_id(hero_rig, 0)).to_str().unwrap(),
            "hero_idle"
        );
        p2l_rig_free(hero_rig);

        // 2. Opening `lone.moc3` must NOT attach unrelated textures, cdi3, expressions, or motions.
        let lone_c = CString::new(dir.join("lone.moc3").to_string_lossy().as_ref()).unwrap();
        let lone_rig = p2l_rig_load_file(lone_c.as_ptr(), 0, err.as_mut_ptr() as *mut _, err.len());
        assert!(!lone_rig.is_null(), "opening lone.moc3 failed");
        let mut png_len = 0usize;
        assert!(
            p2l_texture_png(lone_rig, 0, &mut png_len, ptr::null_mut(), ptr::null_mut()).is_null(),
            "lone.moc3 must not inherit unrelated model textures"
        );
        assert_eq!(
            CStr::from_ptr(p2l_parameter_name(lone_rig, 0)).to_str().unwrap(),
            "ParamAngleX"
        );
        assert_eq!(p2l_expression_count(lone_rig), 0);
        assert_eq!(p2l_clip_count(lone_rig), 0);
        p2l_rig_free(lone_rig);
    }

    let _ = fs::remove_dir_all(&dir);
}

#[test]
fn cubism_archive_rejects_drive_prefix_unc_and_non_png_texture_reads() {
    use crate::cubism::archive::normalize_rel_path;

    assert!(normalize_rel_path("C:/Windows/win.ini").is_err());
    assert!(normalize_rel_path("C:\\Windows\\win.ini").is_err());
    assert!(normalize_rel_path("//attacker/share/a.moc3").is_err());
    assert!(normalize_rel_path("\\\\attacker\\share\\a.moc3").is_err());
    assert!(normalize_rel_path("/etc/passwd").is_err());
    assert!(normalize_rel_path("../secret.png").is_err());
    assert!(normalize_rel_path("textures/a.png:ads").is_err());
    assert_eq!(normalize_rel_path("textures\\page0.png").unwrap(), "textures/page0.png");

    // Non-PNG files referenced in FileReferences.Textures must never be embedded as raw PNG data.
    let _guard = core_test_lock();
    let lib = mock_core_library();
    let c_lib = CString::new(lib.to_str().unwrap()).unwrap();
    let mut err = [0i8; 512];

    let dir = std::env::temp_dir().join(format!("p2l_cubism_sec_test_{}", std::process::id()));
    let _ = fs::remove_dir_all(&dir);
    fs::create_dir_all(&dir).unwrap();
    fs::write(dir.join("hero.moc3"), synthetic_moc3()).unwrap();
    fs::write(dir.join("secret.txt"), b"SUPER_SECRET_TOKEN_12345").unwrap();
    fs::write(
        dir.join("hero.model3.json"),
        br#"{"Version":3,"FileReferences":{"Moc":"hero.moc3","Textures":["secret.txt"]}}"#,
    )
    .unwrap();

    unsafe {
        assert!(p2l_set_cubism_core(c_lib.as_ptr(), err.as_mut_ptr() as *mut _, err.len()));
        let c_file = CString::new(dir.join("hero.model3.json").to_string_lossy().as_ref()).unwrap();
        let rig = p2l_rig_load_file(c_file.as_ptr(), 0, err.as_mut_ptr() as *mut _, err.len());
        assert!(!rig.is_null(), "loading model failed");
        let mut png_len = 0usize;
        assert!(
            p2l_texture_png(rig, 0, &mut png_len, ptr::null_mut(), ptr::null_mut()).is_null(),
            "non-PNG file must not be returned as texture data"
        );
        p2l_rig_free(rig);
    }
    let _ = fs::remove_dir_all(&dir);
}
