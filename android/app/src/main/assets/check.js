var ok = false, el = null;
try {
  if (cond && cond.type === 'text') {
    var body = document.body ? document.body.innerText : '';
    ok = norm(body).indexOf(norm(cond.text)) >= 0;
  } else if (cond && cond.type === 'url') {
    var href = location.href;
    try { ok = new RegExp(cond.pattern).test(href); } catch (e) { ok = false; }
    if (!ok) ok = href.indexOf(cond.pattern) >= 0;
  } else if (cond && cond.type === 'expression') {
    ok = !!(0, eval)(cond.script);
  } else {
    var t = (cond && cond.type === 'selector') ? cond.selector : target;
    if (t) {
      var res = resolveTarget(t, false);
      if (res.ok) {
        el = res.el;
        if (state === 'hidden') ok = false;
        else if (state === 'enabled') ok = stateOf(el).enabled;
        else if (state === 'checked') ok = stateOf(el).checked;
        else if (state === 'attached') ok = true;
        else ok = isVis(el);
      } else {
        ok = (state === 'hidden' || state === 'detached');
      }
    } else { ok = document.readyState === 'complete'; }
  }
} catch (e) { ok = false; }
var info = null;
if (el) { var r = el.getBoundingClientRect(); info = { tag: el.tagName.toLowerCase(), role: roleOf(el), name: nameOf(el), rect: { x: r.left, y: r.top, width: r.width, height: r.height }, state: stateOf(el), selector: selOf(el) }; }
return JSON.stringify({ ok: ok, url: location.href, title: document.title, element: info });
