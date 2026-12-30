from flows_a import F, flow, tapdigits, enter_pin
from flows_b import MW, CS
from source_flags import (
    COMMUNITY_TOR_OFF_IDS,
    COMMUNITY_TOR_OFF_TEXTS,
    FINGERPRINT_HINT,
    HAS_COMMUNITY_TOR_OFF,
    HAS_FINGERPRINT_HINT,
    HAS_PAYNYM_SPINNER,
)


def fingerprint_hint_assert():
    # Gated: on when #625 is in app source (current master) or
    # MAESTRO_ASSERT_FINGERPRINT_HINT=1 / FIXES_RUN.env forces it on.
    if not HAS_FINGERPRINT_HINT:
        return (
            '# Bare-xpub hint assert gated off (#625 not detected in app source). '
            'Re-run gen/build.py on a checkout that includes it, or set '
            'MAESTRO_ASSERT_FINGERPRINT_HINT=1 / rc3/FIXES_RUN.env.\n'
        )
    return f'''- assertVisible:
    text: "{FINGERPRINT_HINT}"
    label: "Bare-xpub hint is shown"
'''


def fingerprint_hint_toggle():
    # #625: the hint shows only while the editable field is blank. Typing a
    # character hides it; clearing the field shows it again. Nothing is saved
    # (the sheet is dismissed with Back).
    if not HAS_FINGERPRINT_HINT:
        return ''
    return f'''- tapOn: {{ id: "bottomSheetInputField" }}
- inputText: "a"
- assertNotVisible:
    text: "{FINGERPRINT_HINT}"
    label: "#625: hint hides once the field has text"
- eraseText: 4
- assertVisible:
    text: "{FINGERPRINT_HINT}"
    label: "#625: hint returns when the field is blank again"
# Close the soft keyboard (if shown), then the sheet if it is still open.
# Not hideKeyboard: on Android it can send Back itself.
- back
- runFlow:
    when: {{ visible: {{ text: "Master Fingerprint" }} }}
    commands:
      - back
'''


def fingerprint_hint_absent_readonly():
    # #625 (82ca498c): a key imported from a wallet has a read-only field and
    # never shows the missing-fingerprint hint.
    if not HAS_FINGERPRINT_HINT:
        return ''
    return f'''- assertNotVisible:
    text: "{FINGERPRINT_HINT}"
    label: "#625: no hint on a read-only (wallet-imported) key"
'''


def paynym_spinner_assert():
    # Gated the same way as the fingerprint hint: only asserted when the
    # View-on-PayNym loading spinner is present in PayNymPage / PrePairSignerViews
    # (or MAESTRO_ASSERT_PAYNYM_SPINNER=1).
    if not HAS_PAYNYM_SPINNER:
        return (
            '# PayNym lookup spinner not in current app source or MAESTRO_APP_SRC; '
            'gated off. Re-run gen/build.py when the spinner fix lands.\n'
        )
    return '''- extendedWaitUntil:
    visible: { id: "dojoPairingSignerLinkProgress" }
    timeout: 5000
    label: "Loading spinner while View on PayNym looks up the page"
'''


def paynym_not_found_check():
    # The inline error id (dojoPairingSignerLinkError) comes with the
    # View-on-PayNym spinner fix (#624). Without #624 (.14 / .15 / master
    # at 8e13a6b4) PayNymPage shows the same text as a LENGTH_LONG Toast
    # (R.string.paynym_page_not_found), or opens the PayNym page when the
    # signer has one. Gate the inline assert with the spinner flag; on the
    # older UI only wait (optionally) for the toast text and record it.
    if HAS_PAYNYM_SPINNER:
        return '- extendedWaitUntil:\n    visible: { id: "dojoPairingSignerLinkError" }\n    timeout: 40000\n    label: "Inline not-found error (dojoPairingSignerLinkError)"\n- assertVisible:\n    id: "dojoPairingSignerLinkError"\n    text: "No PayNym page to open: PayNym has no name for this code, or it couldn\'t be reached over Tor."\n    label: "Designed inline not-found error"\n'
    return '''# #624 not in this build: inline dojoPairingSignerLinkError gated off.
# Pre-#624 UI: the not-found result is a Toast (or the PayNym page opens).
- extendedWaitUntil:
    visible: { text: "No PayNym page to open.*" }
    timeout: 40000
    optional: true
    label: "Pre-#624 not-found Toast (optional; Toasts are not always in the tree)"
# If the PayNym page opened instead, go Back to the pre-pair dialog.
- runFlow:
    when: { notVisible: { text: "(?i)don.t pair" } }
    commands:
      - back
- extendedWaitUntil:
    visible: { text: "(?i)don.t pair" }
    timeout: 15000
    label: "Pre-pair dialog still open (PAIR never tapped)"
'''


SET = '''- runFlow: ../subflows/open_settings.yaml
'''
def scroll_to(text):
    return f'''- scrollUntilVisible:
    element: {{ text: "{text}" }}
    direction: DOWN
    timeout: 30000
'''
def checkbox(title, checked):
    # Match the checkbox inside the preference row whose title is `title`. (A bare rightOf: {title}
    # matches ANY checkbox to the right of the title, on any row - suite bug S1.)
    return f'''- assertVisible:
    containsChild: {{ id: "android:id/widget_frame", containsChild: {{ id: "android:id/checkbox", checked: {str(checked).lower()} }} }}
    containsDescendants: [ {{ text: "{title}" }} ]
    label: "{title} is {'on' if checked else 'off'}"
'''

def checkbox_wait(title, checked, timeout=180000):
    # KDF-backed toggles (PIN set/remove run Argon2id) need a wait, not an
    # instant assert; same S1-safe row-scoped selector as checkbox().
    return f'''- extendedWaitUntil:
    visible:
      containsChild: {{ id: "android:id/widget_frame", containsChild: {{ id: "android:id/checkbox", checked: {str(checked).lower()} }} }}
      containsDescendants: [ {{ text: "{title}" }} ]
    timeout: {timeout}
    label: "{title} turns {'on' if checked else 'off'}"
'''

flow('SET-15', ['smoke','p1','settings'], 'Settings -> About shows the version', SET + scroll_to('Version') + '''# The scroll stops once the "Version" title shows; its summary can sit just below the
# screen edge (seen on dojobay.16, NL e5 emulator). Scroll on until the value itself is visible.
- scrollUntilVisible:
    element: { text: "[0-9]+\\\\.[0-9]+\\\\.[0-9]+.*" }
    direction: DOWN
    timeout: 15000
- assertVisible: { text: "[0-9]+\\\\.[0-9]+\\\\.[0-9]+.*", below: { text: "Version" } }
- takeScreenshot: SET-15-version
- back
''', known='On the release build this should read 6.0.0; staging reads 5.1.3-dojobay.N')

flow('SYNC-13', ['smoke','p2','settings'], 'Balance query help dialog opens and closes', SET + scroll_to('Help querying correct balance') + '''- tapOn: "Help querying correct balance"
- waitForAnimationToEnd: { timeout: 3000 }
- takeScreenshot: SYNC-13-dialog
- assertNotVisible: { text: "User PIN code", label: "A dialog covers Settings" }
- back
- runFlow: ../subflows/home_basic.yaml
''')

flow('SET-12', ['p2','settings'], 'Explorer selection list opens with choices; Back dismisses the sheet and keeps the current one', SET + '''- copyTextFrom: { text: ".+", below: { text: "Explorer" } }
- evalScript: { script: "${output.ex = maestro.copiedText}", label: "current explorer" }
- tapOn: "Explorer"
- waitForAnimationToEnd: { timeout: 3000 }
- takeScreenshot: SET-12-list
- assertVisible: { text: "${output.ex}" }
- back
- waitForAnimationToEnd: { timeout: 3000 }
- assertVisible: { text: "Settings", label: "Chooser sheet dismissed; Settings still showing" }
- assertVisible: { text: "${output.ex}", below: { text: "Explorer" }, label: "Current explorer unchanged" }
- back
''')

flow('SYNC-15', ['p2','settings'], 'Exchange list opens with sources; cancel keeps the current one', SET + '''- tapOn: "Exchange"
- waitForAnimationToEnd: { timeout: 3000 }
- takeScreenshot: SYNC-15-list
- assertVisible: { text: "coingecko.com" }
- tapOn: { text: "(?i)cancel" }
- assertVisible: { text: "coingecko.com", below: { text: "Exchange" } }
- back
''', known='Switching the source is not automated (would change a user pref the suite then has to restore); only the list is checked')

flow('SYNC-14', ['p1','settings','fiat'], 'Currency EUR shows EUR on Home; switched back to USD', SET + '''- tapOn: "Currency"
- waitForAnimationToEnd: { timeout: 3000 }
- scrollUntilVisible: { element: { text: "EUR" }, direction: DOWN, timeout: 20000 }
- tapOn: "EUR"
- assertVisible: { text: "EUR", below: { text: "Currency" } }
- runFlow: ../subflows/home_basic.yaml
- extendedWaitUntil:
    visible: { id: "exchangeRateTxt", text: ".*EUR" }
    timeout: 120000
- takeScreenshot: SYNC-14-eur
- runFlow: ../subflows/open_settings.yaml
- tapOn: "Currency"
- waitForAnimationToEnd: { timeout: 3000 }
- scrollUntilVisible: { element: { text: "USD" }, direction: DOWN, timeout: 20000 }
- tapOn: "USD"
- assertVisible: { text: "USD", below: { text: "Currency" } }
- runFlow: ../subflows/home_basic.yaml
''')

