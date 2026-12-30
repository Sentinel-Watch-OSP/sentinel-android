// Wait for a toast via the helper logcat cursor (Maestro logs
// "Toast received with <text>"). Env: HELPER, NEEDLE, TIMEOUT_S (default 8).
var needle = (typeof NEEDLE === 'undefined') ? '' : String(NEEDLE);
var timeout = (typeof TIMEOUT_S === 'undefined' || !String(TIMEOUT_S)) ? 8 : Number(TIMEOUT_S);
if (!needle) throw new Error('toast_wait: NEEDLE required');
http.get(HELPER + '/logcat/mark');
var r = http.post(HELPER + '/toast/wait', {
  body: JSON.stringify({ text: needle, timeout_s: timeout }),
  headers: { 'Content-Type': 'application/json' }
});
if (r.status != 200) throw new Error('toast_wait helper failed: ' + r.status);
var obj = JSON.parse(r.body);
output.toastSeen = !!obj.seen;
