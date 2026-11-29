"""Exercise a protocol 1 Fade worker with a readable mesh outside its write targets."""
import argparse
import json
import subprocess


def check_worker(command):
    meshes = [
        {"id": "headwear-r", "opacity": 1.0},
        {"id": 'headwear-左"/', "opacity": 0.75},
        {"id": "face", "opacity": 0.5},
    ]
    targets = [
        [{"kind": "mesh", "id": meshes[0]["id"]}, {"kind": "deformer", "id": meshes[1]["id"]}],
        [{"kind": "mesh", "id": meshes[1]["id"]}, {"kind": "mesh", "id": meshes[2]["id"]}],
        [{"kind": "part", "id": meshes[0]["id"]}],
        [],
    ]
    expected = [[0], [1, 2], [], []]
    requests = [
        {"id": index, "protocol": 1, "method": "evaluate", "reset": index == 1,
         "removed": [], "changed": {}, "config": {"factor": 0.5},
         "meshes": meshes, "targets": case_targets}
        for index, case_targets in enumerate(targets, start=1)
    ]
    completed = subprocess.run(command, input="".join(json.dumps(request) + "\n" for request in requests),
                               capture_output=True, text=True, encoding="utf-8", check=True, timeout=30)
    responses = [json.loads(line) for line in completed.stdout.splitlines()]
    if len(responses) != len(requests):
        raise AssertionError(f"Expected {len(requests)} responses, received {len(responses)}")

    for request, response, indices in zip(requests, responses, expected, strict=True):
        commands = [{"op": "mesh_opacity", "id": meshes[index]["id"], "value": meshes[index]["opacity"] * 0.5}
                    for index in indices]
        wanted = {"id": request["id"], "protocol": 1, "commands": commands}
        if response != wanted:
            raise AssertionError(f"Request {request['id']}: expected {wanted}, received {response}")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("command", nargs=argparse.REMAINDER, help="worker executable and arguments")
    args = parser.parse_args()
    command = args.command[1:] if args.command[:1] == ["--"] else args.command
    if not command:
        parser.error("specify the worker command")
    check_worker(command)
    print("Passed four requests on one worker")
