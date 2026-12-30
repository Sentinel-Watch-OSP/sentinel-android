// Decode QR codes on the current screen (public data only). Sets output.qrTexts (array) / output.qr (first). Env: HELPER
// Retry once if the helper returns no texts (transient screenshot/decode miss). Do not weaken the caller asserts.
function decode() {
    var r = http.get(HELPER + '/qr/screen');
    if (r.status != 200) throw new Error('helper failed: ' + r.status);
    return JSON.parse(r.body);
}
var j = decode();
if (!j.texts || !j.texts.length) { j = decode(); }
output.qrTexts = j.texts || [];
output.qr = output.qrTexts.length ? output.qrTexts[0] : '';
