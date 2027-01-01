/* The header on every page: the glass wakes once the page has moved, and on a phone or a
   narrow window the links sit in a menu under the bar. */
(function () {
  var nav = document.getElementById('nav');
  if (!nav) return;
  function onScroll() { nav.classList.toggle('scrolled', scrollY > 8); }
  addEventListener('scroll', onScroll, { passive: true });
  onScroll();

  var btn = document.getElementById('menuBtn'), menu = document.getElementById('menu');
  if (!btn || !menu) return;
  btn.hidden = false;
  function set(open) {
    menu.hidden = !open;
    nav.classList.toggle('open', open);
    btn.setAttribute('aria-expanded', String(open));
    btn.setAttribute('aria-label', open ? 'Close the menu' : 'Menu');
  }
  btn.addEventListener('click', function () { set(menu.hidden); });
  menu.addEventListener('click', function (e) { if (e.target.closest('a')) set(false); });
  document.addEventListener('pointerdown', function (e) { if (!menu.hidden && !nav.contains(e.target)) set(false); });
  document.addEventListener('keydown', function (e) { if (e.key === 'Escape' && !menu.hidden) { set(false); btn.focus(); } });
  nav.addEventListener('focusout', function (e) { if (!menu.hidden && e.relatedTarget && !nav.contains(e.relatedTarget)) set(false); });
  // Wide enough for the links in the bar again: the menu has nothing left to do.
  matchMedia('(min-width: 881px)').addEventListener('change', function (e) { if (e.matches) set(false); });
})();