flow('SYNC-17', ['p2','settings','fiat'], 'Hide fiat removes fiat on Home; turned back off', SET + scroll_to('Hide fiat values') + checkbox('Hide fiat values', False) + '''- tapOn: "Hide fiat values"
- runFlow: ../subflows/home_basic.yaml
- waitForAnimationToEnd: { timeout: 3000 }
- takeScreenshot: SYNC-17-hidden
- assertNotVisible: { id: "exchangeRateTxt", text: ".*[0-9].*", label: "No fiat on Home" }
- runFlow: ../subflows/open_settings.yaml
''' + scroll_to('Hide fiat values') + '''- tapOn: "Hide fiat values"
''' + checkbox('Hide fiat values', False) + '''- runFlow: ../subflows/home_basic.yaml
''')

flow('SYNC-18', ['p1','settings','privacy'], 'Street mode masks the balances on Home and in a collection; turned back off', SET + scroll_to('Street mode') + checkbox('Street mode', False) + '''- tapOn: "Street mode"
- runFlow: ../subflows/home_basic.yaml
- waitForAnimationToEnd: { timeout: 3000 }
- takeScreenshot: SYNC-18-home
- assertNotVisible: { id: "rvItemCollectionBalance", text: "[0-9].*", label: "Rows masked" }
- assertNotVisible: { id: "homeBalanceBtc", text: "[0-9].*", label: "Total masked" }
- tapOn: { id: "rvItemCollectionTitle", text: "My Wallet" }
- extendedWaitUntil: { visible: { id: "collectionBalanceBtc" }, timeout: 30000 }
- takeScreenshot: SYNC-18-collection
- assertNotVisible: { id: "collectionBalanceBtc", text: "[0-9].*", label: "Collection header masked" }
- runFlow: ../subflows/open_settings.yaml
''' + scroll_to('Street mode') + '''- tapOn: "Street mode"
''' + checkbox('Street mode', False) + '''- runFlow: ../subflows/home_basic.yaml
''')

EXPORT_OPEN = SET + scroll_to('Export Sentinel Backup') + '''- tapOn: "Export Sentinel Backup"
- waitForAnimationToEnd: { timeout: 3000 }
'''
flow('PIN-17', ['p0','settings','security'], 'Backup export asks for the PIN first', SET + checkbox('User PIN code', True) + scroll_to('Export Sentinel Backup') + '''- tapOn: "Export Sentinel Backup"
- waitForAnimationToEnd: { timeout: 3000 }
- takeScreenshot: PIN-17-after-export-tap
- assertVisible: { id: "lockScreenText", label: "PIN prompt before export" }
''')

flow('PIN-18', ['p0','pin','lock','settings'], 'Set a throwaway PIN and remove it in the SAME Settings visit: pad opens on the first tap, one Back leaves Settings; then restore the fixture PIN', SET + checkbox('User PIN code', True) + '''
# baseline: fixture PIN on - remove it first
- tapOn: "User PIN code"
- extendedWaitUntil:
    visible: { id: "lockScreenText", text: "Enter current pin code" }
    timeout: 15000
''' + enter_pin('${MAESTRO_SENTINEL_PIN}', prompt='Enter current pin code', label='Remove the fixture PIN on the visible pad') + checkbox_wait('User PIN code', False) + '''
# throwaway set / confirm, typed on the visible top-most pad only
- evalScript:
    script: "${output.p2 = (String(MAESTRO_SENTINEL_PIN).indexOf('13579') === 0) ? '24680' : '13579'}"
    label: "Pick a 5-digit throwaway PIN (never the real one)"
- tapOn: "User PIN code"
- extendedWaitUntil:
    visible: { id: "lockScreenText", text: "Enter new pin code" }
    timeout: 15000
''' + enter_pin('${output.p2}', prompt='Enter new pin code', label='Set the throwaway PIN on the visible pad') + '''
- extendedWaitUntil:
    visible: { id: "lockScreenText", text: "Please Re-Enter Pin Code" }
    timeout: 15000
''' + enter_pin('${output.p2}', prompt='Please Re-Enter Pin Code', label='Confirm the throwaway PIN on the visible (top) pad') + '''
- extendedWaitUntil:
    notVisible: { id: "lockScreenText" }
    timeout: 15000
    label: "Both pads closed after the confirm"
''' + checkbox_wait('User PIN code', True) + '''
- takeScreenshot: PIN-18-set
# toggle OFF in the SAME visit - the pad must open on the FIRST tap
- tapOn: "User PIN code"
- extendedWaitUntil:
    visible: { id: "lockScreenText", text: "Enter current pin code" }
    timeout: 15000
    label: "Remove pad opens on the first tap (no ghost record)"
''' + enter_pin('${output.p2}', prompt='Enter current pin code', label='Remove the throwaway PIN on the visible pad') + checkbox_wait('User PIN code', False) + '''
- takeScreenshot: PIN-18-removed-same-visit
# the two-Back tell: ONE Back must leave Settings
- back
- extendedWaitUntil:
    visible: { id: "fab" }
    timeout: 30000
    label: "ONE Back press left Settings"
# restore the fixture PIN for the rest of the suite
- runFlow: ../subflows/open_settings.yaml
- tapOn: "User PIN code"
- extendedWaitUntil:
    visible: { id: "lockScreenText", text: "Enter new pin code" }
    timeout: 15000
''' + enter_pin('${MAESTRO_SENTINEL_PIN}', prompt='Enter new pin code', label='Set the fixture PIN on the visible pad') + '''
- extendedWaitUntil:
    visible: { id: "lockScreenText", text: "Please Re-Enter Pin Code" }
    timeout: 15000
    label: "Confirm pad up (restore)"
''' + enter_pin('${MAESTRO_SENTINEL_PIN}', prompt='Please Re-Enter Pin Code', label='Confirm the fixture PIN on the visible (top) pad') + checkbox_wait('User PIN code', True) + '''
- takeScreenshot: PIN-18-restored
- runFlow: ../subflows/home_basic.yaml
''', known='A midway failure leaves the app PIN-less or on the throwaway PIN; restore_baseline does not touch the PIN, so that state needs a manual fix')

def ensure_checkbox(title, checked):
    # Toggle only when the row is already in the other state (tap would otherwise flip a correct value).
    other = str(not checked).lower()
    return scroll_to(title) + f'''- runFlow:
    when:
      visible:
        containsChild: {{ id: "android:id/widget_frame", containsChild: {{ id: "android:id/checkbox", checked: {other} }} }}
        containsDescendants: [ {{ text: "{title}" }} ]
    commands:
      - tapOn: "{title}"
''' + checkbox(title, checked)


def pin_matrix_combo(scramble, haptic):
    # Assumes Settings is showing and User PIN is currently on (currentPin set).
    # Removes the PIN so the following set/confirm uses the persisted scramble/haptic
    # prefs (both depend on pinEnabled in the UI, but PrefsUtil keeps the values).
    s_lab = 'on' if scramble else 'off'
    h_lab = 'on' if haptic else 'off'
    return (
        f'\n# --- scramble {s_lab}, haptic {h_lab} ---\n'
        + ensure_checkbox('Scramble PIN entry', scramble)
        + ensure_checkbox('Haptic Feedback', haptic)
        + f'''- tapOn: "User PIN code"
- extendedWaitUntil:
    visible: {{ id: "lockScreenText", text: "Enter current pin code" }}
    timeout: 15000
    label: "Remove pad (scramble {s_lab}, haptic {h_lab})"
'''
        + enter_pin('${output.currentPin}', prompt='Enter current pin code',
                    label='Remove the current PIN on the visible pad')
        + checkbox_wait('User PIN code', False)
        + f'''
# deliberate mismatch: set throwaway, confirm a different PIN
- tapOn: "User PIN code"
- extendedWaitUntil:
    visible: {{ id: "lockScreenText", text: "Enter new pin code" }}
    timeout: 15000
    label: "Set pad for mismatch (scramble {s_lab}, haptic {h_lab})"
'''
        + enter_pin('${output.p2}', prompt='Enter new pin code',
                    label='Set the throwaway PIN on the visible pad')
        + '''
- extendedWaitUntil:
    visible: { id: "lockScreenText", text: "Please Re-Enter Pin Code" }
    timeout: 15000
'''
        + enter_pin('${output.mismatch}', prompt='Please Re-Enter Pin Code',
                    label='Confirm a different PIN on the visible (top) pad',
                    expect_toast='Pins are not the same')
        + '''
# confirm pad stays open (showError clears the dots; first pad is still underneath)
- assertVisible:
    id: "lockScreenText"
    text: "Please Re-Enter Pin Code"
    label: "Confirm pad still open after the mismatch"
- assertVisible:
    containsChild: { id: "android:id/widget_frame", containsChild: { id: "android:id/checkbox", checked: false } }
    containsDescendants: [ { text: "User PIN code" } ]
    label: "User PIN code was not saved after the mismatch"
# retry confirm with the matching PIN (same confirm pad; field was cleared)
'''
        + enter_pin('${output.p2}', prompt='Please Re-Enter Pin Code',
                    label='Retry confirm with the matching PIN on the visible (top) pad',
                    clear_first=True)
        + '''
- extendedWaitUntil:
    notVisible: { id: "lockScreenText" }
    timeout: 15000
    label: "Both pads closed after the matching confirm"
'''
        + checkbox_wait('User PIN code', True)
        + f'''
- evalScript:
    script: ${{output.currentPin = output.p2}}
    label: "Current PIN is the throwaway"
- runFlow: ../subflows/lock.yaml
- assertVisible: {{ id: "lockScreenText" }}
'''
        + enter_pin('${output.p2}', label='Unlock with the throwaway PIN on the visible pad')
        + f'''
- extendedWaitUntil:
    visible: {{ id: "fab" }}
    timeout: 90000
    label: "Unlocked after set (scramble {s_lab}, haptic {h_lab})"
- runFlow: ../subflows/open_settings.yaml
'''
        + checkbox('User PIN code', True)
        + checkbox('Scramble PIN entry', scramble)
        + checkbox('Haptic Feedback', haptic)
    )


