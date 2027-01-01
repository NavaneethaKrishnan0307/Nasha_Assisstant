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
        assertEquals("kesariya", NashaRelayService.parseLocalMusicCommand("play kesariya on youtube"))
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

    @Test
    fun parsesOfflinePlaybackAndVolumeShortcuts() {
        assertEquals(NashaRelayService.Companion.LocalQuickAction.Pause, NashaRelayService.parseLocalQuickAction("hey nasha, pause the song"))
        assertEquals(NashaRelayService.Companion.LocalQuickAction.Pause, NashaRelayService.parseLocalQuickAction("stop music"))
        assertEquals(NashaRelayService.Companion.LocalQuickAction.Resume, NashaRelayService.parseLocalQuickAction("nasha resume please"))
        assertEquals(NashaRelayService.Companion.LocalQuickAction.Resume, NashaRelayService.parseLocalQuickAction("unpause"))
        assertEquals(NashaRelayService.Companion.LocalQuickAction.Next, NashaRelayService.parseLocalQuickAction("next song"))
        assertEquals(NashaRelayService.Companion.LocalQuickAction.Next, NashaRelayService.parseLocalQuickAction("play next song"))
        assertEquals(NashaRelayService.Companion.LocalQuickAction.Next, NashaRelayService.parseLocalQuickAction("skip track"))
        assertEquals(NashaRelayService.Companion.LocalQuickAction.Previous, NashaRelayService.parseLocalQuickAction("previous song"))
        assertEquals(NashaRelayService.Companion.LocalQuickAction.Previous, NashaRelayService.parseLocalQuickAction("play previous"))
        assertEquals(NashaRelayService.Companion.LocalQuickAction.Mute, NashaRelayService.parseLocalQuickAction("mute speaker"))
        assertEquals(NashaRelayService.Companion.LocalQuickAction.Unmute, NashaRelayService.parseLocalQuickAction("unmute"))
        assertEquals(NashaRelayService.Companion.LocalQuickAction.VolumeDelta(15), NashaRelayService.parseLocalQuickAction("turn up the volume"))
        assertEquals(NashaRelayService.Companion.LocalQuickAction.VolumeDelta(-15), NashaRelayService.parseLocalQuickAction("volume down"))
        assertEquals(NashaRelayService.Companion.LocalQuickAction.VolumeSet(60), NashaRelayService.parseLocalQuickAction("set volume to 60 percent"))
        assertEquals(NashaRelayService.Companion.LocalQuickAction.VolumeSet(100), NashaRelayService.parseLocalQuickAction("max volume"))
        assertNull(NashaRelayService.parseLocalQuickAction("play blinding lights"))
        assertNull(NashaRelayService.parseLocalQuickAction("what is the weather"))
    }
}
