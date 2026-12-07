/* The hero player in 3D — the AerTune disc's stage motion,
   carried over: passing the mouse over the player leans it
   a few degrees toward the cursor, and leaving eases it
   home. The light stays in the room while the player rolls
   under it: the sheen and its terminator are layers over
   the cover that slide on transforms alone, against the
   lean — nothing repaints per frame. The engine sleeps
   whenever the player is off screen or the tab is hidden
   and wakes when it is seen again. Mouse and pen only,
   and only where motion is allowed; every other visitor
   keeps the flat player exactly as it was. */
(function () {
  var np = document.getElementById('np');
  if (!np) return;
  var reduce = window.matchMedia('(prefers-reduced-motion: reduce)').matches;
  if (reduce || !window.matchMedia('(hover: hover) and (pointer: fine)').matches) return;

  function init() {
    // The entrance has had its turn; hand the transform
    // over to this engine for good.
    np.style.animation = 'none';
    np.classList.add('p3d');
    // The light lives on the cover alone, so the player's
    // own controls and text stay clear under it.
    var art = document.getElementById('np-art');
    var lights = document.createElement('div');
    lights.className = 'np-lights';
    lights.setAttribute('aria-hidden', 'true');
    var shade = document.createElement('div');
    shade.className = 'np-shade';
    var sheen = document.createElement('div');
    sheen.className = 'np-sheen';
    lights.appendChild(shade);
    lights.appendChild(sheen);
    if (art) art.appendChild(lights);

    var W = 0, H = 0;
    function measure() {
      var r = (art || np).getBoundingClientRect();
      W = r.width; H = r.height;
    }
    measure();
    window.addEventListener('resize', measure);

    var tx = 0, ty = 0, cx = 0, cy = 0;
    var raf = 0, away = false;
    function frame() {
      cx += (tx - cx) * 0.08; cy += (ty - cy) * 0.08;
      if (Math.abs(tx - cx) <= 0.01 && Math.abs(ty - cy) <= 0.01) { cx = tx; cy = ty; }
      np.style.transform = 'rotateX(' + cy.toFixed(2) + 'deg) rotateY(' + cx.toFixed(2) + 'deg)';
      var lx = (cx * 0.0035 * W).toFixed(1), ly = (cy * 0.0035 * H).toFixed(1);
      sheen.style.transform = 'translate3d(' + (-lx) + 'px,' + ly + 'px,0)';
      shade.style.transform = 'translate3d(' + lx + 'px,' + (-ly) + 'px,0)';
      if (cx !== tx || cy !== ty) {
        raf = requestAnimationFrame(frame);
      } else {
        raf = 0;
        np.classList.remove('p3d-live');
      }
    }
    function kick() {
      if (away || document.hidden) return;
      np.classList.add('p3d-live');
      if (!raf) raf = requestAnimationFrame(frame);
    }
    function sleep() {
      if (raf) { cancelAnimationFrame(raf); raf = 0; }
      np.classList.remove('p3d-live');
    }
    function leanFrom(e) {
      var r = np.getBoundingClientRect();
      var nx = ((e.clientX - r.left) / r.width - 0.5) * 2;
      var ny = ((e.clientY - r.top) / r.height - 0.5) * 2;
      nx = Math.max(-1.15, Math.min(1.15, nx));
      ny = Math.max(-1.15, Math.min(1.15, ny));
      tx = nx * 14; ty = -ny * 14;
    }
    np.addEventListener('pointermove', function (e) {
      if (e.pointerType === 'touch') return;
      leanFrom(e);
      kick();
    });
    np.addEventListener('pointerleave', function () {
      tx = 0; ty = 0; kick();
    });
    np.addEventListener('dragstart', function (e) { e.preventDefault(); });

    // The performance guard: off screen or in a hidden
    // tab the engine fully sleeps — no frames at all —
    // and wakes on sight again.
    if ('IntersectionObserver' in window) {
      new IntersectionObserver(function (entries) {
        away = !entries[0].isIntersecting;
        if (away) { tx = 0; ty = 0; sleep(); }
        else kick();
      }, { threshold: 0 }).observe(np);
    }
    document.addEventListener('visibilitychange', function () {
      if (document.hidden) sleep();
      else kick();
    });
  }

  // Start once the entrance rise has finished, so the two
  // never fight over the transform.
  var started = false;
  function start() { if (!started) { started = true; init(); } }
  np.addEventListener('animationend', function (e) {
    if (e.animationName === 'rise') start();
  });
  setTimeout(start, 1800);
})();