flow('PIN-MATRIX', ['p0','pin','lock','settings'], 'PIN pad settings matrix: scramble on/off × haptic on/off. For each: mismatch warning, then set, confirm, User PIN on, lock and unlock, remove. Other Settings flags (Disable Screenshots, Street mode) are not pad-layout settings and are not included.', SET + checkbox('User PIN code', True) + '''
- evalScript:
    script: "${output.p2 = (String(MAESTRO_SENTINEL_PIN).indexOf('13579') === 0) ? '24680' : '13579'}"
    label: "Pick a 5-digit throwaway PIN (never the real one)"
- evalScript:
    script: "${output.mismatch = (String(output.p2).indexOf('12345') === 0) ? '54321' : '12345'}"
    label: "Pick a 5-digit confirm PIN that does not match"
- evalScript:
    script: ${output.currentPin = String(MAESTRO_SENTINEL_PIN)}
    label: "Start from the fixture PIN"
''' + pin_matrix_combo(False, False) + pin_matrix_combo(False, True) + pin_matrix_combo(True, False) + pin_matrix_combo(True, True) + '''
# restore fixture PIN, scramble on, haptic off (baseline: pinEnabled + scramblePin true; haptic defaults off)
- tapOn: "User PIN code"
- extendedWaitUntil:
    visible: { id: "lockScreenText", text: "Enter current pin code" }
    timeout: 15000
    label: "Remove throwaway before fixture restore"
''' + enter_pin('${output.currentPin}', prompt='Enter current pin code', label='Remove the throwaway PIN on the visible pad') + checkbox_wait('User PIN code', False) + '''
- tapOn: "User PIN code"
- extendedWaitUntil:
    visible: { id: "lockScreenText", text: "Enter new pin code" }
    timeout: 15000
''' + enter_pin('${MAESTRO_SENTINEL_PIN}', prompt='Enter new pin code', label='Set the fixture PIN on the visible pad') + '''
- extendedWaitUntil:
    visible: { id: "lockScreenText", text: "Please Re-Enter Pin Code" }
    timeout: 15000
    label: "Confirm pad up (fixture restore)"
''' + enter_pin('${MAESTRO_SENTINEL_PIN}', prompt='Please Re-Enter Pin Code', label='Confirm the fixture PIN on the visible (top) pad') + checkbox_wait('User PIN code', True) + ensure_checkbox('Scramble PIN entry', True) + ensure_checkbox('Haptic Feedback', False) + '''
- takeScreenshot: PIN-MATRIX-restored
- runFlow: ../subflows/home_basic.yaml
''', known='A midway failure leaves the app PIN-less, on the throwaway PIN, or with scramble/haptic not at baseline; restore_baseline does not touch the PIN, so that state needs a manual fix')

flow('SET-01', ['smoke','p0','settings','backup','clipboard'], 'Export backup to the clipboard produces an encrypted blob (random throwaway password, clipboard cleared after)', '''- evalScript:
    script: ${output.pw = 'mt-' + Math.random().toString(36).slice(2) + Math.random().toString(36).slice(2)}
    label: "Random one-off export password (blob is discarded)"
''' + EXPORT_OPEN + '''- runFlow: { when: { visible: { id: "lockScreenText" } }, commands: [ { runFlow: ../subflows/unlock.yaml } ] }
- tapOn: "Copy to clipboard"
- extendedWaitUntil: { visible: { text: "Add payload password|Password" }, timeout: 15000 }
- tapOn: { id: ".*(input|edit|EditText).*|bottomSheetInputField", index: 0, optional: true }
- inputText: ${output.pw}
- tapOn: { text: "(?i)encrypt|confirm|ok" }
- waitForAnimationToEnd: { timeout: 10000 }
- runScript: { file: ../scripts/js/clip_info.js, label: "clipboard length + prefix" }
- evalScript: { script: "${output.ok = output.clipLen > 500 && output.clipPrefix.indexOf('{') === 0}", label: "blob check" }
- runScript: { file: ../scripts/js/clip_set.js, env: { TEXT: " " }, label: "Clear the clipboard (do not leave a backup in it)" }
- assertTrue: { condition: "${output.ok}", label: "Clipboard held a JSON backup blob (>500 chars)" }
- runFlow: ../subflows/home_basic.yaml
''', known='Content (2 collections + Dojo) is checked offline in manual runs only; N16 (empty blob after process death) is not covered')

IMPORT_OPEN = SET + scroll_to('Import Sentinel Backup') + '''- tapOn: "Import Sentinel Backup"
- extendedWaitUntil: { visible: { id: "importPastePayloadBtn" }, timeout: 20000 }
'''
flow('SET-05', ['p0','settings','backup','clipboard'], 'Wrong backup password: "Incorrect password", nothing imported (dummy empty blob)', IMPORT_OPEN + '''- runScript: { file: ../scripts/js/clip_set.js, env: { TEXT: "${DUMMY_BACKUP}" }, label: "clipboard = dummy backup (empty payload)" }
- tapOn: { id: "importPastePayloadBtn" }
- extendedWaitUntil: { visible: { id: "importPasswordInput" }, timeout: 15000 }
- tapOn: { id: "importPasswordInput" }
- inputText: "definitely-the-wrong-password"
- hideKeyboard
- scrollUntilVisible:
    element: { id: "importStartBtn" }
    direction: DOWN
    timeout: 10000
- tapOn: { id: "importStartBtn" }
- extendedWaitUntil:
    visible: { text: "Incorrect password, please try again\\\\.?" }
    timeout: 60000
- takeScreenshot: SET-05-wrong-password
- assertNotVisible: { text: "Imported.*" }
- runScript: { file: ../scripts/js/clip_set.js, env: { TEXT: " " }, label: "clear clipboard" }
- back
- runFlow: ../subflows/home_basic.yaml
- assertVisible: { id: "rvItemCollectionTitle", text: "My Wallet" }
''')

flow('SET-06', ['p1','settings','backup','clipboard'], 'Corrupt (truncated) backup: import options appear; error on Start; nothing imported (accepted for 6.0.0)', IMPORT_OPEN + '''# Accepted for 6.0.0 per Max: a truncated backup still shows the import
# checkboxes and options. The error appears when Start is pressed. A
# developer follow-up after 6.0.0 will add earlier corrupt-backup
# detection and a clearer message.
- runScript: { file: ../scripts/js/clip_set.js, env: { TEXT: "${DUMMY_BACKUP_TRUNC}" }, label: "clipboard = truncated dummy backup" }
- tapOn: { id: "importPastePayloadBtn" }
- waitForAnimationToEnd: { timeout: 5000 }
- takeScreenshot: SET-06-truncated
- extendedWaitUntil: { visible: { id: "importPasswordInput" }, timeout: 15000 }
- tapOn: { id: "importPasswordInput" }
- inputText: "x-wrong"
- hideKeyboard
- scrollUntilVisible:
    element: { id: "importStartBtn" }
    direction: DOWN
    timeout: 10000
- assertVisible: { id: "importCollections", label: "Import collections option shown" }
- assertVisible: { id: "importPrefs", label: "Import Preferences option shown" }
- assertVisible: { id: "importDojo", label: "Import Dojo option shown" }
- assertVisible: { id: "importClearExisting", label: "Clear existing collections option shown" }
- assertVisible: { id: "importStartBtn", label: "Start remains available" }
- tapOn: { id: "importStartBtn" }
- extendedWaitUntil:
    visible: { id: "textinput_error", text: "Incorrect password, please try again" }
    timeout: 60000
    label: "Error after Start"
- assertNotVisible: { text: "Imported.*" }
- runScript: { file: ../scripts/js/clip_set.js, env: { TEXT: " " }, label: "clear clipboard" }
- back
- runFlow: ../subflows/home_basic.yaml
- assertVisible: { id: "rvItemCollectionTitle", text: "My Wallet" }
''')

