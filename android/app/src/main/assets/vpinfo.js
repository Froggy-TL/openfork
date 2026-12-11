var v = window.visualViewport;
return JSON.stringify({
  w: innerWidth, h: innerHeight, dpr: devicePixelRatio, sx: Math.round(scrollX), sy: Math.round(scrollY),
  vw: v ? v.width : innerWidth, vh: v ? v.height : innerHeight, ox: v ? v.offsetLeft : 0, oy: v ? v.offsetTop : 0,
  u: location.href, t: document.title, rs: document.readyState
});
