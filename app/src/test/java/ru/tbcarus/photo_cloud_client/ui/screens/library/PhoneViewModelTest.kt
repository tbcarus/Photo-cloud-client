package ru.tbcarus.photo_cloud_client.ui.screens.library

import android.app.Application
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.*
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.mockito.Mockito.*
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import ru.tbcarus.photo_cloud_client.api.models.FolderDto
import ru.tbcarus.photo_cloud_client.backup.*
import ru.tbcarus.photo_cloud_client.core.network.ApiServiceFactory
import ru.tbcarus.photo_cloud_client.core.server.ServerPreferences
import ru.tbcarus.photo_cloud_client.core.storage.TokenStorage
import ru.tbcarus.photo_cloud_client.di.BaseUrlProvider
import ru.tbcarus.photo_cloud_client.library.*
import ru.tbcarus.photo_cloud_client.transfer.*

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class PhoneViewModelTest {
    private val account = BackupAccount("http://${java.util.UUID.randomUUID()}/", "alice")
    private val preferences = ServerPreferences(ApplicationProvider.getApplicationContext())
    private val queue = mock(ManualUploadQueue::class.java)
    private val root = FolderDto(1, null, "root", "ROOT")
    private val child = FolderDto(2, 1, "Photos", "USER")
    private var children = listOf(child)
    private var currentAccount: BackupAccount? = account
    private val repository = object : LibraryRepository(mock(ApiServiceFactory::class.java)) {
        override suspend fun getRoot() = LibraryResult.Success(root)
        override suspend fun getChildren(folderId: Long) = LibraryResult.Success(if (folderId == 1L) children else emptyList())
    }
    private val accounts = object : BackupAccountProvider(mock(BaseUrlProvider::class.java), mock(TokenStorage::class.java)) {
        override suspend fun current() = currentAccount
        override fun observe() = flowOf(currentAccount)
    }
    private val uris = listOf(Uri.parse("content://media/external/images/media/1"))
    @Before fun setup() { Dispatchers.setMain(UnconfinedTestDispatcher()) }
    @After fun cleanup() { Dispatchers.resetMain() }
    private fun model() = PhoneViewModel(repository, accounts, preferences, queue)
    private suspend fun ready(vm: PhoneViewModel) = withTimeout(5_000) { vm.state.first { !it.busy } }

    @Test fun rememberedFolderIsOfferedAndConfirmedThroughExistingQueue() = runBlocking {
        preferences.saveManualDestination(account.serverUrl, account.accountId, listOf(1, 2))
        val vm = model()
        vm.begin(uris)
        assertEquals(listOf(root, child), ready(vm).path)
        vm.confirm()
        assertEquals("Добавлено в очередь: 1 файл", ready(vm).message)
        vm.consumeMessage()
        assertNull(vm.state.value.message)
        verify(queue).enqueue(UploadDestination(2, false, child.name, listOf(1, 2)), uris, account)
    }

    @Test fun deletedDestinationRequiresExplicitReplacement() = runBlocking {
        preferences.saveManualDestination(account.serverUrl, account.accountId, listOf(1, 999))
        val vm = model()
        vm.begin(uris)
        assertNotNull(ready(vm).error)
        vm.confirm()
        verify(queue).select(anyString(), eq(uris) ?: uris)
        verifyNoMoreInteractions(queue)
        vm.navigate(root = true)
        assertNull(ready(vm).error)
        vm.confirm()
        ready(vm)
        verify(queue).enqueue(UploadDestination(1, true, root.name, listOf(1)), uris, account)
        assertEquals(listOf(1L), preferences.manualDestination(account.serverUrl, account.accountId))
    }

    @Test fun folderBecomingManagedBeforeConfirmationIsRejected() = runBlocking {
        preferences.saveManualDestination(account.serverUrl, account.accountId, listOf(1, 2))
        val vm = model()
        vm.begin(uris)
        ready(vm)
        children = listOf(child.copy(backupSource = "backup"))
        vm.confirm()
        assertNotNull(ready(vm).error)
        verify(queue).select(anyString(), eq(uris) ?: uris)
        verifyNoMoreInteractions(queue)
    }

    @Test fun accountChangeCannotUploadIntoPreviousAccountsFolder() = runBlocking {
        val vm = model()
        vm.begin(uris)
        ready(vm)
        currentAccount = account.copy(accountId = "bob")
        vm.confirm()
        assertNotNull(ready(vm).error)
        verify(queue).select(anyString(), eq(uris) ?: uris)
        verifyNoMoreInteractions(queue)
    }

    @Test fun closingDestinationReleasesItsSelectionWithoutEnqueue() = runBlocking {
        val vm = model() // Владелец незавершённого выбора.
        vm.begin(uris)
        ready(vm)
        val owner = mockingDetails(queue).invocations.single().arguments[0] as String // ID владельца доступа.
        vm.close()
        assertTrue(ready(vm).uris.isEmpty())
        verify(queue).select(owner, uris)
        verify(queue).releaseSelection(owner)
        verifyNoMoreInteractions(queue)
    }

    @Test fun finalViewModelRemovalReleasesSelectionOutsideCancelledScope() = runBlocking {
        val vm = model() // Смена конфигурации сохраняет этот объект; clear означает окончательное удаление.
        val store = androidx.lifecycle.ViewModelStore()
        store.put("phone", vm)
        vm.begin(uris)
        ready(vm)
        val owner = mockingDetails(queue).invocations.single().arguments[0] as String // ID сохраняется до clear.
        store.clear()
        verify(queue).releaseSelectionInBackground(owner)
    }
}
