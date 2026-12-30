// Swipe along feeSlider's own bounds. Logs start/end against Choose coins.
// Env: HELPER, START_FRAC (default 0.85), END_FRAC (default 0.15), DURATION_MS (default 1500).
// Sets output.swipeOk, output.wouldHitOther, output.swipeStart, output.swipeEnd.
var startFrac = (typeof START_FRAC === 'undefined' || !String(START_FRAC)) ? 0.85 : Number(START_FRAC);
var endFrac = (typeof END_FRAC === 'undefined' || !String(END_FRAC)) ? 0.15 : Number(END_FRAC);
var duration = (typeof DURATION_MS === 'undefined' || !String(DURATION_MS)) ? 1500 : Number(DURATION_MS);
var r = http.post(HELPER + '/swipe/along', {
  body: JSON.stringify({
    id: 'feeSlider',
    start_frac: startFrac,
    end_frac: endFrac,
    duration_ms: duration,
    log_ids: ['coinControlBtn', 'coinControlRow']
  }),
  headers: { 'Content-Type': 'application/json' }
});
if (r.status != 200 && r.status != 400) throw new Error('swipe/along failed: ' + r.status);
var obj = JSON.parse(r.body);
output.swipeOk = !!obj.ok;
output.wouldHitOther = !!obj.would_hit_other;
output.swipeStart = (obj.start || []).join(',');
output.swipeEnd = (obj.end || []).join(',');
output.swipeLog = JSON.stringify({
  start: obj.start,
  end: obj.end,
  target: obj.target,
  hits: obj.hits,
  would_hit_other: obj.would_hit_other
});
