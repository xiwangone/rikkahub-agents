package me.rerere.rikkahub.data.vault

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.time.Instant

class CloudAkSignerTest {

    private fun config(profile: String, region: String = "", service: String = "") =
        CloudAkConfig(profile, "testak", region, service, null)

    @Test
    fun volcSignatureMatchesVector() {
        val signed = CloudAkSigner.sign(
            config(CloudAkProfile.VOLC, "cn-beijing", "iam"), "testsecret", "POST",
            "https://open.volcengineapi.com/?Action=ListUsers&Version=2020-08-01",
            "{\"Action\":\"ListUsers\"}",
            now = Instant.parse("2026-12-17T12:00:00Z"),
        )
        assertTrue(
            signed.headers.getValue("Authorization").contains(
                "Signature=9841c725c32264b9d853610fa9fb6745088ad4972bba2faf5acb0430de7b6d6d",
            ),
        )
        assertEquals("20261217T120000Z", signed.headers["X-Date"])
    }

    @Test
    fun awsSignatureMatchesOfficialExample() {
        // AWS 官方 SigV4 示例：AKIDEXAMPLE / 20150830T123600Z / us-east-1 / iam / ListUsers。
        val c = CloudAkConfig(CloudAkProfile.AWS_SIGV4, "AKIDEXAMPLE", "us-east-1", "iam", null)
        val signed = CloudAkSigner.sign(
            c, "wJalrXUtnFEMI/K7MDENG+bPxRfiCYEXAMPLEKEY", "GET",
            "https://iam.amazonaws.com/?Action=ListUsers&Version=2010-05-08", "",
            contentType = "application/x-www-form-urlencoded; charset=utf-8",
            now = Instant.parse("2015-08-30T12:36:00Z"),
        )
        assertTrue(
            signed.headers.getValue("Authorization").contains(
                "Signature=5d672d79c15b13162d9279b0855cfba6789a8edb4c82c400e06b5924a6f2b5d7",
            ),
        )
    }

    @Test
    fun aliyunRpcSignatureMatchesOfficialExample() {
        // 阿里云官方 RPC 示例：testid/testsecret，DescribeRegions，固定 nonce 与时间戳。
        val c = CloudAkConfig(CloudAkProfile.ALIYUN_RPC, "testid", "", "", null)
        val signed = CloudAkSigner.sign(
            c, "testsecret", "GET",
            "https://ecs.aliyuncs.com/?Timestamp=2016-02-23T12:46:24Z&Format=XML" +
                "&Action=DescribeRegions&Version=2014-05-26",
            "",
            now = Instant.parse("2016-02-23T12:46:24Z"),
            nonce = "3ee8c1b8-83d3-44af-a94f-4e0ad82fd6cf",
        )
        assertEquals("OLeaidS1JvxuMvnyHOwuJ+uX5qY=", signed.queryParams["Signature"])
        assertEquals("testid", signed.queryParams["AccessKeyId"])
    }

    @Test
    fun tencentTc3SignatureMatchesVector() {
        val signed = CloudAkSigner.sign(
            config(CloudAkProfile.TENCENT_TC3, service = "cvm"), "testsecret", "POST",
            "https://cvm.tencentcloudapi.com/", "{\"Limit\":1}",
            now = Instant.ofEpochSecond(1551113065),
        )
        assertTrue(
            signed.headers.getValue("Authorization").contains(
                "Signature=01d3eca1c242a8551b14f830cfa784c89992bc49c44b594363ca830b088959a8",
            ),
        )
        assertEquals("1551113065", signed.headers["X-TC-Timestamp"])
    }

    @Test
    fun awsS3SignsPayloadHashHeader() {
        // S3 协议（含 R2 的 s3 profile）要求 x-amz-content-sha256 进签名头。
        val c = CloudAkConfig(CloudAkProfile.AWS_SIGV4, "AKIDEXAMPLE", "auto", "s3", null)
        val signed = CloudAkSigner.sign(
            c, "secret", "GET",
            "https://acc.r2.cloudflarestorage.com/", "",
            now = Instant.parse("2026-12-18T03:00:00Z"),
        )
        assertEquals(
            "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855",
            signed.headers["X-Amz-Content-Sha256"],
        )
        assertTrue(signed.headers.getValue("Authorization").contains("SignedHeaders=content-type;host;x-amz-content-sha256;x-amz-date"))
    }

    @Test
    fun huaweiSignatureMatchesVector() {
        val signed = CloudAkSigner.sign(
            config(CloudAkProfile.HUAWEI), "testsecret", "GET",
            "https://vpc.cn-north-4.myhuaweicloud.com/v1/proj/vpcs?limit=2", "",
            now = Instant.parse("2019-11-15T03:36:55Z"),
        )
        assertTrue(
            signed.headers.getValue("Authorization").contains(
                "Signature=26fc2e349463e9927c7eec6750ef659e10f4e8d68745799eb03eb1c193bc2d4d",
            ),
        )
    }

    @Test
    fun genericHmacSignatureMatchesVector() {
        val signed = CloudAkSigner.sign(
            config(CloudAkProfile.GENERIC_HMAC), "testsecret", "GET",
            "https://api.example.com/v1/items?a=1", "",
            now = Instant.ofEpochSecond(1700000000),
        )
        assertEquals(
            "c1a15e122d1be26057d83a056ddd54b8341bce4f077bffcdfcaed98805a56f8d",
            signed.headers["X-Signature"],
        )
        assertEquals("testak", signed.headers["X-Api-Key"])
    }

