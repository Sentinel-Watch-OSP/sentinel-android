"""A small JSON Schema validator for the subset the signer-list schema uses.

Supported keywords: type, const, enum, required, properties,
additionalProperties (false only), items, minItems, maxItems, minLength,
maxLength, pattern, minimum, maximum. Unknown keywords raise, so the schema
can't silently rely on something this validator ignores.
"""

import re

_TYPES = {
    "object": dict,
    "array": list,
    "string": str,
    "boolean": bool,
}
_IGNORED = {"$schema", "$id", "title", "description", "$comment"}
_SUPPORTED = _IGNORED | {
    "type", "const", "enum", "required", "properties", "additionalProperties",
    "items", "minItems", "maxItems", "minLength", "maxLength", "pattern",
    "minimum", "maximum",
}


def _type_ok(value, name):
    if name == "integer":
        return isinstance(value, int) and not isinstance(value, bool)
    if name not in _TYPES:
        raise ValueError("unsupported schema type %r" % name)
    return isinstance(value, _TYPES[name])


def validate(value, schema, path="$"):
    """Return a list of error strings (empty if valid)."""
    unknown = set(schema) - _SUPPORTED
    if unknown:
        raise ValueError("unsupported schema keywords at %s: %s" % (path, sorted(unknown)))
    out = []
    if "type" in schema and not _type_ok(value, schema["type"]):
        return ["%s: expected %s" % (path, schema["type"])]
    if "const" in schema and value != schema["const"]:
        out.append("%s: must be %r" % (path, schema["const"]))
    if "enum" in schema and value not in schema["enum"]:
        out.append("%s: must be one of %r" % (path, schema["enum"]))
    if isinstance(value, dict):
        for key in schema.get("required", []):
            if key not in value:
                out.append("%s: missing %r" % (path, key))
        props = schema.get("properties", {})
        if schema.get("additionalProperties", True) is False:
            for key in value:
                if key not in props:
                    out.append("%s: unexpected property %r" % (path, key))
        elif schema.get("additionalProperties", True) is not True:
            raise ValueError("only additionalProperties: false is supported")
        for key, sub in props.items():
            if key in value:
                out.extend(validate(value[key], sub, "%s.%s" % (path, key)))
    if isinstance(value, list):
        if len(value) < schema.get("minItems", 0):
            out.append("%s: needs at least %d items" % (path, schema["minItems"]))
        if "maxItems" in schema and len(value) > schema["maxItems"]:
            out.append("%s: at most %d items" % (path, schema["maxItems"]))
        if "items" in schema:
            for i, item in enumerate(value):
                out.extend(validate(item, schema["items"], "%s[%d]" % (path, i)))
    if isinstance(value, str):
        if len(value) < schema.get("minLength", 0):
            out.append("%s: too short" % path)
        if "maxLength" in schema and len(value) > schema["maxLength"]:
            out.append("%s: too long" % path)
        if "pattern" in schema and not re.search(schema["pattern"], value):
            out.append("%s: doesn't match %s" % (path, schema["pattern"]))
    if isinstance(value, int) and not isinstance(value, bool):
        if "minimum" in schema and value < schema["minimum"]:
            out.append("%s: below %d" % (path, schema["minimum"]))
        if "maximum" in schema and value > schema["maximum"]:
            out.append("%s: above %d" % (path, schema["maximum"]))
    return out
