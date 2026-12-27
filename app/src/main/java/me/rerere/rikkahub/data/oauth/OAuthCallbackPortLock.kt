package me.rerere.rikkahub.data.oauth

/**
 * Process-wide mutual exclusion for loopback OAuth callback servers. The
 * Codex and ChatGPT sign-in flows both need port 1455, so only one of them
 * may hold a callback server at a time; the other fails fast with a clear
 * message instead of fighting over the bind.
 */
internal object OAuthCallbackPortLock {
    private var owner: String? = null

    @Synchronized
    fun tryAcquire(owner: String): Boolean {
        if (this.owner != null && this.owner != owner) return false
        this.owner = owner
        return true
    }

    @Synchronized
    fun release(owner: String) {
        if (this.owner == owner) {
            this.owner = null
        }
    }
}
