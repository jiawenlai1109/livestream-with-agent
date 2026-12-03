"""Dependency-free subset checks; not a replacement for standards validators."""
import json, pathlib, re
P = pathlib.Path(__file__).resolve().parent
api = json.loads((P / 'openapi.json').read_text(encoding='utf-8-sig'))
ws = json.loads((P / 'websocket.schema.json').read_text(encoding='utf-8-sig'))
fixtures = json.loads((P / 'fixtures.json').read_text(encoding='utf-8-sig'))
def resolve(schema, document):
    if '$ref' in schema:
        target = document
        for part in schema['$ref'][2:].split('/'): target = target[part]
        return target
    return schema
def check(value, schema, document=api):
    schema = resolve(schema, document)
    if 'const' in schema: assert value == schema['const']
    if 'enum' in schema: assert value in schema['enum']
    types = schema.get('type', [])
    if isinstance(types, str): types = [types]
    matches = {'string': lambda x: isinstance(x, str), 'integer': lambda x: isinstance(x, int) and not isinstance(x, bool), 'object': lambda x: isinstance(x, dict), 'array': lambda x: isinstance(x, list), 'null': lambda x: x is None}
    if types: assert any(matches[t](value) for t in types), (value, types)
    if isinstance(value, dict):
        assert set(schema.get('required', [])) <= value.keys(), (value, schema)
        if schema.get('additionalProperties') is False: assert value.keys() <= schema.get('properties', {}).keys(), value
        for k, v in value.items():
            if k in schema.get('properties', {}): check(v, schema['properties'][k], document)
    if isinstance(value, list):
        assert schema.get('minItems', 0) <= len(value) <= schema.get('maxItems', 10**9)
        for v in value: check(v, schema['items'], document)
    if isinstance(value, str):
        assert len(value) >= schema.get('minLength', 0)
        assert len(value) <= schema.get('maxLength', 10**9)
    if isinstance(value, int): assert value >= schema.get('minimum', -10**9)
def refs(node):
    if isinstance(node, dict):
        if '$ref' in node:
            target = api
            for part in node['$ref'][2:].split('/'): target = target[part]
        for v in node.values(): refs(v)
    elif isinstance(node, list):
        for v in node: refs(v)
assert api['openapi'] == '3.1.0'; refs(api)
for item in fixtures['http']:
    matches = [(path, ops) for path, ops in api['paths'].items() if re.fullmatch(re.sub(r'\{[^}]+\}', '[^/]+', path), item['path'])]
    assert len(matches) == 1, item
    operation = matches[0][1][item['method'].lower()]
    if 'request' in item: check(item['request'], operation['requestBody']['content']['application/json']['schema'])
    if 'response' in item: check(item['response'], operation['responses'][str(item['status'])]['content']['application/json']['schema'])
    else: assert item['status'] == 204
ws_variants = [resolve(schema, ws) for schema in ws['oneOf']]
for case in fixtures['websocket']:
    for entry in case['frames']:
        assert entry['direction'] in ('client', 'server')
        variants = [s for s in ws_variants if s['properties']['type']['const'] == entry['frame']['type']]
        assert len(variants) == 1
        check(entry['frame'], variants[0], ws)
assert len({s['properties']['type']['const'] for s in ws_variants}) == len(ws_variants)
chat = next(entry['frame'] for case in fixtures['websocket'] for entry in case['frames']
            if entry['frame']['type'] == 'chat.message')
batch = next(schema for schema in ws_variants if schema['properties']['type']['const'] == 'chat.batch')
check({'type': 'chat.batch', 'items': [chat, dict(chat, messageId='next')]}, batch, ws)
assert {'TC-01 switch', 'TC-02 reconnect and stopped', 'TC-03 denial', 'TC-04 2 per second; length limit 5'} <= {x['case'] for x in fixtures['websocket']}
print('PASS: JSON parsed; local refs, HTTP fixture schemas, WS frame schemas and TC-01–04 case presence checked')
