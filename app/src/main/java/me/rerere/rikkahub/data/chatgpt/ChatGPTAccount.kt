package me.rerere.rikkahub.data.chatgpt

import kotlinx.serialization.Serializable

/**
 * One ChatGPT sign-in registration plus its credential, stored together in the
 * encrypted no-backup file (see ChatGPTCredentialStore). The registration
 * outlives the credential: signing out clears [ChatGPTAccountEntry.credential]
 * but keeps the registration so the next sign-in reuses the issued client id
 * instead of registering a new client.
 */
@Serializable
data class ChatGPTRegistration(
    val clientId: String,
    val subject: String? = null,
    val email: String? = null,
    val planUsageGranted: Boolean = false,
    val lastUsedAt: Long = 0L,
)

@Serializable
data class ChatGPTCredential(
    val accessToken: String,
    val refreshToken: String,
    val expiresAt: Long,
)

@Serializable
data class ChatGPTAccountEntry(
    val registration: ChatGPTRegistration,
    val credential: ChatGPTCredential? = null,
)

@Serializable
internal data class ChatGPTAccountState(
    val entries: List<ChatGPTAccountEntry> = emptyList(),
)

/** A usable access token for one registration, returned by the repository. */
data class ChatGPTSession(
    val clientId: String,
    val accessToken: String,
)

/** Most recently used first; ties break by email then client id for a stable list. */
internal fun sortedChatGPTEntries(
    entries: List<ChatGPTAccountEntry>,
): List<ChatGPTAccountEntry> =
    entries.sortedWith(
        compareByDescending<ChatGPTAccountEntry> { it.registration.lastUsedAt }
            .thenBy { it.registration.email.orEmpty() }
            .thenBy { it.registration.clientId },
    )

/**
 * Display label for a registration: the account email when known, with the
 * last six characters of the client id appended when another registration
 * shares the same email so the entries stay distinguishable.
 */
internal fun chatGPTRegistrationLabel(
    entry: ChatGPTAccountEntry,
    entries: List<ChatGPTAccountEntry>,
): String {
    val email = entry.registration.email?.takeIf { it.isNotBlank() } ?: return "ChatGPT"
    val duplicates = entries.count { it.registration.email == email }
    return if (duplicates > 1) {
        "$email · ${entry.registration.clientId.takeLast(6)}"
    } else {
        email
    }
}
