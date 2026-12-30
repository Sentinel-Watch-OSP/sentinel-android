// Map the visible pad's t[a-j] labels (output.pk_a..pk_j from copyTextFrom)
// to output.pinKey0..pinKey7. Env: PIN (or MAESTRO_SENTINEL_PIN).
// Never writes the PIN or tapped digits to the log; only key ids.
var pin = (typeof PIN !== 'undefined' && String(PIN) && String(PIN) !== 'undefined')
  ? String(PIN) : String(MAESTRO_SENTINEL_PIN);
var map = {};
var letters = 'abcdefghij';
for (var i = 0; i < letters.length; i++) {
  var c = letters.charAt(i);
  var lab = output['pk_' + c];
  if (lab) map[String(lab)] = 't' + c;
}
var ok = !!pin && pin.length >= 5 && pin.length <= 8;
for (var j = 0; j < 8; j++) {
  output['pinKey' + j] = (j < pin.length && ok) ? (map[pin.charAt(j)] || '') : '';
  if (j < pin.length && !output['pinKey' + j]) ok = false;
}
output.pinLen = pin.length;
output.pinMapOk = ok;
if (!ok) {
  throw new Error('pin_map: could not map the visible pad keys');
}
