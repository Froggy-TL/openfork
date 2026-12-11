var el = null, info = null;
if (target) {
  var res = resolveTarget(target, false);
  if (!res.ok) return JSON.stringify(res);
  el = res.el;
}
if (to) {
  var bottom = (to === 'bottom' || to === 'end');
  if (el && el.scrollTo) el.scrollTo(0, bottom ? el.scrollHeight : 0);
  else window.scrollTo(0, bottom ? Math.max(document.documentElement.scrollHeight, document.body ? document.body.scrollHeight : 0) : 0);
} else if (dx || dy) {
  if (el && (el.scrollHeight > el.clientHeight || el.scrollWidth > el.clientWidth)) el.scrollBy(dx, dy);
  else window.scrollBy(dx, dy);
} else if (el) {
  el.scrollIntoView({ block: 'center', inline: 'center', behavior: 'instant' });
}
if (el) {
  var r = el.getBoundingClientRect();
  info = { tag: el.tagName.toLowerCase(), role: roleOf(el), name: nameOf(el), rect: { x: r.left, y: r.top, width: r.width, height: r.height }, state: stateOf(el), selector: selOf(el) };
}
return JSON.stringify({ ok: true, viewport: vp(), target: info });
