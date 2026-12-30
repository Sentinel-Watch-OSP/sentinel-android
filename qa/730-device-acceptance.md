# #730 device acceptance and pentest checklist

Branch: fix/730-inbound-refresh-coordinator (PR #838, issue #730)
Build: staging debug from this branch HEAD. Every commit after 6c789b0e
adds only files under qa/, so the built code is identical to 6c789b0e,
which CI verified with the four-leg XML gate.
Device: Pixel 7, testnet, Dojo paired, adb connected.

Runner: fill the Verdict column per row (PASS / FAIL / SKIP + one line).
A FAIL does not stop the run; record it and continue unless the app
crashed.

## 0 Rules

- No address, xpub, txid, or onion host goes into this file, a PR
  comment, or an attached screenshot. Say "the offer address" and
  "the payment tx", never the literal string.
- On any FAIL, capture locally:
  adb logcat -d | grep -iE 'Inbound refresh|WebSocketHandler|AndroidRuntime'
  Keep the excerpt; do not paste raw addresses into it.
- Green CI is already paid for 6c789b0e. This checklist is the device
  verification that green does not cover.

## 1 Preconditions

P1 Fresh install: uninstall the old build, install the new staging
   debug APK, pair Dojo, let the first sync round finish.
P2 Two collections; at least one ("A") must be xpub-based with a BIP84
   receive path. Note which collection is A.
P3 An external testnet wallet that can pay on demand and can
   double-spend one of its own inputs with a higher fee (RBF replace).
P4 logcat streaming, filter in section 4.

## 2 Acceptance rows

A1 Inbound refresh flips the receive offer
   Steps: open A, Receive tab, wait for Ready (address visible). Pay
   the offer address from the external wallet. Keep the screen open.
   Expect: text flips to "Payment detected; checking for a fresh
   address." then a NEW address renders Ready within seconds. The paid
   address never re-renders. A copy tap during Checking shows the
   checking toast, not an address.

A2 Review sheet stale banner and recompose
   Steps: Send tab of A, pick A as the destination through the
   own-collection picker, compose to the review sheet. Pay the
   reviewed offer address from the external wallet.
   Expect: the review shows "This receive address may now be used..."
   with an enabled Recompose button; the reviewed transaction diagram
   is unchanged. Tap Recompose: checking text, then a new address
   lands in the diagram; amount, fee and coin rows unchanged; QR and
   fingerprint re-land on their own; broadcast still available.

A3 Recompose failure drill (fail-safe)
   Steps: continue from A2, enable airplane mode, tap Recompose again.
   Expect: "A fresh address cannot be offered right now..." and the
   reviewed transaction plus its QR stay byte-for-byte identical;
   broadcast still available. Back online, Recompose works again.

A4 Notification tap routing (single collection)
   Steps: background the app. Pay A's current offer address. Tap the
   notification.
   Expect: the tap opens A's details directly (not Home), and the
   balance and new tx are already there without a manual sync.

A5 Street Mode masking
   Steps: enable Street Mode, pay A.
   Expect: the notification body shows the masked amount (no number);
   the lockscreen shade shows the title only.

A6 Hide as Tasks silence
   Steps: enable Hide as Tasks, pay A, wait, reveal and open.
   Expect: no payment notification was posted at all, and the
   collection still refreshed (new tx visible on open, no
   pull-to-refresh needed).

## 3 Attack rows

X1 Dust storm
   Steps: pay A's offer address with several rapid dust payments
   (several small txs in quick succession). Watch the Receive tab.
   Expect: no freeze; refreshes coalesce while running (bounded rounds,
   not one per payment); the final offer is fresh; one notification per
   incoming tx is normal, and every tap still lands correctly; no
   "Inbound refresh retry" storm in logcat.

X2 RBF replace then evict
   Steps: pay the offer address with a replaceable tx, then
   double-spend the same input with a higher fee to a different
   address so the first tx vanishes from the mempool. Refresh.
   Expect: the offer address stays Ready/fresh (the vanished payment
   never marked it used); the receive offer does not change because of
   the vanished tx; if a review was open on it, the banner re-judges
   and lands on CURRENT once the replacement is what history shows.

X3 Refresh racing manual sync
   Steps: pull-to-refresh on Home and pay A mid-round.
   Expect: no crash; no duplicate tx rows in A; balances consistent
   afterwards; no extra "Payment received" beyond one per tx.

X4 Background mid-check
   Steps: start A1's flow; while the payment-checking text is showing,
   press Home, lock, unlock, return.
   Expect: no crash; on return the offer resolves to the fresh
   address (the check re-runs); the checking text never survives as a
   dead end while the screen is foregrounded.

X5 Stale notification tap
   Steps: pay A so a notification posts; inside the app, delete
   collection A; tap the still-showing notification.
   Expect: the activity finishes cleanly (brief flash, closes or
   lands Home); no crash, no error dialog.

X6 (optional) Gap-jump payment
   Steps: with Dojo tooling, pay an address derived well beyond A's
   current receive counter (several hundred indexes ahead).
   Expect: the next refresh picks the payment up through key
   matching; the index-jump snackbar appears once on A's details; the
   next offer starts from the advanced counter; funds visible.

## 4 Logcat watch points

Stream with:
  adb logcat | grep -iE 'Inbound refresh|tor gate|OnConnect|AndroidRuntime'

Expected lines, none of which may carry an address or key:
- OnConnect(reason=... on socket reconnects
- Connect deferred by tor gate (reason=... while Tor bootstraps
- tor-on await completed: ready=true after Tor lands
- Inbound refresh retry: collection=... kind=... delay=... only while
  offline, never as a storm during X1
- No AndroidRuntime FATAL EXCEPTION anywhere in the run.

Self-check: after A1, grep the logcat dump for the literal offer
address string you saw on screen. Expect zero hits.

## 5 Results

| Row | Verdict | Note |
|-----|---------|------|
| A1  |         |      |
| A2  |         |      |
| A3  |         |      |
| A4  |         |      |
| A5  |         |      |
| A6  |         |      |
| X1  |         |      |
| X2  |         |      |
| X3  |         |      |
| X4  |         |      |
| X5  |         |      |
| X6  |         |      |

## 6 Outcome

All PASS: paste the filled table back; the phase-3 pentest report and
the PR body refresh follow, then the un-draft decision.
Any FAIL: attach the redaction-safe logcat excerpt per section 0 and
paste the table; the row gets a written finding before anything else
moves.
