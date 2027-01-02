// Helpers over P2lNative and a rig handle that frees itself, for Unity and .NET hosts. MIT License.
using System;
using System.Runtime.InteropServices;
using System.Text;

namespace PSD2Live.Runtime
{
    public static class P2l
    {
        /// <summary>A UTF-8 string the runtime returned, or null for a null pointer.</summary>
        public static string Utf8(IntPtr text)
        {
            if (text == IntPtr.Zero) return null;
            int length = 0;
            while (Marshal.ReadByte(text, length) != 0) length++;
            var bytes = new byte[length];
            Marshal.Copy(text, bytes, 0, length);
            return Encoding.UTF8.GetString(bytes);
        }

        /// <summary>[text] as the null-terminated UTF-8 the runtime takes.</summary>
        public static byte[] Text(string text)
        {
            if (text == null) return null;
            var bytes = Encoding.UTF8.GetBytes(text);
            Array.Resize(ref bytes, bytes.Length + 1);
            return bytes;
        }

        /// <summary>Whether the loaded library implements the ABI these declarations were generated from.</summary>
        public static bool Compatible()
        {
            uint abi;
            try { abi = P2lNative.p2l_abi_version(); }
            catch (EntryPointNotFoundException) { return false; }
            return abi >> 16 == P2lNative.ABI_VERSION_MAJOR && (abi & 0xffff) >= P2lNative.ABI_VERSION_MINOR;
        }

        /// <summary>Whether this p2l_runtime build includes the optional Cubism .moc3 host layer (false by default; enabled with --features cubism-host).</summary>
        public static bool CubismHostEnabled { get { return P2lNative.p2l_cubism_host_enabled(); } }

        /// <summary>The active Live2DCubismCore csmGetVersion() word, or 0 when not installed/loaded.</summary>
        public static uint CubismCoreVersion { get { return P2lNative.p2l_cubism_core_version(); } }

        /// <summary>Configures a user-downloaded Live2DCubismCore library or SDK folder (null/empty auto-discovers).</summary>
        public static void SetCubismCore(string libraryPath = null)
        {
            var error = new byte[512];
            if (!P2lNative.p2l_set_cubism_core(Text(libraryPath), error, (UIntPtr)error.Length))
            {
                int end = Array.IndexOf(error, (byte)0);
                throw new InvalidOperationException(Encoding.UTF8.GetString(error, 0, end < 0 ? error.Length : end));
            }
        }
    }

    /// <summary>One loaded rig (.p2lrt or Cubism .moc3 / .model3.json): its parameters, clips, physics and last pose. Not thread-safe; Dispose frees it.</summary>
    public sealed class P2lRig : IDisposable
    {
        public IntPtr Handle { get; private set; }

        private P2lRig(IntPtr handle) { Handle = handle; }

        /// <summary>Loads the bytes of a .p2lrt, .moc3 or .zip model (auto-detected); throws ArgumentException on failure.</summary>
        public static P2lRig Load(byte[] bytes)
        {
            var error = new byte[512];
            IntPtr handle = P2lNative.p2l_rig_load(bytes, (UIntPtr)bytes.Length, error, (UIntPtr)error.Length);
            if (handle == IntPtr.Zero)
            {
                int end = Array.IndexOf(error, (byte)0);
                throw new ArgumentException(Encoding.UTF8.GetString(error, 0, end < 0 ? error.Length : end));
            }
            return new P2lRig(handle);
        }

        /// <summary>Loads a .p2lrt, .model3.json, .moc3, .zip file or model directory from disk.</summary>
        public static P2lRig LoadFile(string filePath)
        {
            var error = new byte[512];
            IntPtr handle = P2lNative.p2l_rig_load_file(P2l.Text(filePath), 0, error, (UIntPtr)error.Length);
            if (handle == IntPtr.Zero)
            {
                int end = Array.IndexOf(error, (byte)0);
                throw new ArgumentException(Encoding.UTF8.GetString(error, 0, end < 0 ? error.Length : end));
            }
            return new P2lRig(handle);
        }

        /// <summary>P2lNative.MODEL_P2LRT (1) or P2lNative.MODEL_CUBISM (2).</summary>
        public int ModelKind { get { return P2lNative.p2l_model_kind(Handle); } }
        public uint MocVersion { get { return P2lNative.p2l_moc_version(Handle); } }
        public bool Settled { get { return P2lNative.p2l_settled(Handle); } }

        /// <summary>Why a call panicked inside the runtime, after which the rig answers nothing; null while it works.</summary>
        public string Failure { get { return P2l.Utf8(P2lNative.p2l_rig_failure(Handle)); } }

        public float CanvasWidth { get { float w, h; P2lNative.p2l_canvas(Handle, out w, out h); return w; } }
        public float CanvasHeight { get { float w, h; P2lNative.p2l_canvas(Handle, out w, out h); return h; } }

        public int ParameterCount { get { return (int)P2lNative.p2l_parameter_count(Handle); } }
        public string ParameterId(int index) { return P2l.Utf8(P2lNative.p2l_parameter_id(Handle, (uint)index)); }
        public int ParameterIndex(string id) { return P2lNative.p2l_parameter_index(Handle, P2l.Text(id)); }
        public void SetParameter(int index, float value) { P2lNative.p2l_set_parameter(Handle, (uint)index, value); }
        public void ResetParameters() { P2lNative.p2l_reset_parameters(Handle); }
        public bool SetParameterOverride(int index, float value, float weight) { return P2lNative.p2l_set_parameter_override(Handle, (uint)index, value, weight); }
        public void ClearParameterOverrides() { P2lNative.p2l_clear_parameter_overrides(Handle); }
        public void ClearOverrides(uint mask = P2lNative.OVERRIDE_ALL) { P2lNative.p2l_clear_overrides(Handle, mask); }

