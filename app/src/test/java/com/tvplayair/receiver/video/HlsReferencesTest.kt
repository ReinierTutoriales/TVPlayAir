package com.tvplayair.receiver.video

import org.junit.Assert.assertEquals
import org.junit.Test

class HlsReferencesTest {
    private val playlist = "mlhls://localhost/show/list.m3u8?key=1"

    @Test
    fun namesOfAPlaylistBecomeAbsolute() {
        for ((name, address) in listOf(
            "seg.ts" to "mlhls://localhost/show/seg.ts",
            " ../v/a.ts " to "mlhls://localhost/v/a.ts",
            "/a.ts?b=c:d" to "mlhls://localhost/a.ts?b=c:d",
            "https://cdn.example.org/a.ts" to "https://cdn.example.org/a.ts",
            "//cdn.example.org/a.ts" to "mlhls://cdn.example.org/a.ts",
            // A signature alone belongs to the same playlist.
            "?token=abc" to "mlhls://localhost/show/list.m3u8?token=abc",
            "2026-12-02T15:35:47.ts" to "mlhls://localhost/show/2026-12-02T15:35:47.ts",
            // Characters that java.net.URI rejects.
            "part|1 {a}.ts" to "mlhls://localhost/show/part|1 {a}.ts"
        )) assertEquals(name, address, resolveHlsReference(playlist, name))
    }

    @Test
    fun onlyNamesThatLookLikeAddressesChangeInAPlaylist() {
        val text = """
            #EXTM3U
            #EXT-X-PROGRAM-DATE-TIME:2026-12-02T15:35:47Z
            #EXT-X-KEY:METHOD=AES-128,URI="15:35.key",IV=0x1
            #EXT-X-MAP:URI="https://cdn.example.org/init.mp4"
            2026-12-02T15:35:47.ts
            https://cdn.example.org:8080/a.ts
            data:text/plain,a
            folder/15:35.ts
            seg.ts?at=15:35
        """.trimIndent()
        val expected = text.replace("\"15:35.key", "\"./15:35.key").replace("\n2026-12-02T15", "\n./2026-12-02T15")
        assertEquals(expected, withRelativeNames(text))
    }
}
