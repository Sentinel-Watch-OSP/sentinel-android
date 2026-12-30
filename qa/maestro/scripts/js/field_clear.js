// Clear the focused EditText (MOVE_END then DEL). Use after tapOn the field.
// Maestro eraseText is a no-op when the cursor is at the start (multiline names).
// Env: HELPER. Does not log field contents.
var r = http.post(HELPER + '/field/clear', { body: '' });
if (r.status != 200) throw new Error('field_clear helper failed: ' + r.status);
