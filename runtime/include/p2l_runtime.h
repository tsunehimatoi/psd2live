/*
 * PSD2Live runtime: plays .p2lrt rigs compiled by PSD2Live (and, when built with cubism-host and given a
 * user-installed Live2DCubismCore library, Cubism .moc3 / .model3.json / .zip models) through one
 * unified C ABI. MIT License.
 *
 * One handle per loaded rig holds its parameters, clip player and physics. Set parameter values, call
 * p2l_update (clips, physics, deformation) or p2l_evaluate (deformation only), then read each mesh's
 * vertices in canvas pixels (y down) and draw them back to front in p2l_render_order. Pointers returned
 * stay valid until the handle is freed; pose data until the next evaluation. A null handle is accepted
 * everywhere and returns zeros; an index out of range on a working handle returns NULL for strings and
 * pointers, -1 for indices and modes, NaN for values and false for the functions that report success.
 *
 * Several rigs of one character share its file through a model: p2l_model_load once, p2l_rig_create per
 * character. p2l_rig_load is the two in one. Both functions auto-detect .p2lrt, .moc3 and .zip
 * payloads; p2l_model_load_file and p2l_rig_load_file also accept .model3.json files and model directories.
 *
 * Threads: a model is read-only and may be shared by rigs on any threads. A rig must not be used from two
 * threads at once, reads included (p2l_bone_transform, for one, updates the rig); different rigs may run on
 * different threads.
 *
 * A call that panics inside the runtime (a bug, or a rig the reader let through that cannot be evaluated)
 * never unwinds into the host: the call returns as for a null handle, the handle fails, p2l_rig_failure
 * tells why, and from then on it acts as a null handle until p2l_rig_free.
 *
 * Drawing. The reference is the software rasterizer in PSD2Live (format-compile, SoftwareRasterizer), which
 * follows the editor's compositing; the web player, the Godot node and the editor's preview draw the same way.
 * - Textures hold straight (not premultiplied) alpha. Sample them bilinearly; the rules below work on
 *   premultiplied color (rgb*a, a).
 * - A mesh's fragment: c = texel; c.rgb *= multiply; c.rgb += screen*c.a - c.rgb*screen; then c *= opacity*k,
 *   where k is the mask coverage, 1 without masks.
 * - Masks: coverage is the source-over union of the mask meshes' texture alpha at the point,
 *   1 - product(1 - alpha). Draw mask meshes at their own vertices with their culling flags and ignore
 *   their colors and opacity, but leave out those out of effect (P2L_MESH_INACTIVE): they cover nothing. An
 *   inverted mask takes 1 - coverage.
 * - Culling: with culling on, only Cubism's front faces draw: those with (b - a) x (c - a) < 0 in canvas
 *   coordinates (x right, y down), which turn counter-clockwise as the picture shows them.
 * - Compositing a source s over the destination d, both premultiplied, by a color blend mode and an alpha
 *   blend mode:
 *   P2L_BLEND_CUBISM_ADD (any alpha mode)       rgb = s.rgb + d.rgb, a = d.a
 *   P2L_BLEND_CUBISM_MULTIPLY (any alpha mode)  rgb = s.rgb*d.rgb + d.rgb*(1 - s.a), a = d.a
 *   P2L_BLEND_NORMAL with P2L_ALPHA_OVER        s + d*(1 - s.a)
 *   every other pair                            with Cs, Cb the unpremultiplied colors and B(Cb, Cs) the
 *     mode's W3C blend function (NORMAL: Cs; CUBISM_ADD, ADD and ADD_GLOW: min(1, Cb + Cs); the multiplies:
 *     Cb*Cs; the rest as named): overlap p = s.a*d.a, or min(s.a, d.a) for CONJOINT_OVER, or
 *     max(s.a + d.a - 1, 0) for DISJOINT_OVER; w = p/s.a; m = (1 - w)*Cs + w*B; the alpha mode's factors
 *     OVER Fa = 1, Fb = 1 - s.a; ATOP Fa = d.a, Fb = 1 - s.a; OUT Fa = 0, Fb = 1 - s.a (the source erases);
 *     CONJOINT_OVER Fa = 1, Fb = s.a >= d.a ? 0 : 1 - s.a/d.a; DISJOINT_OVER Fa = 1, Fb = min(1, (1 - s.a)/d.a);
 *     rgb = s.a*Fa*m + d.a*Fb*Cb, a = s.a*Fa + d.a*Fb, everything clamped to 0..1.
 * - Isolated groups (p2l_render_commands): draw the group's commands into a cleared layer; then the layer's
 *   pixel, unpremultiplied, takes the group's multiply and screen colors as a mesh's texel does, its alpha is
 *   scaled by the group's opacity and mask coverage, and it composites by the group's modes (p2l_part_composite,
 *   p2l_part_masks, p2l_part_group). Players that do not isolate draw p2l_render_order instead.
 */
#ifndef P2L_RUNTIME_H
#define P2L_RUNTIME_H

#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

/* The ABI this header declares. The major version changes when a function changes or goes, the minor one when
 * functions are added. A host built against this header works with a library whose p2l_abi_version() passes
 * P2L_ABI_COMPATIBLE; a library without p2l_abi_version predates ABI 1.0. 1.1 adds models, update stages, the
 * host layer, parts and isolated groups, alpha blending and what the file says about parameters, clips and the
 * parameter panel. 1.2 adds clip layers with priorities, clip events, several expressions at once, the rig's
 * opacity, color overrides, physics wind and stabilization, behavior settings and lip sync from audio. 1.3 adds the
 * software renderer, p2l_render. 1.4 adds what changed per mesh, a log and a host allocator. 1.5 adds the unified
 * Cubism .moc3 / .model3.json host layer (optional at build time), file/directory loaders, layout, clip sounds and
 * group queries, and rig settled state. 1.6 adds depth-ordered pixel-accurate hit testing with pass-through
 * and occluder touch policies, mesh bounds, and zero-readback occupied rectangle clustering. 1.7 adds native
 * same-device/same-queue Metal and Direct3D 12 GPU rendering (plus a reference software GPU backend) for zero-copy
 * rig previews and binary canvas/atlas scene streams. 1.8 adds native OpenGL 3.3 Core / OpenGL ES 3.0,
 * Direct3D 11, and Vulkan 1.1+ GPU backends alongside iOS Metal and Android/iOS/HarmonyOS NEXT Cubism host support.
 * 1.9 adds GPU rig drawing through a full matrix, p2l_gpu_draw_rig_transform, expression priorities,
 * p2l_set_expression_priority, and P2L_MESH_INACTIVE for hosts that draw masks themselves.
 * 1.10 adds per-mesh host opacity overrides (p2l_set_mesh_opacity, p2l_mesh_host_opacity), bulk override
 * clearing and parameter reset (p2l_clear_overrides, P2L_OVERRIDE_*, p2l_reset_parameters), host color override
 * readback (p2l_mesh_host_colors, p2l_part_host_colors), per-mesh host draw order overrides
 * (p2l_set_mesh_draw_order, p2l_mesh_host_draw_order), O(1) ID-to-index lookups (p2l_clip_index, p2l_mesh_index,
 * p2l_part_index, p2l_bone_index, p2l_expression_index, p2l_hit_area_index, p2l_surface_index), and expression
 * state readback (p2l_expression_weight, p2l_expression_priority). */