# ---------------- collections (throwaway data only) ----------------
TC = '''- runFlow: ../subflows/ensure_test_collection.yaml
'''
OPEN_TC = TC + '''- tapOn: { id: "rvItemCollectionTitle", text: "MaestroT" }
- extendedWaitUntil: { visible: { id: "collection_details_transaction_edit_option" }, timeout: 30000 }
'''
EDIT_TC = OPEN_TC + '''- tapOn: { id: "collection_details_transaction_edit_option" }
- extendedWaitUntil: { visible: { id: "collectionEdiText", text: "MaestroT" }, timeout: 20000 }
'''
def add_in_edit(key, label):
    return f'''- tapOn: {{ id: "addNewPubFab" }}
- extendedWaitUntil: {{ visible: {{ id: "pastePubKey" }}, timeout: 20000 }}
- runScript: {{ file: ../scripts/js/clip_set.js, env: {{ TEXT: "{key}" }}, label: "clipboard = throwaway key" }}
- tapOn: {{ id: "pastePubKey" }}
- runFlow:
    when: {{ visible: {{ id: "bottomSheetInputField" }} }}
    commands:
      - tapOn: {{ id: "bottomSheetInputField" }}
      - eraseText: 30
      - inputText: "{label}"
      - tapOn: {{ id: "bottomSheetConfirmPositiveBtn" }}
- waitForAnimationToEnd: {{ timeout: 5000 }}
'''
SAVE_EDIT = '''- tapOn: { id: "saveCollectionMenuItem" }
- waitForAnimationToEnd: { timeout: 5000 }
'''
def home_paste(key):
    return f'''- runFlow:
    file: ../subflows/paste_pubkey.yaml
    env: {{ KEY: "{key}" }}
- waitForAnimationToEnd: {{ timeout: 5000 }}
'''

flow('00-SETUP', ['setup','smoke','p0'], 'Suite setup: unlocked Home with My Wallet and Cold Storage; leftover throwaway collections removed', '''- runFlow: ../subflows/home.yaml
- assertVisible: { id: "rvItemCollectionTitle", text: "My Wallet" }
- assertVisible: { id: "rvItemCollectionTitle", text: "Cold Storage" }
- runFlow: { file: ../subflows/delete_test_collection.yaml, env: { TEST_COLLECTION: "MaestroT" } }
- runFlow: { file: ../subflows/delete_test_collection.yaml, env: { TEST_COLLECTION: "MaestroT-Addr" } }
- runFlow: { file: ../subflows/delete_test_collection.yaml, env: { TEST_COLLECTION: "MaestroT-44" } }
- takeScreenshot: SETUP-home
''')

flow('COL-01', ['smoke','p0','collection'], 'New collection from a throwaway vpub; Receive shows the independently derived m/0/0 address', '''- runFlow: { file: ../subflows/delete_test_collection.yaml, env: { TEST_COLLECTION: "MaestroT" } }
''' + OPEN_TC + '''- assertVisible: "KeyA"
- tapOn: { id: "bottom_nav_receive" }
- extendedWaitUntil: { visible: { id: "receiveAddressText", text: "tb1.*" }, timeout: 30000 }
- takeScreenshot: COL-01-receive
- assertVisible: { id: "receiveAddressText", text: "${VPUB_A_ADDR0}", label: "Address = BIP84 m/0/0 derived offline from the vpub" }
- back
''')

flow('COL-02', ['smoke','p0','collection'], 'Add a 2nd key in edit: both listed and saved', EDIT_TC + '''- runFlow:
    when: { notVisible: { id: "pubKeyItemLabel", text: "KeyB" } }
    commands:
''' + '\n'.join('      ' + l for l in add_in_edit('${VPUB_B}', 'KeyB').splitlines()) + '''
- assertVisible: { id: "pubKeyItemLabel", text: "KeyA" }
- assertVisible: { id: "pubKeyItemLabel", text: "KeyB" }
''' + SAVE_EDIT + '''- runFlow: ../subflows/home_basic.yaml
- tapOn: { id: "rvItemCollectionTitle", text: "MaestroT" }
- extendedWaitUntil: { visible: { text: "KeyB" }, timeout: 30000 }
- assertVisible: "KeyA"
- takeScreenshot: COL-02-tabs
- back
''')

flow('COL-03', ['p0','collection'], 'Add a key via Home NEW -> choose the collection: edit shows the existing keys plus the new one', TC + home_paste('${VPUB_C}') + '''- runFlow: ../subflows/wait_choose_collection.yaml
- tapOn: { text: "MaestroT", below: { text: "Choose collection" } }
- runFlow:
    when: { visible: { id: "bottomSheetInputField" } }
    commands:
      - tapOn: { id: "bottomSheetInputField" }
      - eraseText: 30
      - inputText: "KeyC"
      - tapOn: { id: "bottomSheetConfirmPositiveBtn" }
- extendedWaitUntil: { visible: { id: "collectionEdiText" }, timeout: 30000 }
- takeScreenshot: COL-03-edit
- assertVisible: { id: "pubKeyItemLabel", text: "KeyA", label: "Existing key still listed" }
- assertVisible: { id: "pubKeyItemLabel", text: "KeyC" }
''' + SAVE_EDIT + '''- runFlow: ../subflows/home_basic.yaml
''')

flow('COL-04', ['p0','collection','known-fixed'], 'Duplicate key via Home -> choose collection: "already exists", keys kept, no empty edit (fixed #243)', TC + home_paste('${VPUB_A}') + '''- runFlow: ../subflows/wait_choose_collection.yaml
- tapOn: { text: "MaestroT", below: { text: "Choose collection" } }
- runFlow:
    when: { visible: { id: "bottomSheetInputField" } }
    commands:
      - tapOn: { id: "bottomSheetConfirmPositiveBtn" }
- waitForAnimationToEnd: { timeout: 5000 }
- takeScreenshot: COL-04-after
- runFlow:
    when: { visible: { id: "collectionEdiText" } }
    commands:
      - assertVisible: { id: "pubKeyItemLabel", text: "KeyA", label: "If edit opens, the existing key is listed (not an empty edit)" }
      - back
- runFlow: ../subflows/home_basic.yaml
- tapOn: { id: "rvItemCollectionTitle", text: "MaestroT" }
- extendedWaitUntil: { visible: { text: "KeyA" }, timeout: 30000 }
- back
''')

flow('COL-05', ['p0','collection','known-fixed'], 'After a duplicate attempt, ADD NEW + save keeps the old keys (fixed #243)', EDIT_TC + add_in_edit('${VPUB_A}', 'dup') + '''- runFlow: { when: { visible: { id: "pastePubKey" } }, commands: [ back ] }
''' + add_in_edit('${VPUB_D}', 'KeyD') + '''- assertVisible: { id: "pubKeyItemLabel", text: "KeyA" }
- assertVisible: { id: "pubKeyItemLabel", text: "KeyD" }
''' + SAVE_EDIT + '''- runFlow: ../subflows/home_basic.yaml
- tapOn: { id: "rvItemCollectionTitle", text: "MaestroT" }
- extendedWaitUntil: { visible: { text: "KeyD" }, timeout: 30000 }
- assertVisible: "KeyA"
- takeScreenshot: COL-05-tabs
- back
''')

flow('COL-06', ['p1','collection'], 'Duplicate in edit: "Public key already exists in this collection", keys kept', EDIT_TC + '''- tapOn: { id: "addNewPubFab" }
- extendedWaitUntil: { visible: { id: "pastePubKey" }, timeout: 20000 }
- runScript: { file: ../scripts/js/clip_set.js, env: { TEXT: "${VPUB_A}" }, label: "clipboard = existing key" }
- tapOn: { id: "pastePubKey" }
- runFlow:
    when: { visible: { id: "bottomSheetInputField" } }
    commands:
      - tapOn: { id: "bottomSheetConfirmPositiveBtn" }
- extendedWaitUntil:
    visible: { text: "Public key already exists in this collection" }
    timeout: 15000
- takeScreenshot: COL-06-snackbar
- runFlow: { when: { visible: { id: "pastePubKey" } }, commands: [ back ] }
- assertVisible: { id: "pubKeyItemLabel", text: "KeyA" }
- back
- runFlow: ../subflows/home_basic.yaml
''')

def key_menu(label, key_type=None):
    # Match the row by pubKeyItemLabel (and pubKeyType when given). The type is a
    # separate view (id pubKeyType, e.g. BIP84) — it is not part of the label text.
    # rightOf: {label} would match ANY moreButton to the right, including a higher
    # row's button (COL-14 opened KeyA's menu when the label was KeyB).
    descendants = [f'{{ id: "pubKeyItemLabel", text: "{label}" }}']
    if key_type:
        descendants.append(f'{{ id: "pubKeyType", text: "{key_type}" }}')
    desc = ", ".join(descendants)
    shown = f"{label} {key_type}".strip() if key_type else label
    return f'''- tapOn:
    id: "moreButton"
    childOf:
      id: "constraintLayoutRv"
      containsDescendants: [ {desc} ]
    label: "key menu for {shown}"
- waitForAnimationToEnd: {{ timeout: 3000 }}
'''
flow('COL-14', ['p1','collection'], 'Edit a key label: new label shown in the tabs', EDIT_TC + '''- runFlow:
    when: { notVisible: { id: "pubKeyItemLabel", text: "KeyB" } }
    commands:
''' + '\n'.join('      ' + l for l in add_in_edit('${VPUB_B}', 'KeyB').splitlines()) + '''
''' + key_menu('KeyB') + '''- tapOn: "Edit"
- extendedWaitUntil: { visible: { id: "bottomSheetInputField" }, timeout: 10000 }
- tapOn: { id: "bottomSheetInputField" }
- eraseText: 30
- inputText: "KeyB2"
- tapOn: { id: "bottomSheetConfirmPositiveBtn" }
- assertVisible: { id: "pubKeyItemLabel", text: "KeyB2" }
''' + SAVE_EDIT + '''- runFlow: ../subflows/home_basic.yaml
- tapOn: { id: "rvItemCollectionTitle", text: "MaestroT" }
- extendedWaitUntil: { visible: { text: "KeyB2" }, timeout: 30000 }
- takeScreenshot: COL-14-tabs
- back
''')

