// Double-tap composeBtn without ever tapping Broadcast.
// Env: HELPER, GAP_MS (default 80).
// Sets output.doubleTapOk, output.tapped, output.secondSkipped.
var gap = (typeof GAP_MS === 'undefined' || !String(GAP_MS)) ? 80 : Number(GAP_MS);
var r = http.post(HELPER + '/compose/safe-double-tap', {
  body: JSON.stringify({ gap_ms: gap }),
  headers: { 'Content-Type': 'application/json' }
});
var obj = JSON.parse(r.body);
output.doubleTapOk = !!obj.ok;
output.tapped = obj.tapped || 0;
output.secondSkipped = !!obj.second_skipped;
output.doubleTapReason = obj.reason || obj.error || obj.method || '';
if (r.status != 200 && r.status != 400) throw new Error('safe-double-tap failed: ' + r.status);