#define P2L_ABI_VERSION_MAJOR 1
#define P2L_ABI_VERSION_MINOR 10
#define P2L_ABI_VERSION ((P2L_ABI_VERSION_MAJOR << 16) | P2L_ABI_VERSION_MINOR)
#define P2L_ABI_COMPATIBLE(v) (((v) >> 16) == P2L_ABI_VERSION_MAJOR && ((v) & 0xffffu) >= P2L_ABI_VERSION_MINOR)
/* The ABI the library implements, major << 16 | minor. */
uint32_t p2l_abi_version(void);

typedef struct P2lRig P2lRig;
typedef struct P2lModel P2lModel;
typedef struct P2lGpu P2lGpu;
typedef struct P2lGpuTarget P2lGpuTarget;

/* What goes wrong (loads that fail, rigs that fail, pages the renderer cannot decode) goes to [log] with [user];
 * NULL for none. Any thread may set it; it is called from the thread the failing call runs on. */
#define P2L_LOG_ERROR 0
#define P2L_LOG_WARNING 1
typedef void (*P2lLog)(int32_t level, const char *message, void *user);
void p2l_set_log(P2lLog log, void *user);
/* All the runtime's memory from [allocate] and [free] (sizes and alignments as given) from now on. Call it first,
 * from one thread, before anything else of the runtime: false, changing nothing, once the runtime has taken memory
 * from the system, for a missing function, or in a build without the host-allocator feature. */
typedef void *(*P2lAllocate)(size_t size, size_t align, void *user);
typedef void (*P2lFree)(void *pointer, size_t size, size_t align, void *user);
bool p2l_set_allocator(P2lAllocate allocate, P2lFree free, void *user);

/* Whether this binary was compiled with the optional Cubism .moc3 host layer (--features cubism-host; false by default). */
bool p2l_cubism_host_enabled(void);
/* Configures the user-downloaded Live2DCubismCore library from [library_path] (a shared library file, an extracted
 * CubismSdkForNative folder, or NULL/empty to auto-discover from CUBISM_SDK_ROOT or ~/.psd2live/cubism). */
bool p2l_set_cubism_core(const char *library_path, char *error, size_t error_capacity);
/* The loaded Live2DCubismCore csmGetVersion() word (major << 24 | minor << 16 | patch), or 0 when unavailable. */
uint32_t p2l_cubism_core_version(void);

/* Loads [len] bytes of a .p2lrt file (version 1 or 2) or, when cubism-host is enabled, a .moc3 or .zip
 * bundle (auto-detected); on failure returns NULL and writes a message into [error]. */
P2lRig *p2l_rig_load(const uint8_t *bytes, size_t len, char *error, size_t error_capacity);
/* p2l_rig_load with flags: P2L_LOAD_VERIFY_CRC checks every chunk that carries a CRC. */
#define P2L_LOAD_VERIFY_CRC 1u
P2lRig *p2l_rig_load_ex(const uint8_t *bytes, size_t len, uint32_t flags, char *error, size_t error_capacity);
/* Loads a .p2lrt, .model3.json, .moc3, .zip file or model directory from [file_path]. */
P2lRig *p2l_rig_load_file(const char *file_path, uint32_t flags, char *error, size_t error_capacity);
/* A model to create rigs from, read as p2l_rig_load_ex reads; NULL with a message in [error] on failure. */
P2lModel *p2l_model_load(const uint8_t *bytes, size_t len, uint32_t flags, char *error, size_t error_capacity);
/* A model loaded from [file_path] (.p2lrt, .model3.json, .moc3, .zip or directory). */
P2lModel *p2l_model_load_file(const char *file_path, uint32_t flags, char *error, size_t error_capacity);
/* Lets go of the model; the rigs created from it keep it until they are freed. */
void p2l_model_free(P2lModel *model);
/* A rig on [model] at its defaults, sharing the model with every rig created from it; NULL with a message in
 * [error] when its first evaluation fails. */
P2lRig *p2l_rig_create(const P2lModel *model, char *error, size_t error_capacity);
/* The underlying format of [rig]: P2L_MODEL_P2LRT (1), P2L_MODEL_CUBISM (2), or P2L_MODEL_NONE (0) for NULL/failed. */
#define P2L_MODEL_NONE 0
#define P2L_MODEL_P2LRT 1
#define P2L_MODEL_CUBISM 2
int32_t p2l_model_kind(const P2lRig *rig);
/* The Cubism .moc3 format version (1..6) for a Cubism model, or 0 for a .p2lrt rig. */
uint32_t p2l_moc_version(const P2lRig *rig);
/* The versions and chunks this runtime reads, e.g. "1,2 STRS/1 CANV/1 ...": major versions, then tag/newest version. */
const char *p2l_format_support(void);
void p2l_rig_free(P2lRig *rig);
/* Why a call on the handle panicked, after which it acts as a null handle; NULL while it works. */
const char *p2l_rig_failure(const P2lRig *rig);
/* The library's build version, "major.minor.patch"; p2l_abi_version tells which functions it has. */
const char *p2l_version(void);
void p2l_canvas(const P2lRig *rig, float *width, float *height);
/* Where the canvas origin sits in canvas pixels, and the pixels in a model unit (0 when the file names none). */
void p2l_canvas_origin(const P2lRig *rig, float *x, float *y, float *pixels_per_unit);

/* Parameters */
uint32_t p2l_parameter_count(const P2lRig *rig);
const char *p2l_parameter_id(const P2lRig *rig, uint32_t index);
const char *p2l_parameter_name(const P2lRig *rig, uint32_t index);
int32_t p2l_parameter_index(const P2lRig *rig, const char *id);
bool p2l_parameter_range(const P2lRig *rig, uint32_t index, float *min, float *max, float *default_value);
/* P2L_PARAMETER_REPEAT: values beyond the range wrap; P2L_PARAMETER_BLEND_SHAPE: it weighs blend shapes. */
#define P2L_PARAMETER_REPEAT 1u
#define P2L_PARAMETER_BLEND_SHAPE 2u
uint32_t p2l_parameter_flags(const P2lRig *rig, uint32_t index);
/* The values a parameter panel snaps the parameter to, ascending; returns how many there are. */
uint32_t p2l_parameter_snaps(const P2lRig *rig, uint32_t index, float *out, uint32_t capacity);
/* The pose the host sets, p2l_parameter_count values: what every update and evaluation starts from. Clips,
 * expressions, behaviors and physics apply over a copy of it, so additive layers never accumulate here. */
