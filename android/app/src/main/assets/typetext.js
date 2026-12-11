function setVal(el, v) {
  var proto = el.tagName === 'TEXTAREA' ? HTMLTextAreaElement.prototype : HTMLInputElement.prototype;
  var d = Object.getOwnPropertyDescriptor(proto, 'value');
  if (d && d.set) d.set.call(el, v); else el.value = v;
  el.dispatchEvent(new Event('input', { bubbles: true }));
  el.dispatchEvent(new Event('change', { bubbles: true }));
}
var el = document.activeElement;
if (!el || el === document.body) return JSON.stringify(fail('BrowserTargetNotFound', 'No focused element to type into. Click an input first or pass a target.'));
var isField = el.tagName === 'INPUT' || el.tagName === 'TEXTAREA';
if (clear) {
  if (isField) setVal(el, '');
  else if (el.isContentEditable) { document.execCommand('selectAll'); document.execCommand('delete'); }
}
if (isField) {
  var s = el.selectionStart, e = el.selectionEnd;
  if (s === null || s === undefined) { setVal(el, el.value + text); }
  else { setVal(el, el.value.slice(0, s) + text + el.value.slice(e)); try { el.setSelectionRange(s + text.length, s + text.length); } catch (x) {} }
} else if (el.isContentEditable) {
  document.execCommand('insertText', false, text);
} else {
  return JSON.stringify(fail('BrowserOperationFailed', 'The focused element is not editable (' + el.tagName.toLowerCase() + ').'));
}
var val = isField ? el.value : (el.textContent || '');
var ss = isField && el.selectionStart !== null ? el.selectionStart : val.length;
var se = isField && el.selectionEnd !== null ? el.selectionEnd : val.length;
return JSON.stringify({ ok: true, value: String(val).slice(0, 2000), selectionStart: ss, selectionEnd: se, tag: el.tagName.toLowerCase(), role: roleOf(el), name: nameOf(el), type: el.type || '' });
