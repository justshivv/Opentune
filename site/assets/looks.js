/* The looks rail's controls: step buttons in the heading and
   drag-to-scroll for the mouse. The rail always starts at
   zero — a position the browser restored from an earlier
   visit is cleared — and the buttons step exactly one card
   pitch at a time from wherever the rail rests, so every
   stop sits on the card grid and the ends are exact. Touch
   keeps its native swipe; the keyboard, its focus scrolling. */
(function () {
  var rail = document.getElementById('looksRail');
  if (!rail) return;
  var prev = document.getElementById('looksPrev'), next = document.getElementById('looksNext');
  var reduce = window.matchMedia('(prefers-reduced-motion: reduce)').matches;

  rail.scrollLeft = 0;

  function maxScroll() { return Math.max(0, rail.scrollWidth - rail.clientWidth); }
  function sync() {
    if (!prev || !next) return;
    prev.disabled = rail.scrollLeft <= 1;
    next.disabled = rail.scrollLeft >= maxScroll() - 1;
  }
  function pitch() {
    var figs = rail.children;
    if (figs.length < 2) return 0;
    return figs[1].offsetLeft - figs[0].offsetLeft;
  }
  function step(dir) {
    var p = pitch();
    if (!p) return;
    var target = Math.round((rail.scrollLeft + dir * 2 * p) / p) * p;
    target = Math.max(0, Math.min(maxScroll(), target));
    rail.scrollTo({ left: target, behavior: reduce ? 'auto' : 'smooth' });
  }
  if (prev && next) {
    prev.addEventListener('click', function () { step(-1); });
    next.addEventListener('click', function () { step(1); });
    rail.addEventListener('scroll', sync, { passive: true });
    window.addEventListener('resize', sync);
    window.addEventListener('load', sync);
    sync();
  }

  if (!window.matchMedia('(hover: hover) and (pointer: fine)').matches) return;
  var down = false, dragging = false, startX = 0, startScroll = 0;
  rail.addEventListener('dragstart', function (e) { e.preventDefault(); });
  rail.addEventListener('pointerdown', function (e) {
    if (e.pointerType !== 'mouse' || e.button !== 0) return;
    down = true; dragging = false;
    startX = e.clientX; startScroll = rail.scrollLeft;
    rail.classList.add('dragging');
  });
  rail.addEventListener('pointermove', function (e) {
    if (!down) return;
    var dx = e.clientX - startX;
    if (!dragging && Math.abs(dx) > 4) {
      dragging = true;
      try { rail.setPointerCapture(e.pointerId); } catch (err) {}
    }
    if (dragging) {
      e.preventDefault();
      rail.scrollLeft = startScroll - dx;
    }
  });
  function end() {
    if (!down) return;
    down = false; dragging = false;
    rail.classList.remove('dragging');
    sync();
  }
  rail.addEventListener('pointerup', end);
  rail.addEventListener('pointercancel', end);
})();
