#!/usr/bin/env python3
"""Generate the release settings catalog from app sources.

Parses SettingsLayout.kt (pages/groups/order), SettingsScreen.kt
(Entry titles, search words, row kind, row summary, slider range)
and AppSettings.kt (choice enums). Fails loudly on any setting it
cannot classify, so a release never ships a partial catalog.
"""
import json, re, sys
from pathlib import Path

ROOT = Path(sys.argv[1] if len(sys.argv) > 1 else ".")
VERSION = sys.argv[2] if len(sys.argv) > 2 else "unknown"
LAYOUT = (ROOT / "app/src/main/java/com/opentune/ui/settings/SettingsLayout.kt").read_text()
SCREEN = (ROOT / "app/src/main/java/com/opentune/ui/settings/SettingsScreen.kt").read_text()
SETTINGS = (ROOT / "core/src/main/java/com/opentune/data/settings/AppSettings.kt").read_text()

# Choice settings whose options are an enum in AppSettings.kt.
CHOICE_ENUM = {
    "Remix": "RemixPreset", "Crossfeed": "CrossfeedChoice",
    "ReplayGain & preamp": "ReplayGainChoice",
    "Effects performance": "EffectsQuality",
    "Behind the title and controls": "CanvasLook",
    "Media notification buttons": "NotificationControls",
    "Volume level": "VolumeLevel", "Data saver": "DataSaver",
    "Preload whole lossless songs": "LosslessPreload",
    "Tempo match": "TempoMatch", "On Wi-Fi": "AudioQuality",
    "On mobile data": "AudioQuality", "Player layout": "PlayerStyle",
    "Player background": "PlayerBackground", "Theme": "ThemeMode",
    "Palette style": "PaletteStyleOption",
    "Automix performance": "AutomixPerformance",
    "Performance profile": "PerformanceProfile",
    "Bit-perfect output": "BitPerfectOutput",
    "Lyrics animation": "LyricsAnimation",
    "Lyrics alignment": "LyricsAlign", "Glass style": "GlassStyle",
    "Sheet style": "SheetStyle", "Page layout": "PageLayout",
    "Page buttons": "PageButtons", "Choice menus": "ChoiceMenuStyle",
    "Dock animation": "DockMotion", "Dock lens": "DockLens",
    "Page transitions": "PageTransition",
    "Artist page shade": "ArtistShade",
    "Playlist page background": "ListBackground",
    "Song change": "CoverChange", "Seek bar thickness": "SeekbarThickness",
    "Seek bar handle": "SeekbarThumb", "Seek bar colour": "SeekbarColor",
    "Seek bar time": "SeekbarTime", "Recommendations": "Recommender",
    "Lyrics sources": "LyricsSource",
    "Audio details page": "SignalPathStyle",
    "Player buttons": "ControlStyle",
    "Download quality": "AudioQuality",
}
# Choice settings whose options are literal lists in the row.
CHOICE_LITERAL = {
    "Add-on quality": ["Auto", "Hi-Res", "FLAC", "High"],
    "Machine-made songs": ["Hide", "Mark", "Allow"],
    "Output precision": ["16-bit PCM", "32-bit float"],
    "Songs to preload": ["5", "10", "15", "20"],
    "Automix length": ["Auto", "4 s", "6 s", "8 s", "12 s"],
    "Playlists in Library": ["Tiles", "List"],
    'Video quality on Wi-Fi': ['Auto', '2160p', '1440p', '1080p', '720p', '480p', '360p', '240p', '144p'],
    'Video quality on mobile data': ['Auto', '2160p', '1440p', '1080p', '720p', '480p', '360p', '240p', '144p'],
    'SponsorBlock categories': ['Non-music sections', 'Sponsors', 'Self-promotion', 'Subscribe and like reminders', 'Intros', 'Endcards and credits', 'Previews and recaps', 'Filler and jokes'],
    'Fonts & readability': ['System sans', 'Outfit', 'Serif', 'Monospace', 'Imported font'],
    'App language': ['System language', 'Español', 'Français', 'Deutsch', 'Português', 'Bahasa Indonesia', 'العربية', 'বাংলা', 'தமிழ்', 'English', 'हिन्दी', 'ਪੰਜਾਬੀ', 'తెలుగు', 'मराठी', 'ગુજરાતી', 'ಕನ್ನಡ', 'മലയാളം', 'اردو', 'Русский', '日本語', '한국어', '简体中文', 'Türkçe', 'Italiano', 'Tiếng Việt', 'Polski', 'Nederlands', 'ไทย', 'فارسی', 'Українська', 'Bahasa Melayu', 'Svenska', 'Ελληνικά', 'Čeština', 'Română', 'Magyar', '繁體中文'],
    'App icon': ['Classic', 'Midnight', 'Pearl', 'Sunset', 'Ocean', 'Aurora', 'Gold', 'Neon'],
    'Stream downloaded songs': ['Never', 'On Wi-Fi only', 'Whenever online'],
    'Sync listening history': ['This device', 'YouTube Music'],
}
# Choice settings whose options depend on the device or the
# member's own content; the reason ships instead of a guess.
CHOICE_NO_OPTIONS = {
    "High performance mode": "refresh rates depend on the device",
    "Accent color": "colour swatches, no named options in source",
    "Artist signatures": "options come from the member's artists",
}
# Sliders: title -> unit (range parsed from the row).
SLIDER_UNIT = {
    "Crossfade": "seconds", "Fade length": "seconds",
    "Cover corners": "dp", "Haptic feedback": "strength",
    "Lyrics text size": "percent of standard",
    "Smart download limit": "songs",
    "Smart download battery": "percent battery",
    "Song cache limit": "MB",
}
NAVIGATION = {"Audio sources", "Discord card", "Equalizer",
              "Downloaded songs", "Hidden songs and artists",
              "Followed artists", "Local music folder", "Replay",
              "Wrapped", "Contributors", "Card preview",
              "Design your card"}
