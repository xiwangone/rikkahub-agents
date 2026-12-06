package me.rerere.rikkahub.data.vault

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 新建写入前的同名拦截判定。
 *
 * 目标名已存在时新建必须拦下，不能静默覆盖旧凭证的值/描述/类型；
 * 同名编辑（只改同一条）不在此判定内，目标就是它自己；
 * 改名到已存在的名字走改名分支的判定（见 [resumableRenameTarget]），也不在这里。
 */
class VaultCreateNameConflictTest {

    @Test
    fun `create with an existing name is blocked`() {
        assertTrue(shouldBlockCreateForExistingName(oldName = null, targetExists = true))
    }

    @Test
    fun `create with a free name is allowed`() {
        assertFalse(shouldBlockCreateForExistingName(oldName = null, targetExists = false))
    }

    @Test
    fun `editing the same name is not blocked even though it exists`() {
        assertFalse(shouldBlockCreateForExistingName(oldName = "MY_CRED", targetExists = true))
    }

    @Test
    fun `rename to an existing name is not this check's job`() {
        assertFalse(shouldBlockCreateForExistingName(oldName = "OLD_CRED", targetExists = true))
    }
}
