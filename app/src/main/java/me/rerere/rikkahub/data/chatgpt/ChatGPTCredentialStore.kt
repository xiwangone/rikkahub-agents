package me.rerere.rikkahub.data.chatgpt

import android.content.Context
import java.io.File
import kotlinx.serialization.json.Json
import me.rerere.rikkahub.data.crypto.EncryptedJsonStore

/** Persistence boundary for ChatGPT registrations and credentials. */
internal interface ChatGPTAccountStore {
    fun read(): ChatGPTAccountState

    fun write(state: ChatGPTAccountState): Boolean
}

/**
 * Registrations and credentials live in an encrypted file under
 * noBackupFilesDir: they never enter Settings/DataStore, backups, or the
 * web surface, which only see the provider setting (name, models, enabled).
 */
internal class ChatGPTCredentialStore(
    context: Context,
    json: Json,
) : ChatGPTAccountStore {
    private val store = EncryptedJsonStore(
        file = File(context.noBackupFilesDir, FILE_NAME),
        keyAlias = KEY_ALIAS,
        json = json,
        serializer = ChatGPTAccountState.serializer(),
        defaultFactory = { ChatGPTAccountState() },
    )

    override fun read(): ChatGPTAccountState = store.read()

    override fun write(state: ChatGPTAccountState): Boolean = store.write(state)

    private companion object {
        const val FILE_NAME = "chatgpt_accounts.enc"
        const val KEY_ALIAS = "rikkahub_chatgpt_accounts"
    }
}
