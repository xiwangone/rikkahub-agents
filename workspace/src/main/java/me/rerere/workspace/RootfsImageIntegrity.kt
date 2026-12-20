package me.rerere.workspace

import java.io.File
import java.security.MessageDigest

/**
 * Pinned SHA-256 digests for the built-in rootfs image URLs, keyed by exact
 * URL. A downloaded archive whose URL appears here is verified before it is
 * extracted; a mismatch refuses the install.
 *
 * The Debian preset is intentionally absent: its download URL is resolved
 * to the newest dated snapshot at install time, so no digest can be pinned
 * ahead of time. Custom images may carry a user-supplied expected digest
 * instead; either way a mismatch refuses the install.
 *
 * When a preset version is bumped, update the URL and its digest together;
 * the unit test checks every entry is a well-formed digest.
 */
internal val PINNED_ROOTFS_SHA256: Map<String, String> = mapOf(
    // Ubuntu 26.04.1 base
    "https://cdimage.ubuntu.com/ubuntu-base/releases/26.04/release/" +
        "ubuntu-base-26.04.1-base-arm64.tar.gz" to
        "5a1906794ced63a71a8119c3f211ef5f0bbe0a243001b4bbd41fdf80c5b219fd",
    "https://cdimage.ubuntu.com/ubuntu-base/releases/26.04/release/" +
        "ubuntu-base-26.04.1-base-amd64.tar.gz" to
        "a496a960472ce474a59590b8987d3a1135d3cbef1991f3b1abe8cacfea8bf85a",
    // Ubuntu 24.04.5 base
    "https://cdimage.ubuntu.com/ubuntu-base/releases/24.04/release/" +
        "ubuntu-base-24.04.5-base-arm64.tar.gz" to
        "a91d5a93010193712d346d761372b7c9db6dfcf093893161c64ca107f05914f2",
    "https://cdimage.ubuntu.com/ubuntu-base/releases/24.04/release/" +
        "ubuntu-base-24.04.5-base-amd64.tar.gz" to
        "e77b6f10c2590cef872b33ee9f635a0e3fd1f57fb074c0e52b5c7f56147a0c86",
    // Alpine 3.24.3 minirootfs
    "https://dl-cdn.alpinelinux.org/alpine/v3.24/releases/aarch64/" +
        "alpine-minirootfs-3.24.3-aarch64.tar.gz" to
        "4d3f80afaebd447c5591a63a73bde380a149fe8b2d85488cafabb2ff97551f50",
    "https://dl-cdn.alpinelinux.org/alpine/v3.24/releases/x86_64/" +
        "alpine-minirootfs-3.24.3-x86_64.tar.gz" to
        "f8e1cafba9b1b283b5d30d06f9885c8d2bc161ffe9083ade8e2e157813a53407",
)

/** Expected SHA-256 (lowercase hex) for a pinned rootfs URL, or null. */
internal fun expectedRootfsSha256(url: String): String? {
    val trimmed = url.trim()
    PINNED_ROOTFS_SHA256[trimmed]?.let { return it }
    // The same preset image fetched from a plain-http mirror still has a
    // known digest: scheme is not part of the image identity.
    if (trimmed.startsWith("http://", ignoreCase = true)) {
        return PINNED_ROOTFS_SHA256["https://" + trimmed.substring("http://".length)]
    }
    return null
}

/** True when [value] is a well-formed SHA-256 hex digest. */
internal fun isSha256Hex(value: String): Boolean =
    value.trim().length == 64 && value.trim().all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }

/** SHA-256 of [file] as lowercase hex, streamed so large archives stay cheap. */
internal fun sha256Hex(file: File): String {
    val digest = MessageDigest.getInstance("SHA-256")
    file.inputStream().buffered().use { input ->
        val buffer = ByteArray(64 * 1024)
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            digest.update(buffer, 0, read)
        }
    }
    return digest.digest().joinToString("") { byte -> "%02x".format(byte) }
}

/** True when [file] hashes to [expectedSha256] (case-insensitive hex). */
internal fun rootfsArchiveMatches(file: File, expectedSha256: String): Boolean =
    sha256Hex(file).equals(expectedSha256.trim(), ignoreCase = true)

/**
 * Rootfs downloads must use http(s). The archive becomes the executable
 * environment for every workspace shell command, so a plain-http download
 * from a public host goes through the cleartext approval gate before any
 * byte is fetched, and the archive is digest-checked before extraction
 * whenever an expected digest is known.
 */
internal fun requireHttpRootfsUrl(url: String) {
    val trimmed = url.trim()
    require(
        trimmed.startsWith("https://", ignoreCase = true) ||
            trimmed.startsWith("http://", ignoreCase = true),
    ) {
        "Rootfs download url must use http:// or https://"
    }
}
