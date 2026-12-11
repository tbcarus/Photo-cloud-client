package ru.tbcarus.photo_cloud_client.auth

import java.io.IOException
import kotlinx.coroutines.flow.MutableStateFlow
import ru.tbcarus.photo_cloud_client.utils.JwtUtils
import ru.tbcarus.photo_cloud_client.transfer.TransferControl
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.withContext
import ru.tbcarus.photo_cloud_client.api.models.AuthRequest
import ru.tbcarus.photo_cloud_client.api.models.LogoutRequest
import ru.tbcarus.photo_cloud_client.core.network.ApiErrorParser
import ru.tbcarus.photo_cloud_client.core.network.ApiServiceFactory
import ru.tbcarus.photo_cloud_client.core.storage.TokenStorage
import ru.tbcarus.photo_cloud_client.core.storage.Tokens
import ru.tbcarus.photo_cloud_client.di.BaseUrlProvider
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class AuthRepository @Inject constructor(
    private val storage: TokenStorage,
    private val baseUrlProvider: BaseUrlProvider,
    private val apiServiceFactory: ApiServiceFactory
) {
    @Inject @JvmField var transferControl: TransferControl = TransferControl()

    val tokensFlow: Flow<Tokens?> get() = storage.tokensFlow

    fun isReady(): Boolean = baseUrlProvider.isReady

    fun getTokens(): Tokens? = storage.getTokens()
    fun saveTokens(tokens: Tokens) { transferControl.login { storage.saveTokens(tokens) } }
    fun clearTokens() { transferControl.stop { storage.clear() } }

    suspend fun register(email: String, password: String): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val resp = apiServiceFactory.registerAuthService().register(AuthRequest(email, password)).execute()
            if (resp.isSuccessful) resp.body()?.get("message") ?: "Registered"
            else throw Exception(ApiErrorParser.parse(resp))
        }
    }

    suspend fun login(email: String, password: String): Result<Tokens> = withContext(Dispatchers.IO) {
        runCatching {
            val resp = apiServiceFactory.plainAuthService().login(AuthRequest(email, password)).execute()
            if (resp.isSuccessful) {
                val body = resp.body() ?: throw Exception("Empty login response")
                val access = body.accessToken
                val refresh = body.refreshToken
                if (access.isNullOrBlank() || refresh.isNullOrBlank()) {
                    throw Exception("Invalid login response: missing token")
                }
                Tokens(access, refresh)
            } else {
                throw Exception(ApiErrorParser.parse(resp))
            }
        }
    }

    suspend fun logout(): Result<Unit> {
        // Локальный выход не зависит от доступности Server. Поздний refresh/logout не затронет новый вход.
        val initial = transferControl.stop {
            storage.getTokens().also { storage.clear() }
        }
        val url = baseUrlProvider.baseUrl
        return withContext(Dispatchers.IO) {
            runCatching {
                val tokens = initial ?: throw Exception("No tokens")
                val isolated = object : TokenStorage {
                    override val tokensFlow = MutableStateFlow<Tokens?>(tokens)
                    override fun getTokens() = tokensFlow.value
                    override fun saveTokens(tokens: Tokens) { tokensFlow.value = tokens }
                    override fun clear() { tokensFlow.value = null }
                    override fun replaceIf(expected: Tokens, replacement: Tokens?) = tokensFlow.compareAndSet(expected, replacement)
                }
                val service = apiServiceFactory.logoutService(url, isolated)
                val response = service.logout(LogoutRequest(tokens.refreshToken)).execute()
                // Refresh мог заменить R1 на R2 при повторе запроса с прежним телом.
                val replaced = isolated.getTokens()?.refreshToken?.takeIf { it != tokens.refreshToken }
                val replacedResponse = replaced?.let { service.logout(LogoutRequest(it)).execute() }
                if (!response.isSuccessful) throw Exception(ApiErrorParser.parse(response))
                if (replacedResponse != null && !replacedResponse.isSuccessful)
                    throw Exception(ApiErrorParser.parse(replacedResponse))
            }
        }
    }

    /** Проверяем тот же JWT subject на новом адресе, не публикуя его рабочим очередям. */
    suspend fun verifyAddress(url: String): String? = withContext(Dispatchers.IO) {
        val initial = storage.getTokens() ?: return@withContext null
        val account = JwtUtils.getSubject(initial.accessToken)
            ?: throw IOException("Не удалось определить аккаунт")
        val candidate = AddressVerificationStorage(storage, initial)
        val response = apiServiceFactory.candidateAuthService(url, candidate).testAuth().execute()
        if (!response.isSuccessful) throw IOException("Новый адрес не подтвердил авторизацию аккаунта")
        if (candidate.getTokens() == null || candidate.getTokens() != storage.getTokens())
            throw IOException("Аккаунт изменился во время проверки")
        account
    }

    suspend fun testAuth(): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val resp = apiServiceFactory.authTestService().testAuth().execute()
            if (resp.isSuccessful) resp.body()?.message ?: "OK"
            else throw Exception(ApiErrorParser.parse(resp))
        }
    }
}
