package me.rerere.rikkahub.data.ai.tools.local

import me.rerere.rikkahub.data.datastore.SshPlatform
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * SshPresets.forHost 的主机名归类：词元匹配，不用子串。
 * 旧实现用特征词子串 contains，把 winston / twin-server / darwin（含 win）、
 * mywinpc（含 win 与 pc）误判为 Windows，未显式传 platform 的
 * ssh_exec_saved(preset=...) 会在 Linux 机上展开 powershell 模板。
 * 报告点名的 apac-01 不含 "pc" 子串，旧实现本就返回 linux——本类仍把它钉为
 * linux，作回归守卫，不作修法依据。
 */
class SshPresetsForHostTest {

    private val linux = SshPresets.byHost.getValue("linux")
    private val windows = SshPresets.byHost.getValue("windows")

    @Test
    fun `apac-01 is linux`() {
        assertEquals(linux, SshPresets.forHost("apac-01"))
    }

    @Test
    fun `winston is linux not windows`() {
        assertEquals(linux, SshPresets.forHost("winston"))
    }

    @Test
    fun `twin-server is linux not windows`() {
        assertEquals(linux, SshPresets.forHost("twin-server"))
    }

    @Test
    fun `twinserver is linux not windows`() {
        assertEquals(linux, SshPresets.forHost("twinserver"))
    }

    @Test
    fun `darwin is linux not windows`() {
        assertEquals(linux, SshPresets.forHost("darwin"))
    }

    @Test
    fun `winston FQDN is linux not windows`() {
        assertEquals(linux, SshPresets.forHost("winston.example.com"))
    }

    @Test
    fun `mywinpc is linux not windows`() {
        assertEquals(linux, SshPresets.forHost("mywinpc"))
    }

    @Test
    fun `win10pro is linux`() {
        assertEquals(linux, SshPresets.forHost("win10pro"))
    }

    @Test
    fun `winsrv2022 is linux`() {
        assertEquals(linux, SshPresets.forHost("winsrv2022"))
    }

    @Test
    fun `win-pc is windows`() {
        assertEquals(windows, SshPresets.forHost("win-pc"))
    }

    @Test
    fun `win2022 is windows`() {
        assertEquals(windows, SshPresets.forHost("win2022"))
    }

    @Test
    fun `pc01 is windows`() {
        assertEquals(windows, SshPresets.forHost("pc01"))
    }

    @Test
    fun `windows11 is windows`() {
        assertEquals(windows, SshPresets.forHost("windows11"))
    }

    @Test
    fun `ms-01 is windows`() {
        assertEquals(windows, SshPresets.forHost("ms-01"))
    }

    @Test
    fun `desktop-pc is windows`() {
        assertEquals(windows, SshPresets.forHost("desktop-pc"))
    }

    @Test
    fun `exact names linux and windows resolve to their templates`() {
        assertEquals(linux, SshPresets.forHost("linux"))
        assertEquals(windows, SshPresets.forHost("windows"))
    }

    @Test
    fun `explicit platform beats the name hint`() {
        assertEquals(windows, SshPresets.forHost("apac-01", SshPlatform.WINDOWS))
        assertEquals(linux, SshPresets.forHost("win-pc", SshPlatform.LINUX))
        assertEquals(linux, SshPresets.forHost("apac-01", SshPlatform.AUTO))
        assertEquals(windows, SshPresets.forHost("win-pc", SshPlatform.AUTO))
    }

    @Test
    fun `matchesWindowsHint agrees with forHost classification`() {
        assertEquals(false, SshPresets.matchesWindowsHint("apac-01"))
        assertEquals(false, SshPresets.matchesWindowsHint("winston"))
        assertEquals(false, SshPresets.matchesWindowsHint("twin-server"))
        assertEquals(true, SshPresets.matchesWindowsHint("win2022"))
        assertEquals(true, SshPresets.matchesWindowsHint("ms-01"))
    }
}