float *p2l_parameter_values(P2lRig *rig);
/* The values the last evaluation used, after every layer; read-only. */
const float *p2l_parameter_current(const P2lRig *rig);
void p2l_set_parameter(P2lRig *rig, uint32_t index, float value);
/* The host's layer, for face tracking and the like: after clips, expressions and behaviors, before physics,
 * the parameter moves toward [value] by [weight] 0..1 (1 replaces). Weight 0 takes the layer off it. */
bool p2l_set_parameter_override(P2lRig *rig, uint32_t index, float value, float weight);
void p2l_clear_parameter_overrides(P2lRig *rig);
/* Bulk override flags for p2l_clear_overrides (ABI 1.10). */
#define P2L_OVERRIDE_PARAMETERS 1u
#define P2L_OVERRIDE_OPACITY 2u
#define P2L_OVERRIDE_COLORS 4u
#define P2L_OVERRIDE_DRAW_ORDER 8u
#define P2L_OVERRIDE_TOUCH 16u
#define P2L_OVERRIDE_ALL 31u
/* Clears the selected host overrides (parameter overrides, rig/part/mesh host opacities, part/mesh host colors,
 * mesh host draw orders, and/or per-mesh touch policies) from the next evaluation. */
void p2l_clear_overrides(P2lRig *rig, uint32_t mask);
/* Resets every parameter in the host's base pose back to its default value. */
void p2l_reset_parameters(P2lRig *rig);
/* Parameters with a role such as "EyeBlink" or "LipSync"; returns how many there are. */
uint32_t p2l_role_parameters(const P2lRig *rig, const char *role, uint32_t *out, uint32_t capacity);

/* Parameter panel: pairs shown as one two-dimensional control (horizontal, vertical; returns the pair count),
 * and the group tree in pre-order, each node followed by its children. */
uint32_t p2l_gui_joysticks(const P2lRig *rig, uint32_t *out, uint32_t capacity);
uint32_t p2l_gui_node_count(const P2lRig *rig);
/* The parameter a leaf shows (-1 for a group), how many nodes follow as its children, whether it starts open. */
bool p2l_gui_node(const P2lRig *rig, uint32_t index, int32_t *parameter, uint32_t *children, bool *open);
const char *p2l_gui_node_id(const P2lRig *rig, uint32_t index);
const char *p2l_gui_node_name(const P2lRig *rig, uint32_t index);
/* 0 no label, 1 a preset named in [preset], 2 a custom color in [argb]. */
int32_t p2l_gui_node_label(const P2lRig *rig, uint32_t index, const char **preset, uint32_t *argb);

/* Evaluation */
/* Deforms the rig at the host's pose alone: what an earlier update's clips and physics added is not kept. */
void p2l_evaluate(P2lRig *rig);
/* Advances clips, behaviors and physics by [dt] seconds over the current values, then evaluates. */
void p2l_update(P2lRig *rig, float dt);
/* p2l_update running only the layers in [stages], in this order but for the graph, which runs between clips and
 * expressions; the others neither advance nor apply. */
#define P2L_STAGE_CLIPS 1u
#define P2L_STAGE_EXPRESSIONS 2u
#define P2L_STAGE_BEHAVIORS 4u
#define P2L_STAGE_POSES 8u
#define P2L_STAGE_PHYSICS 16u
#define P2L_STAGE_SIM 32u
#define P2L_STAGE_GRAPH 64u
#define P2L_STAGE_ALL 127u
void p2l_update_stages(P2lRig *rig, float dt, uint32_t stages);
/* Whether clips, expressions, gaze, poses, pendulum physics and live simulations are all currently at rest. */
bool p2l_settled(const P2lRig *rig);
void p2l_physics_reset(P2lRig *rig);
/* Wind on every pendulum besides gravity, in physics units (x right, y down), as Cubism's physics wind. */
void p2l_physics_wind(P2lRig *rig, float x, float y);
/* Hangs every pendulum at rest under the last evaluation's pose, as Cubism's stabilization does, and evaluates. */
void p2l_physics_stabilize(P2lRig *rig);
/* The rig's opacity, 0..1, multiplying every mesh on top of what clips set (1 until set); p2l_opacity gives the
 * product at the last update. */
void p2l_set_opacity(P2lRig *rig, float opacity);
float p2l_opacity(const P2lRig *rig);
/* Colors in place of a mesh's evaluated multiply and screen colors (three floats each; a null one stands for
 * white multiply or black screen), from the next evaluation; both null gives the mesh its own back. The part
 * version covers every mesh under the part without colors of its own set. */
bool p2l_set_mesh_colors(P2lRig *rig, uint32_t index, const float *multiply, const float *screen);
bool p2l_set_part_colors(P2lRig *rig, uint32_t index, const float *multiply, const float *screen);
/* Host color overrides readback (ABI 1.10): true when a host override is currently set on the mesh/part,
 * writing three floats each into non-NULL [multiply] and [screen]; false otherwise. */
bool p2l_mesh_host_colors(const P2lRig *rig, uint32_t index, float *multiply, float *screen);
bool p2l_part_host_colors(const P2lRig *rig, uint32_t index, float *multiply, float *screen);

/* Behaviors: P2L_BLINK | P2L_BREATH | P2L_LOOK | P2L_LIP_SYNC; blinking and breathing start on. */
#define P2L_BLINK 1u
#define P2L_BREATH 2u
#define P2L_LOOK 4u
#define P2L_LIP_SYNC 8u
void p2l_behaviors(P2lRig *rig, uint32_t flags);
/* Reseeds the blink timing. Every rig after the first in a process gets a seed of its own, so rigs side by
 * side do not blink together; a host wanting the same blinks every run seeds them. */
void p2l_behavior_seed(P2lRig *rig, uint32_t seed);
/* Blink timing in seconds: the interval drawn evenly between the two, then how long the eyes take to close, stay
 * closed and open (2..6, 0.1, 0.05, 0.15 until set); false, changing nothing, for negative or reversed times. */
bool p2l_blink_settings(P2lRig *rig, float interval_min, float interval_max, float closing, float closed, float opening);
/* How strongly breathing sways and gaze turns, and how quickly gaze follows; 1 each until set. */
bool p2l_behavior_strength(P2lRig *rig, float sway, float look, float look_speed);
/* Lip sync from audio: the root mean square of [count] samples (-1..1) times [gain], clamped to 0..1, becomes
 * the mouth opening (as p2l_lip_sync); returns it. */
