package ru.tbcarus.photo_cloud_client.ui

import ru.tbcarus.photo_cloud_client.auth.AuthRepository
import ru.tbcarus.photo_cloud_client.core.storage.InMemoryTokenStorage
import android.app.Application
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.*
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import ru.tbcarus.photo_cloud_client.core.network.ApiServiceFactory
import ru.tbcarus.photo_cloud_client.core.server.ServerPreferences
import ru.tbcarus.photo_cloud_client.core.server.ServerRepository
import ru.tbcarus.photo_cloud_client.di.BaseUrlProvider
import ru.tbcarus.photo_cloud_client.media.PeriodicSyncCoordinator
import ru.tbcarus.photo_cloud_client.ui.components.ConnectionStatus
import ru.tbcarus.photo_cloud_client.ui.screens.network.NetworkViewModel

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class NetworkSetupTest {
    private val server = MockWebServer()
    private val prefs = mock(ServerPreferences::class.java)
    private val coordinator = mock(PeriodicSyncCoordinator::class.java)
    private val provider = BaseUrlProvider(prefs)
    private val client = OkHttpClient()

    @Before fun setup() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        server.start()
        `when`(prefs.connection()).thenReturn(flowOf(null to null))
    }
    @After fun close() { server.shutdown(); Dispatchers.resetMain() }
    private fun model() = NetworkViewModel(provider, prefs,
        ServerRepository(ApiServiceFactory(provider, client, client, client)), coordinator, AuthRepository(InMemoryTokenStorage(), provider, ApiServiceFactory(provider, client, client, client)))

    @Test fun firstConnectionSavesOnlyAfterSuccessfulProbe() = runBlocking {
        val vm = model()
        assertTrue(vm.uiState.value.initialized)
        assertFalse(vm.uiState.value.configured)
        server.enqueue(MockResponse().setHeader("Content-Type", "application/json").setBody("{\"message\":\"OK\"}"))
        vm.onIpChange("127.0.0.1")
        vm.onPortChange(server.port.toString())
        vm.testConnection()
        withTimeout(5000) { vm.uiState.first { it.configured } }
        verify(prefs).saveConnection("127.0.0.1", server.port.toString())
        assertEquals("http://127.0.0.1:${server.port}/", provider.baseUrl)
    }

    @Test fun unavailableSavedServerKeepsConfiguration() = runBlocking {
        `when`(prefs.connection()).thenReturn(flowOf("127.0.0.1" to server.port.toString()))
        server.enqueue(MockResponse().setResponseCode(503))
        val vm = model()
        withTimeout(5000) { vm.uiState.first { it.connectionStatus == ConnectionStatus.ERROR } }
        assertTrue(vm.uiState.value.configured)
        assertEquals("http://127.0.0.1:${server.port}/", provider.baseUrl)
        verify(prefs, never()).saveConnection(anyString(), anyString())
    }
}
