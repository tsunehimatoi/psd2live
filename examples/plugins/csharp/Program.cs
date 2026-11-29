using System.Text.Json.Nodes;

var objects = new JsonObject();
string? line;
while ((line = Console.ReadLine()) != null)
{
    var request = JsonNode.Parse(line)!.AsObject();
    var response = new JsonObject { ["protocol"] = 1, ["id"] = request["id"]!.DeepClone() };
    try
    {
        if (request["protocol"]!.GetValue<int>() != 1) throw new Exception("Unsupported protocol");
        if (request["reset"]!.GetValue<bool>()) objects.Clear();
        foreach (var key in request["removed"]!.AsArray()) objects.Remove(key!.GetValue<string>());
        foreach (var pair in request["changed"]!.AsObject()) objects[pair.Key] = pair.Value!.DeepClone();
        var commands = new JsonArray();
        var factor = request["config"]!["factor"]!.GetValue<double>();
        var targetIds = new HashSet<string>(StringComparer.Ordinal);
        foreach (var target in request["targets"]!.AsArray())
            if (target!["kind"]!.GetValue<string>() == "mesh")
                targetIds.Add(target["id"]!.GetValue<string>());
        foreach (var mesh in request["meshes"]!.AsArray())
        {
            var id = mesh!["id"]!.GetValue<string>();
            if (!targetIds.Contains(id)) continue;
            commands.Add(new JsonObject {
                ["op"] = "mesh_opacity", ["id"] = id,
                ["value"] = mesh["opacity"]!.GetValue<double>() * factor
            });
        }
        response["commands"] = commands;
    }
    catch (Exception error) { response["error"] = error.Message; }
    Console.WriteLine(response.ToJsonString());
    Console.Out.Flush();
}
