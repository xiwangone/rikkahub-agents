package me.rerere.rikkahub.data.network

import org.junit.Assert.assertEquals
import org.junit.Test

/** 探测被拒日志必须带主机名，排查时才能定位是哪台主机。 */
class CleartextProbeRefusalLogTest {
    @Test
    fun refusalLogCarriesHost() {
        assertEquals(
            "cleartext probe refused without approval: host=example.com",
            cleartextProbeRefusalLog("example.com"),
        )
    }
}
