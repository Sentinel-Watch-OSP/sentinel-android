// Wait for a toast (logcat) and/or exact UI string(s) / resource-id(s).
// Env: HELPER, TOAST, TEXT, ID, TEXTS (||), IDS (||), TIMEOUT_S.
// Sets output.waitOk, output.waitWhich ('toast' | 'text' | 'id' | '').
function splitList(value) {
  if (typeof value === 'undefined' || value === null) return [];
  var s = String(value);
  if (!s) return [];
  return s.split('||').map(function (part) { return part.trim(); }).filter(Boolean);
}
var toast = (typeof TOAST === 'undefined') ? '' : String(TOAST);
var text = (typeof TEXT === 'undefined') ? '' : String(TEXT);
var id = (typeof ID === 'undefined') ? '' : String(ID);
var texts = splitList(typeof TEXTS === 'undefined' ? '' : TEXTS);
var ids = splitList(typeof IDS === 'undefined' ? '' : IDS);
if (text) texts.push(text);
if (id) ids.push(id);
var timeout = (typeof TIMEOUT_S === 'undefined' || !String(TIMEOUT_S)) ? 40 : Number(TIMEOUT_S);
var r = http.post(HELPER + '/wait/any', {
  body: JSON.stringify({
    toast: toast,
    text: '',
    id: '',
    texts: texts,
    ids: ids,
    timeout_s: timeout,
    exact_text: true
  }),
  headers: { 'Content-Type': 'application/json' }
});
if (r.status != 200) throw new Error('wait_any helper failed: ' + r.status);
var obj = JSON.parse(r.body);
output.waitOk = !!obj.ok;
output.waitWhich = obj.which || '';
output.toastSeen = obj.which === 'toast';