float p2l_lip_sync_samples(P2lRig *rig, const float *samples, size_t count, float gain);
/* Where to look, each axis -1..1 (x right, y up). */
void p2l_look_at(P2lRig *rig, float x, float y);
/* Mouth opening 0..1. */
void p2l_lip_sync(P2lRig *rig, float level);

/* Clips */
uint32_t p2l_clip_count(const P2lRig *rig);
const char *p2l_clip_id(const P2lRig *rig, uint32_t index);
const char *p2l_clip_name(const P2lRig *rig, uint32_t index);
/* O(1) ID-to-index lookup (ABI 1.10), returning -1 when not found or on NULL arguments. */
int32_t p2l_clip_index(const P2lRig *rig, const char *id);
/* The group a clip belongs to, such as "Idle"; empty when none. */
const char *p2l_clip_group(const P2lRig *rig, uint32_t index);
/* The optional sound file path referenced by a clip in .model3.json; empty when none. */
const char *p2l_clip_sound(const P2lRig *rig, uint32_t index);
/* How many clips belong to [group] (e.g. "Idle", "TapBody"), and the clip index of [entry] within [group] (-1 if none). */
uint32_t p2l_group_clip_count(const P2lRig *rig, const char *group);
int32_t p2l_group_clip(const P2lRig *rig, const char *group, uint32_t entry);
/* Length in seconds, frame rate, whether it loops, and its fade times (1 second when the file names none). */
bool p2l_clip_info(const P2lRig *rig, uint32_t index, float *duration, float *fps, bool *looping, float *fade_in,
                   float *fade_out);
/* Starts clip [index], fading out the current one (every replaced clip finishes its fade); -1 stops. */
void p2l_play(P2lRig *rig, int32_t index);
/* The clip playing, or -1. */
int32_t p2l_clip_playing(const P2lRig *rig);
/* The playing clip's time, wrapped for a loop and held at the end for a one-shot. */
float p2l_clip_time(const P2lRig *rig);
/* Moves the playing clip to [time] seconds; its fade-in goes on as it was. */
void p2l_clip_seek(P2lRig *rig, float time);
bool p2l_clip_finished(const P2lRig *rig);
/* Clip layers, as Cubism's motion managers: each plays one clip at a time over the layers below it, at its
 * weight (1 until set). p2l_play and the p2l_clip_* functions drive layer 0. A clip starts on a layer when its
 * priority is at least that of the clip playing there (0 once that finishes or stops); -1 stops the layer. */
#define P2L_MAX_LAYERS 16u
bool p2l_play_layer(P2lRig *rig, uint32_t layer, int32_t index, uint32_t priority);
bool p2l_set_layer_weight(P2lRig *rig, uint32_t layer, float weight);
/* What the layer plays: the clip (-1 for none), its time, its priority and whether it is a finished one-shot. */
bool p2l_layer_state(const P2lRig *rig, uint32_t layer, int32_t *clip, float *time, uint32_t *priority, bool *finished);
void p2l_layer_seek(P2lRig *rig, uint32_t layer, float time);
/* The clip events (Cubism motion user data) the last update passed, in order: the event's text, and the layer,
 * clip and clip time it came from. A loop fires them every pass; a seek does not fire what it jumps over. */
uint32_t p2l_event_count(const P2lRig *rig);
const char *p2l_event(const P2lRig *rig, uint32_t index, uint32_t *layer, int32_t *clip, float *time);

/* Meshes */
uint32_t p2l_mesh_count(const P2lRig *rig);
const char *p2l_mesh_id(const P2lRig *rig, uint32_t index);
const char *p2l_mesh_name(const P2lRig *rig, uint32_t index);
int32_t p2l_mesh_index(const P2lRig *rig, const char *id);
uint32_t p2l_mesh_vertex_count(const P2lRig *rig, uint32_t index);
const float *p2l_mesh_uvs(const P2lRig *rig, uint32_t index);
const uint32_t *p2l_mesh_indices(const P2lRig *rig, uint32_t index, uint32_t *count);
int32_t p2l_mesh_texture(const P2lRig *rig, uint32_t index);
/* Color blend modes (see Drawing above): Cubism's three, then the extended modes. */
#define P2L_BLEND_NORMAL 0
#define P2L_BLEND_CUBISM_ADD 1
#define P2L_BLEND_CUBISM_MULTIPLY 2
#define P2L_BLEND_ADD 3
#define P2L_BLEND_ADD_GLOW 4
#define P2L_BLEND_DARKEN 5
#define P2L_BLEND_MULTIPLY 6
#define P2L_BLEND_COLOR_BURN 7
#define P2L_BLEND_LINEAR_BURN 8
#define P2L_BLEND_LIGHTEN 9
#define P2L_BLEND_SCREEN 10
#define P2L_BLEND_COLOR_DODGE 11
#define P2L_BLEND_OVERLAY 12
#define P2L_BLEND_SOFT_LIGHT 13
#define P2L_BLEND_HARD_LIGHT 14
#define P2L_BLEND_LINEAR_LIGHT 15
#define P2L_BLEND_HUE 16
#define P2L_BLEND_COLOR 17
/* The color blend mode, and whether the mesh culls back faces. */
int32_t p2l_mesh_blend(const P2lRig *rig, uint32_t index, bool *culling);
/* Alpha blend modes, Cubism 5.3's. */
#define P2L_ALPHA_OVER 0
#define P2L_ALPHA_ATOP 1
#define P2L_ALPHA_OUT 2
#define P2L_ALPHA_CONJOINT_OVER 3
#define P2L_ALPHA_DISJOINT_OVER 4
int32_t p2l_mesh_alpha_blend(const P2lRig *rig, uint32_t index);
/* The part holding the mesh, or -1. */
int32_t p2l_mesh_part(const P2lRig *rig, uint32_t index);
uint32_t p2l_mesh_masks(const P2lRig *rig, uint32_t index, uint32_t *out, uint32_t capacity, bool *inverted);
const float *p2l_mesh_vertices(const P2lRig *rig, uint32_t index);
float p2l_mesh_opacity(const P2lRig *rig, uint32_t index);
/* An opacity the host gives the mesh, 0..1 (1 until set), multiplying its evaluated opacity without
 * deactivating it as a clip mask; NaN / false when there is no such mesh. */
float p2l_mesh_host_opacity(const P2lRig *rig, uint32_t index);
bool p2l_set_mesh_opacity(P2lRig *rig, uint32_t index, float opacity);
float p2l_mesh_draw_order(const P2lRig *rig, uint32_t index);
/* Per-mesh host draw order override (ABI 1.10): finite values replace the mesh's evaluated draw order when
 * sorting its render group from the next evaluation; non-finite (NaN) clears the override.
 * p2l_mesh_host_draw_order returns NaN when no override is set or there is no such mesh (0 on a NULL handle). */
