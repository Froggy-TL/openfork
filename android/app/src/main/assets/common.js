var SEL = 'a[href],button,input:not([type=hidden]),select,textarea,summary,[role=button],[role=link],[role=checkbox],[role=radio],[role=tab],[role=menuitem],[role=switch],[role=option],[role=combobox],[role=textbox],[role=searchbox],[onclick],[contenteditable=""],[contenteditable=true],[tabindex]:not([tabindex="-1"])';
function isVis(el) {
  try {
    var r = el.getBoundingClientRect();
    if (r.width <= 0 || r.height <= 0) return false;
    var cs = getComputedStyle(el);
    return !(cs.visibility === 'hidden' || cs.display === 'none' || parseFloat(cs.opacity) === 0);
  } catch (e) { return false; }
}
function roleOf(el) {
  var r = el.getAttribute('role');
  if (r) return r;
  var t = el.tagName.toLowerCase();
  if (t === 'a') return 'link';
  if (t === 'button' || t === 'summary') return 'button';
  if (t === 'select') return 'combobox';
  if (t === 'textarea') return 'textbox';
  if (/^h[1-6]$/.test(t)) return 'heading';
  if (t === 'input') {
    var ty = (el.type || 'text').toLowerCase();
    if (ty === 'checkbox') return 'checkbox';
    if (ty === 'radio') return 'radio';
    if (ty === 'button' || ty === 'submit' || ty === 'reset' || ty === 'image') return 'button';
    if (ty === 'range') return 'slider';
    if (ty === 'search') return 'searchbox';
    return 'textbox';
  }
  if (el.isContentEditable) return 'textbox';
  return 'generic';
}
function nameOf(el) {
  var n = el.getAttribute('aria-label');
  if (n && n.trim()) return n.trim().slice(0, 120);
  var lb = el.getAttribute('aria-labelledby');
  if (lb) {
    var s = '';
    lb.split(/\s+/).forEach(function (id) { var e = document.getElementById(id); if (e) s += (e.innerText || e.textContent || '') + ' '; });
    if (s.trim()) return s.trim().slice(0, 120);
  }
  if (el.labels && el.labels.length) {
    var l = el.labels[0].innerText;
    if (l && l.trim()) return l.trim().replace(/\s+/g, ' ').slice(0, 120);
  }
  var tg = el.tagName;
  if (tg === 'IMG') return el.alt || '';
  if (tg === 'INPUT') {
    var ty = (el.type || '').toLowerCase();
    if (ty === 'button' || ty === 'submit' || ty === 'reset') return el.value || ty;
    if (ty === 'image') return el.alt || '';
    return el.placeholder || el.getAttribute('title') || el.name || '';
  }
  if (tg === 'TEXTAREA' || tg === 'SELECT') return el.placeholder || el.getAttribute('title') || el.name || '';
  var t = (el.innerText || el.textContent || '').trim().replace(/\s+/g, ' ');
  if (!t) { var im = el.querySelector && el.querySelector('img[alt]'); if (im) t = im.alt; }
  if (!t) t = el.getAttribute('title') || el.getAttribute('placeholder') || '';
  return t.slice(0, 120);
}
function stateOf(el) {
  var dis = el.disabled === true || el.getAttribute('aria-disabled') === 'true';
  var chk = el.checked === true || el.getAttribute('aria-checked') === 'true' || el.getAttribute('aria-pressed') === 'true';
  return {
    visible: isVis(el),
    enabled: !dis,
    checked: chk,
    focused: document.activeElement === el,
    readonly: el.readOnly === true || el.getAttribute('aria-readonly') === 'true'
  };
}
function esc(v) { return String(v).replace(/\\/g, '\\\\').replace(/"/g, '\\"'); }
function selOf(el) {
  var tid = el.getAttribute('data-testid');
  if (tid) return { kind: 'testid', value: '[data-testid="' + esc(tid) + '"]', confidence: 'high' };
  if (el.id) return { kind: 'id', value: '#' + (window.CSS && CSS.escape ? CSS.escape(el.id) : el.id), confidence: 'high' };
  var al = el.getAttribute('aria-label');
  if (al) return { kind: 'aria', value: el.tagName.toLowerCase() + '[aria-label="' + esc(al) + '"]', confidence: 'med' };
  var parts = [], cur = el, depth = 0;
  while (cur && cur.nodeType === 1 && cur !== document.documentElement && depth < 5) {
    var p = cur.parentElement, tag = cur.tagName.toLowerCase();
    if (p) {
      var node = cur;
      var sib = Array.prototype.filter.call(p.children, function (c) { return c.tagName === node.tagName; });
      if (sib.length > 1) tag += ':nth-of-type(' + (sib.indexOf(cur) + 1) + ')';
    }
    parts.unshift(tag);
    cur = p;
    depth++;
  }
  return { kind: 'structural', value: parts.join(' > '), confidence: 'low' };
}
function vp() {
  return { width: innerWidth, height: innerHeight, dpr: devicePixelRatio, scrollX: Math.round(scrollX), scrollY: Math.round(scrollY) };
}
function norm(s) { return String(s || '').replace(/\s+/g, ' ').trim().toLowerCase(); }
function matchText(s, v, exact) { s = norm(s); v = norm(v); return exact ? s === v : s.indexOf(v) >= 0; }
function find(t) {
  var v = t.value, exact = t.exact === true;
  try {
    switch (t.type) {
      case 'css': return document.querySelector(v);
      case 'xpath': return document.evaluate(v, document, null, 9, null).singleNodeValue;
      case 'testid': return document.querySelector('[data-testid="' + esc(v) + '"]');
      case 'placeholder': return document.querySelector('[placeholder="' + esc(v) + '"]');
      case 'name': return document.querySelector('[name="' + esc(v) + '"]');
      case 'label': {
        var ls = document.querySelectorAll('label');
        for (var i = 0; i < ls.length; i++) {
          if (matchText(ls[i].innerText, v, exact) && ls[i].control) return ls[i].control;
        }
        return document.querySelector('[aria-label="' + esc(v) + '"]');
      }
      case 'role': {
        var rs = document.querySelectorAll(SEL + ',[role]');
        for (var j = 0; j < rs.length; j++) { if (roleOf(rs[j]) === v && isVis(rs[j])) return rs[j]; }
        return null;
      }
      case 'text': {
        var cs = document.querySelectorAll('a,button,input,textarea,select,label,summary,[role],h1,h2,h3,h4,h5,h6,li,td,th,p,span,div,b,i,strong,em');
        var best = null;
        for (var k = 0; k < cs.length; k++) {
          var c = cs[k];
          if (!isVis(c)) continue;
          var txt = c.tagName === 'INPUT' ? c.value : (c.innerText || c.textContent);
          if (!matchText(txt, v, exact)) continue;
          if (!best || best.contains(c)) best = c;
        }
        if (best) { var up = best.closest(SEL); if (up) best = up; }
        return best;
      }
    }
  } catch (e) { return null; }
  return null;
}
function fail(tag, msg) { return { ok: false, tag: tag, message: msg }; }
function resolveTarget(target, doScroll) {
  var el = null;
  if (target.ref !== undefined) {
    var s = window.__ofSnap;
    if (!s || s.version !== target.snapshotVersion) {
      return fail('BrowserStaleRefError', 'Snapshot ' + target.snapshotVersion + ' is stale (current: ' + (s ? s.version : 'none') + '). Take a new snapshot.');
    }
    var idx = parseInt(String(target.ref).replace(/^e/, ''), 10) - 1;
    el = s.els[idx];
    if (!el) return fail('BrowserTargetNotFound', 'Unknown ref ' + target.ref);
    if (!el.isConnected) return fail('BrowserStaleRefError', 'Element ' + target.ref + ' is no longer in the page. Take a new snapshot.');
  } else if (target.type !== undefined) {
    el = find(target);
    if (!el) return fail('BrowserTargetNotFound', 'No element found for ' + target.type + '=' + target.value);
  } else {
    return fail('BrowserInvalidSelector', 'Unsupported target');
  }
  if (doScroll) { try { el.scrollIntoView({ block: 'center', inline: 'center', behavior: 'instant' }); } catch (e) { try { el.scrollIntoView(); } catch (e2) {} } }
  var r = el.getBoundingClientRect();
  return {
    ok: true,
    tag: el.tagName.toLowerCase(),
    role: roleOf(el),
    name: nameOf(el),
    rect: { x: r.left, y: r.top, width: r.width, height: r.height },
    center: { x: Math.max(0, Math.round(r.left + r.width / 2)), y: Math.max(0, Math.round(r.top + r.height / 2)) },
    state: stateOf(el),
    selector: selOf(el),
    el: el
  };
}
function strip(res) { if (res && res.el) { var o = {}; for (var k in res) if (k !== 'el') o[k] = res[k]; return o; } return res; }