flow('COL-15', ['p2','collection'], 'View Master Fingerprint: bare xpub has an empty editable field; Ashigaru-imported keys show an 8-hex fingerprint', EDIT_TC + key_menu('KeyA') + '''- tapOn: "View Master Fingerprint"
- extendedWaitUntil: { visible: { text: "Master Fingerprint" }, timeout: 10000 }
- takeScreenshot: COL-15-fingerprint
# MaestroT KeyA is a bare vpub paste: it does not carry the master fingerprint
# (only its parent's), so an empty, editable field is correct app behavior.
- assertVisible:
    id: "bottomSheetInputField"
    text: ""
    enabled: true
    label: "Bare xpub: Fingerprint field is empty and editable"
- assertNotVisible:
    id: "bottomSheetInputField"
    text: "[0-9a-fA-F]{8}"
    label: "Bare xpub: no 8-hex fingerprint in the field"
- assertVisible: "SAVE"
''' + fingerprint_hint_assert() + fingerprint_hint_toggle() + ('' if HAS_FINGERPRINT_HINT else '- back\n') + '''- back
- runFlow: ../subflows/home_basic.yaml
# Fixture My Wallet is an Ashigaru pairing import (TEST_PLAN; PairingPayloadImport
# stores watch-only[0] as fingerPrint on every imported key).
''' + MW + '''- tapOn: { id: "collection_details_transaction_edit_option" }
- extendedWaitUntil: { visible: { id: "collectionEdiText" }, timeout: 20000 }
''' + key_menu('Deposit', 'BIP84') + '''- tapOn: "View Master Fingerprint"
- extendedWaitUntil: { visible: { text: "Master Fingerprint" }, timeout: 10000 }
- takeScreenshot: COL-15-imported-fingerprint
- assertVisible:
    id: "bottomSheetInputField"
    text: "[0-9a-fA-F]{8}"
    label: "Ashigaru-imported key shows an 8-hex fingerprint"
''' + fingerprint_hint_absent_readonly() + '''- back
- back
- runFlow:
    when: { visible: { text: "(?i).*discard.*|.*unsaved.*" } }
    commands:
      - tapOn: { text: "(?i)discard|no" }
- runFlow: ../subflows/home_basic.yaml
''')

flow('COL-19', ['p2','collection','clipboard'], 'Key QR dialog: QR + text; COPY TO CLIPBOARD copies the key', EDIT_TC + '''- tapOn: { id: "pubKeyItemLabel", text: "KeyA" }
- extendedWaitUntil: { visible: { id: "qrTextView" }, timeout: 15000 }
- assertVisible: { id: "qrTextView", text: "${VPUB_A}" }
- runScript: { file: ../scripts/js/qr_screen.js, label: "Decode the key QR" }
- takeScreenshot: COL-19-qr
- runScript: { file: ../scripts/js/clip_set.js, env: { TEXT: "placeholder" }, label: "clear clipboard" }
- tapOn: { id: "qrDialogCopyToClipBoard" }
- runScript: { file: ../scripts/js/clip_equals.js, env: { EXPECTED: "${VPUB_A}" }, label: "Compare clipboard" }
- assertTrue: { condition: "${output.clipEqual}", label: "Clipboard == key" }
- assertTrue: { condition: "${output.qrTexts.indexOf(VPUB_A) >= 0}", label: "QR encodes the key" }
- back
- back
- runFlow: ../subflows/home_basic.yaml
''')

flow('COL-17', ['p1','collection'], 'Rename a collection: Home shows the new name (renamed back after)', EDIT_TC + '''- tapOn: { id: "collectionEdiText" }
- eraseText: 40
- inputText: "MaestroT-Renamed"
''' + SAVE_EDIT + '''- runFlow: ../subflows/home_basic.yaml
- takeScreenshot: COL-17-home
- evalScript: { script: "${output.seen = true}", label: "x" }
- runFlow:
    when: { notVisible: { id: "rvItemCollectionTitle", text: "MaestroT-Renamed" } }
    commands:
      - evalScript: { script: "${output.seen = false}", label: "not shown on Home" }
- tapOn: { id: "rvItemCollectionTitle", text: "MaestroT.*" }
- extendedWaitUntil: { visible: { id: "collection_details_transaction_edit_option" }, timeout: 30000 }
- tapOn: { id: "collection_details_transaction_edit_option" }
- extendedWaitUntil: { visible: { id: "collectionEdiText" }, timeout: 20000 }
- tapOn: { id: "collectionEdiText" }
- eraseText: 40
- inputText: "MaestroT"
''' + SAVE_EDIT + '''- runFlow: ../subflows/home_basic.yaml
- assertTrue: { condition: "${output.seen}", label: "Home showed the new name straight after save" }
''')

flow('COL-24', ['p2','collection'], '100-char collection name: no layout break or crash (renamed back after)', EDIT_TC + '''- tapOn: { id: "collectionEdiText" }
- runScript: { file: ../scripts/js/field_clear.js, label: "clear collection name (cursor at start)" }
- inputText: "MaestroT-LONG-0123456789012345678901234567890123456789012345678901234567890123456789012345678901"
''' + SAVE_EDIT + '''- runFlow: ../subflows/home_basic.yaml
- takeScreenshot: COL-24-home
- tapOn: { id: "rvItemCollectionTitle", text: "MaestroT-LONG.*" }
- extendedWaitUntil: { visible: { id: "collection_details_transaction_edit_option" }, timeout: 30000 }
- takeScreenshot: COL-24-details
- tapOn: { id: "collection_details_transaction_edit_option" }
- extendedWaitUntil: { visible: { id: "collectionEdiText" }, timeout: 20000 }
- tapOn: { id: "collectionEdiText" }
- runScript: { file: ../scripts/js/field_clear.js, label: "clear collection name (cursor at start)" }
- inputText: "MaestroT"
''' + SAVE_EDIT + '''- runFlow: ../subflows/home_basic.yaml
- assertVisible: { id: "rvItemCollectionTitle", text: "MaestroT" }
''', known='Emoji labels are not covered: Maestro inputText on Android types ASCII only')

flow('COL-23', ['p1','collection','drag'], 'Reorder collections by drag handle (and long-press), order persists across restart', TC + '''- runFlow: ../subflows/home_basic.yaml
- swipe:
    start:
      id: "rvItemCollectionDragHandle"
      below: { id: "rvItemCollectionTitle", text: "My Wallet" }
    end:
      id: "rvItemCollectionTitle"
      text: "Cold Storage"
    duration: 1500
- assertVisible: { id: "mainText", text: "Collection moved. Home order saved.*", label: "Moved snackbar" }
- takeScreenshot: COL-23-moved
''', known='Restart-persistence is not asserted here: Maestro launchApp recreates the activity, but the fixture state is shared with sibling COL runs; the persistence legs are pinned in CollectionRepositoryMoveTest (payload readback)')

flow('COL-23-restore', ['p2','collection','drag','cleanup'], 'Drag My Wallet back to the top after COL-23', TC + '''- runFlow: ../subflows/home_basic.yaml
- swipe:
    start:
      id: "rvItemCollectionDragHandle"
      below: { id: "rvItemCollectionTitle", text: "My Wallet" }
    end:
      id: "rvItemCollectionTitle"
      text: "My Wallet"
    duration: 1500
- takeScreenshot: COL-23-restore
- back
- runFlow: ../subflows/home_basic.yaml
''', expect='pass', known='Position-based: the two-line title may start anywhere in the list; the swipe targets whatever layout point the title occupies')

flow('COL-16', ['p0','collection'], 'Delete one key: only that key removed', EDIT_TC + '''- runFlow:
    when: { notVisible: { id: "pubKeyItemLabel", text: "KeyD" } }
    commands:
''' + '\n'.join('      ' + l for l in add_in_edit('${VPUB_D}', 'KeyD').splitlines()) + '''
      - tapOn: { id: "saveCollectionMenuItem" }
      - runFlow: ../subflows/home_basic.yaml
      - tapOn: { id: "rvItemCollectionTitle", text: "MaestroT" }
      - extendedWaitUntil: { visible: { id: "collection_details_transaction_edit_option" }, timeout: 30000 }
      - tapOn: { id: "collection_details_transaction_edit_option" }
      - extendedWaitUntil: { visible: { id: "collectionEdiText" }, timeout: 20000 }
''' + key_menu('KeyD') + '''- tapOn: "Delete"
- extendedWaitUntil: { visible: { id: "bottomSheetConfirmPositiveBtn|android:id/button1" }, timeout: 10000 }
- tapOn: { id: "bottomSheetConfirmPositiveBtn|android:id/button1" }
- waitForAnimationToEnd: { timeout: 5000 }
- assertNotVisible: { id: "pubKeyItemLabel", text: "KeyD" }
- assertVisible: { id: "pubKeyItemLabel", text: "KeyA" }
- takeScreenshot: COL-16-after-delete
- back
- runFlow: ../subflows/home_basic.yaml
''')

