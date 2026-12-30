"""SENDMAX device checks and ROB-11-REPEAT (generated into qa/maestro/rc3/)."""
from flows_a import flow
from flows_b import SEND, ADDR, amount


def SEND_FROM(collection):
    return f'''- runFlow:
    file: ../subflows/open_collection.yaml
    env: {{ COLLECTION: "{collection}" }}
- tapOn: {{ id: "bottom_nav_send" }}
- scrollUntilVisible:
    element: {{ id: "composeBtn" }}
    direction: DOWN
    timeout: 30000
- extendedWaitUntil: {{ visible: {{ id: "composeBtn" }}, timeout: 30000 }}
- extendedWaitUntil:
    visible: {{ id: "totalBTC", text: "[0-9.]+ BTC" }}
    timeout: 60000
'''



# Never sign, send, or broadcast. Compose, check amount and fee, then Back.
def back_unsigned(shot):
    return f'''- assertVisible: {{ id: "broadCastTransactionBtn", label: "Unsigned Transaction screen (BROADCAST is never tapped)" }}
- takeScreenshot: {shot}-unsigned
- scrollUntilVisible:
    element: {{ id: "totalMinerFee" }}
    direction: DOWN
    timeout: 20000
    optional: true
- runFlow:
    when:
      visible: {{ id: "totalMinerFee" }}
    commands:
      - assertVisible: {{ id: "totalMinerFee", text: "[0-9.]+ BTC", label: "Total miner fee shown" }}
      - takeScreenshot: {shot}-fee
- back
- assertVisible: {{ id: "composeBtn", label: "Back on the Send form (never Broadcast)" }}
- assertNotVisible: {{ id: "broadCastTransactionBtn" }}
'''


WAIT_UNSPENTS_THEN_COMPOSE = '''# Tapping the total marks spend-all and starts compose. Current master
# shows "Verifying unspents with Dojo…" while prev-txs are fetched (after a
# 300ms delay; a cache hit may not show it). Wait with Maestro, not the
# helper: wait_any uses uiautomator dump, which conflicts with Maestro.
- extendedWaitUntil:
    visible: { text: "Verifying unspents with Dojo…" }
    timeout: 8000
    optional: true
    label: "Watch for Verifying unspents with Dojo… (may be brief)"
- scrollUntilVisible:
    element: { id: "composeBtn" }
    direction: DOWN
    timeout: 30000
- runFlow:
    when:
      visible: { id: "composeBtn", enabled: true }
    commands:
      - tapOn: { id: "composeBtn", label: "COMPOSE (only if still on the form)" }
- extendedWaitUntil:
    visible: { id: "psbtQRCode|psbtCopyBtn|unsignedTxView|broadCastTransactionBtn" }
    timeout: 180000
    label: "Unsigned Transaction screen after spend-all (never tap Broadcast)"
'''


def sendmax_total(fid, btc, sats, shot, collection):
    flow(
        fid,
        ['p0', 'send', 'sendmax', 'rc3'],
        f'Tap Total available amount at {btc} tBTC ({sats} sats) composes a max send; never broadcast',
        SEND_FROM(collection) + f'''- copyTextFrom: {{ id: "totalBTC" }}
- evalScript:
    script: "${{output.totalSats = Math.round(parseFloat(String(maestro.copiedText).replace(/[^0-9.]/g,''))*1e8)}}"
    label: "Available total in sats"
- takeScreenshot: {shot}-total
- assertTrue:
    condition: ${{output.totalSats === {sats}}}
    label: "Deposit total is exactly {sats} sats ({btc} tBTC)"
''' + ADDR + f'''- tapOn: {{ id: "totalBTC", label: "Tap Total available amount (spend-all / max)" }}
- takeScreenshot: {shot}-after-tap
''' + WAIT_UNSPENTS_THEN_COMPOSE + back_unsigned(shot) + '''- back
''',
        known=(
            f'Requires a watched Deposit whose spendable UTXOs sum to exactly {sats} sats. '
            'If the fixture does not have that total, use the send-max mock to inject it, '
            'or an incoming testnet4 payment to a throwaway key (we never sign). Never broadcast.'
        ),
    )


sendmax_total('SENDMAX-029', '0.29', 29000000, 'SENDMAX-029', 'A0')
sendmax_total('SENDMAX-057', '0.57', 57000000, 'SENDMAX-057', 'A1')
sendmax_total('SENDMAX-058', '0.58', 58000000, 'SENDMAX-058', 'A2')

