// The opening's dive, ported from the web player's opening.ts and
// openingDraw.ts (themselves a port of the app's OpeningReveal.kt):
// after the settle and glint (assets/splash.css), the page dives into
// the mark. It becomes a window onto the site, outlined in white,
// and rushes forward until the site fills the screen.
(function () {
  var splash = document.getElementById('splash');
  if (!splash) return;
  // Left out with reduced motion in the system, as in the player.
  if (window.matchMedia('(prefers-reduced-motion: reduce)').matches || typeof Path2D === 'undefined') { splash.remove(); return; }
  // Once per session: a return visit in the same session skips the opening.
  var seen = false;
  try {
    seen = !!window.sessionStorage.getItem('neptune-splash');
    if (!seen) window.sessionStorage.setItem('neptune-splash', '1');
  } catch (e) { /* storage unavailable: play the opening as before */ }
  // A script that arrives late finds the splash already clearing (splash.css): it stays gone.
  if (seen || performance.now() > 2000) { splash.remove(); return; }
  // The page stays put until the opening is over.
  document.documentElement.classList.add('opening');
  function unlock() { document.documentElement.classList.remove('opening'); }
  var MARK_D = 'M49.9,28.1C49.4,28.1 49.1,28.3 48.7,28.7C48.2,29 48.7,27.7 47.4,30.1C46.1,32.4 42.4,40.1 40.8,42.9C39.3,45.7 38.9,45.9 38.1,46.9C37.3,48 36.7,48.6 35.9,49.2C35.2,49.8 34.1,50.2 33.5,50.4C32.9,50.6 32.7,50.3 32.5,50.2C32.2,50.1 32,50.1 31.8,49.7C31.6,49.3 31.3,49.2 31.2,47.9C31.1,46.6 31.3,43.1 31.2,42C31.1,40.8 30.8,41.2 30.5,41C30.2,40.9 29.8,40.7 29.4,40.9C28.9,41.1 28.7,40.7 27.7,42.1C26.8,43.5 24.7,47.6 23.7,49.2C22.6,50.7 22.3,50.7 21.5,51.4C20.7,52 19.3,52.8 18.8,53.2C18.3,53.7 18.3,53.7 18.3,54.1C18.3,54.4 18.2,54.6 18.5,55.1C18.9,55.5 19.9,56.3 20.3,56.8C20.7,57.3 20.8,57.6 21,58.2C21.2,58.8 21.4,59.3 21.5,60.5C21.5,61.7 21.3,64.6 21.3,65.6C21.4,66.7 21.5,66.3 21.6,66.5C21.8,66.8 22.1,67 22.4,67.1C22.7,67.2 23.2,67.2 23.6,67C24,66.8 24,67.2 24.7,66C25.5,64.9 27.2,61.5 28.1,60.2C29,58.8 29.3,58.4 30,58C30.7,57.5 31.6,57.4 32.1,57.4C32.6,57.3 32.8,57.6 33.1,57.8C33.4,58 33.6,58.2 33.9,58.7C34.2,59.2 34.6,59.9 34.8,60.9C35.1,61.9 35.4,62 35.3,64.7C35.2,67.5 34.5,75.1 34.4,77.5C34.4,79.8 34.7,78.5 34.9,78.9C35.2,79.2 35.4,79.5 35.9,79.6C36.5,79.6 37.5,79.6 38.1,79.3C38.8,79 38.4,80.2 39.8,77.7C41.3,75.3 45,67.4 46.7,64.5C48.3,61.6 48.8,61.3 49.6,60.4C50.5,59.4 51.1,59.1 51.6,58.8C52.1,58.5 52.3,58.5 52.6,58.5C53,58.5 53.4,58.5 53.7,58.7C54,58.8 54.3,59.1 54.5,59.5C54.8,59.8 55,60.1 55.1,60.8C55.3,61.4 55.4,62.2 55.5,63.2C55.6,64.2 55.7,64.3 55.6,66.7C55.5,69.1 54.8,75.5 54.8,77.6C54.8,79.7 55.2,79.1 55.6,79.5C56,79.8 56.8,80 57.4,79.9C58,79.9 58.5,79.6 59.1,79.2C59.6,78.7 59.3,79.8 60.7,77.3C62,74.9 65.7,67.2 67.3,64.4C68.9,61.5 69.3,61.4 70.1,60.4C70.9,59.4 71.5,58.8 72.2,58.3C72.9,57.8 74,57.4 74.5,57.2C75.1,57 75.3,57.2 75.5,57.3C75.8,57.5 76.1,57.5 76.3,57.9C76.5,58.4 76.9,58.7 76.9,60C77,61.3 76.6,64.5 76.7,65.6C76.7,66.8 77,66.5 77.3,66.7C77.7,66.9 78.3,67 78.8,66.8C79.2,66.7 79.2,67.2 80.2,65.7C81.2,64.2 83.4,59.9 84.9,57.9C86.4,56 88.4,54.8 89.2,54C90,53.2 89.6,53.5 89.7,53.1C89.8,52.8 89.9,52.4 89.6,51.9C89.3,51.4 88.3,50.8 87.9,50.3C87.5,49.7 87.2,49.3 87,48.7C86.7,48 86.6,47.5 86.5,46.3C86.4,45.2 86.5,42.6 86.4,41.7C86.4,40.8 86.2,41 86,40.8C85.8,40.6 85.6,40.4 85.3,40.4C85,40.3 84.6,40.3 84.2,40.5C83.8,40.7 83.7,40.5 83,41.6C82.3,42.7 80.8,46 80.1,47.2C79.3,48.5 79.1,48.7 78.5,49.2C77.9,49.6 77.1,49.8 76.6,49.8C76.1,49.9 75.8,49.6 75.5,49.5C75.3,49.3 75.1,49.3 74.8,48.8C74.5,48.3 74,47.4 73.7,46.3C73.4,45.3 73.2,45.3 73.1,42.6C73,39.9 73.4,32.6 73.4,30.3C73.3,28 73.1,29.1 72.7,28.8C72.4,28.4 71.9,28.1 71.3,28.1C70.7,28.1 70,28.2 69.4,28.6C68.8,28.9 68.9,28 67.7,30.3C66.4,32.5 63.3,39.3 61.8,42.1C60.3,44.9 59.6,45.8 58.7,46.9C57.8,48 57.1,48.4 56.5,48.7C56,49.1 55.8,49 55.5,49C55.1,49 54.8,48.9 54.5,48.7C54.1,48.5 53.9,48.2 53.7,47.9C53.5,47.6 53.3,47.6 53.1,46.7C53,45.9 52.6,45.6 52.5,42.9C52.5,40.1 52.9,32.4 52.9,30.1C52.9,27.8 52.7,29.3 52.5,29C52.3,28.7 52.3,28.5 51.9,28.4C51.4,28.2 50.5,28 49.9,28.1Z';
  var SETTLE_MS = 620, HOLD_MS = 60, DIVE_MS = 900, MAX_STEP_MS = 34;
  var VIEWPORT = 108, START_PX = 240, RIM_PX = 2.5, ZOOM = 90;
  function smooth(from, to, x) { var t = Math.min(1, Math.max(0, (x - from) / (to - from))); return t * t * (3 - 2 * t); }
  function bezier(x1, y1, x2, y2) {
    function at(a, b, t) { return 3 * a * t * Math.pow(1 - t, 2) + 3 * b * t * t * (1 - t) + Math.pow(t, 3); }
    return function (t) {
      if (t <= 0) return 0;
      if (t >= 1) return 1;
      var lo = 0, hi = 1;
      for (var i = 0; i < 24; i++) { var mid = (lo + hi) / 2; if (at(x1, x2, mid) < t) lo = mid; else hi = mid; }
      return at(y1, y2, (lo + hi) / 2);
    };
  }
  var DIVE_EASE = bezier(0.6, 0, 0.85, 0.35);
  function drawDive(ctx, mark, w, h, progress) {
    var dv = DIVE_EASE(progress);
    // The mark's size as the splash leaves it: min(240px, 42vmin) across, settled to 105%.
    var base = Math.min(START_PX, Math.min(w, h) * 0.42) / VIEWPORT;
    // A big screen needs a bigger dive for the mark's band to cover it.
    var zoom = ZOOM * Math.max(1, Math.max(w, h) / 900);
    var s = base * 1.05 * Math.exp(Math.log(zoom) * dv * dv);
    var window_ = smooth(0.04, 0.28, dv);
    var fade = 1 - smooth(0.8, 1, dv);
    ctx.clearRect(0, 0, w, h);
    ctx.globalCompositeOperation = 'source-over';
    ctx.globalAlpha = fade;
    ctx.fillStyle = '#000';
    ctx.fillRect(0, 0, w, h);
    ctx.save();
    ctx.translate(w / 2 - (VIEWPORT / 2) * s, h / 2 - (VIEWPORT / 2) * s);
    ctx.scale(s, s);
    ctx.globalAlpha = 1 - window_;
    ctx.fillStyle = '#fff';
    ctx.fill(mark);
    // Then the mark becomes a window onto the site.
    if (window_ > 0) {
      ctx.globalCompositeOperation = 'destination-out';
      ctx.globalAlpha = window_;
      ctx.fillStyle = '#000';
      ctx.fill(mark);
      ctx.globalCompositeOperation = 'source-over';
    }
    // Its white edge outlines the window, the same width on screen however big the mark gets.
    if (fade > 0 && dv > 0) {
      ctx.globalAlpha = fade * Math.min(1, dv * 20);
      ctx.strokeStyle = '#fff';
      ctx.lineJoin = 'round';
      ctx.lineWidth = RIM_PX / s;
      ctx.stroke(mark);
    }
    ctx.restore();
  }
  function dive() {
    if (!splash.isConnected) return;
    // The entrance choreography starts mid-dive, while the
    // window is still opening onto the page.
    window.dispatchEvent(new CustomEvent('neptune:dive'));
    var canvas = document.createElement('canvas');
    canvas.id = 'splashCanvas';
    canvas.setAttribute('aria-hidden', 'true');
    canvas.style.cssText = 'position:fixed;left:0;top:0;z-index:2147483647;pointer-events:none;';
    var ctx = canvas.getContext('2d');
    if (!ctx) { splash.remove(); unlock(); return; }
    // The visible screen, matching the splash's 100dvh box, so the mark
    // sits in the same centre in both halves of the opening.
    var vv = window.visualViewport;
    var width = vv ? vv.width : window.innerWidth, height = vv ? vv.height : window.innerHeight;
    canvas.style.width = width + 'px'; canvas.style.height = height + 'px';
    var ratio = Math.min(window.devicePixelRatio || 1, 2);
    canvas.width = Math.round(width * ratio);
    canvas.height = Math.round(height * ratio);
    ctx.setTransform(ratio, 0, 0, ratio, 0, 0);
    var mark = new Path2D(MARK_D);
    var progress = 0, last = -1;
    function frame(now) {
      if (last >= 0) progress += Math.min(now - last, MAX_STEP_MS) / DIVE_MS;
      last = now;
      if (progress >= 1) { canvas.remove(); unlock(); return; }
      drawDive(ctx, mark, width, height, progress);
      requestAnimationFrame(frame);
    }
    // The canvas takes the splash's place in one frame: drawn as it was left, then the splash goes.
    drawDive(ctx, mark, width, height, 0);
    document.body.appendChild(canvas);
    splash.remove();
    requestAnimationFrame(frame);
  }
  // The splash's settle and glint have finished, and the page has drawn its first frames.
  var settled = new Promise(function (resolve) { setTimeout(resolve, Math.max(0, SETTLE_MS + HOLD_MS - performance.now())); });
  var drawn = new Promise(function (resolve) { requestAnimationFrame(function () { requestAnimationFrame(resolve); }); });
  Promise.all([settled, drawn]).then(dive);
  // If anything goes wrong, the page is never left behind the splash.
  setTimeout(function () {
    if (splash.isConnected) splash.remove();
    var c = document.getElementById('splashCanvas'); if (c) c.remove();
    unlock();
  }, 4000);
})();