float p2l_mesh_host_draw_order(const P2lRig *rig, uint32_t index);
bool p2l_set_mesh_draw_order(P2lRig *rig, uint32_t index, float draw_order);
void p2l_mesh_colors(const P2lRig *rig, uint32_t index, float *multiply, float *screen);
/* Whether the mesh draws at the last evaluation (in the render order with an opacity above 0), and what changed
 * from the evaluation before, as Cubism's dynamic flags: a host uploads only what changed. All change bits are set
 * after the first evaluation.
 * P2L_MESH_INACTIVE (1.9): the mesh is out of effect, as the values are outside the key range of its shape, of a
 * deformer above it or of its part, or a bone above it is disabled. It neither draws nor masks; a hidden or
 * transparent mesh is not inactive and still masks. P2L_MESH_VISIBILITY_CHANGED is set when this changes too. Cubism
 * models never report it: their masks clip whatever the values are. */
#define P2L_MESH_VISIBLE 1u
#define P2L_MESH_VISIBILITY_CHANGED 2u
#define P2L_MESH_OPACITY_CHANGED 4u
#define P2L_MESH_DRAW_ORDER_CHANGED 8u
#define P2L_MESH_RENDER_ORDER_CHANGED 16u
#define P2L_MESH_VERTICES_CHANGED 32u
#define P2L_MESH_COLORS_CHANGED 64u
#define P2L_MESH_INACTIVE 128u
uint32_t p2l_mesh_changes(const P2lRig *rig, uint32_t index);
uint32_t p2l_render_order(const P2lRig *rig, uint32_t *out, uint32_t capacity);
/* p2l_render_order with isolated groups kept: a mesh index, P2L_RENDER_BEGIN_GROUP(part) opening the group of
 * an isolated part, P2L_RENDER_END_GROUP closing it. */
#define P2L_RENDER_END_GROUP (-1)
#define P2L_RENDER_BEGIN_GROUP(part) (-2 - (int32_t)(part))
#define P2L_RENDER_IS_GROUP(command) ((command) <= -2)
#define P2L_RENDER_GROUP_PART(command) ((uint32_t)(-2 - (command)))
uint32_t p2l_render_commands(const P2lRig *rig, int32_t *out, uint32_t capacity);

/* Parts */
uint32_t p2l_part_count(const P2lRig *rig);
const char *p2l_part_id(const P2lRig *rig, uint32_t index);
const char *p2l_part_name(const P2lRig *rig, uint32_t index);
int32_t p2l_part_index(const P2lRig *rig, const char *id);
/* The part holding this one, or -1. */
int32_t p2l_part_parent(const P2lRig *rig, uint32_t index);
#define P2L_PART_VISIBLE 1u
#define P2L_PART_SKETCH 2u
uint32_t p2l_part_flags(const P2lRig *rig, uint32_t index);
/* How the part groups its meshes, P2L_GROUP_*, and the blend modes and mask inversion of an isolated group. */
#define P2L_GROUP_PASS_THROUGH 0
#define P2L_GROUP_SORTED 1
#define P2L_GROUP_ISOLATED 2
int32_t p2l_part_group(const P2lRig *rig, uint32_t index, int32_t *blend, int32_t *alpha_blend, bool *invert_mask);
/* The meshes masking the part's isolated group, the masking parts' meshes included; returns how many. */
uint32_t p2l_part_masks(const P2lRig *rig, uint32_t index, uint32_t *out, uint32_t capacity);
/* The opacity and the multiply and screen colors (three floats each) of the group at the last evaluation. */
bool p2l_part_composite(const P2lRig *rig, uint32_t index, float *opacity, float *multiply, float *screen);
/* The part's draw order at the last evaluation; NaN for no such part. */
float p2l_part_draw_order(const P2lRig *rig, uint32_t index);
/* An opacity the host gives the part, 0..1 (1 until set), multiplying every mesh under it on top of part poses. */
float p2l_part_opacity(const P2lRig *rig, uint32_t index);
bool p2l_set_part_opacity(P2lRig *rig, uint32_t index, float opacity);

/* Advanced mode: what the file's extension chunks add over the Cubism-equivalent evaluation, all off by default.
 * P2L_SKIN skins meshes along true arcs between their baked keys; P2L_EXACT_LINKS moves pivots keyed along a
 * circle on it. p2l_set_advanced returns the features now on (0 is the Cubism-equivalent evaluation). */
#define P2L_SKIN 1u
#define P2L_EXACT_LINKS 2u
#define P2L_SIM 4u
#define P2L_COLLISION 8u
uint32_t p2l_advanced_available(const P2lRig *rig);
uint32_t p2l_set_advanced(P2lRig *rig, uint32_t features);
/* P2L_SIM: cloth and hair run live, stepped by p2l_update at their own rate; p2l_evaluate draws the last step.
 * The baked swing parameters stay at rest and their pendulums are skipped. P2L_COLLISION adds the colliders. */
void p2l_sim_reset(P2lRig *rig);
/* Wind every simulation feels besides its own, canvas pixels per second squared (x right, y down). */
void p2l_sim_wind(P2lRig *rig, float x, float y);
/* Injects resolution-independent normalized acceleration (heights/s^2) and landing impulse (heights/s)
 * into whole-body elastic springs, pendulum physics and live cloth simulations. */
void p2l_inject_external_force(P2lRig *rig, float accel_x, float accel_y, float impulse_x, float impulse_y);
/* Registers an ArtMesh as a zero-tunneling 2D CCD collider for live XPBD cloth simulations. */
bool p2l_sim_add_mesh_collider(P2lRig *rig, uint32_t mesh, float friction, float margin);
void p2l_sim_clear_mesh_colliders(P2lRig *rig);
/* MD-style interactive soft cloth grabbing (`P2L_SIM` only): returns a non-zero grab ID, or 0 on miss. */
uint32_t p2l_sim_grab_begin(P2lRig *rig, float x, float y, float radius, float compliance, float max_force);
bool p2l_sim_grab_move(P2lRig *rig, uint32_t grab_id, float x, float y);
bool p2l_sim_grab_end(P2lRig *rig, uint32_t grab_id);
float p2l_sim_grab_tension(const P2lRig *rig, uint32_t grab_id);
/* The colliders as the last update placed them: ax, ay, bx, by, radius a, radius b in canvas pixels, six floats
 * each, written into out up to capacity colliders; returns how many there are. */
uint32_t p2l_sim_colliders(const P2lRig *rig, float *out, uint32_t capacity);
/* Bones a host can attach things to, and each one's canvas frame at the last evaluation as an affine map
 * [a, b, c, d, tx, ty]: x' = a x + b y + tx, y' = c x + d y + ty. */
