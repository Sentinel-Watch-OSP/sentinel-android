"""Gate assertions that depend on app strings or UI that have not landed yet.

Checks the working-tree app source and git refs (HEAD, origin/master, master)
for a distinctive needle. Re-run gen/build.py after the change lands, or set
the MAESTRO_ASSERT_* env override to force the assertion on, or set
MAESTRO_APP_SRC to one or more local source roots (colon-separated),
such as a local checkout of the app under test. Do not rely only on origin refs.
"""
import os
import subprocess
from pathlib import Path

REPO = Path(__file__).resolve().parents[3]
APP_MAIN = REPO / 'app' / 'src' / 'main'
REFS = ('HEAD', 'origin/master', 'master')
# MAESTRO_GATE_REFS pins the git refs the gates read (comma-separated; empty =
# working tree and MAESTRO_APP_SRC only). Set it to HEAD for a device run on a
# tagged build: origin/master can already hold fixes merged after the build was
# cut (e.g. #624 after dojobay.16), which would switch on asserts for UI the
# APK under test does not have.
if 'MAESTRO_GATE_REFS' in os.environ:
    REFS = tuple(r.strip() for r in os.environ['MAESTRO_GATE_REFS'].split(',') if r.strip())

def _app_src_roots():
    """Working-tree app source plus optional local roots from MAESTRO_APP_SRC.

    MAESTRO_APP_SRC is a colon-separated list of checkouts or app/src/main
    directories (a local checkout of the app under test). The
    gate does not need origin refs when this is set, or when a MAESTRO_ASSERT_*
    flag is 1.
    """
    roots = [APP_MAIN]
    for raw in (os.environ.get('MAESTRO_APP_SRC') or '').split(':'):
        raw = raw.strip()
        if not raw:
            continue
        path = Path(raw)
        if (path / 'app' / 'src' / 'main').is_dir():
            path = path / 'app' / 'src' / 'main'
        if path.is_dir() or path.is_file():
            roots.append(path)
    return roots

FINGERPRINT_HINT = 'Not included in this xpub, enter it from your signer'
# Distinctive ids/names expected with the View-on-PayNym loading-spinner fix.
PAYNYM_SPINNER_NEEDLES = (
    'dojoPairingSignerLinkProgress',
    'payNymLookupProgress',
    'paynym_lookup_progress',
    'payNymProgress',
)
PAYNYM_SPINNER_FILES = (
    'app/src/main/java/com/samourai/sentinel/ui/dojo/PayNymPage.kt',
    'app/src/main/java/com/samourai/sentinel/ui/dojo/PrePairSignerViews.kt',
)


def _read(path: Path) -> str:
    try:
        return path.read_text(errors='replace')
    except OSError:
        return ''


def _existing_refs(*extra):
    """Refs that resolve in this checkout (REFS plus any extras, e.g. a fix branch)."""
    if not REPO.joinpath('.git').exists():
        return []
    out = []
    seen = set()
    if 'MAESTRO_GATE_REFS' in os.environ:
        extra = ()
    for ref in list(REFS) + list(extra):
        if not ref or ref in seen:
            continue
        seen.add(ref)
        chk = subprocess.run(
            ['git', '-C', str(REPO), 'rev-parse', '--verify', ref],
            capture_output=True,
        )
        if chk.returncode == 0:
            out.append(ref)
    return out


def source_has(needle: str, paths=None, extra_refs=()) -> bool:
    """True if needle appears in current app source or latest master."""
    if not needle:
        return False
    roots = list(paths) if paths else _app_src_roots()
    for root in roots:
        root = Path(root)
        if root.is_file():
            if needle in _read(root):
                return True
            continue
        if not root.is_dir():
            continue
        for p in root.rglob('*'):
            if p.suffix in {'.kt', '.java', '.xml'} and needle in _read(p):
                return True
    for ref in _existing_refs(*extra_refs):
        grep = subprocess.run(
            ['git', '-C', str(REPO), 'grep', '-F', '-l', needle, ref, '--', 'app/src/main'],
            capture_output=True,
        )
        if grep.returncode == 0 and grep.stdout.strip():
            return True
    return False


