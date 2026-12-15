/* The custom cursor, ported from the AerTune site: a dot
   that tracks the mouse exactly and a ring that trails it
   on rAF, growing over anything pressable and squeezing
   while pressed. Mouse only — the script adds .fx-cursor
   to <html> only when a fine pointer exists and motion is
   allowed, so touch devices and no-JS visitors keep the
   native cursor untouched. */
(function () {
  var reduce = window.matchMedia('(prefers-reduced-motion: reduce)').matches;
  var dot = document.getElementById('cDot'), ringEl = document.getElementById('cRing');
  if (dot && ringEl && !reduce && window.matchMedia('(hover: hover) and (pointer: fine)').matches) {
    document.documentElement.classList.add('fx-cursor');
    var mx = -100, my = -100, rx = -100, ry = -100, scale = 1, tScale = 1, shown = false;
    document.addEventListener('pointermove', function (e) {
      mx = e.clientX; my = e.clientY;
      if (!shown) { shown = true; rx = mx; ry = my; dot.style.opacity = '1'; ringEl.style.opacity = '1'; }
      dot.style.transform = 'translate3d(' + mx + 'px,' + my + 'px,0)';
    });
    var hovering = false, pressed = false;
    document.addEventListener('pointerover', function (e) {
      hovering = !!e.target.closest('a, button, summary');
      if (!pressed) tScale = hovering ? 1.7 : 1;
    });
    document.addEventListener('pointerdown', function () { pressed = true; tScale = 0.8; });
    document.addEventListener('pointerup', function () { pressed = false; tScale = hovering ? 1.7 : 1; });
    document.documentElement.addEventListener('pointerleave', function () {
      shown = false; dot.style.opacity = '0'; ringEl.style.opacity = '0';
    });
    (function cursorLoop() {
      if (!document.hidden) {
        rx += (mx - rx) * 0.16; ry += (my - ry) * 0.16;
        scale += (tScale - scale) * 0.22;
        ringEl.style.transform = 'translate3d(' + rx + 'px,' + ry + 'px,0) scale(' + scale.toFixed(3) + ')';
        ringEl.style.background = scale > 1.3 ? 'rgba(255,107,87,.10)' : 'transparent';
      }
      requestAnimationFrame(cursorLoop);
    })();
  }
})();
