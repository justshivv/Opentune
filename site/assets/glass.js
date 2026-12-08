/* Liquid glass for the top bar, ported from the AerTune
   site (aertune.vercel.app), where the same engine runs
   the add-on page's capsule. The capsule is a lens, not
   a frost. Two canvas maps are drawn from the capsule's
   own shape — a rounded-rect SDF — and one SVG backdrop
   filter spends them:
    - a displacement map bends the page at the rim
      (convex squircle profile, Snell's law at IOR 1.5,
      sampled inward around the neutral 128), three times
      at staggered scales so the rim fringes faintly
      red-to-blue, as real glass does;
    - a specular map lights the rim from the surface's
      own normals, bright where the glass faces the light
      above, gone where it turns away.
   Chromium only: the SVG backdrop filter draws nothing
   in Safari/Firefox, so the lens is switched on by a
   Chromium brand check — never by @supports, which
   passes in browsers that render nothing — and every
   other browser keeps the frost layer in site.css. The
   maps are rebuilt only when the capsule changes size,
   never on scroll or movement. The bar's scrolled state
   itself stays with the pages' own scroll drivers. */
(function () {
  var capsule = document.querySelector('.nav-in');
  if (!capsule || !navigator.userAgentData ||
      !navigator.userAgentData.brands.some(function (b) { return b.brand === 'Chromium'; })) return;

  var NS = 'http://www.w3.org/2000/svg';
  var mk = function (tag, attrs) {
    var el = document.createElementNS(NS, tag);
    for (var k in attrs) el.setAttribute(k, attrs[k]);
    return el;
  };
  var svg = mk('svg', { width: '0', height: '0', 'aria-hidden': 'true' });
  svg.style.position = 'absolute';
  var filter = mk('filter', { id: 'neptune-lg', x: '0', y: '0', width: '100%', height: '100%', 'color-interpolation-filters': 'sRGB' });
  var feDispMap = mk('feImage', { preserveAspectRatio: 'none', result: 'dispmap' });
  var feSpecMap = mk('feImage', { preserveAspectRatio: 'none', result: 'specmap' });
  filter.appendChild(feDispMap); filter.appendChild(feSpecMap);
  filter.appendChild(mk('feGaussianBlur', { in: 'SourceGraphic', stdDeviation: '0.4', result: 'soft' }));
  // Chromatic passes: one displacement per channel,
  // the outer channels bent a breath wider/narrower.
  var pass = function (scale, matrix, aRow, out) {
    filter.appendChild(mk('feDisplacementMap', { in: 'soft', in2: 'dispmap', scale: scale, xChannelSelector: 'R', yChannelSelector: 'G', result: out + '0' }));
    filter.appendChild(mk('feColorMatrix', { in: out + '0', type: 'matrix', values: matrix + aRow, result: out }));
  };
  // Every pass keeps the backdrop's alpha: SVG colours
  // are premultiplied, so a pass that zeroes alpha has
  // its colour clamped away with it. With alpha intact,
  // screen-blending the passes is exact addition,
  // channel by channel.
  pass('59', '1 0 0 0 0  0 0 0 0 0  0 0 0 0 0 ', ' 0 0 0 0 1', 'dR');
  pass('55', '0 0 0 0 0  0 1 0 0 0  0 0 0 0 0 ', ' 0 0 0 0 1', 'dG');
  pass('51', '0 0 0 0 0  0 0 0 0 0  0 0 1 0 0 ', ' 0 0 0 0 1', 'dB');
  filter.appendChild(mk('feBlend', { in: 'dR', in2: 'dG', mode: 'screen', result: 'rg' }));
  filter.appendChild(mk('feBlend', { in: 'rg', in2: 'dB', mode: 'screen', result: 'bent' }));
  filter.appendChild(mk('feColorMatrix', { in: 'bent', type: 'saturate', values: '1.5', result: 'sat' }));
  // No frost in the lens: the glass stays clear through
  // its centre as well as its rim — the blur lives only
  // in the fallback layer other browsers get. The
  // specular map screens its light over the bent image.
  filter.appendChild(mk('feBlend', { in: 'sat', in2: 'specmap', mode: 'screen' }));
  svg.appendChild(filter);
  document.body.appendChild(svg);

  // The rim's bend strength, from the squircle profile's
  // slope run through Snell's law and normalised to its
  // own peak: 1 at the rim itself, 0 where the bezel
  // meets the flat centre.
  var SAMPLES = 256;
  var bend = new Float32Array(SAMPLES + 1);
  (function () {
    var height = function (u) { return Math.pow(1 - Math.pow(1 - u, 4), 0.25); };
    var raw = new Float32Array(SAMPLES + 1), peak = 0, i, slope, th;
    for (i = 0; i <= SAMPLES; i++) {
      var u = i / SAMPLES;
      slope = (height(Math.min(1, u + 1 / SAMPLES)) - height(u)) * SAMPLES;
      if (slope > 4) slope = 4;
      th = Math.atan(slope);
      raw[i] = Math.tan(th - Math.asin(Math.sin(th) / 1.5));
      if (raw[i] > peak) peak = raw[i];
    }
    for (i = 0; i <= SAMPLES; i++) bend[i] = peak ? raw[i] / peak : 0;
  })();

  var sdf = function (px, py, hw, hh, r) {
    var qx = Math.abs(px) - (hw - r), qy = Math.abs(py) - (hh - r);
    var ax = Math.max(qx, 0), ay = Math.max(qy, 0);
    return Math.sqrt(ax * ax + ay * ay) + Math.min(Math.max(qx, qy), 0) - r;
  };

  // One pass over the pixels writes both maps: the SDF
  // and its gradient are shared work.
  var buildMaps = function (w, h) {
    var mkCanvas = function () {
      var cv = document.createElement('canvas');
      cv.width = w; cv.height = h;
      return [cv, cv.getContext('2d')];
    };
    var dC = mkCanvas(), sC = mkCanvas();
    var dImg = dC[1].createImageData(w, h), sImg = sC[1].createImageData(w, h);
    var dD = dImg.data, sD = sImg.data;
    var hw = w / 2, hh = h / 2, radius = hh, bezel = 20;
    // The light hangs above, a touch to the left.
    var lx = -0.330, ly = -0.944;
    for (var y = 0; y < h; y++) {
      for (var x = 0; x < w; x++) {
        var idx = (y * w + x) * 4;
        var px = x + 0.5 - hw, py = y + 0.5 - hh;
        var d = -sdf(px, py, hw, hh, radius);
        var rC = 128, gC = 128, spec = 0;
        if (d > 0) {
          if (d < bezel) {
            var gx = sdf(px + 1, py, hw, hh, radius) - sdf(px - 1, py, hw, hh, radius);
            var gy = sdf(px, py + 1, hw, hh, radius) - sdf(px, py - 1, hw, hh, radius);
            var gl = Math.sqrt(gx * gx + gy * gy) || 1;
            var nx = gx / gl, ny = gy / gl;
            var mag = bend[Math.round((d / bezel) * SAMPLES)];
            rC = Math.round(128 - nx * mag * 127);
            gC = Math.round(128 - ny * mag * 127);
            var facing = nx * lx + ny * ly;
            if (facing > 0) spec = Math.pow(facing, 1.5) * mag;
          }
        }
        dD[idx] = rC; dD[idx + 1] = gC; dD[idx + 2] = 128; dD[idx + 3] = 255;
        var sv = Math.round(spec * 0.5 * 255);
        sD[idx] = sv; sD[idx + 1] = sv; sD[idx + 2] = sv; sD[idx + 3] = 255;
      }
    }
    dC[1].putImageData(dImg, 0, 0); sC[1].putImageData(sImg, 0, 0);
    var put = function (fe, cv) {
      fe.setAttribute('href', cv.toDataURL());
      fe.setAttribute('width', w);
      fe.setAttribute('height', h);
    };
    put(feDispMap, dC[0]); put(feSpecMap, sC[0]);
  };

  var mapW = 0, mapH = 0, mapTimer = null;
  var fitGlass = function () {
    var w = Math.round(capsule.clientWidth), h = Math.round(capsule.clientHeight);
    if (!w || !h || (w === mapW && h === mapH)) return;
    mapW = w; mapH = h;
    buildMaps(w, h);
    capsule.classList.add('lg-on');
  };
  fitGlass();
  if (document.fonts && document.fonts.ready) document.fonts.ready.then(fitGlass);
  if (window.ResizeObserver) new ResizeObserver(function () {
    clearTimeout(mapTimer);
    mapTimer = setTimeout(fitGlass, 150);
  }).observe(capsule);
})();
