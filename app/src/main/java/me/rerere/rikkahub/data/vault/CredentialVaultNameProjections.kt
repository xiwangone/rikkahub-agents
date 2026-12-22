package me.rerere.rikkahub.data.vault

import me.rerere.rikkahub.data.db.dao.CredentialNameProjection

/** Strict, non-secret projection for reference suggestions; never loads encrypted credential values. */
internal suspend fun CredentialVaultRepository.getCredentialNameProjections(): List<CredentialNameProjection> =
    dao.getCredentialNameProjections()
