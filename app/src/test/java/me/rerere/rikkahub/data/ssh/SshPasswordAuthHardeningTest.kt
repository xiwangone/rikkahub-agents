package me.rerere.rikkahub.data.ssh

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 关闭密码登录的**命令契约**。
 *
 * 为什么值得钉住：这串命令一旦写歪，代价不是"功能没生效"，而是**机器再也进不去**
 * （配置改了、sshd 重启后拒绝新连接，只能去机房控制台救）。所以把几个不可退让的
 * 顺序与开关固定成断言：
 * 1. 先备份再改（改坏了还能 cp 回来）；
 * 2. 改完必须 `sshd -t` 校验语法，再 reload；
 * 3. 兜底 drop-in 必须是 `00-` 前缀（sshd 对同一项取首次出现的值，50- 会把它盖回去）；
 * 4. 成功要有可观测标记 `POLICY_APPLIED`，调用方据此判断，不看退出码猜；
 * 5. 回滚命令必须独立可用（不依赖本次会话状态）。
 */
class SshPasswordAuthHardeningTest {

    private val cmd = SshPasswordAuthHardening.disablePasswordAuthCommand()
    private val rollback = SshPasswordAuthHardening.rollbackCommand()

    @Test
    fun `backup happens before rewrite`() {
        val backupAt = cmd.indexOf("cp -a")
        val rewriteAt = cmd.indexOf("sed -i")
        assertTrue("命令里应包含备份", backupAt >= 0)
        assertTrue("命令里应包含改写", rewriteAt >= 0)
        assertTrue("备份必须先于改写", backupAt < rewriteAt)
        assertTrue(cmd.contains(SshPasswordAuthHardening.BACKUP_DIR))
    }

    @Test
    fun `validates syntax before reload`() {
        val checkAt = cmd.indexOf("sshd -t")
        val reloadAt = cmd.indexOf("systemctl reload")
        assertTrue("必须先 sshd -t", checkAt >= 0)
        assertTrue("必须 reload", reloadAt >= 0)
        assertTrue("语法校验必须先于 reload", checkAt < reloadAt)
    }

    @Test
    fun `fallback dropin sorts before cloud-init`() {
        assertTrue(cmd.contains(SshPasswordAuthHardening.FALLBACK_DROPIN))
        // 50-cloud-init.conf 之类的 drop-in 会覆盖后面的同名项；只有 00- 前缀能抢在前面生效
        assertTrue(SshPasswordAuthHardening.FALLBACK_DROPIN.endsWith("/00-password-auth-off.conf"))
        assertTrue(cmd.contains("PasswordAuthentication no"))
    }

    @Test
    fun `emits observable success marker`() {
        assertTrue(cmd.contains("echo POLICY_APPLIED"))
        assertTrue(cmd.contains("systemctl reload ssh"))
    }

    @Test
    fun `does not touch unrelated sshd policy`() {
        // 越界改动（端口 / root 登录 / 防火墙）各自都有一条能锁死机器的路径，本批不做
        assertFalse(cmd.contains("PermitRootLogin"))
        assertFalse(cmd.contains("ufw"))
        assertFalse(cmd.contains("iptables"))
        assertFalse(cmd.contains("Port 22"))
    }

    @Test
    fun `rollback restores backups and reloads`() {
        assertTrue(rollback.contains(SshPasswordAuthHardening.BACKUP_DIR))
        assertTrue(rollback.contains("cp -a"))
        assertTrue(rollback.contains("sshd -t"))
        assertTrue(rollback.contains("systemctl reload"))
        assertTrue(rollback.contains("echo POLICY_ROLLED_BACK"))
        assertFalse("回滚不得依赖 apply 阶段的内存状态", rollback.contains("POLICY_APPLIED"))
    }
}