ACTION = {"Sign out", "Clear song cache", "Clear playlist cache",
          "Clear image cache", "Delete downloaded updates",
          "Clear listening history", "Export data", "Import data",
          "Import a playlist", "Check for updates",
          "Show the welcome again", "Show tips again",
          "Export diagnostics", "Star on GitHub", "Source code",
          "Support NepTune", "NepTune community", "justshivv",
          "aerluc", "What's new", "YouTube Music account",
          "Spotify account", "Amazon Music", "Music server",
          "Music Assistant", "Telegram", "Show on Discord",
          "Last.fm scrobbling", "ListenBrainz"}

def enum_options(name):
    m = re.search(r"enum class " + name + r"\b[^{]*\{(.*?)\n\}", SETTINGS, re.S)
    if not m:
        raise SystemExit(f"enum not found: {name}")
    body = m.group(1).split(";")[0]
    opts = []
    for line in body.splitlines():
        line = line.strip()
        mm = re.match(r'\w+\("((?:[^"\\]|\\.)*)"(?:\s*,\s*"((?:[^"\\]|\\.)*)")?', line)
        if mm:
            opts.append({"label": mm.group(1), "summary": mm.group(2)})
    if not opts:
        raise SystemExit(f"enum has no labelled options: {name}")
    return opts

def categories():
    cats = []
    body = LAYOUT.split("SETTINGS_CATEGORIES = listOf(")[1].split("NESTED_PAGES")[0]
    chunks = body.split("SettingsCategory(")[1:]
    for chunk in chunks:
        head = re.match(r'\s*"([^"]+)",\s*"([^"]+)",\s*"([^"]*)"', chunk)
        if not head:
            continue
        key, title, summary = head.groups()
        groups = []
        for g in re.finditer(r'"([^"]+)" to listOf\(', chunk):
            rest = chunk[g.end():]
            end, in_q = 0, False
            while end < len(rest):
                if rest[end] == '"':
                    in_q = not in_q
                elif rest[end] == ")" and not in_q:
                    break
                end += 1
            titles = re.findall(r'"([^"]+)"', rest[:end])
            if titles:
                groups.append((g.group(1), titles))
        cats.append({"key": key, "title": title,
                     "summary": summary, "groups": groups})
    if not cats:
        raise SystemExit("no categories parsed")
    return cats

