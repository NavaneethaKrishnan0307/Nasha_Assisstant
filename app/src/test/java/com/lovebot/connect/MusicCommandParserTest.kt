package com.lovebot.connect

import com.lovebot.connect.service.NashaRelayService
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class MusicCommandParserTest {

    @Test
    fun extractsExactSongName() {
        assertEquals("taki taki", NashaRelayService.parseLocalMusicCommand("play taki taki song"))
        assertEquals("blinding lights", NashaRelayService.parseLocalMusicCommand("hi nasha, play blinding lights please"))
        assertEquals("kesariya", NashaRelayService.parseLocalMusicCommand("play kesariya on spotify"))
        assertEquals("shape of you", NashaRelayService.parseLocalMusicCommand("hey nasha play the song shape of you"))
        assertEquals("believer", NashaRelayService.parseLocalMusicCommand("wake up nasha, play believer on youtube music!"))
    }

    @Test
    fun returnsEmptySentinelForBareSongRequest() {
        assertEquals("", NashaRelayService.parseLocalMusicCommand("play song"))
        assertEquals("", NashaRelayService.parseLocalMusicCommand("play a song"))
        assertEquals("", NashaRelayService.parseLocalMusicCommand("nasha, play some music on youtube"))
        assertEquals("", NashaRelayService.parseLocalMusicCommand("hey nasha play a song please"))
    }

    @Test
    fun ignoresNonMusicCommands() {
        assertNull(NashaRelayService.parseLocalMusicCommand("what time is it"))
        assertNull(NashaRelayService.parseLocalMusicCommand("play pause"))
        assertNull(NashaRelayService.parseLocalMusicCommand("play resume"))
    }
}
