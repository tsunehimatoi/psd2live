"""External protocol-2 version of the Kotlin ribbon curl example."""
import math

from psd2live_plugin import read_f32le, run, write_f32le


def evaluate(request, blobs):
    if "mesh_positions" not in request["capabilities"]:
        raise ValueError("This host does not support mesh_positions")
    bend, lift = (request["config"][field] for field in ("bend", "lift"))
    target_ids = {target["id"] for target in request["targets"] if target["kind"] == "mesh"}
    response_blobs = {}
    commands = []
    for mesh in request.get("meshes", ()):
        if mesh["id"] not in target_ids or "positions" not in mesh:
            continue
        points = read_f32le(blobs, mesh["positions"])
        if not points or (bend == 0 and lift == 0):
            continue
        xs, ys = points[::2], points[1::2]
        left, top = min(xs), min(ys)
        width, height = max(xs) - left, max(ys) - top
        if width <= 0 or height <= 0:
            continue
        for i in range(0, len(points), 2):
            x, y = points[i : i + 2]
            u = (x - left) / width
            t = (y - top) / height
            weight = t * t
            points[i] = x + bend * height * weight
            points[i + 1] = y - lift * min(width, height) * weight * math.sin(math.pi * u)
        commands.append({
            "op": "mesh_positions",
            "id": mesh["id"],
            "positions": write_f32le(response_blobs, f"positions-{len(commands)}", points),
        })
    return {"commands": commands}, response_blobs


if __name__ == "__main__":
    run(evaluate)