flow(
    'SENDMAX-ARRIVING',
    ['p0', 'send', 'sendmax', 'rc3'],
    'Sit 150s on Send and record the total; Home refresh then compose is the passing path',
    SEND_FROM('A0') + '''- copyTextFrom: { id: "totalBTC" }
- evalScript:
    script: "${output.beforeSats = Math.round(parseFloat(String(maestro.copiedText).replace(/[^0-9.]/g,''))*1e8)}"
    label: "Total before the 150s sit"
- takeScreenshot: SENDMAX-ARRIVING-before
''' + ADDR + '''# Leave the Send screen open. Inject or receive one new unspent (mock
# POST /qa/add_unspent, or scripts/live_deposit.py --broadcast to A0/0/1
# when LIVE_DEPOSIT_ENABLED=1; never copy or log the WIF).
# Manual fallback if the script fails twice. This wallet never signs.
# The 150s sit is a recorded observation, not a hard fail: Send does not
# poll, and onResume does not fetch (post-6.0.0 UX issue). Do not assert
# that the total rose. The passing path is SENDMAX-ARRIVING-REFRESH then
# SENDMAX-ARRIVING-COMPOSE.
- runScript:
    file: ../scripts/js/sleep.js
    env:
      SECONDS: "150"
    label: "Wait 150s on Send and record whether the total moved"
- copyTextFrom: { id: "totalBTC" }
- evalScript:
    script: "${output.afterSats = Math.round(parseFloat(String(maestro.copiedText).replace(/[^0-9.]/g,''))*1e8)}"
    label: "Total after the 150s sit (observation only)"
- takeScreenshot: SENDMAX-ARRIVING-after
- evalScript:
    script: "${output.sitUnchanged = (output.afterSats === output.beforeSats)}"
    label: "Record whether the sit left the total unchanged"
- back
''',
    known='The 150s sit on Send is a known observation (tracked by a post-6.0.0 UX issue), not a hard fail. Send does not poll. The passing path is SENDMAX-ARRIVING-REFRESH then SENDMAX-ARRIVING-COMPOSE after a Home pull-to-refresh. Deposit via mock or scripts/live_deposit.py (LIVE_DEPOSIT_ENABLED=1, --broadcast, ledger in evidence). Never broadcast from the app.',
)

flow(
    'SENDMAX-EXPIRED',
    ['p0', 'send', 'sendmax', 'rc3'],
    'After 15+ minutes idle on Send, tapping the total still composes (expired-token retry)',
    SEND_FROM('A0') + ADDR + '''- copyTextFrom: { id: "totalBTC" }
- evalScript:
    script: "${output.totalSats = Math.round(parseFloat(String(maestro.copiedText).replace(/[^0-9.]/g,''))*1e8)}"
    label: "Total before the idle"
- takeScreenshot: SENDMAX-EXPIRED-before-idle
# Stay on Send. Dojo access tokens expired at about 15 minutes on the final run.
- runScript:
    file: ../scripts/js/sleep.js
    env:
      SECONDS: "960"
    label: "Wait 16 minutes on Send (Dojo token expiry)"
- takeScreenshot: SENDMAX-EXPIRED-after-idle
# The 15-minute PIN lock (AccessFactory.lastPin) may appear on the next
# screen change after the 16-minute idle, or already be showing. Unlock if
# needed, then tap; if the first tap only revealed the lock, unlock and retap.
- runFlow: ../subflows/unlock.yaml
- tapOn: { id: "totalBTC", label: "Tap Total available amount after the idle" }
- runFlow:
    when:
      visible: { id: "lockScreenText" }
    commands:
      - runFlow: ../subflows/unlock.yaml
      - tapOn: { id: "totalBTC", label: "Retap total after unlocking the PIN lock" }
''' + WAIT_UNSPENTS_THEN_COMPOSE + back_unsigned('SENDMAX-EXPIRED') + '''- back
''',
    known='16 minute wait on the Send screen against a real testnet4 Dojo (token expiry). Current master should refresh once on 401 and compose. Never broadcast. Never leave the app mid-wait.',
)

flow(
    'SENDMAX-UNREACHABLE',
    ['p0', 'send', 'sendmax', 'rc3'],
    'When Dojo is unreachable, compose shows Could not reach Dojo and Retry; Retry composes after it is back',
    SEND_FROM('A0') + ADDR + '''- takeScreenshot: SENDMAX-UNREACHABLE-before
- tapOn: { id: "totalBTC", label: "Tap Total available amount" }
# The run script must make the Dojo unreachable here (stop the mock, or
# the existing iptables / HS-down approach). This flow then waits for the
# wording and Retry — it does not itself change the network.
- extendedWaitUntil:
    visible: { text: "Could not reach Dojo" }
    timeout: 180000
    label: "Could not reach Dojo (send-max wording)"
- assertVisible: { id: "composeRetryBtn", label: "Retry is shown" }
- takeScreenshot: SENDMAX-UNREACHABLE-retry
# Restore Dojo (mock up, or lift the block) before tapping Retry. The run
# script does that; this flow then taps Retry only.
- tapOn: { id: "composeRetryBtn", label: "Retry compose (Dojo restored; never Broadcast)" }
''' + WAIT_UNSPENTS_THEN_COMPOSE + back_unsigned('SENDMAX-UNREACHABLE') + '''- back
''',
    known='Operator or run script must drop Dojo (mock stop or iptables/HS-down, as in the cb4017b2 / dojobay-unreachable run) after the total is tapped, then restore it before Retry. Never broadcast.',
)