def fingerprint_hint_landed() -> bool:
    # Default (no FIXES_RUN.env / MAESTRO_ASSERT_*) stays off until #625
    # is in app source or origin/master. Force on with
    # MAESTRO_ASSERT_FINGERPRINT_HINT=1 to force it on.
    if os.environ.get('MAESTRO_ASSERT_FINGERPRINT_HINT') == '1':
        return True
    return source_has(FINGERPRINT_HINT)


def paynym_spinner_landed() -> bool:
    # Defaults off without MAESTRO_ASSERT_PAYNYM_SPINNER=1 / FIXES_RUN.env.
    # PAYNYM-01 no longer uses this to inject a Maestro spinner wait; the
    # spinner is proven by tools/paynym_spinner_record.py.
    if os.environ.get('MAESTRO_ASSERT_PAYNYM_SPINNER') == '1':
        return True
    if any(source_has(n) for n in PAYNYM_SPINNER_NEEDLES):
        return True
    # A ProgressBar added to the PayNym lookup path (not the community list loader).
    for rel in PAYNYM_SPINNER_FILES:
        p = REPO / rel
        text = _read(p) if p.is_file() else ''
        if not text:
            # still check git refs for the file
            if source_has('ProgressBar', paths=None):
                pass
        if 'ProgressBar' in text or 'progressBar' in text:
            return True
        # git show the file on refs
        for ref in REFS:
            r = subprocess.run(
                ['git', '-C', str(REPO), 'show', f'{ref}:{rel}'],
                capture_output=True, text=True, errors='replace',
            )
            if r.returncode == 0 and ('ProgressBar' in r.stdout or 'progressBar' in r.stdout):
                return True
    return False


HAS_FINGERPRINT_HINT = fingerprint_hint_landed()
HAS_PAYNYM_SPINNER = paynym_spinner_landed()


# Community Dojos must not auto-start Tor when Tor is off (#626).
# Override with MAESTRO_ASSERT_COMMUNITY_TOR_OFF=1 if app source is not visible.
# Strict TOR-S4 asserts (Tor-off state visible; Tor not auto-started) are always on.
# Only the Turn-Tor-on tap and the follow-on Waiting-for-Tor / list steps are gated.
COMMUNITY_TOR_OFF_NEEDLES = (
    'communityDojoTorOff',
    'community_dojo_tor_off',
    'communityDojoEnableTor',
    'community_dojo_enable_tor',
    'communityDojoTurnTorOn',
    'community_dojo_turn_tor_on',
)
COMMUNITY_TOR_OFF_REFS = (
    'origin/fix/community-dojo-tor-off',
    'fix/community-dojo-tor-off',
)
# Preferred markers from the local Tor-off fix (id communityDojoTorOff
# with the text 'Tor is not connected'). 'Tor is off' is a fallback only.
COMMUNITY_TOR_OFF_TEXTS = (
    'Tor is not connected',
    'Tor is off',
)
COMMUNITY_TOR_OFF_IDS = (
    'communityDojoTorOff',
)
COMMUNITY_TOR_OFF_ENABLE_ID = 'communityDojoEnableTor'
COMMUNITY_TOR_OFF_ENABLE_TEXT = 'Turn on Tor'


def community_tor_off_landed() -> bool:
    # Defaults off without MAESTRO_ASSERT_COMMUNITY_TOR_OFF=1 / FIXES_RUN.env.
    if os.environ.get('MAESTRO_ASSERT_COMMUNITY_TOR_OFF') == '1':
        return True
    extra = COMMUNITY_TOR_OFF_REFS
    return any(source_has(n, extra_refs=extra) for n in COMMUNITY_TOR_OFF_NEEDLES)


HAS_COMMUNITY_TOR_OFF = community_tor_off_landed()
