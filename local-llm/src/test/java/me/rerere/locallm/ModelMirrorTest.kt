package me.rerere.locallm

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ModelMirrorTest {

    private val hfUrl = "https://huggingface.co/Qwen/Qwen3-4B-GGUF/resolve/main/Qwen3-4B-Q4_K_M.gguf"

    @Test fun `applySource swaps host and keeps path`() {
        assertEquals(
            "https://hf-mirror.com/Qwen/Qwen3-4B-GGUF/resolve/main/Qwen3-4B-Q4_K_M.gguf",
            ModelMirrors.applySource(hfUrl, ModelMirrors.HF_MIRROR),
        )
    }

    @Test fun `applySource leaves non-HF manual URLs untouched`() {
        val manual = "https://example.com/models/custom.gguf"
        assertEquals(manual, ModelMirrors.applySource(manual, ModelMirrors.HF_MIRROR))
    }

    @Test fun `applySource supports custom prefix and port`() {
        val custom = ModelMirrorSource("custom-x", "X", "https://mirror.example.com:8443/hf")
        assertEquals(
            "https://mirror.example.com:8443/hf/Qwen/Qwen3-4B-GGUF/resolve/main/Qwen3-4B-Q4_K_M.gguf",
            ModelMirrors.applySource(hfUrl, custom),
        )
    }

    @Test fun `officialForm only for mirror-shaped URLs`() {
        assertEquals(
            hfUrl,
            ModelMirrors.officialForm(
                "https://hf-mirror.com/Qwen/Qwen3-4B-GGUF/resolve/main/Qwen3-4B-Q4_K_M.gguf",
            ),
        )
        assertNull(ModelMirrors.officialForm(hfUrl))
        assertNull(ModelMirrors.officialForm("https://example.com/models/custom.gguf"))
    }

    @Test fun `normalizeBaseUrl accepts host and https forms, rejects http and junk`() {
        assertEquals("https://mirror.example.com", ModelMirrors.normalizeBaseUrl("mirror.example.com"))
        assertEquals("https://mirror.example.com", ModelMirrors.normalizeBaseUrl("https://mirror.example.com/"))
        assertEquals(
            "https://mirror.example.com:8443/hf",
            ModelMirrors.normalizeBaseUrl("https://mirror.example.com:8443/hf/"),
        )
        assertNull(ModelMirrors.normalizeBaseUrl("http://mirror.example.com"))
        assertNull(ModelMirrors.normalizeBaseUrl(""))
        assertNull(ModelMirrors.normalizeBaseUrl("https://"))
        assertNull(ModelMirrors.normalizeBaseUrl("https://user:pass@mirror.example.com"))
    }

    @Test fun `custom add remove and selection fallback`() {
        val added = ModelMirrors.addCustom(emptyList(), "Mine", "mirror.example.com")
        assertEquals(1, added?.size)
        val source = added?.first()
        assertEquals("https://mirror.example.com", source?.baseUrl)
        assertFalse(source?.builtIn ?: true)
        // Duplicate base and duplicate built-in are refused.
        assertNull(ModelMirrors.addCustom(added.orEmpty(), "Again", "https://mirror.example.com"))
        assertNull(ModelMirrors.addCustom(emptyList(), "HF", "huggingface.co"))
        assertNull(ModelMirrors.addCustom(emptyList(), "  ", "mirror.example.com"))
        // Selection resolves, and a deleted selection falls back to official.
        assertEquals(source, ModelMirrors.resolveSelected(added.orEmpty(), source?.id))
        val removed = ModelMirrors.removeCustom(added.orEmpty(), source?.id.orEmpty())
        assertTrue(removed.isEmpty())
        assertEquals(ModelMirrors.OFFICIAL, ModelMirrors.resolveSelected(removed, source?.id))
        assertEquals(ModelMirrors.OFFICIAL, ModelMirrors.resolveSelected(emptyList(), "nope"))
        assertEquals(ModelMirrors.HF_MIRROR, ModelMirrors.resolveSelected(emptyList(), ModelMirrors.HF_MIRROR_ID))
    }

    @Test fun `custom encode decode round trip and corrupt payload`() {
        val custom = ModelMirrors.addCustom(emptyList(), "Mine", "mirror.example.com").orEmpty()
        assertEquals(custom, ModelMirrors.decodeCustom(ModelMirrors.encodeCustom(custom)))
        assertTrue(ModelMirrors.decodeCustom("not json").isEmpty())
        assertTrue(ModelMirrors.decodeCustom(null).isEmpty())
        assertTrue(ModelMirrors.decodeCustom("").isEmpty())
    }

    @Test fun `gpu mode stored parsing falls back to auto`() {
        assertEquals(LocalGpuMode.AUTO, LocalGpuMode.fromStored(null))
        assertEquals(LocalGpuMode.AUTO, LocalGpuMode.fromStored("bogus"))
        assertEquals(LocalGpuMode.GPU, LocalGpuMode.fromStored("GPU"))
        assertEquals(LocalGpuMode.CPU, LocalGpuMode.fromStored("CPU"))
    }

    @Test fun `gpu decision defaults by device class`() {
        assertTrue(LocalGpuDecision.isAdrenoClass("Qualcomm", "SM8750", "qcom"))
        assertTrue(LocalGpuDecision.isAdrenoClass(null, "SM8550", null))
        assertTrue(LocalGpuDecision.isAdrenoClass("", "", "qcom"))
        assertFalse(LocalGpuDecision.isAdrenoClass("MediaTek", "MT6989", "mt6989"))
        assertFalse(LocalGpuDecision.isAdrenoClass("Google", "Tensor G4", "zuma"))
        assertFalse(LocalGpuDecision.isAdrenoClass(null, null, null))

        assertEquals(LocalGpuDecision.ALL_LAYERS, LocalGpuDecision.gpuLayers(LocalGpuMode.AUTO, isAdreno = true))
        assertEquals(0, LocalGpuDecision.gpuLayers(LocalGpuMode.AUTO, isAdreno = false))
        assertEquals(0, LocalGpuDecision.gpuLayers(LocalGpuMode.CPU, isAdreno = true))
        assertEquals(LocalGpuDecision.ALL_LAYERS, LocalGpuDecision.gpuLayers(LocalGpuMode.GPU, isAdreno = false))
    }

    @Test fun `normalizeBaseUrl rejects bad port punycode and loopback, keeps encoded prefix`() {
        assertNull(ModelMirrors.normalizeBaseUrl("https://mirror.example.com:99999"))
        assertNull(ModelMirrors.normalizeBaseUrl("https://mirror.example.com:0"))
        assertNull(ModelMirrors.normalizeBaseUrl("https://xn--80ak6aa92e.com"))
        assertNull(ModelMirrors.normalizeBaseUrl("https://127.0.0.1:8443"))
        assertNull(ModelMirrors.normalizeBaseUrl("https://[::1]:8443"))
        assertNull(ModelMirrors.normalizeBaseUrl("https://169.254.1.1"))
        assertEquals(
            "https://mirror.example.com/a%20b",
            ModelMirrors.normalizeBaseUrl("https://mirror.example.com/a%20b"),
        )
        assertEquals(
            "https://192.168.1.10:8443/hf",
            ModelMirrors.normalizeBaseUrl("https://192.168.1.10:8443/hf"),
        )
        assertEquals(
            "https://mirror.example.com",
            ModelMirrors.normalizeBaseUrl("https://MIRROR.Example.COM"),
        )
    }

    @Test fun `private resolve URL is not rerouted`() {
        val priv = "https://models.internal/resolve/v1/demo.gguf"
        assertFalse(ModelMirrors.isHuggingFaceShaped(priv))
        assertEquals(priv, ModelMirrors.applySource(priv, ModelMirrors.HF_MIRROR))
        assertNull(ModelMirrors.officialForm(priv))
    }

    @Test fun `applySource adds missing prefix on same host`() {
        val custom = ModelMirrorSource("custom-x", "X", "https://mirror.example.com/hf")
        assertEquals(
            "https://mirror.example.com/hf/Qwen/Qwen3-4B-GGUF/resolve/main/model.gguf",
            ModelMirrors.applySource(
                "https://huggingface.co/Qwen/Qwen3-4B-GGUF/resolve/main/model.gguf",
                custom,
            ),
        )
    }

    @Test fun `same host different prefix or port get distinct ids`() {
        val a = ModelMirrors.addCustom(emptyList(), "A", "https://mirror.example.com/hf1")
        val b = ModelMirrors.addCustom(a.orEmpty(), "B", "https://mirror.example.com/hf2")
        val c = ModelMirrors.addCustom(b.orEmpty(), "C", "https://mirror.example.com:8443/hf1")
        assertEquals(3, c?.size)
        assertEquals(3, c?.map { it.id }?.toSet()?.size)
    }

    @Test fun `adreno class covers qti sdm and platform codenames, rejects sm prefix alone`() {
        assertTrue(LocalGpuDecision.isAdrenoClass("QTI", null, null))
        assertTrue(LocalGpuDecision.isAdrenoClass(null, "SDM845", null))
        assertTrue(LocalGpuDecision.isAdrenoClass(null, null, "kona"))
        assertTrue(LocalGpuDecision.isAdrenoClass(null, null, null, board = "lahaina"))
        assertFalse(LocalGpuDecision.isAdrenoClass(null, "SMT-X510", "mtk"))
        assertFalse(LocalGpuDecision.isAdrenoClass("MediaTek", "MT6989", "mt6989"))
    }

    @Test fun `ipv6 literal is normalized without double brackets and parses cleanly`() {
        val normalized = ModelMirrors.normalizeBaseUrl("https://[2001:db8::1]/hf")
        assertEquals("https://[2001:db8::1]/hf", normalized)
        assertEquals("https://[2001:db8::1]:8443/hf", ModelMirrors.normalizeBaseUrl("[2001:db8::1]:8443/hf"))
        assertEquals("[2001:db8::1]", java.net.URI(normalized.orEmpty()).host)
    }

    @Test fun `ipv6 loopback unspecified link-local and ipv4-mapped forms are rejected`() {
        listOf(
            "https://[::1]",
            "https://[0:0:0:0:0:0:0:1]",
            "https://[::]",
            "https://[0:0:0:0:0:0:0:0]",
            "https://[::ffff:127.0.0.1]",
            "https://[::ffff:7f00:1]",
            "https://[::ffff:169.254.169.254]",
            "https://[::ffff:0.0.0.0]",
            "https://[::127.0.0.1]",
            "https://[fe80::1]",
            "https://[febf::1]",
        ).forEach { url ->
            assertNull("should reject $url", ModelMirrors.normalizeBaseUrl(url))
        }
    }
}