uint32_t p2l_bone_count(const P2lRig *rig);
const char *p2l_bone_id(const P2lRig *rig, uint32_t index);
int32_t p2l_bone_index(const P2lRig *rig, const char *id);
bool p2l_bone_transform(P2lRig *rig, uint32_t index, float *out);

/* Expressions: a few parameters set over the motion, faded as Cubism fades exp3 expressions. p2l_expression
 * plays one alone, fading the others out; -1 fades them all out. However one starts (here, by p2l_expression_add
 * or by the graph), when it still fades out it goes on from the weight it has left and rises to full over its
 * whole fade in; stopped and started again with no p2l_update between, it plays on as if it had not been stopped.
 * Only when another expression of the same priority started after it and still plays or fades out does it fade in
 * from 0, over that one, while what is left of it fades out below. */
uint32_t p2l_expression_count(const P2lRig *rig);
const char *p2l_expression_id(const P2lRig *rig, uint32_t index);
const char *p2l_expression_name(const P2lRig *rig, uint32_t index);
int32_t p2l_expression_index(const P2lRig *rig, const char *id);
void p2l_expression(P2lRig *rig, int32_t index);
/* Several expressions at once: add fades one in with those playing, remove fades one out; the playing ones
 * (not fading out) come oldest first, whatever their priorities. */
bool p2l_expression_add(P2lRig *rig, uint32_t index);
bool p2l_expression_remove(P2lRig *rig, uint32_t index);
uint32_t p2l_expressions_playing(const P2lRig *rig, uint32_t *out, uint32_t capacity);
/* The order expressions apply in, however they start (p2l_expression, p2l_expression_add or the graph): from
 * the lowest priority to the highest, so a higher one covers a lower one that started later. At equal
 * priorities the one started later applies later. A priority is 0 until set, belongs to this rig and holds until
 * set again, whether or not the expression plays. Setting it moves an expression that plays or fades out from
 * the next p2l_update on; its fade goes on as it was. */
bool p2l_set_expression_priority(P2lRig *rig, uint32_t index, uint32_t priority);
/* Expression state readback (ABI 1.10): current fade weight 0..1 (0 when inactive or NULL handle, NaN when out
 * of range) and host priority set by p2l_set_expression_priority (0 until set or out of range). */
float p2l_expression_weight(const P2lRig *rig, uint32_t index);
uint32_t p2l_expression_priority(const P2lRig *rig, uint32_t index);
/* Hit areas (e.g. "HitAreaHead", "HitAreaBody"): depth-ordered from topmost to bottommost visible mesh.
 * Meshes without a touch binding pass through to interactive meshes beneath them. */
uint32_t p2l_hit_area_count(const P2lRig *rig);
const char *p2l_hit_area_id(const P2lRig *rig, uint32_t index);
const char *p2l_hit_area_name(const P2lRig *rig, uint32_t index);
int32_t p2l_hit_area_index(const P2lRig *rig, const char *id);
int32_t p2l_hit_test(const P2lRig *rig, float x, float y);
/* Extended depth-ordered hit test with optional 1-bit alpha mask and occluder short-circuiting.
 * Any output pointer may be NULL. Returns true when an interactive or occluding mesh intercepted (x, y). */
#define P2L_HIT_ALPHA_MASK 1u
#define P2L_HIT_OCCLUDERS 2u
bool p2l_hit_test_ex(const P2lRig *rig, float x, float y, uint32_t flags, int32_t *hit_area, int32_t *mesh,
                     float *u, float *v, bool *occluded);
/* Per-mesh touch policies: PASSTHROUGH skips the mesh, INTERACTIVE triggers its hit area, OCCLUDER blocks. */
#define P2L_TOUCH_PASSTHROUGH 0
#define P2L_TOUCH_INTERACTIVE 1
#define P2L_TOUCH_OCCLUDER 2
bool p2l_set_mesh_touch_policy(P2lRig *rig, uint32_t index, int32_t policy);
int32_t p2l_mesh_touch_policy(const P2lRig *rig, uint32_t index);
/* Compact cluster of canvas-space bounding rectangles [min_x, min_y, max_x, max_y] covering all visible
 * opaque meshes without GPU readback; max_rects == 0 defaults to 16. */
uint32_t p2l_occupied_rects(P2lRig *rig, float *out, uint32_t capacity, uint32_t max_rects);
/* Deformed canvas-space bounding box of mesh [index]. */
bool p2l_mesh_bounds(const P2lRig *rig, uint32_t index, float *min_x, float *min_y, float *max_x, float *max_y);
/* The meshes a hit area covers, written into out up to capacity; returns how many there are. */
uint32_t p2l_hit_area_meshes(const P2lRig *rig, uint32_t index, uint32_t *out, uint32_t capacity);
/* Part poses (Cubism pose3): each group shows one of its parts, fading the others out as p2l_update steps. */
uint32_t p2l_pose_group_count(const P2lRig *rig);
uint32_t p2l_pose_group_size(const P2lRig *rig, uint32_t group);
bool p2l_pose_show(P2lRig *rig, uint32_t group, uint32_t entry);
int32_t p2l_pose_shown(const P2lRig *rig, uint32_t group);
/* A mesh's user data, empty when it has none. */
const char *p2l_mesh_user_data(const P2lRig *rig, uint32_t index);
/* Cubism .model3.json Layout entries (e.g. "Width", "CenterX", "CenterY"); 0 for a rig without layout. */
uint32_t p2l_layout_count(const P2lRig *rig);
const char *p2l_layout(const P2lRig *rig, uint32_t index, float *value);
/* The file's generator information as key-value pairs. */
uint32_t p2l_meta_count(const P2lRig *rig);
const char *p2l_meta_key(const P2lRig *rig, uint32_t index);
const char *p2l_meta_value(const P2lRig *rig, uint32_t index);

/* Expression graph & anti-snap state machines (`GRPH` chunk). Models without a graph pay zero cost. */
uint32_t p2l_graph_input_count(const P2lRig *rig);
const char *p2l_graph_input_name(const P2lRig *rig, uint32_t index);
int32_t p2l_graph_input_index(const P2lRig *rig, const char *name);
bool p2l_graph_set_input(P2lRig *rig, uint32_t index, float value);
float p2l_graph_input(const P2lRig *rig, uint32_t index);
uint32_t p2l_state_machine_count(const P2lRig *rig);
const char *p2l_state_machine_id(const P2lRig *rig, uint32_t index);
int32_t p2l_state_machine_state(const P2lRig *rig, uint32_t index);
const char *p2l_state_machine_state_id(const P2lRig *rig, uint32_t sm, uint32_t state);
bool p2l_state_machine_set_state(P2lRig *rig, uint32_t sm, uint32_t state);