def entries():
    out = {}
    parts = re.split(r'Entry\("', SCREEN)[1:]
    for p in parts:
        title = p.split('"', 1)[0]
        kw = re.match(r'[^"]*",\s*"([^"]*)"', p)
        chunk = p[:4000]
        summary = None
        sm = re.search(r'summary = "((?:[^"\\]|\\.)*)"', chunk)
        if sm:
            summary = sm.group(1)
        else:
            # Dynamic summary (if/when/enum): the longest real
            # sentence inside the summary/detail expression is
            # its source description. Nothing outside it.
            expr = ""
            em = re.search(r'(?:summary|detail) = (.{0,900}?)(?:, icon|, beta|, trailing|, below|, enabled|\n\s*\))', chunk, re.S)
            if em:
                expr = em.group(1)
            lits = [x for x in re.findall(
                r'"((?:[^"\\]|\\.){25,})"', expr)
                if " " in x and "://" not in x and "{" not in x and "\n" not in x and "->" not in x and "::" not in x]
            if lits:
                summary = max(lits, key=len)
        # Exact alias: the row's own title when it differs
        # from the Entry title members search by.
        exact = []
        rm2 = re.search(
            r'(?:ToggleRow|NavRow|SettingRow|ServiceRow)\(\s*'
            r'(?:ServiceKind\.\w+,\s*)?"([^"]+)"', chunk)
        if rm2 and rm2.group(1) != title:
            exact = [rm2.group(1)]
        rng = None
        if "TRANSPORT_FADE_MIN_MS" in chunk:
            rng = [0.3, 3.0]
        rm = re.search(r'valueRange\s*=\s*([\d.]+)f\.\.([\d.]+)f', chunk)
        if rm:
            rng = [float(rm.group(1)), float(rm.group(2))]
        out[title] = {
            "keywords": kw.group(1).split() if kw else [],
            "exact": exact,
            "summary": summary, "range": rng,
            "toggle": "ToggleRow(" in chunk[:1200],
            "nav": "NavRow(" in chunk[:1200],
            "slider": "Slider(" in chunk,
        }
    return out

def slug(text):
    return re.sub(r"[^a-z0-9]+", "-", text.lower()).strip("-")

def main():
    cats, ents = categories(), entries()
    records, seen = [], set()
    for c in cats:
        records.append({
            "id": c["key"], "title": c["title"],
            "container": c["title"], "group": "",
            "path": ["Settings", c["title"]],
            "control": "container", "options": [],
            "range": None, "unit": None,
            "description": c["summary"] or None,
            "description_null_reason": None if c["summary"]
                else "no real description in source",
            "options_null_reason": None,
            "aliases": {"exact": [], "related": []}})
        for group, titles in c["groups"]:
            for title in titles:
                if title in seen:
                    raise SystemExit(f"named twice: {title}")
                seen.add(title)
                e = ents.get(title)
                if e is None:
                    raise SystemExit(f"place with no setting: {title}")
                if title in SLIDER_UNIT:
                    control = "slider"
                    if e["range"] is None:
                        raise SystemExit(f"slider range missing: {title}")
                elif title in CHOICE_ENUM or title in CHOICE_LITERAL or title in CHOICE_NO_OPTIONS:
                    control = "choice"
                elif title in NAVIGATION:
                    control = "navigation"
                elif title in ACTION:
                    control = "action"
                elif e["toggle"]:
                    control = "toggle"
                elif e["nav"]:
                    control = "navigation"
                else:
                    raise SystemExit(f"unclassified setting: {title}")
                options = []
                if title in CHOICE_ENUM:
                    options = enum_options(CHOICE_ENUM[title])
                elif title in CHOICE_LITERAL:
                    options = [{"label": x, "summary": None}
                               for x in CHOICE_LITERAL[title]]
                records.append({
                    "id": f"{c['key']}-{slug(title)}",
                    "title": title, "container": c["title"],
                    "group": group,
                    "path": ["Settings", c["title"], title],
                    "control": control, "options": options,
                    "range": e["range"] if control == "slider" else None,
                    "unit": SLIDER_UNIT.get(title),
                    "description": e["summary"],
                    "description_null_reason": None if e["summary"]
                        else "no real description in source",
                    "options_null_reason": CHOICE_NO_OPTIONS.get(title),
                    "aliases": {"exact": e["exact"],
                                "related": e["keywords"]}})
    missing = set(ents) - seen
    if missing:
        raise SystemExit(f"settings with no place: {sorted(missing)}")
    print(json.dumps({"app_version": VERSION, "records": records},
                     ensure_ascii=False, indent=1))

if __name__ == "__main__":
    main()
