package ru.tbcarus.photo_cloud_client.auth

import kotlinx.coroutines.flow.MutableStateFlow
import ru.tbcarus.photo_cloud_client.core.storage.TokenStorage
import ru.tbcarus.photo_cloud_client.core.storage.Tokens
import ru.tbcarus.photo_cloud_client.utils.JwtUtils
import java.io.IOException

internal class AddressVerificationStorage(private val original: TokenStorage, initial: Tokens) : TokenStorage {
    override val tokensFlow = MutableStateFlow<Tokens?>(initial)
    private val account = JwtUtils.getSubject(initial.accessToken)
    override fun getTokens() = tokensFlow.value
    override fun saveTokens(tokens: Tokens) { error("Use replaceIf") }
    override fun clear() { tokensFlow.value = null }
    override fun replaceIf(expected: Tokens, replacement: Tokens?): Boolean {
        if (tokensFlow.value != expected) return false
        if (replacement != null) {
            if (account == null || JwtUtils.getSubject(replacement.accessToken) != account)
                throw IOException("Новый адрес не подтвердил прежний аккаунт")
            if (!original.replaceIf(expected, replacement)) throw IOException("Аккаунт изменился во время проверки")
        }
        tokensFlow.value = replacement
        return true
    }
}
