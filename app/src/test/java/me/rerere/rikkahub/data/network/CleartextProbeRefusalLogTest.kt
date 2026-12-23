package me.rerere.rikkahub.data.network

import org.junit.Assert.assertEquals
import org.junit.Test

/** 探测被拒日志必须带主机名与端口，排查时才能定位是哪台主机的哪个服务。 */
class CleartextProbeRefusalLogTest {
    @Test
    fun refusalLogCarriesHost() {
        assertEquals(
            "cleartext probe refused without approval: host=example.com:8080",
            cleartextProbeRefusalLog("example.com", 8080),
        )
    }
}
