// Enter a PIN on the visible, top-most pad only (the first set pad stays
// in the view tree under "Please Re-Enter Pin Code" and must not be tapped).
// Env: HELPER, PIN (or MAESTRO_SENTINEL_PIN), CONFIRM (default 1), PROMPT
// (optional pad title), CLEAR_FIRST (0/1), EXPECT_TOAST (optional), LOG_TAPPED
// (0/1; the suite fixture / throwaway PIN may be echoed, never a user PIN).
var pin = (typeof PIN !== 'undefined' && String(PIN) && String(PIN) !== 'undefined')
  ? String(PIN) : String(MAESTRO_SENTINEL_PIN);
if (!pin || pin === 'undefined') throw new Error('pin_enter: no PIN provided');
var body = {
  pin: pin,
  confirm: (typeof CONFIRM === 'undefined' || String(CONFIRM) !== '0'),
  prompt: (typeof PROMPT === 'undefined') ? '' : String(PROMPT),
  clear_first: (typeof CLEAR_FIRST !== 'undefined' && String(CLEAR_FIRST) === '1')
};
if (typeof EXPECT_TOAST !== 'undefined' && String(EXPECT_TOAST)) {
  body.expect_toast = String(EXPECT_TOAST);
}
var r = http.post(HELPER + '/pin/enter', {
  body: JSON.stringify(body),
  headers: { 'Content-Type': 'application/json' }
});
if (r.status != 200) {
  throw new Error('pin_enter helper failed: ' + r.status);
}
var obj = JSON.parse(r.body);
output.pinEnterOk = !!obj.ok;
output.pinDots = obj.dots;
output.pinLen = pin.length;
output.pinTappedMatches = !!(obj.tapped && obj.tapped.join('') === pin);
output.pinPadPrompt = obj.prompt || '';
output.pinPadCount = obj.pads;
output.toastSeen = !!obj.toast_seen;
if (typeof LOG_TAPPED !== 'undefined' && String(LOG_TAPPED) === '1') {
  output.pinTapped = (obj.tapped || []).join('');
}
if (!output.pinEnterOk) {
  throw new Error(obj.error || 'pin_enter failed');
}
