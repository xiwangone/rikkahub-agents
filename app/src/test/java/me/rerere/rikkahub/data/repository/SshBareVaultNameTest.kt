package me.rerere.rikkahub.data.repository

import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * 裸名解析：不带 `$$` 的内容，恰好是库里已有的条目名时当引用，否则原样保留（按一次性明文处理）。
 */
class SshBareVaultNameTest {

    private val lookup: (String) -> String? = { name ->
        mapOf("MY_SSH_PW" to "MY_SSH_PW", "MY_SSH_KEY" to "MY_SSH_KEY")[name]
    }

    @Test
    fun `exact vault entry name becomes a reference`() = runTest {
        assertEquals("\$\$MY_SSH_PW", bareVaultNameToRef("MY_SSH_PW", lookup))
    }

    @Test
    fun `unknown name stays as-is for one-time use`() = runTest {
        assertNull(bareVaultNameToRef("hunter2", lookup))
    }

    @Test
    fun `already prefixed input is untouched`() = runTest {
        assertNull(bareVaultNameToRef("\$\$MY_SSH_PW", lookup))
    }

    @Test
    fun `blank input is untouched`() = runTest {
        assertNull(bareVaultNameToRef("", lookup))
    }

    @Test
    fun `lowercase bare name resolves through normalization`() = runTest {
        assertEquals("\$\$MY_SSH_PW", bareVaultNameToRef("my_ssh_pw", lookup))
    }

    @Test
    fun `password with surrounding spaces is never treated as a name`() = runTest {
        // 首尾空格是合法的密码字符：带空格的内容不做归一化查找，原样按一次性明文处理
        assertNull(bareVaultNameToRef(" hunter2 ", lookup))
        assertNull(bareVaultNameToRef(" MY_SSH_PW ", lookup))
    }
}