/* Embedded dynamic surfaces (`SURF` chunk): zero-copy video/screen/UI texture binding, planar homography
 * and occlusion-aware pointer/IME coordinate bridging. */
uint32_t p2l_surface_count(const P2lRig *rig);
const char *p2l_surface_id(const P2lRig *rig, uint32_t index);
int32_t p2l_surface_index(const P2lRig *rig, const char *id);
int32_t p2l_surface_mesh(const P2lRig *rig, uint32_t index);
int32_t p2l_mesh_surface(const P2lRig *rig, uint32_t mesh);
bool p2l_surface_bind_texture(P2lRig *rig, uint32_t index, uint64_t native_handle, uint32_t width, uint32_t height,
                              bool flip_y);
bool p2l_surface_texture(const P2lRig *rig, uint32_t index, uint64_t *native_handle, uint32_t *width, uint32_t *height,
                         bool *flip_y);
bool p2l_surface_homography(const P2lRig *rig, uint32_t index, bool inverse, float *out_mat3);
bool p2l_surface_screen_to_uv(const P2lRig *rig, uint32_t index, float x, float y, uint32_t hit_flags, float *u,
                              float *v);
bool p2l_surface_uv_to_screen(const P2lRig *rig, uint32_t index, float u, float v, float *x, float *y);

/* Portable OpenGL 3.3 Core & OpenGL ES 3.0 / ANGLE shader sources for zero-GC embedded rendering. */
#define P2L_GL_CORE_330 0
#define P2L_GL_ES_300 1
#define P2L_SHADER_MESH_VS 0
#define P2L_SHADER_MESH_FS 1
#define P2L_SHADER_SURFACE_FS 2
#define P2L_SHADER_MASK_FS 3
const char *p2l_gl_shader_source(int32_t profile, int32_t kind);

/* Low-power residency telemetry: convergence, next wakeup interval in ms (UINT32_MAX if idle), and dirty rect. */
bool p2l_frame_telemetry(const P2lRig *rig, bool *settled, uint32_t *next_wakeup_ms, float *dirty_min_x,
                         float *dirty_min_y, float *dirty_max_x, float *dirty_max_y);

/* Memory for passing a rig in from a WebAssembly host: [len] zeroed bytes, freed with the same [len]. */
uint8_t *p2l_alloc(size_t len);
void p2l_dealloc(uint8_t *pointer, size_t len);

/* Software rendering: draws the last evaluation into [rgba], width x height RGBA8 pixels, rows top first, by the
 * drawing rules above (masks, isolated groups, every blend mode, culling), as PSD2Live's reference rasterizer does.
 * [transform] maps canvas pixels to image pixels as [a, b, c, d, tx, ty]; NULL fits the canvas into the image from
 * its top left corner. P2L_RENDER_STRAIGHT gives straight alpha (premultiplied otherwise); P2L_RENDER_KEEP draws
 * over what [rgba] holds instead of transparency. Embedded PNG pages decode themselves (non-interlaced); other
 * pages draw once p2l_render_texture gives them straight RGBA8 pixels (NULL takes them back). */
#define P2L_RENDER_STRAIGHT 1u
#define P2L_RENDER_KEEP 2u
bool p2l_render(P2lRig *rig, uint8_t *rgba, uint32_t width, uint32_t height, const float *transform, uint32_t flags);
bool p2l_render_texture(P2lRig *rig, uint32_t page, const uint8_t *rgba, uint32_t width, uint32_t height);

/* Textures: PNG bytes per page; NULL, with [len] 0, for a page that is not an embedded PNG. */
uint32_t p2l_texture_count(const P2lRig *rig);
const uint8_t *p2l_texture_png(const P2lRig *rig, uint32_t index, size_t *len, uint32_t *width, uint32_t *height);
/* A page's kind (0 PNG, 1 KTX2, 2 a file next to the rig, -1 none), size and embedded bytes; returns the file
 * name, empty for an embedded page. */
const char *p2l_texture_info(const P2lRig *rig, uint32_t index, int32_t *kind, uint32_t *width, uint32_t *height,
                             const uint8_t **data, size_t *len);

/* WebAssembly zero-import moc3 host bridge (exported on wasm32 builds with --features cubism-host for p2l.js):
 * - uint8_t *p2l_wasm_extract_moc3(const uint8_t *bytes, size_t len, size_t *out_len);
 * - uint32_t p2l_wasm_register_moc3(const uint8_t *desc, size_t desc_len, uint32_t core_version);
 * - uint32_t p2l_wasm_last_instance(void);
 * - size_t   p2l_wasm_instance_buffers(uint32_t instance_id, size_t *out_ptrs_12);
 * - void     p2l_wasm_prepare_update(P2lRig *rig, float dt, uint32_t stages);
 * - void     p2l_wasm_commit(P2lRig *rig);
 * - void     p2l_wasm_free_instance(uint32_t instance_id);
 * - void     p2l_wasm_free_template(uint32_t template_id); */

/* Native GPU renderer (ABI 1.7 to 1.9): shares the host window's Metal (macOS/iOS id<MTLDevice> + id<MTLCommandQueue>),
 * Direct3D 12 (ID3D12Device* + ID3D12CommandQueue*), Direct3D 11 (ID3D11Device* + ID3D11DeviceContext*), OpenGL 3.3
 * Core / OpenGL ES 3.0, or Vulkan 1.1+ context on the render thread without readback, or runs on the cross-platform
 * reference software backend (P2L_GPU_BACKEND_SOFTWARE) for headless tests and driverless environments. */
#define P2L_GPU_BACKEND_NONE 0
#define P2L_GPU_BACKEND_SOFTWARE 1
#define P2L_GPU_BACKEND_METAL 2
#define P2L_GPU_BACKEND_D3D12 3
#define P2L_GPU_BACKEND_OPENGL 4
#define P2L_GPU_BACKEND_D3D11 5
#define P2L_GPU_BACKEND_VULKAN 6

typedef const void *(*P2lGlGetProcAddress)(const char *symbol, void *user);

/* Initialization descriptor for p2l_gpu_create_vulkan:
 * - struct_size: must be sizeof(P2lVulkanInit) (or >= sizeof(P2lVulkanInit) for forward-compatible extensions),
 *   or 0 for default sizing. Smaller non-zero sizes are rejected before reading the remaining fields.
 * - Borrow mode: when physical_device, device, and graphics_queue are non-zero (together with the matching
 *   instance and graphics_queue_family), the backend borrows the host's Vulkan objects for zero-copy sharing
 *   and will NOT destroy them on p2l_gpu_destroy.
 * - Standalone mode: when [init] is NULL or those handles are zero, the backend creates and owns a standalone
 *   Vulkan 1.1 instance, device, and graphics queue.
 * - get_instance_proc_addr: optional host PFN_vkGetInstanceProcAddr; when NULL, the runtime dynamically loads
 *   the platform Vulkan loader. */