flow(
    'SENDMAX-10PLUS',
    ['p0', 'send', 'sendmax', 'rc3'],
    'A Deposit with 10 or more unspents: tapping the total verifies unspents and composes a max send',
    SEND_FROM('A2') + '''- takeScreenshot: SENDMAX-10PLUS-total
''' + ADDR + '''- tapOn: { id: "totalBTC", label: "Tap Total available amount (10+ unspents)" }
- extendedWaitUntil:
    visible: { text: "Verifying unspents with Dojo…" }
    timeout: 20000
    label: "Verifying unspents with Dojo… was shown on a 10+ coin max send"
- takeScreenshot: SENDMAX-10PLUS-unspents
- scrollUntilVisible:
    element: { id: "composeBtn" }
    direction: DOWN
    timeout: 30000
- runFlow:
    when:
      visible: { id: "composeBtn", enabled: true }
    commands:
      - tapOn: { id: "composeBtn", label: "COMPOSE if still on the form" }
- extendedWaitUntil:
    visible: { id: "psbtQRCode|psbtCopyBtn|unsignedTxView|broadCastTransactionBtn" }
    timeout: 300000
    label: "Unsigned Transaction after a 10+ unspent max send (never Broadcast)"
''' + back_unsigned('SENDMAX-10PLUS') + '''- back
''',
    known='Needs 10 or more spendable unspents on the selected From account. Confirm the count on the UTXO list at run start (do not print addresses). If fewer than 10, inject with the mock or receive incoming throwaway outputs — we never sign. Never broadcast.',
)


def _rob11_tries(variant, delay, n=10):
    bits = []
    # delay is seconds; Maestro wait ms
    wait_ms = int(float(delay) * 1000)
    for i in range(1, n + 1):
        bits.append(f'''- assertNotVisible:
    id: "broadCastTransactionBtn"
    label: "Broadcast is not on screen before COMPOSE ({variant} {i}/{n})"
- tapOn:
    id: "composeBtn"
    label: "First COMPOSE tap {variant} {i}/{n} (id-resolved, never Broadcast)"
- waitForAnimationToEnd: {{ timeout: 500 }}
- runFlow:
    when:
      notVisible: {{ id: "broadCastTransactionBtn" }}
    commands:
      - runFlow:
          when:
            visible: {{ id: "composeBtn" }}
          commands:
            - tapOn:
                id: "composeBtn"
                label: "Second COMPOSE tap {variant} {i}/{n}; skipped if Broadcast already visible"
- extendedWaitUntil: {{ visible: {{ id: "broadCastTransactionBtn" }}, timeout: 60000 }}
- takeScreenshot: ROB-11-REPEAT-{variant}-{i:02d}-after-double
- waitForAnimationToEnd: {{ timeout: {wait_ms} }}
- back
- waitForAnimationToEnd: {{ timeout: 3000 }}
- takeScreenshot: ROB-11-REPEAT-{variant}-{i:02d}-after-back
- runFlow:
    when:
      visible: {{ id: "broadCastTransactionBtn" }}
    commands:
      - back
      - waitForAnimationToEnd: {{ timeout: 3000 }}
- extendedWaitUntil:
    visible: {{ id: "composeBtn" }}
    timeout: 30000
    label: "Back on the Send form before the next try (never Broadcast)"
- assertNotVisible:
    id: "broadCastTransactionBtn"
    label: "Left the PSBT screen with Back only ({variant} {i}/{n})"
''')
    return ''.join(bits)


flow(
    'ROB-11-REPEAT',
    ['p1', 'send', 'robustness', 'rc3'],
    'Double-tap COMPOSE then one Back, 10 times immediately and 10 times after a 1s pause; report which tries fail',
    SEND + ADDR + amount('0.001') + '''- hideKeyboard
- waitForAnimationToEnd: { timeout: 2000 }
- scrollUntilVisible:
    element: { id: "composeBtn" }
    direction: DOWN
    timeout: 30000
- takeScreenshot: ROB-11-REPEAT-setup
# 10 tries: Back about 0.1s after Broadcast becomes visible (the 15:02 failure timing).
''' + _rob11_tries('immediate', '0.1') + '''# 10 tries: Back after a 1s pause.
''' + _rob11_tries('delayed', '1.0') + '''- takeScreenshot: ROB-11-REPEAT-done
- back
''',
    known='Each try double-taps COMPOSE by id (never a coordinate tap, never Broadcast); the second tap is skipped if Broadcast is already visible. Screenshots land in the Maestro artifacts (copied to ROB11_EVIDENCE_DIR). All 20 tries run. Never broadcast.',
)