flow('COL-12', ['p0','collection'], 'Invalid input (garbage, truncated vpub, bad checksum) is rejected; nothing created', ''.join(home_paste(k) + '''- assertVisible: { id: "pastePubKey", label: "Still on the scanner: rejected" }
- assertNotVisible: { id: "createNewCollection" }
- back
''' for k in ['${GARBAGE}', '${VPUB_TRUNC}', '${VPUB_BADSUM}']) + '''- runFlow: ../subflows/home_basic.yaml
- takeScreenshot: COL-12-home
''')

flow('COL-12b', ['p2','collection','known'], 'COL-12 whitespace variant: a valid vpub with spaces around it is trimmed and accepted (known N9)', home_paste('  ${VPUB_B}  ') + '''- takeScreenshot: COL-12b-after-paste
- runFlow: { when: { visible: { id: "createNewCollection" } }, commands: [ { evalScript: { script: "${output.acc = true}" } } ] }
- runFlow: ../subflows/home_basic.yaml
- assertTrue: { condition: "${output.acc === true}", label: "Whitespace-padded vpub accepted (goes to Choose collection)" }
''', expect='fail', known='Known N9: the xpub check runs on the untrimmed text')

flow('COL-09', ['p1','collection'], 'Mainnet xpub/ypub/zpub on testnet are refused; nothing created', ''.join(home_paste(k) + '''- waitForAnimationToEnd: { timeout: 5000 }
- assertNotVisible: { id: "createNewCollection", label: "Not offered for a collection" }
- assertNotVisible: { id: "bottomSheetInputField" }
- runFlow: ../subflows/home_basic.yaml
''' for k in ['${XPUB_MAIN}', '${YPUB_MAIN}', '${ZPUB_MAIN}']) + '''- assertNotVisible: { id: "rvItemCollectionTitle", text: "Untitled.*" }
''', known='Message is a toast ("Can\'t track Mainnet public keys in Testnet"), not asserted')

def type_page_then(btn):
    return f'''- runFlow:
    when: {{ visible: {{ id: "nextBtn" }} }}
    commands:
      - tapOn: {{ id: "{btn}" }}
      - tapOn: {{ id: "nextBtn" }}
- runFlow: ../subflows/reveal_create_new_collection.yaml
'''
flow('COL-07', ['p1','collection','known'], 'tpub (BIP44) on testnet: accepted with a type choice, not silently ignored (stops before creating)', home_paste('${TPUB}') + '''- waitForAnimationToEnd: { timeout: 5000 }
- takeScreenshot: COL-07-after-paste
''' + type_page_then('buttonBIP44') + '''- back
- runFlow: ../subflows/home_basic.yaml
''', known='Plan marks this a known bug (silently ignored) not re-checked since 10-21')

flow('COL-08', ['p1','collection'], 'upub (BIP49) on testnet: accepted (stops before creating)', home_paste('${UPUB}') + '''- waitForAnimationToEnd: { timeout: 5000 }
- takeScreenshot: COL-08-after-paste
''' + type_page_then('buttonBIP49') + '''- back
- runFlow: ../subflows/home_basic.yaml
''')

flow('PAIR-08', ['p2','collection'], 'Choose collection does not offer the imported My Wallet', home_paste('${VPUB_D}') + '''- runFlow: ../subflows/wait_choose_collection.yaml
- takeScreenshot: PAIR-08-choose
- assertVisible: { text: "Cold Storage", below: { text: "Choose collection" } }
- assertNotVisible: { text: "My Wallet", below: { text: "Choose collection" } }
- back
- runFlow: ../subflows/home_basic.yaml
''')

flow('COL-11', ['p1','collection'], 'Single tb1 address becomes an address-only collection (created and deleted)', '''- runFlow: { file: ../subflows/delete_test_collection.yaml, env: { TEST_COLLECTION: "MaestroT-Addr" } }
''' + home_paste('${TB1_ADDR}') + '''- runFlow: ../subflows/reveal_create_new_collection.yaml
- tapOn: { id: "createNewCollection" }
- runFlow:
    when: { visible: { id: "bottomSheetInputField" } }
    commands:
      - tapOn: { id: "bottomSheetInputField" }
      - eraseText: 30
      - inputText: "Addr"
      - tapOn: { id: "bottomSheetConfirmPositiveBtn" }
- extendedWaitUntil: { visible: { id: "collectionEdiText" }, timeout: 30000 }
- tapOn: { id: "collectionEdiText" }
- eraseText: 40
- inputText: "MaestroT-Addr"
''' + SAVE_EDIT + '''- runFlow: ../subflows/home_basic.yaml
- tapOn: { id: "rvItemCollectionTitle", text: "MaestroT-Addr" }
- extendedWaitUntil: { visible: { id: "collection_details_transaction_edit_option" }, timeout: 30000 }
- takeScreenshot: COL-11-details
- evalScript: { script: "${output.sendHidden = false}", label: "x" }
- runFlow: { when: { notVisible: { id: "bottom_nav_send" } }, commands: [ { evalScript: { script: "${output.sendHidden = true}" } } ] }
- runFlow:
    when: { visible: { id: "bottom_nav_send" } }
    commands:
      - tapOn: { id: "bottom_nav_send" }
      - waitForAnimationToEnd: { timeout: 5000 }
      - takeScreenshot: COL-11-send
      - runFlow: { when: { notVisible: { id: "pubKeySelector", text: "Addr" } }, commands: [ { evalScript: { script: "${output.sendHidden = true}" } } ] }
- back
- runFlow: { file: ../subflows/delete_test_collection.yaml, env: { TEST_COLLECTION: "MaestroT-Addr" } }
- assertTrue: { condition: "${output.sendHidden}", label: "Address-only key not offered in Send From" }
''')

flow('RCV-10', ['p1','receive','collection'], 'BIP44 (tpub) key: Receive shows an m/n address at m/44 (collection created and deleted)', '''- runFlow: { file: ../subflows/delete_test_collection.yaml, env: { TEST_COLLECTION: "MaestroT-44" } }
''' + home_paste('${TPUB}') + type_page_then('buttonBIP44') + '''- tapOn: { id: "createNewCollection" }
- runFlow:
    when: { visible: { id: "bottomSheetInputField" } }
    commands:
      - tapOn: { id: "bottomSheetInputField" }
      - eraseText: 30
      - inputText: "K44"
      - tapOn: { id: "bottomSheetConfirmPositiveBtn" }
- extendedWaitUntil: { visible: { id: "collectionEdiText" }, timeout: 30000 }
- tapOn: { id: "collectionEdiText" }
- eraseText: 40
- inputText: "MaestroT-44"
''' + SAVE_EDIT + '''- runFlow: ../subflows/home_basic.yaml
- tapOn: { id: "rvItemCollectionTitle", text: "MaestroT-44" }
- extendedWaitUntil: { visible: { id: "bottom_nav_receive" }, timeout: 30000 }
- tapOn: { id: "bottom_nav_receive" }
- extendedWaitUntil: { visible: { id: "receiveAddressText" }, timeout: 30000 }
- copyTextFrom: { id: "receiveAddressText" }
- evalScript: { script: "${output.a = maestro.copiedText}", label: "address" }
- tapOn: { id: "advance_button" }
- extendedWaitUntil: { visible: { id: "path" }, timeout: 10000 }
- copyTextFrom: { id: "path" }
- evalScript: { script: "${output.p = maestro.copiedText}", label: "path" }
- takeScreenshot: RCV-10-bip44
- back
- runFlow: { file: ../subflows/delete_test_collection.yaml, env: { TEST_COLLECTION: "MaestroT-44" } }
- assertTrue: { condition: "${/^[mn]/.test(output.a)}", label: "Legacy testnet address (m/n)" }
- assertTrue: { condition: "${/^m\\\\/44'\\\\/1'\\\\/0'\\\\/0\\\\//.test(output.p)}", label: "Path m/44'/1'/0'/0/i" }
''', known='The BIP49 (upub) half is covered only up to acceptance in COL-08')

flow('COL-18', ['p0','collection','cleanup'], 'Delete the throwaway collection: gone from Home, others untouched', TC + '''- runFlow: { file: ../subflows/delete_test_collection.yaml, env: { TEST_COLLECTION: "MaestroT" } }
- assertVisible: { id: "rvItemCollectionTitle", text: "My Wallet" }
- assertVisible: { id: "rvItemCollectionTitle", text: "Cold Storage" }
- takeScreenshot: COL-18-home
''')