typedef struct P2lVulkanInit {
    uint32_t struct_size;
    uint32_t graphics_queue_family;
    uint64_t instance;
    uint64_t physical_device;
    uint64_t device;
    uint64_t graphics_queue;
    const void *get_instance_proc_addr;
} P2lVulkanInit;

#define P2L_GPU_PIXEL_BGRA8_PREMUL 0
#define P2L_GPU_PIXEL_RGBA8_PREMUL 1
#define P2L_GPU_PIXEL_RGBA8_STRAIGHT 2
#define P2L_GPU_PIXEL_BGRA8_STRAIGHT 3

#define P2L_GPU_FILTER_NEAREST 0
#define P2L_GPU_FILTER_BILINEAR 1
#define P2L_GPU_FILTER_TRILINEAR 2
#define P2L_GPU_FILTER_ANISO_4X 4
#define P2L_GPU_FILTER_ANISO_8X 8
#define P2L_GPU_FILTER_ANISO_16X 16

P2lGpu *p2l_gpu_create_metal(uint64_t mtl_device, uint64_t mtl_command_queue, char *error, size_t error_capacity);
P2lGpu *p2l_gpu_create_d3d12(uint64_t d3d12_device, uint64_t d3d12_command_queue, char *error, size_t error_capacity);
P2lGpu *p2l_gpu_create_opengl(P2lGlGetProcAddress loader, void *user, bool is_gles, char *error, size_t error_capacity);
P2lGpu *p2l_gpu_create_opengl_current(bool is_gles, char *error, size_t error_capacity);
P2lGpu *p2l_gpu_create_d3d11(uint64_t d3d11_device, uint64_t d3d11_context, char *error, size_t error_capacity);
P2lGpu *p2l_gpu_create_vulkan(const P2lVulkanInit *init, char *error, size_t error_capacity);
P2lGpu *p2l_gpu_create_software(void);
void p2l_gpu_destroy(P2lGpu *gpu);
int32_t p2l_gpu_backend(const P2lGpu *gpu);
const char *p2l_gpu_adapter_name(const P2lGpu *gpu);
uint32_t p2l_gpu_upload_texture(P2lGpu *gpu, const uint8_t *pixels, uint32_t width, uint32_t height, int32_t format,
                                bool mipmaps, int32_t filtering);
bool p2l_gpu_update_texture(P2lGpu *gpu, uint32_t texture_id, uint32_t x, uint32_t y, uint32_t width, uint32_t height,
                            const uint8_t *pixels, int32_t format);
bool p2l_gpu_set_texture_filtering(P2lGpu *gpu, uint32_t texture_id, int32_t filtering);
void p2l_gpu_free_texture(P2lGpu *gpu, uint32_t texture_id);
P2lGpuTarget *p2l_gpu_target_create(P2lGpu *gpu);
/* Ensures [target] has a backing texture of at least [width] x [height] with the requested MSAA [samples] and
 * supersampling [scale]. Non-NULL output pointers receive the native texture handle, allocated capacity, and
 * backend-specific native pixel format in [out_native_format]:
 * - Metal:        MTLPixelFormatBGRA8Unorm (80)
 * - Direct3D 12:  DXGI_FORMAT_R8G8B8A8_UNORM (28)
 * - Direct3D 11:  DXGI_FORMAT_B8G8R8A8_UNORM (87)
 * - OpenGL/GLES:  GL_RGBA8 (0x8058)
 * - Vulkan:       VkFormat (e.g. VK_FORMAT_B8G8R8A8_UNORM 44 or VK_FORMAT_R8G8B8A8_UNORM 37)
 * - Software:     P2L_GPU_PIXEL_RGBA8_PREMUL (1) */
bool p2l_gpu_target_ensure(P2lGpu *gpu, P2lGpuTarget *target, uint32_t width, uint32_t height, uint32_t samples,
                           uint32_t scale, uint64_t *out_native_texture, uint32_t *out_capacity_width,
                           uint32_t *out_capacity_height, int32_t *out_native_format);
/* Returns the OpenGL/GLES framebuffer object (FBO) name backing [target], or 0 on non-OpenGL backends. */
uint32_t p2l_gpu_target_gl_framebuffer(const P2lGpuTarget *target);
void p2l_gpu_target_notify_state(P2lGpu *gpu, P2lGpuTarget *target, uint32_t native_state);
bool p2l_gpu_target_read_pixels(P2lGpu *gpu, P2lGpuTarget *target, uint32_t width, uint32_t height,
                                uint8_t *out_rgba_premul);
void p2l_gpu_target_destroy(P2lGpu *gpu, P2lGpuTarget *target);
bool p2l_gpu_draw_rig(P2lGpu *gpu, P2lGpuTarget *target, const P2lRig *rig, const uint32_t *page_textures,
                      uint32_t page_count, uint32_t width, uint32_t height, float scale, float offset_x,
                      float offset_y);
/* p2l_gpu_draw_rig at any angle and size, mirrored too: [transform] maps canvas pixels to image pixels as
 * [a, b, c, d, tx, ty] (x' = a x + b y + tx, y' = c x + d y + ty), the matrix p2l_render takes; NULL fits the canvas
 * into the image from its top left corner. False, drawing nothing, for a matrix with a NaN or an infinity in it. */
bool p2l_gpu_draw_rig_transform(P2lGpu *gpu, P2lGpuTarget *target, const P2lRig *rig, const uint32_t *page_textures,
                                uint32_t page_count, uint32_t width, uint32_t height, const float *transform);

/* Pure 2D layered mesh scene rendering (ABI 1.8): reuses the core mesh, mask, and 18x5 composite pipelines. */
#define P2L_GPU_CMD_DRAW_LEAF 1u
#define P2L_GPU_CMD_BEGIN_GROUP 2u
#define P2L_GPU_CMD_END_GROUP 3u
#define P2L_GPU_CMD_TEXTURE_QUAD 8u

bool p2l_gpu_sync_mesh(P2lGpu *gpu, uint32_t mesh_id, const float *positions, uint32_t position_floats,
                       const float *uvs, uint32_t uv_floats, const uint32_t *indices, uint32_t index_count);
void p2l_gpu_free_mesh(P2lGpu *gpu, uint32_t mesh_id);
bool p2l_gpu_draw_canvas_scene(P2lGpu *gpu, P2lGpuTarget *target, uint32_t width, uint32_t height,
                               const float *pixel_transform, const uint32_t *commands, size_t command_words);

#ifdef __cplusplus
}
#endif

#endif
