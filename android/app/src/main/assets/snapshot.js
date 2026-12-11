var all = document.querySelectorAll(SEL + ',h1,h2,h3,h4,h5,h6');
var els = [], out = [], nodes = [], count = 0, trunc = false;
for (var i = 0; i < all.length; i++) {
  var el = all[i];
  if (!includeHidden && !isVis(el)) continue;
  var isH = /^H[1-6]$/.test(el.tagName);
  var r = el.getBoundingClientRect();
  var rect = { x: r.left, y: r.top, width: r.width, height: r.height };
  if (isH) {
    count++;
    var ht = (el.innerText || el.textContent || '').trim().replace(/\s+/g, ' ').slice(0, 160);
    if (ht) nodes.push({ role: 'heading', name: ht, states: ['level=' + el.tagName.charAt(1)], target: { rect: rect }, children: [] });
    continue;
  }
  if (els.length >= maxEls) { trunc = true; continue; }
  count++;
  els.push(el);
  var st = stateOf(el);
  var role = roleOf(el), name = nameOf(el);
  var ref = 'e' + els.length;
  out.push({
    ref: ref, role: role, name: name, selector: selOf(el), rect: rect,
    center: { x: Math.max(0, Math.round(r.left + r.width / 2)), y: Math.max(0, Math.round(r.top + r.height / 2)) },
    state: st
  });
  var states = [];
  if (!st.enabled) states.push('disabled');
  if (st.checked) states.push('checked');
  if (st.focused) states.push('focused');
  if (st.readonly) states.push('readonly');
  var node = { role: role, name: name, states: states, target: { rect: rect }, children: [] };
  if (el.value !== undefined && el.value !== '' && el.type !== 'password') node.value = String(el.value).slice(0, 200);
  nodes.push(node);
}
window.__ofSnap = { version: ver, els: els };
var text = document.body ? (document.body.innerText || '') : '';
if (text.length > 20000) { text = text.slice(0, 20000); trunc = true; }
return JSON.stringify({
  url: location.href, title: document.title, elements: out,
  tree: [{ role: 'document', name: document.title, states: [], children: nodes }],
  text: text, truncated: trunc, count: count, viewport: vp()
});
