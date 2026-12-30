// Sleep up to 1200s. Env: HELPER, SECONDS.
var seconds = (typeof SECONDS === 'undefined' || !String(SECONDS)) ? 0 : Number(SECONDS);
var r = http.post(HELPER + '/sleep', {
  body: JSON.stringify({ seconds: seconds }),
  headers: { 'Content-Type': 'application/json' }
});
if (r.status != 200) throw new Error('sleep failed: ' + r.status);
var obj = JSON.parse(r.body);
output.slept = obj.slept;
