"""The pinned release signer list.

The list lives in docs/release-signers.md, as a table for people and a json
code block for tools. Both must agree, the block must match the schema, and
every notification address must be what the payment code derives to.
"""

import json
import os
import re

from . import bip47, errors, schema
from .errors import ReleaseError

HERE = os.path.dirname(os.path.abspath(__file__))
TOOL_DIR = os.path.dirname(HERE)
REPO_ROOT = os.path.dirname(os.path.dirname(TOOL_DIR))
SCHEMA_PATH = os.path.join(TOOL_DIR, "schema", "release-signers.schema.json")
DEFAULT_SIGNERS_MD = os.path.join(REPO_ROOT, "docs", "release-signers.md")

BLOCK_START = "<!-- signer-list:begin -->"
BLOCK_END = "<!-- signer-list:end -->"


class Signer:
    def __init__(self, id, name, payment_code, notification_address):
        self.id = id
        self.name = name
        self.payment_code = payment_code
        self.notification_address = notification_address

    def __repr__(self):
        return "Signer(%s)" % self.id


class SignerList:
    def __init__(self, threshold, signers):
        self.threshold = threshold
        self.signers = signers

    def by_code(self, code):
        for s in self.signers:
            if s.payment_code == code:
                return s
        return None

    def by_id(self, signer_id):
        for s in self.signers:
            if s.id == signer_id:
                return s
        return None


def load_schema():
    with open(SCHEMA_PATH, encoding="utf-8") as f:
        return json.load(f)


def from_json(data):
    """Validate a decoded signer list and return a SignerList."""
    problems = schema.validate(data, load_schema())
    if problems:
        raise ReleaseError(errors.SIGNER_LIST, "; ".join(problems))
    signers = []
    for entry in data["signers"]:
        derived = bip47.notification_address(entry["paymentCode"])
        if derived != entry["notificationAddress"]:
            raise ReleaseError(
                errors.SIGNER_LIST,
                "%s: payment code derives to %s, not the listed %s"
                % (entry["id"], derived, entry["notificationAddress"]),
            )
        signers.append(Signer(entry["id"], entry["name"], entry["paymentCode"], entry["notificationAddress"]))
    for field in ("id", "payment_code", "notification_address"):
        values = [getattr(s, field) for s in signers]
        if len(set(values)) != len(values):
            raise ReleaseError(errors.SIGNER_LIST, "duplicate %s in the signer list" % field)
    if data["threshold"] > len(signers):
        raise ReleaseError(errors.SIGNER_LIST, "threshold is higher than the number of signers")
    return SignerList(data["threshold"], signers)


def extract_json_block(markdown):
    if markdown.count(BLOCK_START) != 1 or markdown.count(BLOCK_END) != 1:
        raise ReleaseError(errors.SIGNER_LIST, "expected exactly one signer-list block")
    inner = markdown.split(BLOCK_START, 1)[1].split(BLOCK_END, 1)[0].strip()
    fence = "```"
    if not inner.startswith(fence + "json\n") or not inner.endswith("\n" + fence):
        raise ReleaseError(errors.SIGNER_LIST, "the signer-list block must be a single json code block")
    try:
        return json.loads(inner[len(fence) + 5: -len(fence)])
    except ValueError as exc:
        raise ReleaseError(errors.SIGNER_LIST, "signer-list block isn't valid JSON: %s" % exc)


_ROW_RE = re.compile(r"^\| *([^|]+?) *\| *([a-z0-9]+) *\| *(PM8T[A-Za-z0-9]+) *\| *(1[A-Za-z0-9]+) *\|$")


def table_rows(markdown):
    """(name, id, code, address) rows from the people-facing table."""
    rows = []
    for line in markdown.split("\n"):
        m = _ROW_RE.match(line.strip())
        if m:
            rows.append(m.groups())
    return rows


def load_markdown(path=None):
    path = path or DEFAULT_SIGNERS_MD
    with open(path, encoding="utf-8") as f:
        text = f.read()
    data = extract_json_block(text)
    signer_list = from_json(data)
    rows = table_rows(text)
    expected = [(s.name, s.id, s.payment_code, s.notification_address) for s in signer_list.signers]
    if rows != expected:
        raise ReleaseError(errors.SIGNER_LIST, "the table in %s doesn't match its json block" % os.path.basename(path))
    m = re.search(r"Threshold: \*\*([0-9]+) of ([0-9]+)\*\*", text)
    if not m or int(m.group(1)) != signer_list.threshold or int(m.group(2)) != len(signer_list.signers):
        raise ReleaseError(errors.SIGNER_LIST, "the stated threshold doesn't match the json block")
    return signer_list


def load(path=None):
    """Load a signer list from docs/release-signers.md or a plain .json file."""
    if path and path.endswith(".json"):
        with open(path, encoding="utf-8") as f:
            return from_json(json.load(f))
    return load_markdown(path)
