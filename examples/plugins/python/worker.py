from sdk import run


def evaluate(request, objects):
    factor = request['config']['factor']
    target_ids = {target['id'] for target in request['targets'] if target['kind'] == 'mesh'}
    return [dict(op='mesh_opacity', id=mesh['id'], value=mesh['opacity'] * factor)
            for mesh in request['meshes'] if mesh['id'] in target_ids]


run(evaluate)