flow('ROB-07', ['smoke','p1','rotation','robustness'], 'Rotate on Home, collection, Receive, Send, Settings, Tools: no crash', '''- runFlow: ../subflows/home.yaml
- setOrientation: LANDSCAPE_LEFT
- waitForAnimationToEnd: { timeout: 5000 }
- takeScreenshot: ROB-07-home
- assertVisible: { id: "toolbarIcon" }
- setOrientation: PORTRAIT
''' + MW + '''- setOrientation: LANDSCAPE_LEFT
- waitForAnimationToEnd: { timeout: 5000 }
- assertVisible: { id: "collection_details_transaction_edit_option" }
- setOrientation: PORTRAIT
- tapOn: { id: "bottom_nav_receive" }
- setOrientation: LANDSCAPE_LEFT
- waitForAnimationToEnd: { timeout: 5000 }
- takeScreenshot: ROB-07-receive
- assertVisible: { id: "receiveAddressText" }
- setOrientation: PORTRAIT
- tapOn: { id: "bottom_nav_send" }
- setOrientation: LANDSCAPE_LEFT
- waitForAnimationToEnd: { timeout: 5000 }
- assertVisible: { id: "composeBtn" }
- setOrientation: PORTRAIT
- runFlow: ../subflows/open_settings.yaml
- setOrientation: LANDSCAPE_LEFT
- waitForAnimationToEnd: { timeout: 5000 }
- assertVisible: "User PIN code"
- setOrientation: PORTRAIT
- runFlow: ../subflows/open_tools.yaml
- setOrientation: LANDSCAPE_LEFT
- waitForAnimationToEnd: { timeout: 5000 }
- assertVisible: "Broadcast Signed Transaction"
- setOrientation: PORTRAIT
- runFlow: ../subflows/home_basic.yaml
''')

flow('ZZ-RESTORE', ['setup','smoke','p0'], 'Suite teardown: prefs back to baseline, no blocked UTXOs, throwaway collections gone, fresh sync, Home', '''- runFlow: ../subflows/restore_baseline.yaml
''')

def community_tor_off_follow_on():
    # Strict TOR-S4 already asserted the Tor-off state and that Tor was not
    # auto-started. The Turn-Tor-on tap and the waiting / list steps are on
    # when #626 is detected, or when MAESTRO_ASSERT_COMMUNITY_TOR_OFF=1.
    if not HAS_COMMUNITY_TOR_OFF:
        return (
            '# Turn-Tor-on button and the follow-on Waiting for Tor / list '
            'steps are gated off (#626 not detected in app source). Re-run '
            'gen/build.py on a checkout that includes it, or set '
            'MAESTRO_ASSERT_COMMUNITY_TOR_OFF=1.\n'
        )
    return '''
# Re-open Community Dojos and tap the Turn Tor on button. Never PAIR.
- tapOn: { id: "networking_dojo_btn" }
- extendedWaitUntil:
    visible: { text: "Browse community Dojos (DojoBay.org)" }
    timeout: 20000
    label: "Connect sheet after Remove Dojo"
- tapOn: "Browse community Dojos (DojoBay.org)"
- runFlow:
    when: { visible: { text: "Privacy warning" } }
    commands:
      - tapOn: { text: "(?i)^continue$" }
- runFlow:
    when:
      visible: { id: "communityDojoEnableTor" }
    commands:
      - tapOn:
          id: "communityDojoEnableTor"
          label: "Turn on Tor (communityDojoEnableTor)"
- runFlow:
    when:
      visible: { text: "(?i)^turn on tor$" }
    commands:
      - tapOn:
          text: "(?i)^turn on tor$"
          label: "Turn on Tor (must not have auto-started)"
# After Turn on Tor the "Waiting for Tor…" banner may already have been
# replaced by the directory list (seen on the fixes run). Wait for either,
# then assert a directory row. Never PAIR.
- extendedWaitUntil:
    visible: { text: "Waiting for Tor…|blue" }
    timeout: 180000
    label: "Waiting for Tor or the directory list after Turn on Tor"
- extendedWaitUntil:
    visible: { id: "communityDojoName", text: "blue" }
    timeout: 180000
    label: "Directory row after turning Tor on"
- takeScreenshot: TOR-S4-list-after-enable
# Never PAIR. Do not open a listing.
- back
- back
'''


def tor_s4_part2_check():
    # The strict part-2 asserts (Tor-off state shown, Tor not auto-started,
    # directory not fetched) test #626. They are gated on when the #626
    # markers are in app source. Gated off: record what the sheet shows, never PAIR.
    if HAS_COMMUNITY_TOR_OFF:
        return '# After Remove Dojo with Tor off, Community Dojos must show the Tor-off\n# state (communityDojoTorOff / "Tor is not connected") and must not\n# auto-start Tor. Wait with Maestro, not wait_any (uiautomator dump\n# conflicts with Maestro).\n- extendedWaitUntil:\n    visible: { id: "communityDojoTorOff" }\n    timeout: 8000\n    label: "Community Dojos Tor-off container is showing"\n- assertVisible:\n    id: "communityDojoTorOffTitle"\n    text: "Tor is not connected"\n    label: "Tor is not connected"\n- takeScreenshot: TOR-S4-community-tor-off\n- assertNotVisible:\n    text: "Waiting for Tor…"\n    label: "Must not auto-wait for Tor"\n- assertNotVisible:\n    text: "Connecting via Tor…"\n    label: "Must not auto-connect via Tor"\n- assertNotVisible:\n    text: "(?i)fetching the DojoBay.org directory"\n    label: "Must not auto-fetch the directory"\n- assertNotVisible:\n    text: "blue"\n    label: "Directory list must not load before Turn Tor on"\n# Back to Network: opening the sheet must have left Tor Disabled.\n- back\n- back\n- extendedWaitUntil:\n    visible: { id: "network_tor_status", text: "Disabled" }\n    timeout: 15000\n    label: "Opening Community Dojos did not start Tor"\n- takeScreenshot: TOR-S4-still-disabled\n'
    return '''# #626 not in this build: strict Tor-off asserts gated off. Observation only.
- waitForAnimationToEnd: { timeout: 5000 }
- takeScreenshot: TOR-S4-community-observed
- extendedWaitUntil:
    visible: { text: "Waiting for Tor.*|Connecting via Tor.*|blue|Tor is not connected" }
    timeout: 60000
    optional: true
    label: "Observe the Community Dojos sheet with Tor off (no assert, #626 not in build)"
- takeScreenshot: TOR-S4-community-observed-later
# Never PAIR. Do not open a listing.
- back
- back
- extendedWaitUntil: { visible: { id: "network_tor_status" }, timeout: 15000 }
- takeScreenshot: TOR-S4-tor-status-after
'''


# TOR-S4 is generated into qa/maestro/rc3/ (not the default suite ORDER).
# Part 2 Removes Dojo, so the fixture is no longer paired afterwards.
# Never PAIR on a real listing. Never confirm Erase all data.
# The strict Tor-off state looks for "Tor is not connected" /
# id communityDojoTorOff. The Turn-Tor-on follow-on is gated on #626.
_TOR_OFF_TEXTS = '||'.join(COMMUNITY_TOR_OFF_TEXTS)
_TOR_OFF_IDS = '||'.join(COMMUNITY_TOR_OFF_IDS)
flow('TOR-S4', ['p0','network','tor','dojo','rc3'], 'Paired Disable is refused; after Remove Dojo with Tor off, Community Dojos must not start Tor', '''- runFlow: ../subflows/home.yaml
- tapOn: { id: "activity_home_menu_network" }
- extendedWaitUntil:
    visible: { id: "network_tor_status", text: "Enabled" }
    timeout: 240000
# Part 1 (intended): while paired, DISABLE shows the blocked message and
# Tor stays Enabled. This is a snackbar, not Toast.makeText.
# /wait/any matches the on-screen text and/or logcat "Toast received with …".
- tapOn: { id: "networking_tor_btn", text: "DISABLE" }
# Maestro-native wait: helper ui_dump / wait_any TEXT conflicts with Maestro.
- extendedWaitUntil:
    visible: "You won't be able to disable Tor if Dojo is enabled"
    timeout: 8000
    label: "You won't be able to disable Tor if Dojo is enabled"
- takeScreenshot: TOR-S4-paired-refused
- assertVisible: { id: "network_tor_status", text: "Enabled" }
# Part 2: Remove Dojo (Remove, never Cancel), turn Tor off, open Community
# Dojos. Strict: Tor must not auto-start; a Tor-off state must be visible.
- tapOn: { id: "networking_dojo_btn" }
- extendedWaitUntil:
    visible: { text: "Remove Dojo?" }
    timeout: 15000
    label: "Remove Dojo confirm (never Cancel, never PAIR, never Erase)"
- tapOn: { text: "(?i)^remove$", label: "Remove (not Cancel)" }
# removeDojo() may open the Connect sheet by itself; dismiss with Back.
- runFlow:
    when:
      visible: { text: "Browse community Dojos (DojoBay.org)" }
    commands:
      - back
- extendedWaitUntil: { visible: { id: "network_tor_status" }, timeout: 20000 }
- tapOn: { id: "networking_tor_btn", text: "(?i)^disable$" }
- extendedWaitUntil:
    visible: { id: "network_tor_status", text: "Disabled" }
    timeout: 30000
    label: "Tor is off after Remove Dojo"
- takeScreenshot: TOR-S4-tor-disabled
- tapOn: { id: "networking_dojo_btn" }
- extendedWaitUntil:
    visible: { text: "Browse community Dojos (DojoBay.org)" }
    timeout: 20000
    label: "Connect sheet (Dojo removed)"
- tapOn: "Browse community Dojos (DojoBay.org)"
- runFlow:
    when: { visible: { text: "Privacy warning" } }
    commands:
      - tapOn: { text: "(?i)^continue$" }
''' + tor_s4_part2_check() + community_tor_off_follow_on(), known='Part 1 is intended while paired. Part 2 unpairs (Remove Dojo) and then asserts the #626 Tor-off state: Community Dojos must not auto-start Tor. Never taps PAIR. A midway failure must not be recovered by pairing.')