    @Test
    fun canonicalQuerySortsByEncodedKeyAndValue() {
        // 编码后排序：%C3%A9 的首字符 % 小于 a，应排在 a 之前；
        // 按解码原文排序会把 é 排到 a 之后，与 SigV4 规范不一致。
        assertEquals(
            "%C3%A9=1&a=2",
            CloudAkCrypto.canonicalQuery(listOf("a" to "2", "é" to "1")),
        )
        // 重复键按编码后的值排序。
        assertEquals(
            "a=%C3%A9&a=b",
            CloudAkCrypto.canonicalQuery(listOf("a" to "b", "a" to "é")),
        )
        assertEquals(
            "Action=ListUsers&Version=2010-05-08",
            CloudAkCrypto.canonicalQuery(
                listOf("Version" to "2010-05-08", "Action" to "ListUsers"),
            ),
        )
    }

    @Test
    fun parseQueryKeepsLiteralPlus() {
        // raw query 里 + 是字面加号，不是表单空格：解码成空格再编码 %20
        // 会让 OCI request-target 与服务端不一致、签名对不上。
        assertEquals(listOf("q" to "a+b"), CloudAkCrypto.parseQuery("q=a+b"))
        assertEquals(listOf("q" to "a b"), CloudAkCrypto.parseQuery("q=a%20b"))
        assertEquals(
            "q=a%2Bb",
            CloudAkCrypto.canonicalQuery(CloudAkCrypto.parseQuery("q=a+b")),
        )
    }

    @Test
    fun configMissingFieldsReported() {
        assertNull(CloudAkConfig.fromMeta(mapOf("sign_profile" to "volc")))
        val missing = CloudAkConfig.missingFields(mapOf("sign_profile" to "volc"))
        assertEquals(listOf("access_key_id", "region", "service"), missing)
    }

    @Test
    fun targetDomainMismatchRejected() {
        val c = CloudAkConfig(CloudAkProfile.VOLC, "ak", "cn-beijing", "ecs", "https://open.volcengineapi.com")
        assertNull(CloudAkSigner.validateTarget(c, "https://open.volcengineapi.com/?Action=X"))
        val err = CloudAkSigner.validateTarget(c, "https://evil.example.com/?Action=X")
        assertEquals("target_domain_mismatch", err?.code)
        assertEquals("validate_target", err?.stage)
    }

    @Test
    fun secretNeverInSignedOutput() {
        val signed = CloudAkSigner.sign(
            config(CloudAkProfile.VOLC, "cn-beijing", "ecs"), "topsecretvalue", "GET",
            "https://open.volcengineapi.com/?Action=DescribeInstances&Version=2020-04-01", "",
            now = Instant.parse("2026-12-17T12:00:00Z"),
        )
        assertTrue(signed.headers.values.none { it.contains("topsecretvalue") })
    }

    @Test
    fun unknownProfileEnvelope() {
        try {
            CloudAkSigner.sign(
                CloudAkConfig("nope", "ak", "", "", null), "s", "GET",
                "https://api.example.com/", "",
            )
            fail("expected CloudAkException")
        } catch (e: CloudAkException) {
            assertEquals("unknown_profile", e.code)
            assertTrue(e.message.orEmpty().contains("\"stage\":\"resolve_config\""))
        }
    }

    @Test
    fun ociSigningVerifiesWithGeneratedKey() {
        val pair = java.security.KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }
            .generateKeyPair()
        val pem = "-----BEGIN " + "PRIVATE KEY-----\n" +
            java.util.Base64.getMimeEncoder(64, "\n".toByteArray())
                .encodeToString(pair.private.encoded) +
            "\n-----END PRIVATE KEY-----\n"
        val meta = mapOf(
            "sign_profile" to "oci",
            "tenancy_ocid" to "ocid1.tenancy.oc1..aaa",
            "user_ocid" to "ocid1.user.oc1..bbb",
            "fingerprint" to "aa:bb:cc",
            "api_base_url" to "https://iaas.us-ashburn-1.oraclecloud.com",
        )
        val config = CloudAkConfig.fromMeta(meta)
        assertNotNull(config)
        val signed = CloudAkSigner.sign(
            config!!, pem, "GET",
            "https://iaas.us-ashburn-1.oraclecloud.com/20160918/instances?compartmentId=ocid1.compartment.oc1..ccc",
            "", now = Instant.parse("2026-12-30T12:00:00Z"),
        )
        val auth = signed.headers["Authorization"].orEmpty()
        assertTrue(auth.startsWith("Signature version=\"1\""))
        assertTrue(auth.contains("keyId=\"ocid1.tenancy.oc1..aaa/ocid1.user.oc1..bbb/aa:bb:cc\""))
        assertTrue(signed.headers.values.none { it.contains("PRIVATE KEY") })
        assertEquals(
            listOf("tenancy_ocid", "user_ocid", "fingerprint"),
            CloudAkConfig.missingFields(mapOf("sign_profile" to "oci")),
        )
    }

}
