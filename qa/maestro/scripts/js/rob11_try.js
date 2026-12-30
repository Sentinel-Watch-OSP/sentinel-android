// One ROB-11-REPEAT try. Env: HELPER, VARIANT, INDEX, EVIDENCE_DIR, BACK_DELAY_S.
// Sets output.tryPass, output.tryError, output.reportPath.
var variant = (typeof VARIANT === 'undefined') ? 'immediate' : String(VARIANT);
var index = (typeof INDEX === 'undefined' || !String(INDEX)) ? 1 : Number(INDEX);
var ev = (typeof EVIDENCE_DIR === 'undefined') ? '' : String(EVIDENCE_DIR);
var delay = (typeof BACK_DELAY_S === 'undefined' || !String(BACK_DELAY_S))
  ? (variant === 'delayed' ? 1.0 : 0.1)
  : Number(BACK_DELAY_S);
var r = http.post(HELPER + '/rob11/try', {
  body: JSON.stringify({
    variant: variant,
    index: index,
    evidence_dir: ev,
    back_delay_s: delay
  }),
  headers: { 'Content-Type': 'application/json' }
});
if (r.status != 200) throw new Error('rob11/try failed: ' + r.status + ' ' + r.body);
var obj = JSON.parse(r.body);
output.tryPass = !!obj.pass;
output.tryError = obj.error || '';
output.reportPath = obj.report_path || '';
output.tapped = (obj.double_tap && obj.double_tap.tapped) || 0;
output.secondSkipped = !!(obj.double_tap && obj.double_tap.second_skipped);