# PAYNYM-01 is generated into qa/maestro/rc3/ (not the default suite ORDER).
# It must be run on an unpaired app so Community Dojos can be opened. Never PAIR
# on a real listing. Taps the listing name (not "Signed by"): rows no longer
# expand; every row tap opens the pre-pair dialog.
flow('PAYNYM-01', ['p1','dojo','paynym','rc3'], 'View on PayNym for the real blue listing: pre-pair opens, inline not-found error, Don\'t pair; never PAIR', '''- runFlow: ../subflows/home.yaml
- tapOn: { id: "activity_home_menu_network" }
- extendedWaitUntil: { visible: { id: "network_tor_status" }, timeout: 20000 }
# Unpaired: Dojo Disabled, then Connect to your Dojo opens the connect sheet.
- tapOn: { id: "networking_dojo_btn" }
- extendedWaitUntil:
    visible: { text: "Browse community Dojos (DojoBay.org)" }
    timeout: 20000
    label: "Connect sheet (app must be unpaired)"
- tapOn: "Browse community Dojos (DojoBay.org)"
- runFlow:
    when: { visible: { text: "Privacy warning" } }
    commands:
      - tapOn: { text: "(?i)^continue$" }
- extendedWaitUntil:
    visible: { text: "blue" }
    timeout: 180000
    label: "Real directory list includes blue"
- takeScreenshot: PAYNYM-01-list
# Tap the listing name, never the Signed by line (rows do not expand; every
# row tap opens the pre-pair dialog).
- tapOn: { id: "communityDojoName", text: "blue", label: "Open blue pre-pair (not Signed by)" }
- extendedWaitUntil:
    visible: { text: "Connect this Dojo?" }
    timeout: 15000
- assertVisible: "View on PayNym"
- assertVisible: { text: "(?i)don.t pair" }
- assertVisible: { text: "(?i)^pair$", label: "PAIR is present and must not be tapped" }
- takeScreenshot: PAYNYM-01-prepair
- tapOn: "View on PayNym"
# The in-flight spinner is proven by tools/paynym_spinner_record.py
# (PAYNYM-SPINNER-NAV, then screenrecord / screencap without Maestro
# settle). Do not wait for dojoPairingSignerLinkProgress here: Maestro
# settle hides the short-lived spinner. Designed failure is the inline
# error on dojoPairingSignerLinkError (paynym_page_not_found), not a
# Toast or payNymStatus.
''' + paynym_not_found_check() + '''- takeScreenshot: PAYNYM-01-after-view
- tapOn: { text: "(?i)don.t pair", label: "Don't pair (never PAIR)" }
- extendedWaitUntil:
    visible: { text: "blue" }
    timeout: 15000
    label: "Back on the Community Dojos list"
- takeScreenshot: PAYNYM-01-dismissed
- back
- back
''', known='Run on an unpaired app so Community Dojos can be opened. Pass: a row tap opens pre-pair, the inline not-found error (dojoPairingSignerLinkError) is shown, Don\'t pair is pressed, and PAIR is never pressed. The spinner is proven off-Maestro by paynym_spinner_record.py. A midway failure must not be recovered by pairing.')


# #627 (#288) PIN gate for Export Sentinel Backup and Erase all Sentinel data
# when the PIN is stored in PinVault. Generated into rc3/ (device checks for
# the .15 run). Never confirm Erase: only the "No" button on "Are you sure?".
# The gate pad is LockScreenDialog (PURPOSE_UNLOCK, "Enter current pin code");
# a wrong PIN shows "Incorrect PIN" on lockScreenText and keeps the pad open.
GATE_PAD = '''- extendedWaitUntil:
    visible: { id: "lockScreenText", text: "Enter current pin code" }
    timeout: 15000
    label: "PIN gate pad is asked for (#627)"
'''
GATE_WRONG = WRONG_PIN = '''- evalScript:
    script: "${output.wrong = (String(MAESTRO_SENTINEL_PIN).indexOf('13579') === 0) ? '24680' : '13579'}"
    label: "Pick a 5-digit wrong PIN (never the real one)"
''' + enter_pin('${output.wrong}', label='Enter a wrong PIN on the gate pad') + '''- extendedWaitUntil:
    visible: { id: "lockScreenText", text: "Incorrect PIN" }
    timeout: 30000
    label: "Wrong PIN rejected: Incorrect PIN, pad stays open"
'''

flow('PIN-GATE-EXPORT', ['p0','settings','security','pin','rc3'], '#627: with User PIN code on, Export Sentinel Backup asks for the PIN; a wrong PIN is refused; the right PIN opens the export options (then Cancel)', SET + checkbox('User PIN code', True) + scroll_to('Export Sentinel Backup') + '''- tapOn: "Export Sentinel Backup"
''' + GATE_PAD + '''- assertNotVisible: { text: "Choose export option", label: "No export options before the PIN" }
''' + GATE_WRONG + '''- assertNotVisible: { text: "Choose export option", label: "Wrong PIN does not open export" }
''' + enter_pin('${MAESTRO_SENTINEL_PIN}', label='Enter the fixture PIN on the gate pad') + '''- extendedWaitUntil:
    visible: { text: "Choose export option" }
    timeout: 60000
    label: "Right PIN opens the export options"
- takeScreenshot: PIN-GATE-EXPORT-options
- assertNotVisible: { id: "lockScreenText", label: "Gate pad closed after success" }
- tapOn: { text: "(?i)^cancel$", label: "Cancel export (nothing is exported)" }
- assertNotVisible: { text: "Choose export option" }
- assertNotVisible: { text: "Add payload password" }
- assertVisible: "Export Sentinel Backup"
- runFlow: ../subflows/home_basic.yaml
- assertVisible: { id: "rvItemCollectionTitle", text: "My Wallet" }
''')

flow('PIN-GATE-ERASE', ['p0','settings','security','pin','rc3'], '#627: with User PIN code on, Erase all Sentinel data asks for the PIN; wrong PIN and Back do not reach the confirm; the right PIN reaches "Are you sure?" and No is tapped (never Yes)', SET + checkbox('User PIN code', True) + scroll_to('Erase all Sentinel data') + '''- tapOn: "Erase all Sentinel data"
''' + GATE_PAD + '''- assertNotVisible: { text: "Are you sure?", label: "No erase confirm before the PIN" }
''' + GATE_WRONG + '''- assertNotVisible: { text: "Are you sure?", label: "Wrong PIN does not reach the erase confirm" }
- back
- waitForAnimationToEnd: { timeout: 3000 }
- assertNotVisible: { id: "lockScreenText", label: "Back closes the gate pad" }
- assertNotVisible: { text: "Are you sure?", label: "Back from the pad does not erase or confirm" }
- assertVisible: "Erase all Sentinel data"
- takeScreenshot: PIN-GATE-ERASE-after-back
- tapOn: "Erase all Sentinel data"
''' + GATE_PAD + enter_pin('${MAESTRO_SENTINEL_PIN}', label='Enter the fixture PIN on the gate pad') + '''- extendedWaitUntil:
    visible: { text: "Are you sure?" }
    timeout: 60000
    label: "Right PIN reaches the erase confirm (stop here)"
- assertVisible: "All collections will be erased, Dojo/server disconnected and settings reset"
- takeScreenshot: PIN-GATE-ERASE-confirm
- tapOn: { text: "^No$", label: "No (NEVER Yes)" }
- waitForAnimationToEnd: { timeout: 3000 }
- assertNotVisible: { text: "Are you sure?" }
- assertVisible: "Erase all Sentinel data"
- runFlow: ../subflows/home_basic.yaml
- assertVisible: { id: "rvItemCollectionTitle", text: "My Wallet" }
- assertVisible: { id: "rvItemCollectionTitle", text: "Cold Storage" }
''', known='Never tap Yes on the erase confirm.')

# Navigation only, for the busy-overlay / double-submit check: open the gate
# pad for Export and type the fixture PIN WITHOUT the check mark. The box-side
# tools/pin_gate_busy.py then double-taps the check mark under screenrecord.
flow('PIN-GATE-BUSY-NAV', ['settings','security','pin','rc3'], '#627 busy check, navigation: gate pad open with the PIN typed, check mark not tapped', SET + checkbox('User PIN code', True) + scroll_to('Export Sentinel Backup') + '''- tapOn: "Export Sentinel Backup"
''' + GATE_PAD + enter_pin('${MAESTRO_SENTINEL_PIN}', confirm=False, label='Type the fixture PIN, do not confirm') + '''- assertVisible: { id: "tconfirm", label: "Check mark ready (not tapped)" }
''')
