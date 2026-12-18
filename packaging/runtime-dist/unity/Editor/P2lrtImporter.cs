// Imports .p2lrt files directly as Unity TextAsset objects without requiring manual renaming to .bytes. MIT License.
using System.IO;
using UnityEditor.AssetImporters;
using UnityEngine;

namespace PSD2Live.Runtime.Editor
{
    [ScriptedImporter(1, "p2lrt")]
    public sealed class P2lrtImporter : ScriptedImporter
    {
        public override void OnImportAsset(AssetImportContext ctx)
        {
            byte[] bytes = File.ReadAllBytes(ctx.assetPath);
            var asset = new TextAsset(bytes);
            asset.name = Path.GetFileNameWithoutExtension(ctx.assetPath);
            ctx.AddObjectToAsset("main", asset);
            ctx.SetMainObject(asset);
        }
    }
}
