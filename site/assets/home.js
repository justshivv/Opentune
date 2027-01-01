// The home page's live parts: the hero's player, the header, the latest release and its downloads,
// the star count and the iPhone build. Everything here enhances a page that already
// reads fine without it; reveals are CSS-only (site.css).
(() => {
  const $ = (id) => document.getElementById(id);

  /* The hero's player: a few songs in turn, the hero taking each cover's colours as the
     app does. It runs by itself while it's on screen (not with reduced motion), and the
     three buttons work. The first song is in the page already, so it reads without this. */
  (() => {
    const np = $("np"), hero = $("hero");
    if (!np || !hero) return;
    // Made-up songs, with artwork drawn for this page.
    const SONGS = [
      { id: "dunes", t: "Low Sun", a: "Ona Verrel", alt: "The cover of Low Sun: a pale sun going down behind red dunes", c: ["#b3402c", "#ff9a52", "#4a1430"], at: 64, q: "Hi-Res Lossless · 24-bit/48 kHz", hr: 1 },
      { id: "ferry", t: "Last Ferry Out", a: "Halcyon Wick", alt: "The cover of Last Ferry Out: a lit ferry crossing a moonlit sea", c: ["#14507f", "#7fb4dc", "#08223c"], at: 58, q: "Lossless · 16-bit/44.1 kHz" },
      { id: "marigold", t: "Marigold Road", a: "Tara Ninth", alt: "The cover of Marigold Road: strings of orange and yellow marigolds", c: ["#a3173f", "#ff9a1f", "#4a0a26"], at: 47, q: "Lossless · 16-bit/44.1 kHz" },
      { id: "glass", t: "Glasshouse", a: "Juno Ashgrove", alt: "The cover of Glasshouse: leaves cut from green and orange paper", c: ["#2f7d58", "#c9d98a", "#0e2a22"], at: 92, q: "Hi-Res Lossless · 24-bit/48 kHz", hr: 1 },
      { id: "moons", t: "Paper Moons", a: "Low Orbit Choir", alt: "The cover of Paper Moons: the moon's phases around rings of violet paper", c: ["#5b3fc0", "#b79bf5", "#1f1350"], at: 31, q: "Lossless · 16-bit/44.1 kHz" },
      { id: "kites", t: "Let It Climb", a: "The Kite Hours", alt: "The cover of Let It Climb: bright kites in a blue sky", c: ["#1c86c9", "#ffce3a", "#0c4a78"], at: 75, q: "Hi-Res Lossless · 24-bit/48 kHz", hr: 1 },
    ];
    const LENGTH = 200, EVERY = 4800;
    const art = $("np-art"), title = $("np-title"), artist = $("np-artist"), fill = $("np-fill"), now = $("np-now"), left = $("np-left"), play = $("np-play");
    
    const covers = [art.querySelector("img")];
    const clock = (s) => Math.floor(s / 60) + ":" + String(Math.floor(s % 60)).padStart(2, "0");
    const still = matchMedia("(prefers-reduced-motion: reduce)").matches;
    let at = 0, pos = SONGS[0].at, playing = !still, seen = true, timer = 0, swap = 0;
    const cover = (i) => {
      if (!covers[i]) {
        const img = new Image(560, 560);
        img.alt = SONGS[i].alt;
        img.decoding = "async";
        img.src = "img/covers/" + SONGS[i].id + ".webp";
        art.appendChild(img);
        covers[i] = img;
      }
      return covers[i];
    };
    const paint = () => {
      fill.style.width = (pos / LENGTH) * 100 + "%";
      now.textContent = clock(pos);
      left.textContent = "-" + clock(LENGTH - pos);
    };
    function show(i) {
      at = (i + SONGS.length) % SONGS.length;
      const song = SONGS[at], img = cover(at);
      const light = () => {
        covers.forEach((c) => c && c.classList.toggle("on", c === img));
        song.c.forEach((c, n) => hero.style.setProperty("--c" + (n + 1), c));
      };
      // The colours follow the cover, so they wait for it.
      if (img.complete) light(); else img.addEventListener("load", light, { once: true });
      np.classList.add("swap");
      clearTimeout(swap);
      swap = setTimeout(() => { title.textContent = song.t; artist.textContent = song.a; np.querySelectorAll(".np-q-text").forEach((el) => { el.textContent = song.q; }); np.classList.toggle("hires", !!song.hr); np.classList.remove("swap");
        // The shine starts over with the song: a fresh copy
        // of its window restarts its pass from rest, so the
        // sweep never lands mid-word on a change.
        const sh = np.querySelector(".np-q-shine");
        if (sh) sh.replaceWith(sh.cloneNode(true));
      }, 160);
      pos = song.at;
        paint();
      cover((at + 1) % SONGS.length);
    }
    const schedule = () => {
      clearInterval(timer);
      if (!playing || !seen) return;
      let ticks = 0;
      timer = setInterval(() => {
        pos = Math.min(LENGTH, pos + 1);
        paint();
        if (++ticks * 1000 >= EVERY) { show(at + 1); ticks = 0; }
      }, 1000);
    };
    $("np-next").addEventListener("click", () => { show(at + 1); schedule(); });
    $("np-prev").addEventListener("click", () => { show(at - 1); schedule(); });
    play.addEventListener("click", () => {
      playing = !playing;
      np.classList.toggle("paused", !playing);
      play.setAttribute("aria-label", playing ? "Pause the preview" : "Play the preview");
      schedule();
    });
    if (still) { np.classList.add("paused"); play.setAttribute("aria-label", "Play the preview"); }
    if ("IntersectionObserver" in window) new IntersectionObserver(([e]) => { seen = e.isIntersecting; schedule(); }).observe(np);
    document.addEventListener("visibilitychange", () => { seen = !document.hidden; schedule(); });
    paint();
    schedule();
  })();

  /* The lyrics can be stopped: they loop for as long as the page is open. */
  const lyricsBtn = $("lyricsBtn");
  if (lyricsBtn) lyricsBtn.addEventListener("click", () => {
    const paused = lyricsBtn.parentElement.classList.toggle("paused");
    lyricsBtn.setAttribute("aria-pressed", String(paused));
    lyricsBtn.lastElementChild.textContent = paused ? "Play the lyrics" : "Pause the lyrics";
  });

  /* The download buttons name the device the page is open on. What the browser can't tell for
     certain (a Mac's chip, outside Chromium) goes to that device's row, where both builds are. */
  const DEVICES = {
    android: { label: "Download for Android", row: "download", file: "arm64" },
    tv: { label: "Get it for your TV", row: "get-tv" },
    windows: { label: "Download for Windows", row: "get-computer", file: "windows" },
    mac: { label: "Get it for Mac", row: "get-computer" },
    linux: { label: "Get it for Linux", row: "get-computer" },
    iphone: { label: "Get it for iPhone", row: "get-iphone" },
    ipad: { label: "Get it for iPad", row: "get-iphone" },
  };
  const device = (() => {
    const ua = navigator.userAgent, platform = navigator.platform || "";
    if (/Android TV|GoogleTV|Google TV|BRAVIA|\bAFT\w/i.test(ua)) return "tv";
    if (/Android/i.test(ua)) return "android";
    if (/iPhone|iPod/.test(ua)) return "iphone";
    // An iPad says it's a Mac, but a Mac has no touch screen.
    if (/iPad/.test(ua) || (platform === "MacIntel" && navigator.maxTouchPoints > 1)) return "ipad";
    if (/CrOS/.test(ua)) return null;
    if (/Windows/.test(ua)) return "windows";
    if (/Macintosh/.test(ua)) return "mac";
    return /Linux|X11/.test(ua) ? "linux" : null;
  })();
  const get = device && { ...DEVICES[device] };
  const files = {};
  // A 32-bit phone can't install the 64-bit build.
  if (device === "android" && /armv7|i686/.test(navigator.platform || "")) get.file = "universal";
  function aimButtons() {
    if (!get) return;
    const file = get.file && files[get.file];
    document.querySelectorAll("[data-get-row]").forEach((a) => { a.href = "#" + get.row; });
    document.querySelectorAll("[data-get]").forEach((a) => {
      a.href = file ? file.browser_download_url : "#" + get.row;
      a.querySelector("[data-get-label]").textContent = get.label;
      const size = a.querySelector("[data-get-size]");
      if (size) { size.hidden = !(file && file.size); if (file && file.size) size.textContent = mb(file.size); }
    });
  }
  if (get) {
    const row = $(get.row);
    if (row && row.tagName === "LI") row.classList.add("yours");
    // The extension doesn't exist for phones and TVs, so the browser player can't be offered there.
    if (["android", "iphone", "ipad", "tv"].includes(device)) document.querySelectorAll("[data-browser]").forEach((a) => {
      a.href = "#everywhere";
      a.textContent = "Every device";
    });
    // Chromium can say which processor a computer has.
    const uad = navigator.userAgentData;
    if ((device === "mac" || device === "windows") && uad && uad.getHighEntropyValues) uad.getHighEntropyValues(["architecture"]).then(({ architecture }) => {
      if (!architecture) return;
      if (device === "mac") { get.file = architecture === "arm" ? "mac-arm" : "mac-intel"; get.label = "Download for Mac"; }
      else if (architecture === "arm") get.file = "windows-arm";
      aimButtons();
    }).catch(() => {});
  }

  /* Releases. releases.json is written next to this page each time the site deploys, and
     the site deploys after every release, so it names the newest build without an edit.
     GitHub's API is asked as well for download counts, when its hourly limit allows. */
  const LATEST_PAGE = "https://github.com/justshivv/Opentune/releases/latest";
  const esc = (s) => String(s).replace(/[&<>"]/g, (c) => ({ "&": "&amp;", "<": "&lt;", ">": "&gt;", '"': "&quot;" }[c]));
  const mb = (bytes) => (bytes / 1048576).toFixed(1) + " MB";
  const ago = (iso) => {
    const d = (Date.now() - new Date(iso)) / 864e5;
    return d < 1 ? "today" : d < 2 ? "yesterday" : d < 30 ? Math.floor(d) + " days ago" : d < 60 ? "a month ago" : Math.floor(d / 30) + " months ago";
  };
  // GitHub's generated notes end each line with "by @someone in <link>"; only the change is kept.
  const cleanNote = (l) => l.replace(/^[-*•] /, "").replace(/\*\*/g, "").replace(/\(?https?:\/\/\S+\)?/g, "")
    .replace(/\s+by\s+@[\w-]+(\s+in)?\s*$/i, "").replace(/\s+in\s*$/i, "").trim();
  const notesOf = (rel) => {
    if (Array.isArray(rel.highlights) && rel.highlights.length) return rel.highlights.map(cleanNote).filter(Boolean);
    return (rel.body || "").split("\n").map((l) => l.trim()).filter((l) => /^[-*•] /.test(l))
      .map(cleanNote).filter(Boolean).slice(0, 4);
  };
  // A release's files, by what each button offers. NepTune Classic is retired, so its files are passed over.
  const filesOf = (rel) => {
    const find = (...tests) => {
      for (const re of tests) {
        const a = (rel.assets || []).find((f) => !/^NepTune-Classic-/.test(f.name) && re.test(f.name));
        if (a) return a;
      }
      return null;
    };
    const universal = find(/universal\.apk$/);
    return {
      arm64: find(/arm64-v8a\.apk$/) || universal, universal, tv: find(/-TV-.*\.apk$/),
      windows: find(/-win-x64\.exe$/, /-win\.exe$/), "windows-arm": find(/-win-arm64\.exe$/, /-win\.exe$/),
      "mac-arm": find(/-mac-arm64\.dmg$/), "mac-intel": find(/-mac-x64\.dmg$/),
      linux: find(/-linux-x86_64\.AppImage$/, /\.AppImage$/), deb: find(/-linux-amd64\.deb$/),
    };
  };
  // The pill at the top: a few words for each release. One without a line here says "See what's new".
  const PILL = { "v1.2.0": "Connect and music videos" };

  function renderReleases(list, live) {
    const box = $("rel-list");
    box.textContent = "";
    list.slice(0, 1).forEach((rel, i) => {
      const apk = filesOf(rel).arm64;
      const url = apk && apk.browser_download_url;
      const notes = notesOf(rel);
      const when = new Date(rel.published_at);
      const dated = isNaN(when) ? "" : when.toLocaleDateString("en-GB", { day: "numeric", month: "short", year: "numeric" }) + " · " + ago(rel.published_at);
      const downloads = (rel.assets || []).filter((a) => /\.apk$/.test(a.name)).reduce((n, a) => n + (a.download_count || 0), 0);
      const row = document.createElement("article");
      row.className = "rel";
      row.innerHTML =
        '<div class="ver"><b>' + esc(rel.tag_name) + (i === 0 ? '<span class="new">Latest</span>' : "") + "</b>" + (dated ? "<small>" + dated + "</small>" : "") + "</div>" +
        '<div class="notes"><h3>' + esc(rel.name || rel.tag_name) + "</h3>" +
        (notes.length ? "<ul>" + notes.map((n) => "<li>" + esc(n) + "</li>").join("") + "</ul>" : '<p class="muted">The full notes are on GitHub.</p>') + "</div>" +
        '<div class="side">' + (url ? '<a class="btn" href="' + esc(url) + '">Android APK' + (apk.size ? ' <span class="sub">' + mb(apk.size) + "</span>" : "") + "</a>" : "") +
        (rel.html_url ? '<a href="' + esc(rel.html_url) + '">Release notes</a>' : "") +
        (live && downloads ? '<span class="muted">' + downloads.toLocaleString("en-US") + " downloads</span>" : "") + "</div>";
      box.appendChild(row);
    });

    const rel = list[0];
    Object.assign(files, filesOf(rel));
    $("ver-badge").textContent = rel.tag_name;
    $("ver-note").textContent = PILL[rel.tag_name] || "See what's new";
    const when = new Date(rel.published_at);
    $("android-version").textContent = rel.tag_name + (isNaN(when) ? "" : ", released " + ago(rel.published_at)) + ".";
    // Each button goes straight to its file, and says how big it is; without one, to the release's page.
    document.querySelectorAll("[data-file]").forEach((link) => {
      const a = files[link.dataset.file];
      link.href = a ? a.browser_download_url : (rel.html_url || LATEST_PAGE);
      let sub = link.querySelector(".sub");
      if (!sub) { sub = document.createElement("span"); sub.className = "sub"; link.append(" ", sub); }
      sub.textContent = a && a.size ? mb(a.size) : "";
      sub.hidden = !(a && a.size);
    });
    aimButtons();
    $("rel-intro").textContent = "The newest of " + list.length + (list.length === 1 ? " published build" : " published builds") + ", straight from GitHub Releases.";
    $("rel-source").innerHTML = (live ? "Read live from GitHub." : "As of this site's last update, which follows every release.") +
      ' <a href="https://github.com/justshivv/Opentune/releases">See every release on GitHub</a>';
  }

  aimButtons();

  const published = (list) => (Array.isArray(list) ? list.filter((r) => !r.draft && !r.prerelease) : []);
  const getJson = (url, opts) => fetch(url, opts).then((r) => (r.ok ? r.json() : Promise.reject(r.status)));
  let shown = false;
  getJson("releases.json", { cache: "no-cache" }).then(published)
    .then((list) => { if (list.length) { renderReleases(list, false); shown = true; } })
    .catch(() => {})
    .then(() => getJson("https://api.github.com/repos/justshivv/Opentune/releases?per_page=10"))
    .then(published)
    .then((list) => { if (list.length) { renderReleases(list, true); shown = true; } })
    .catch(() => {})
    .then(() => {
      if (shown) return;
      $("rel-source").innerHTML = 'Couldn\'t load the list just now. <a href="https://github.com/justshivv/Opentune/releases">See every release on GitHub</a>.';
    });

  getJson("https://api.github.com/repos/justshivv/Opentune")
    .then((repo) => {
      if (!(repo.stargazers_count > 0)) return;
      const s = $("stars");
      s.textContent = "★ " + repo.stargazers_count.toLocaleString("en-US");
      s.hidden = false;
    }).catch(() => {});

  // ios/source.json is written at deploy time once an iPhone build exists.
  getJson("ios/source.json", { cache: "no-cache" }).then((src) => {
    const v = src && src.apps && src.apps[0] && src.apps[0].versions && src.apps[0].versions[0];
    if (!v || !v.version) return;
    $("ios-ver").textContent = "Current build " + v.version + (v.size ? " · " + mb(v.size) : "") + " · iOS " + String(v.minOSVersion || "16.0").replace(/\.0$/, "") + " or newer.";
  }).catch(() => {});

})();
