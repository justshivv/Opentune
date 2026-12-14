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
    var mx = -100, my = -100, rx = -100, ry = -100, scale = 1, tScale = 1, shown = false, last = 0, ringActive = false;
    document.addEventListener('pointermove', function (e) {
      mx = e.clientX; my = e.clientY;
      if (!shown) {
        shown = true; rx = mx; ry = my;
        dot.style.opacity = '1'; ringEl.style.opacity = '1';
      }
      dot.style.transform = 'translate3d(' + mx + 'px,' + my + 'px,0)';
    }, { passive: true });
    var hovering = false, pressed = false;
    document.addEventListener('pointerover', function (e) {
      hovering = !!e.target.closest('a, button, summary');
      if (!pressed) tScale = hovering ? 1.7 : 1;
    }, { passive: true });
    document.addEventListener('pointerdown', function () { pressed = true; tScale = 0.8; }, { passive: true });
    document.addEventListener('pointerup', function () { pressed = false; tScale = hovering ? 1.7 : 1; }, { passive: true });
    document.documentElement.addEventListener('pointerleave', function () {
      shown = false; dot.style.opacity = '0'; ringEl.style.opacity = '0';
    }, { passive: true });
    (function cursorLoop(now) {
      var dt = last ? Math.min((now - last) / 1000, 0.05) : 1 / 60;
      last = now;
      if (!document.hidden && shown) {
        var ringEase = 1 - Math.exp(-12 * dt);
        var scaleEase = 1 - Math.exp(-16 * dt);
        rx += (mx - rx) * ringEase; ry += (my - ry) * ringEase;
        scale += (tScale - scale) * scaleEase;
        ringEl.style.transform = 'translate3d(' + rx.toFixed(2) + 'px,' + ry.toFixed(2) + 'px,0) scale(' + scale.toFixed(3) + ')';
        var nextActive = scale > 1.3;
        if (nextActive !== ringActive) {
          ringActive = nextActive;
          ringEl.style.backgroundColor = ringActive ? 'rgba(255,107,87,.10)' : 'transparent';
        }
      }
      requestAnimationFrame(cursorLoop);
    })(performance.now());
  }
})();
