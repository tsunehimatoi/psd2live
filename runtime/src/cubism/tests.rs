//! End-to-end tests for the `cubism-host` layer using a clean-room synthetic mock `Live2DCubismCore`
//! shared library compiled on the fly during `cargo test`. MIT License.

use crate::ffi::*;
use std::ffi::{CStr, CString};
use std::fs;
use std::path::PathBuf;
use std::process::Command;
use std::ptr;
use std::sync::OnceLock;

fn mock_core_library() -> PathBuf {
    static LIB_PATH: OnceLock<PathBuf> = OnceLock::new();
    LIB_PATH
        .get_or_init(|| {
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

fn build_qdpreview_bundle() -> Vec<u8> {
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

    let manifest_path = b"hero.model3.json";
    let mut out = Vec::new();
    out.extend_from_slice(b"QDPREVIEW");
    out.extend_from_slice(&1u32.to_le_bytes());
    out.extend_from_slice(&(manifest_path.len() as u32).to_le_bytes());
    out.extend_from_slice(&(assets.len() as u32).to_le_bytes());
    out.extend_from_slice(manifest_path);
    for (path, payload) in assets {
        out.extend_from_slice(&(path.len() as u32).to_le_bytes());
        out.extend_from_slice(&(payload.len() as u64).to_le_bytes());
        out.extend_from_slice(path.as_bytes());
        out.extend_from_slice(payload);
    }
    out
}

#[test]
fn unified_abi_loads_and_evaluates_cubism_moc3_and_bundles_with_full_capabilities() {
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

        // 2. Auto-detect full QDPREVIEW Cubism 5.3 bundle through p2l_model_load!
        let bundle = build_qdpreview_bundle();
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