        public int ClipCount { get { return (int)P2lNative.p2l_clip_count(Handle); } }
        public string ClipId(int index) { return P2l.Utf8(P2lNative.p2l_clip_id(Handle, (uint)index)); }
        public int ClipIndex(string id) { return P2lNative.p2l_clip_index(Handle, P2l.Text(id)); }
        public void Play(int clip) { P2lNative.p2l_play(Handle, clip); }
        public bool PlayLayer(int layer, int clip, uint priority) { return P2lNative.p2l_play_layer(Handle, (uint)layer, clip, priority); }
        public bool SetLayerWeight(int layer, float weight) { return P2lNative.p2l_set_layer_weight(Handle, (uint)layer, weight); }

        public int ExpressionIndex(string id) { return P2lNative.p2l_expression_index(Handle, P2l.Text(id)); }
        public void Expression(int index) { P2lNative.p2l_expression(Handle, index); }
        public bool AddExpression(int index) { return P2lNative.p2l_expression_add(Handle, (uint)index); }
        public bool RemoveExpression(int index) { return P2lNative.p2l_expression_remove(Handle, (uint)index); }
        public float ExpressionWeight(int index) { return P2lNative.p2l_expression_weight(Handle, (uint)index); }
        public uint ExpressionPriority(int index) { return P2lNative.p2l_expression_priority(Handle, (uint)index); }
        public bool SetExpressionPriority(int index, uint priority) { return P2lNative.p2l_set_expression_priority(Handle, (uint)index, priority); }

        public float Opacity
        {
            get { return P2lNative.p2l_opacity(Handle); }
            set { P2lNative.p2l_set_opacity(Handle, value); }
        }
        public int PartIndex(string id) { return P2lNative.p2l_part_index(Handle, P2l.Text(id)); }
        public float PartOpacity(int index) { return P2lNative.p2l_part_opacity(Handle, (uint)index); }
        public bool SetPartOpacity(int index, float opacity) { return P2lNative.p2l_set_part_opacity(Handle, (uint)index, opacity); }
        public bool SetPartColors(int index, float[] multiply, float[] screen) { return P2lNative.p2l_set_part_colors(Handle, (uint)index, multiply, screen); }

        public int BoneIndex(string id) { return P2lNative.p2l_bone_index(Handle, P2l.Text(id)); }
        public int HitAreaIndex(string id) { return P2lNative.p2l_hit_area_index(Handle, P2l.Text(id)); }
        public int HitTest(float x, float y) { return P2lNative.p2l_hit_test(Handle, x, y); }
        public int SurfaceIndex(string id) { return P2lNative.p2l_surface_index(Handle, P2l.Text(id)); }

        public void Update(float seconds) { P2lNative.p2l_update(Handle, seconds); }
        public void Evaluate() { P2lNative.p2l_evaluate(Handle); }
        public void LookAt(float x, float y) { P2lNative.p2l_look_at(Handle, x, y); }
        public void LipSync(float level) { P2lNative.p2l_lip_sync(Handle, level); }

        public int MeshCount { get { return (int)P2lNative.p2l_mesh_count(Handle); } }
        public int MeshIndex(string id) { return P2lNative.p2l_mesh_index(Handle, P2l.Text(id)); }
        public float MeshHostOpacity(int index) { return P2lNative.p2l_mesh_host_opacity(Handle, (uint)index); }
        public bool SetMeshOpacity(int index, float opacity) { return P2lNative.p2l_set_mesh_opacity(Handle, (uint)index, opacity); }
        public float MeshHostDrawOrder(int index) { return P2lNative.p2l_mesh_host_draw_order(Handle, (uint)index); }
        public bool SetMeshDrawOrder(int index, float drawOrder) { return P2lNative.p2l_set_mesh_draw_order(Handle, (uint)index, drawOrder); }
        public bool SetMeshColors(int index, float[] multiply, float[] screen) { return P2lNative.p2l_set_mesh_colors(Handle, (uint)index, multiply, screen); }

        /// <summary>Mesh [index]'s vertices from the last evaluation, canvas pixels with y down, two floats each.</summary>
        public float[] Vertices(int index)
        {
            var values = new float[P2lNative.p2l_mesh_vertex_count(Handle, (uint)index) * 2];
            IntPtr vertices = P2lNative.p2l_mesh_vertices(Handle, (uint)index);
            if (vertices != IntPtr.Zero && values.Length > 0) Marshal.Copy(vertices, values, 0, values.Length);
            return values;
        }

        /// <summary>
        /// Draws the last evaluation into [rgba], width x height RGBA8 rows top first, with the runtime's software
        /// renderer; null [transform] fits the canvas into the image.
        /// </summary>
        public bool Render(byte[] rgba, int width, int height, float[] transform = null, bool straight = true)
        {
            return P2lNative.p2l_render(Handle, rgba, (uint)width, (uint)height, transform, straight ? P2lNative.RENDER_STRAIGHT : 0);
        }

        public void Dispose()
        {
            if (Handle == IntPtr.Zero) return;
            P2lNative.p2l_rig_free(Handle);
            Handle = IntPtr.Zero;
        }
    }
}
