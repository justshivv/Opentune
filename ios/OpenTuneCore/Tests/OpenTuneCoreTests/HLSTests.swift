import XCTest
@testable import OpenTuneCore

/** YouTube's HLS manifests, cut down to their shape: the song plays from its AAC-LC audio group alone. */
final class HLSTests: XCTestCase {
    let base = URL(string: "https://manifest.googlevideo.com/api/manifest/hls_variant/id/abc/file/index.m3u8")!
    let master = """
    #EXTM3U
    #EXT-X-INDEPENDENT-SEGMENTS
    #EXT-X-MEDIA:URI="https://manifest.googlevideo.com/api/manifest/hls_playlist/id/abc/itag/233/index.m3u8",TYPE=AUDIO,GROUP-ID="233",NAME="Default",DEFAULT=YES,AUTOSELECT=YES
    #EXT-X-MEDIA:URI="https://manifest.googlevideo.com/api/manifest/hls_playlist/id/abc/itag/234/index.m3u8",TYPE=AUDIO,GROUP-ID="234",NAME="Default",DEFAULT=YES,AUTOSELECT=YES
    #EXT-X-MEDIA:URI="https://manifest.googlevideo.com/api/timedtext/en.vtt",TYPE=SUBTITLES,GROUP-ID="vtt",LANGUAGE="en",NAME="English",DEFAULT=NO,AUTOSELECT=YES
    #EXT-X-STREAM-INF:BANDWIDTH=300694,CODECS="avc1.4D4015,mp4a.40.5",RESOLUTION=426x240,AUDIO="233",SUBTITLES="vtt"
    https://manifest.googlevideo.com/api/manifest/hls_playlist/id/abc/itag/229/index.m3u8
    #EXT-X-STREAM-INF:BANDWIDTH=385245,CODECS="avc1.4D4015,mp4a.40.2",RESOLUTION=426x240,AUDIO="234",SUBTITLES="vtt"
    https://manifest.googlevideo.com/api/manifest/hls_playlist/id/abc/itag/230/index.m3u8
    """

    func testTheAudioGroupsAreReadWithTheirCodecs() {
        let groups = HLS.audioGroups(master: master, base: base)
        XCTAssertEqual(groups.map(\.groupId), ["233", "234"])
        XCTAssertEqual(groups.map(\.codec), ["mp4a.40.5", "mp4a.40.2"])
    }

    func testAACLowComplexityIsChosen() {
        XCTAssertEqual(HLS.bestAudio(master: master, base: base)?.url.absoluteString,
                       "https://manifest.googlevideo.com/api/manifest/hls_playlist/id/abc/itag/234/index.m3u8")
    }

    func testAMediaPlaylistHasNoAudioGroupsAndListsItsSegments() {
        let media = """
        #EXTM3U
        #EXT-X-VERSION:3
        #EXT-X-TARGETDURATION:7
        #EXTINF:5.24,
        https://rr1---sn-x.googlevideo.com/videoplayback/id/abc/itag/234/sq/0/file/seg.ts
        #EXTINF:5.16,
        seg1.ts
        #EXT-X-ENDLIST
        """
        XCTAssertNil(HLS.bestAudio(master: media, base: base))
        let segments = HLS.segments(media: media, base: base)
        XCTAssertEqual(segments.count, 2)
        XCTAssertEqual(segments[1].absoluteString, "https://manifest.googlevideo.com/api/manifest/hls_variant/id/abc/file/seg1.ts")
    }

    func testQuotedAttributesKeepTheirCommas() {
        let attrs = HLS.attributes(#"BANDWIDTH=1,CODECS="avc1.4D4015,mp4a.40.2",AUDIO="234""#)
        XCTAssertEqual(attrs["CODECS"], "avc1.4D4015,mp4a.40.2")
        XCTAssertEqual(attrs["AUDIO"], "234")
    }

    func testStreamsAreOfferedFileFirstThenHLS() {
        let json = JSON.parse(Data(#"""
        {"playabilityStatus":{"status":"OK"},"videoDetails":{"lengthSeconds":"185"},
         "streamingData":{"hlsManifestUrl":"https://manifest.googlevideo.com/x.m3u8",
          "adaptiveFormats":[{"itag":140,"mimeType":"audio/mp4; codecs=\"mp4a.40.2\"","bitrate":130000,"url":"https://rr1.googlevideo.com/videoplayback?itag=140","contentLength":"3000000"},
                             {"itag":251,"mimeType":"audio/webm; codecs=\"opus\"","bitrate":160000,"url":"https://rr1.googlevideo.com/videoplayback?itag=251"}]}}
        """#.utf8))!
        let found = Innertube.candidates(json, client: .androidVR)
        XCTAssertEqual(found.map(\.isHLS), [false, true])
        XCTAssertEqual(found[0].contentLength, 3_000_000)
        XCTAssertEqual(found.map(\.source), ["ANDROID_VR 1.65.10 file", "ANDROID_VR 1.65.10 hls"])
        XCTAssertEqual(found[0].durationMs, 185_000)
    }
}
