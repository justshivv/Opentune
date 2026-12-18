# Third-party notices

NepTune is licensed under the GNU General Public License v3.0 (see
[LICENSE](LICENSE)). It includes or uses the following code, libraries,
fonts and data, under their own licences.

The optional Echo motion effects are adapted from [Echo Music](https://github.com/EchoMusicApp/Echo-Music/tree/a31a72bd958f7cdc128db17d2ea6ae90c3489aa1),
by the Echo Music contributors, under GPLv3. The sources are
`ui/player/MiniPlayer.kt` (animated glow and wavy play button) and
`ui/component/BottomSheet.kt` (soft spring), under
`app/src/main/kotlin/com/music/echo/` at that revision.
NepTune adapts these in `ui/player/EchoMotion.kt`, `PlayerButtons.kt`
and `ui/PageMotion.kt`, with its own palette, pause/lifecycle
handling and reduced-motion behavior. See [Echo motion](docs/echo-motion.md).

The earlier community lossless integration was adapted from
[Spotui](https://github.com/Spotui/Spotui/tree/main/app/src/main/java/com/music/spotui/lossless)
under GPLv3, with Qobuz relay protocol references from
[Meld](https://github.com/FrancescoGrazioso/Meld) (Metrolist Project, GPLv3).
Its fixed provider registry, relay and SpotiFLAC verification implementation have
been removed; FLAC validation and rendition-cache behavior remain in `data/lossless/`.

The HTTP add-on client in `data/addons/` implements the documented
[BitChord add-on protocol](https://bitchord.kushagrasingh.in/docs), informed by
[BitChord's source](https://github.com/kushagrasinghx/BitChord) under GPLv3.
NepTune supplies its own settings, persistence, strict catalog matching,
transport validation and ordered lookup integration. No executable extension
packages are bundled.

The JioSaavn URL decoding and
conditional 320 kbps rendition selection follow
[BitChord's JioSaavnService](https://github.com/kushagrasinghx/BitChord/blob/main/app/src/main/java/com/music/bitchord/data/jiosaavn/JioSaavnService.kt)
(GPLv3). NepTune adds conservative catalog matching and byte/size verification.

The Innertube client, response parser and YouTube stream resolver under
`data/innertube/` are adapted from
[BitChord](https://github.com/kushagrasinghx/BitChord), used under its
GPLv3 license. The InnerTubeX glue and the PoToken WebView
(`data/innertube/InnerTubeXResolver.kt`, `data/innertube/potoken/`,
`assets/po_token.html`) also come from BitChord; the PoToken code follows
NewPipe's design. [InnerTubeX](https://github.com/MetrolistGroup/innertubex)
by MetrolistGroup, its JavaScript interpreter
[quackjs](https://github.com/MetrolistGroup/quackjs) and
[NewPipeExtractor](https://github.com/TeamNewPipe/NewPipeExtractor)
are used as libraries under GPLv3. Liquid Glass uses Kyant's
[backdrop](https://github.com/Kyant0/AndroidLiquidGlass) library, and
frosted glass uses [Haze](https://github.com/chrisbanes/haze). The
[Outfit](https://github.com/Outfitio/Outfit-Fonts) font is used under the
SIL Open Font License 1.1 (`third_party/outfit/OFL.txt`). Album covers
come from the [Cover Art Archive](https://coverartarchive.org) through
[MusicBrainz](https://musicbrainz.org), and recommendations from
[ListenBrainz](https://listenbrainz.org), all run by the MetaBrainz
Foundation. Headphone corrections come from
[AutoEq](https://github.com/jaakkopasanen/AutoEq) by Jaakko Pasanen (MIT).
Skip segments come from [SponsorBlock](https://sponsor.ajay.app) (data
under CC BY-NC-SA 4.0), and radio stations from the
[Radio Browser](https://www.radio-browser.info) community directory.
The QR code on a Listen together invite is made with
[ZXing](https://github.com/zxing/zxing) (`com.google.zxing:core`), by the
ZXing authors, under the Apache License 2.0.
On computers, YouTube's Opus stream and other formats are decoded by
[FFmpeg](https://ffmpeg.org) (LGPL 2.1 or later), through Bytedeco's
[JavaCV](https://github.com/bytedeco/javacv) and
[JavaCPP Presets](https://github.com/bytedeco/javacpp-presets) (Apache
License 2.0 and GPLv2 with the Classpath exception).
On Android, Dolby Digital and Dolby Digital Plus are decoded, where the
phone has no decoder of its own, by [FFmpeg](https://ffmpeg.org) 7.1.1
(LGPL 2.1 or later, built with only its AC-3 and E-AC-3 decoders) through
the audio classes and JNI glue of Media3's FFmpeg decoder module (Apache
License 2.0). How it is built is in `third_party/ffmpeg-dolby`.

## TDLib

The phone app's Telegram music source runs on [TDLib](https://github.com/tdlib/td)
1.8.70 (commit `23383aef218a3123f02b744bfa91bde21056a814`), Telegram's
client library, by Aliaksei Levin and Arseny Smirnov, under the Boost
Software License 1.0. It is built from that commit by
`third_party/tdlib/build-android.sh` into `libtdjsonjava.so`, TDLib's JSON
interface over JNI; TDLib's own `JsonClient.java` from the same commit is
in `third_party/tdlib/java`. The library statically links
[OpenSSL](https://www.openssl.org) 3.5.9 (tag `openssl-3.5.9`, commit
`45e844fa2a14ec92d146bd8f5778ac130b6625fb`), built from source by the same
script, under the Apache License 2.0, and TDLib's copy of
[SQLite](https://sqlite.org) (public domain) with
[SQLCipher](https://www.zetetic.net/sqlcipher/)'s encryption (Copyright (c)
2008, Zetetic LLC, BSD-3-Clause). Where each comes from and how it is
checked is in `third_party/tdlib/README.md`.

> Boost Software License - Version 1.0 - August 17th, 2003
>
> Permission is hereby granted, free of charge, to any person or organization
> obtaining a copy of the software and accompanying documentation covered by
> this license (the "Software") to use, reproduce, display, distribute,
> execute, and transmit the Software, and to prepare derivative works of the
> Software, and to permit third-parties to whom the Software is furnished to
> do so, all subject to the following:
>
> The copyright notices in the Software and this entire statement, including
> the above license grant, this restriction and the following disclaimer,
> must be included in all copies of the Software, in whole or in part, and
> all derivative works of the Software, unless such copies or derivative
> works are solely in the form of machine-executable object code generated by
> a source language processor.
>
> THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
> IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
> FITNESS FOR A PARTICULAR PURPOSE, TITLE AND NON-INFRINGEMENT. IN NO EVENT
> SHALL THE COPYRIGHT HOLDERS OR ANYONE DISTRIBUTING THE SOFTWARE BE LIABLE
> FOR ANY DAMAGES OR OTHER LIABILITY, WHETHER IN CONTRACT, TORT OR OTHERWISE,
> ARISING FROM, OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER
> DEALINGS IN THE SOFTWARE.

SQLCipher's licence, as TDLib carries it (`sqlite/sqlite/LICENSE`):

> Copyright (c) 2008, ZETETIC LLC
> All rights reserved.
>
> Redistribution and use in source and binary forms, with or without
> modification, are permitted provided that the following conditions are met:
>     * Redistributions of source code must retain the above copyright
>       notice, this list of conditions and the following disclaimer.
>     * Redistributions in binary form must reproduce the above copyright
>       notice, this list of conditions and the following disclaimer in the
>       documentation and/or other materials provided with the distribution.
>     * Neither the name of the ZETETIC LLC nor the
>       names of its contributors may be used to endorse or promote products
>       derived from this software without specific prior written permission.
>
> THIS SOFTWARE IS PROVIDED BY ZETETIC LLC ''AS IS'' AND ANY
> EXPRESS OR IMPLIED WARRANTIES, INCLUDING, BUT NOT LIMITED TO, THE IMPLIED
> WARRANTIES OF MERCHANTABILITY AND FITNESS FOR A PARTICULAR PURPOSE ARE
> DISCLAIMED. IN NO EVENT SHALL ZETETIC LLC BE LIABLE FOR ANY
> DIRECT, INDIRECT, INCIDENTAL, SPECIAL, EXEMPLARY, OR CONSEQUENTIAL DAMAGES
> (INCLUDING, BUT NOT LIMITED TO, PROCUREMENT OF SUBSTITUTE GOODS OR SERVICES;
> LOSS OF USE, DATA, OR PROFITS; OR BUSINESS INTERRUPTION) HOWEVER CAUSED AND
> ON ANY THEORY OF LIABILITY, WHETHER IN CONTRACT, STRICT LIABILITY, OR TORT
> (INCLUDING NEGLIGENCE OR OTHERWISE) ARISING IN ANY WAY OUT OF THE USE OF THIS
> SOFTWARE, EVEN IF ADVISED OF THE POSSIBILITY OF SUCH DAMAGE.

## BitChord browser player and audio compatibility fixes

The `web/` preview adapts the existing React/WXT browser player from
[kushagrasinghx/BitChord](https://github.com/kushagrasinghx/BitChord), commit
`edc1e6f36febf71a118e649411d2fc21b70ead45`, licensed GPL-3.0. Its research notes
are preserved in `web/docs/`; NepTune branding, addon integration, host/path
restrictions and build configuration were added here. The original license
applies to the derived files; NepTune is also GPL-3.0.

`LosslessAudioPolicy` adapts BitChord's Samsung FLAC decoder exclusion and
STREAMINFO measurement approach from `AudioOutputPolicy.kt` and
`PlaybackService.kt` at the same commit. It excludes affected Samsung vendor
FLAC decoders and reads actual FLAC metadata rather than treating float PCM
as proof of a hi-res master. `TrackMatcher` (in `core/.../data/lossless`)
is BitChord's `TrackMatcher.kt` from commit
`acf219a7e4a7f52f026d4336d5c7ac5cf7bfafcc`, with catalogue rows as its own
`Candidate` type and only the helpers NepTune uses kept: it decides which
add-on search rows are the song being played, and what to search for. No
proprietary SF Pro font files are bundled in
the browser preview; it uses DM Sans and system fallbacks.

## Material Symbols icons

The settings icons are Google's [Material Symbols](https://fonts.google.com/icons)
in the Rounded style, licensed under the Apache License 2.0. In the app they
are the `symbol_*` vector drawables, listed in `ui/theme/AppIcons.kt`.

## Lucide icons

The desktop app's icons (`desktop/src/main/kotlin/com/opentune/desktop/Glyphs.kt`) are
paths from [Lucide](https://lucide.dev) 0.460.0, only the ones the app uses, drawn at a
slightly lighter stroke. Lucide is released under the ISC License:

```
ISC License

Copyright (c) for portions of Lucide are held by Cole Bemis 2013-2022 as part of Feather (MIT).
All other copyright (c) for Lucide are held by Lucide Contributors 2022.

Permission to use, copy, modify, and/or distribute this software for any
purpose with or without fee is hereby granted, provided that the above
copyright notice and this permission notice appear in all copies.

THE SOFTWARE IS PROVIDED "AS IS" AND THE AUTHOR DISCLAIMS ALL WARRANTIES
WITH REGARD TO THIS SOFTWARE INCLUDING ALL IMPLIED WARRANTIES OF
MERCHANTABILITY AND FITNESS. IN NO EVENT SHALL THE AUTHOR BE LIABLE FOR
ANY SPECIAL, DIRECT, INDIRECT, OR CONSEQUENTIAL DAMAGES OR ANY DAMAGES
WHATSOEVER RESULTING FROM LOSS OF USE, DATA OR PROFITS, WHETHER IN AN
ACTION OF CONTRACT, NEGLIGENCE OR OTHER TORTIOUS ACTION, ARISING OUT OF
OR IN CONNECTION WITH THE USE OR PERFORMANCE OF THIS SOFTWARE.
```

The Feather icons Lucide grew from are MIT licensed (Copyright (c) 2013-2023 Cole Bemis).

## Simple Icons

The music service marks in the song sheet's "Also available on" (`ic_apple_music`,
`ic_tidal`, `ic_amazon_music`, `ic_soundcloud`, `ic_youtube_music`) are paths from
[Simple Icons](https://simpleicons.org), released under CC0 1.0. The marks
themselves are their owners' trademarks and are used only to link to the song there.

## Post-quantum key exchange

Connect's invites and Listen Together's admission add ML-KEM-768 (FIPS 203) to their
P-256 or secp256k1 ECDH:

| Library | Where | Licence |
|---|---|---|
| [Bouncy Castle](https://www.bouncycastle.org/) `bcprov-jdk18on` 1.87 | the Android, TV, watch and desktop apps (`shared`); its checksum is verified in `gradle/verification-metadata.xml` | MIT (Bouncy Castle Licence) |
| [@noble/post-quantum](https://github.com/paulmillr/noble-post-quantum) 0.7.1, with @noble/hashes, @noble/curves and @noble/ciphers | the web player | MIT |

## Desktop app libraries

The desktop app bundles these libraries, each under its own licence:

| Library | Use | Licence |
|---|---|---|
| [JNA](https://github.com/java-native-access/jna) and JNA Platform | window frame, Windows data protection, macOS Keychain and libsecret calls | Apache 2.0 or LGPL 2.1 |
| [miniaudio](https://github.com/mackron/miniaudio) 0.11.26, in `third_party/miniaudio` | the sound output (`desktop/native/otaudio.c`) | Public domain (Unlicense) or MIT No Attribution |
| [dbus-java](https://github.com/hypfvieh/dbus-java) | MPRIS on Linux | MIT |
| [SLF4J](https://www.slf4j.org/) API and simple logger | library logging into `desktop.log` | MIT |
| [FFmpeg](https://ffmpeg.org/) through [JavaCPP Presets](https://github.com/bytedeco/javacpp-presets) | decoding | FFmpeg: LGPL 3 or later as built (`--enable-version3`, without the GPL parts). JavaCPP and JavaCV: Apache 2.0 or GPL 2 with the Classpath exception |
| [jFLAC](https://github.com/nguillaumin/jflac) | FLAC decoding for bit-perfect playback | LGPL 2.1 |
| [sqlite-jdbc](https://github.com/xerial/sqlite-jdbc) | the local library | Apache 2.0 |
| [GraalJS](https://github.com/oracle/graaljs) | running YouTube's player script | Universal Permissive License 1.0 and MIT |
| [Rhino](https://github.com/mozilla/rhino) | the same, where GraalJS can't start | MPL 2.0 |
| [jsoup](https://jsoup.org/) | HTML parsing | MIT |
| [JSON-java](https://github.com/stleary/JSON-java) | JSON | Public domain |
| [Haze](https://github.com/chrisbanes/haze) | frosted glass | Apache 2.0 |
| [MaterialKolor](https://github.com/jordond/MaterialKolor) | colour schemes from cover art | MIT |
| [Coil](https://github.com/coil-kt/coil) | images | Apache 2.0 |
