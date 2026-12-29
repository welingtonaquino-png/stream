package com.streamx.lite.data

import com.streamx.lite.model.StreamType
import org.junit.Assert.assertEquals
import org.junit.Test

class M3uParserTest {

    @Test
    fun `extractM3uAttr extracts quoted attributes case-insensitively`() {
        val line = """#EXTINF:-1 tvg-id="Globo.br" tvg-logo="http://img/globo.png" group-title="Canais Abertos",Globo SP HD"""
        assertEquals("Globo.br", M3uParserUtils.extractM3uAttr(line, "tvg-id"))
        assertEquals("http://img/globo.png", M3uParserUtils.extractM3uAttr(line, "TVG-LOGO"))
        assertEquals("Canais Abertos", M3uParserUtils.extractM3uAttr(line, "group-title"))
        assertEquals("", M3uParserUtils.extractM3uAttr(line, "missing-attr"))
    }

    @Test
    fun `detectM3uStreamType distinguishes VOD from Live`() {
        assertEquals(StreamType.VOD, M3uParserUtils.detectM3uStreamType("http://srv/movie/123.mp4", "Ação"))
        assertEquals(StreamType.VOD, M3uParserUtils.detectM3uStreamType("http://srv/video/99", "Filmes 2026"))
        assertEquals(StreamType.LIVE, M3uParserUtils.detectM3uStreamType("http://srv/live/10.ts", "Esportes"))
    }

    @Test
    fun `detectM3uExtension ignores query strings and falls back to ts`() {
        assertEquals("m3u8", M3uParserUtils.detectM3uExtension("http://srv/live/1.m3u8?token=xyz"))
        assertEquals("mkv", M3uParserUtils.detectM3uExtension("http://srv/vod/film.MKV?auth=1"))
        assertEquals("mp4", M3uParserUtils.detectM3uExtension("http://srv/vod/film.mp4"))
        assertEquals("ts", M3uParserUtils.detectM3uExtension("http://srv/live/12345"))
    }
}
