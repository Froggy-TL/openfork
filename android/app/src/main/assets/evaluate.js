(async function () {
  try {
    var r = __BODY__;
    if (typeof r === 'function') r = r.apply(null, __args);
    if (__aw) r = await r;
    var out;
    try { out = JSON.stringify(r === undefined ? null : r); if (out === undefined) out = 'null'; }
    catch (e) { out = JSON.stringify(String(r)); }
    __ofBridge.done(__id, true, out, r === null ? 'null' : typeof r);
  } catch (e) {
    __ofBridge.done(__id, false, String(e && e.stack ? e.stack : e), 'error');
  }
})();
