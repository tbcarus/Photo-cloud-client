package ru.tbcarus.photo_cloud_client.ui.screens.library

import android.app.Application
import org.junit.rules.RuleChain
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.isOn
import androidx.compose.ui.test.isToggleable
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onChildren
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.isPopup
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performTouchInput
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.mock
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import ru.tbcarus.photo_cloud_client.api.models.FileItemDto
import ru.tbcarus.photo_cloud_client.api.models.FilePageDto
import ru.tbcarus.photo_cloud_client.api.models.FolderDto
import ru.tbcarus.photo_cloud_client.backup.BackupAccount
import ru.tbcarus.photo_cloud_client.backup.BackupSourceRemote
import ru.tbcarus.photo_cloud_client.backup.BackupSourceRepository
import ru.tbcarus.photo_cloud_client.backup.DisableOutcome
import ru.tbcarus.photo_cloud_client.backup.FakeAccess
import ru.tbcarus.photo_cloud_client.backup.FakeAccounts
import ru.tbcarus.photo_cloud_client.backup.FakeScheduler
import ru.tbcarus.photo_cloud_client.core.db.AppDatabase
import ru.tbcarus.photo_cloud_client.core.network.ApiServiceFactory
import ru.tbcarus.photo_cloud_client.core.server.ServerPreferences
import ru.tbcarus.photo_cloud_client.core.server.LibraryViewMode
import ru.tbcarus.photo_cloud_client.core.storage.InMemoryTokenStorage
import ru.tbcarus.photo_cloud_client.core.storage.Tokens
import ru.tbcarus.photo_cloud_client.di.BaseUrlProvider
import ru.tbcarus.photo_cloud_client.library.LibraryRepository
import ru.tbcarus.photo_cloud_client.library.LibraryResult
import ru.tbcarus.photo_cloud_client.library.librarySessionFlow
import ru.tbcarus.photo_cloud_client.library.external.ExternalFiles
import ru.tbcarus.photo_cloud_client.library.original.OriginalCache
import ru.tbcarus.photo_cloud_client.library.thumbnail.LibraryThumbnails
import ru.tbcarus.photo_cloud_client.transfer.FakeDocuments
import ru.tbcarus.photo_cloud_client.transfer.FakeTransferRemote
import ru.tbcarus.photo_cloud_client.transfer.RemoteResult
import ru.tbcarus.photo_cloud_client.transfer.TransferManager
import java.io.IOException
import java.nio.file.Files
import java.util.Base64

/**
 * Плитка Library: тот же ViewModel и состояние, что у списка. Логика операций проверена в LibraryViewModelTest,
 * здесь — представление, его переключение и связь с общим состоянием.
 * Ресурсы библиотек в unit-тесты не подключены (includeAndroidResources меняет поведение других тестов), поэтому
 * выпадающее меню и диалоги Material3 здесь не открываются: их содержимое общее со списком и проверяется на устройстве.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35], qualifiers = "w411dp-h891dp", shadows = [PopupWindowResources::class])
class LibraryGridScreenTest {

    val compose = createAndroidComposeRule<ComponentActivity>()

    @get:Rule
    val rules: RuleChain = RuleChain.outerRule(ComposeTestSetup()).around(compose)

    private val fontScale = androidx.compose.runtime.mutableStateOf(1f)
    private val context = ApplicationProvider.getApplicationContext<Application>()
    private val root = FolderDto(1, null, "root", "ROOT")
    private val camera = FolderDto(2, 1, "Camera", "CAMERA")
    private val autoUploads = FolderDto(3, 1, "AutoUploads", "AUTO_UPLOADS")
    private val source = FolderDto(4, 3, "Phone", "USER", backupSource = "uuid-1")
    private val alpha = FolderDto(5, 1, "Alpha", "USER")
    private val many = FolderDto(6, 1, "Many", "USER")
    private val empty = FolderDto(7, 1, "Empty", "USER")

    private val jpeg = image(10, "photo.jpg", "image/jpeg")
    private val png = image(11, "picture.png", "image/png")
    private val webp = image(12, "image.webp", "image/webp")
    private val pdf = FileItemDto(id = 13, originalFilename = "doc.pdf", mimeType = "application/pdf", checksum = "c13", fileType = "DOCUMENT")
    private val heic = image(14, "fake.jpg", "image/heic")
    private val clip = FileItemDto(id = 15, originalFilename = "clip.mp4", mimeType = "video/mp4", checksum = "c15", fileType = "VIDEO")

    private val server = MockWebServer()
    private val repository = FakeRepository(root)
    private val tokens = InMemoryTokenStorage(tokensOf("alice"))
    private lateinit var baseUrlProvider: BaseUrlProvider
    private lateinit var viewModel: LibraryViewModel
    private lateinit var db: AppDatabase
    private lateinit var thumbnails: LibraryThumbnails

    @Before
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        val jpegBytes = javaClass.getResourceAsStream("/thumbnail/sample.jpg")!!.use { it.readBytes() }
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest) = MockResponse()
                .setHeader("Content-Type", "image/jpeg")
                .setHeader("Cache-Control", "max-age=86400, private")
                .setBody(Buffer().write(jpegBytes))
        }
        server.start()
        baseUrlProvider = BaseUrlProvider(mock(ServerPreferences::class.java)).apply { baseUrl = server.url("/").toString() }

        repository.children[root.id] = listOf(camera, autoUploads, alpha, many, empty)
        repository.children[autoUploads.id] = listOf(source)
        repository.files["${root.id}:0"] = FilePageDto(items = listOf(jpeg, png, webp, pdf, heic, clip))
        repository.files["${source.id}:0"] = FilePageDto(items = listOf(image(20, "synced.jpg", "image/jpeg")))
        repository.files["${many.id}:0"] = FilePageDto(items = (100L until 150L).map { image(it, "n$it.jpg", "image/jpeg") }, hasNext = true)
        repository.files["${many.id}:1"] = FilePageDto(items = (150L until 160L).map { image(it, "n$it.jpg", "image/jpeg") })

        val transfers = TransferManager(
            FakeTransferRemote(), FakeDocuments(context), Files.createTempDirectory("transfer").toFile(),
            librarySessionFlow(baseUrlProvider, tokens), UnconfinedTestDispatcher()
        )
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).allowMainThreadQueries().build()
        val sources = BackupSourceRepository(
            db.backupSourceDao(), FakeDisableRemote(), FakeAccess(context),
            FakeAccounts(BackupAccount(baseUrlProvider.baseUrl, "alice")), FakeScheduler(context)
        )
        // Внешнее открытие в этих тестах не доходит до Server: скачивание сразу отвечает отказом связи.
        val originals = OriginalCache(
            Files.createTempDirectory("originals").toFile(), Files.createTempDirectory("originals-tmp").toFile(),
            OriginalCache.MAX_BYTES, { _, _ -> RemoteResult.NetworkError(IOException("offline")) }, { Long.MAX_VALUE }
        )
        viewModel = LibraryViewModel(repository, baseUrlProvider, tokens, transfers, sources, ExternalFiles(originals), mock(ServerPreferences::class.java).apply {
            org.mockito.Mockito.`when`(libraryViewMode()).thenReturn(kotlinx.coroutines.flow.flowOf(LibraryViewMode.TILES_3))
            org.mockito.Mockito.`when`(libraryViewMode(true)).thenReturn(kotlinx.coroutines.flow.flowOf(LibraryViewMode.GALLERY))
        })
        thumbnails = LibraryThumbnails(
            context, OkHttpClient(), librarySessionFlow(baseUrlProvider, tokens), UnconfinedTestDispatcher(),
            Files.createTempDirectory("thumbnails").toFile()
        )
        compose.setContent {
            val density = androidx.compose.ui.platform.LocalDensity.current
            androidx.compose.runtime.CompositionLocalProvider(
                androidx.compose.ui.platform.LocalDensity provides androidx.compose.ui.unit.Density(density.density, fontScale.value)
            ) { LibraryScreen(viewModel, onOpenNetwork = {}, onOpenLogin = {}, thumbnails = thumbnails) }
        }
        compose.waitForIdle()
    }

    // Незакрытая база оставляет фоновые задачи Room, которые падают уже в следующих тестах.
    @After
    fun tearDown() {
        db.close()
        thumbnails.imageLoader.shutdown()
        server.shutdown()
        Dispatchers.resetMain()
    }

    private fun selectView(label: String) {
        compose.onNodeWithContentDescription("Представление файлов").performClick()
        compose.onNodeWithText(label).performClick()
        compose.waitForIdle()
    }

    private fun dismissMenu() {
        androidx.test.espresso.Espresso.pressBack()
        compose.waitForIdle()
        compose.onNode(isPopup()).assertDoesNotExist()
    }

    private fun toGrid() {
        if (viewModel.viewMode.value == LibraryViewMode.LIST) selectView("Плитки в 3 столбца")
        compose.waitForIdle()
    }

    private fun tile(name: String): androidx.compose.ui.test.SemanticsNodeInteraction {
        compose.onNodeWithTag(GRID_TAG).performScrollToNode(hasTestTag(TILE_TAG_PREFIX + name))
        return compose.onNodeWithTag(TILE_TAG_PREFIX + name)
    }

    private fun open(name: String) {
        tile(name).performClick()
        compose.waitForIdle()
    }

    private fun gridTags(): List<String> =
        compose.onNodeWithTag(GRID_TAG).onChildren().fetchSemanticsNodes()
            .mapNotNull { it.config.getOrElseNullable(SemanticsProperties.TestTag) { null } }

    private fun menuOf(name: String): androidx.compose.ui.test.SemanticsNodeInteraction {
        tile(name)
        return compose.onNode(hasContentDescription("Действия") and hasAnyAncestor(hasTestTag(TILE_TAG_PREFIX + name)))
    }

    private fun pressBack() {
        compose.activityRule.scenario.onActivity { it.onBackPressedDispatcher.onBackPressed() }
        compose.waitForIdle()
    }

    private fun checkedBoxes() = compose.onAllNodes(isToggleable() and isOn())

    @Test
    fun startsAsGridAndSwitchesBothWays() {
        compose.onNodeWithText("Файлы").assertDoesNotExist()
        compose.onNodeWithText("Корень").assertExists()
        assertEquals(LibraryViewMode.TILES_3, viewModel.viewMode.value)
        compose.onNodeWithTag(GRID_TAG).assertExists()
        compose.onNodeWithTag(LIST_TAG).assertDoesNotExist()
        selectView("Список")
        compose.onNodeWithTag(LIST_TAG).assertExists()
        toGrid()
        compose.onNodeWithTag(GRID_TAG).assertExists()
        compose.onNodeWithTag(LIST_TAG).assertDoesNotExist()
        selectView("Список")
        compose.waitForIdle()

        compose.onNodeWithTag(LIST_TAG).assertExists()
        compose.onNodeWithContentDescription("Представление файлов").assertExists()
    }

    @Test
    fun allThreeModesKeepUniformTilesAndContextActions() {
        listOf("Плитки в 2 столбца" to 2, "Плитки в 3 столбца" to 3).forEach { (label, columns) ->
            selectView(label)
            assertEquals(columns, viewModel.viewMode.value.columns)
            val cameraBounds = tile("Camera").fetchSemanticsNode().boundsInRoot
            val alphaBounds = tile("Alpha").fetchSemanticsNode().boundsInRoot
            val imageBounds = tile("photo.jpg").fetchSemanticsNode().boundsInRoot
            assertEquals(cameraBounds.width, imageBounds.width, 1f)
            assertEquals(cameraBounds.height, imageBounds.height, 1f)
            assertEquals(alphaBounds.height, imageBounds.height, 1f)
            menuOf("photo.jpg").performClick()
            compose.onNodeWithText("Переименовать").assertExists()
            dismissMenu()
        }
        selectView("Список")
        compose.onNodeWithTag(LIST_TAG).assertExists()
    }

    private fun checkCompactLayout() {
        val first = compose.onNodeWithTag(TILE_TAG_PREFIX + SHARED_SECTION_NAME).fetchSemanticsNode().boundsInRoot
        val second = compose.onNodeWithTag(TILE_TAG_PREFIX + GRANTED_SECTION_NAME).fetchSemanticsNode().boundsInRoot
        assertEquals(first.top, second.top, 1f)
        assertEquals(first.height, second.height, 1f)
        assertTrue(first.right <= second.left)
        for (label in listOf("Доступно мне", "Предоставлено")) {
            val layouts = mutableListOf<androidx.compose.ui.text.TextLayoutResult>()
            compose.onNodeWithText(label, useUnmergedTree = true).performSemanticsAction(
                androidx.compose.ui.semantics.SemanticsActions.GetTextLayoutResult
            ) { it(layouts) }
            assertEquals(1, layouts.single().lineCount)
            assertFalse(layouts.single().hasVisualOverflow)
        }
        val path = compose.onNodeWithTag("library-path").fetchSemanticsNode().boundsInRoot
        val add = compose.onNodeWithContentDescription("Добавить").fetchSemanticsNode().boundsInRoot
        assertTrue(path.right <= add.left)
        menuOf("Camera").performClick()
        compose.onNodeWithText("Поделиться").assertExists()
    }

    @org.robolectric.annotation.GraphicsMode(org.robolectric.annotation.GraphicsMode.Mode.NATIVE)
    @Test @Config(qualifiers = "w320dp-h720dp")
    fun compactLayoutOnNarrowPhone() = checkCompactLayout()

    @org.robolectric.annotation.GraphicsMode(org.robolectric.annotation.GraphicsMode.Mode.NATIVE)
    @Test @Config(qualifiers = "w600dp-h960dp")
    fun compactLayoutOnWideScreen() = checkCompactLayout()

    @org.robolectric.annotation.GraphicsMode(org.robolectric.annotation.GraphicsMode.Mode.NATIVE)
    @Test @Config(qualifiers = "w320dp-h720dp")
    fun enlargedFontKeepsSharedLabelsAndEqualHeight() {
        compose.runOnIdle { fontScale.value = 2f }
        val first = compose.onNodeWithTag(TILE_TAG_PREFIX + SHARED_SECTION_NAME).fetchSemanticsNode().boundsInRoot
        val second = compose.onNodeWithTag(TILE_TAG_PREFIX + GRANTED_SECTION_NAME).fetchSemanticsNode().boundsInRoot
        assertEquals(first.height, second.height, 1f)
        for (label in listOf("Доступно мне", "Предоставлено")) {
            val layouts = mutableListOf<androidx.compose.ui.text.TextLayoutResult>()
            compose.onNodeWithText(label, useUnmergedTree = true).performSemanticsAction(
                androidx.compose.ui.semantics.SemanticsActions.GetTextLayoutResult
            ) { it(layouts) }
            assertFalse(layouts.single().hasVisualOverflow)
        }
        compose.onNodeWithContentDescription(GRANTED_SECTION_NAME).assertExists()
    }

    @org.robolectric.annotation.GraphicsMode(org.robolectric.annotation.GraphicsMode.Mode.NATIVE)
    @Test @Config(qualifiers = "w320dp-h720dp")
    fun longPathAndFilenameKeepBackAndMenuAccessible() {
        val nested = FolderDto(80, alpha.id, "Очень длинное название вложенной папки с фотографиями", "USER")
        val longFile = jpeg.copy(originalFilename = "Фотография с очень длинным названием из летнего путешествия.jpg")
        repository.children[alpha.id] = listOf(nested)
        repository.files["${nested.id}:0"] = FilePageDto(items = listOf(longFile))
        open("Alpha")
        open(nested.name)
        val layouts = mutableListOf<androidx.compose.ui.text.TextLayoutResult>()
        compose.onNodeWithTag("library-path").performSemanticsAction(
            androidx.compose.ui.semantics.SemanticsActions.GetTextLayoutResult
        ) { it(layouts) }
        assertEquals(1, layouts.single().lineCount)
        assertTrue(layouts.single().isLineEllipsized(0))
        val path = compose.onNodeWithTag("library-path").fetchSemanticsNode().boundsInRoot
        val add = compose.onNodeWithContentDescription("Добавить").fetchSemanticsNode().boundsInRoot
        assertTrue(path.right <= add.left)
        val names = mutableListOf<androidx.compose.ui.text.TextLayoutResult>()
        compose.onNodeWithText(longFile.originalFilename.orEmpty(), useUnmergedTree = true).performSemanticsAction(
            androidx.compose.ui.semantics.SemanticsActions.GetTextLayoutResult
        ) { it(names) }
        assertEquals(2, names.single().lineCount)
        assertTrue(names.single().isLineEllipsized(1))
        menuOf(longFile.originalFilename.orEmpty()).performClick()
        compose.onNodeWithText("Переименовать").assertExists()
        dismissMenu()
        pressBack()
        compose.onNodeWithText("Корень / Alpha", substring = true).assertExists()
    }

    @Test
    fun switchingViewDoesNotReloadCatalog() {
        val before = repository.calls.toList()

        toGrid()
        selectView("Список")
        toGrid()

        assertEquals(before, repository.calls)
    }

    @Test
    fun gridKeepsListOrderFoldersThenFiles() {
        toGrid()

        // В ROOT первыми стоят виртуальные плитки «Доступно мне» и «Предоставлено мной», затем папки и файлы.
        assertEquals(
            listOf(SHARED_SECTION_NAME, GRANTED_SECTION_NAME, "Camera", "AutoUploads", "Alpha", "Many", "Empty", "photo.jpg", "picture.png", "image.webp",
                "doc.pdf", "fake.jpg", "clip.mp4")
                .map { TILE_TAG_PREFIX + it },
            // Последние плитки уходят за край экрана: порядок собирается до и после прокрутки к концу.
            (0..11).flatMap { compose.onNodeWithTag(GRID_TAG).performScrollToIndex(it); gridTags() }.distinct()
        )
    }

    @Test
    fun foldersKeepTheirIconsAndImagesGetThumbnails() {
        toGrid()

        compose.onNodeWithTag(FOLDER_ICON_TAG_PREFIX + "CAMERA", useUnmergedTree = true).assertExists()
        compose.onNodeWithTag(FOLDER_ICON_TAG_PREFIX + "AUTO_UPLOADS", useUnmergedTree = true).assertExists()
        // Robolectric без native graphics не декодирует картинку надёжно: проверяются запросы, а не пиксели.
        compose.onNodeWithTag(GRID_TAG).performScrollToIndex(9)
        compose.waitForIdle()
        val requested = (1..server.requestCount).map { server.takeRequest().path }.toSet()
        assertEquals(listOf(jpeg, png, webp).map { "/api/v1/files/${it.id}/thumbnail" }.toSet(), requested)
        compose.onNodeWithTag(GRID_TAG).performScrollToIndex(11)
        // PDF и HEIC под именем .jpg — значок типа, миниатюра не запрашивается.
        listOf(pdf, heic, clip).forEach {
            compose.onNodeWithTag(FILE_ICON_TAG_PREFIX + it.id, useUnmergedTree = true).assertExists()
            compose.onNodeWithTag(THUMBNAIL_TAG_PREFIX + it.id, useUnmergedTree = true).assertDoesNotExist()
        }
        open("AutoUploads")
        compose.onNodeWithTag(FOLDER_ICON_TAG_PREFIX + "ACTIVE_SOURCE", useUnmergedTree = true).assertExists()
    }

    @Test
    fun folderOpensFromTileAndViewSurvivesNavigation() {
        toGrid()
        open("Alpha")

        assertTrue(repository.calls.contains("children:${alpha.id}"))
        compose.onNodeWithText("Корень / Alpha", substring = true).assertExists()
        compose.onNodeWithText("Папка пуста").assertExists()
        assertTrue(viewModel.viewMode.value != LibraryViewMode.LIST)

        compose.onNodeWithContentDescription("К родительской папке").performClick()
        compose.waitForIdle()
        compose.onNodeWithTag(GRID_TAG).assertExists()
        tile("photo.jpg").assertExists()
    }

    @Test
    fun tappingImageOpensViewerFromGridAndList() {
        toGrid()
        val before = repository.calls.toList()

        tile("photo.jpg").performClick()
        compose.waitForIdle()
        assertEquals(jpeg.id, viewModel.viewerFileId.value)
        viewModel.closeViewer()
        // Документ и HEIC не открываются; запросов каталога нет.
        tile("doc.pdf").performClick()
        tile("fake.jpg").performClick()
        compose.waitForIdle()
        assertEquals(null, viewModel.viewerFileId.value)

        selectView("Список")
        compose.onNodeWithTag(LIST_TAG).performScrollToNode(androidx.compose.ui.test.hasText("picture.png"))
        compose.onNodeWithText("picture.png").performClick()
        compose.waitForIdle()
        assertEquals(png.id, viewModel.viewerFileId.value)
        assertEquals(before, repository.calls)
        compose.onNodeWithText("Выбрано", substring = true).assertDoesNotExist()
    }

    @Test
    fun tappingVideoOpensPlayerFromGridAndList() {
        toGrid()
        compose.onNodeWithTag(GRID_TAG).performScrollToIndex(11)

        tile("clip.mp4").performClick()
        compose.waitForIdle()
        assertEquals(clip.id, viewModel.videoFileId.value)
        assertEquals(null, viewModel.viewerFileId.value)
        viewModel.closeVideo()

        selectView("Список")
        compose.onNodeWithTag(LIST_TAG).performScrollToIndex(11)
        compose.onNodeWithText("clip.mp4").performClick()
        compose.waitForIdle()
        assertEquals(clip.id, viewModel.videoFileId.value)
        assertEquals(null, viewModel.viewerFileId.value)
    }

    @Test
    fun tappingPdfOpensDocumentViewerFromGridAndList() {
        toGrid()

        tile("doc.pdf").performClick()
        compose.waitForIdle()
        assertEquals(pdf.id, viewModel.pdfFileId.value)
        assertEquals(null, viewModel.viewerFileId.value)
        assertEquals(null, viewModel.videoFileId.value)
        viewModel.closePdf()

        selectView("Список")
        // Строки «Доступно мне» и «Предоставлено мной» в ROOT сдвигают файлы: PDF — десятая строка списка.
        compose.onNodeWithTag(LIST_TAG).performScrollToIndex(9)
        compose.onNodeWithText("doc.pdf").performClick()
        compose.waitForIdle()
        assertEquals(pdf.id, viewModel.pdfFileId.value)
    }

    @Test
    fun selectionModeTapTogglesInsteadOfOpeningViewer() {
        toGrid()
        tile("photo.jpg").performTouchInput { longClick() }
        tile("picture.png").performClick()
        compose.waitForIdle()

        assertEquals(null, viewModel.viewerFileId.value)
        compose.onNodeWithText("Выбрано: 2").assertExists()
    }

    @Test
    fun longPressSelectsAndTapsToggleSelectionThatSurvivesViewSwitch() {
        toGrid()

        tile("photo.jpg").performTouchInput { longClick() }
        compose.waitForIdle()
        compose.onNodeWithText("Выбрано: 1").assertExists()
        tile("picture.png").performClick()
        tile("image.webp").performClick()
        tile("image.webp").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("Выбрано: 2").assertExists()
        checkedBoxes().assertCountEquals(2)

        selectView("Список")
        compose.waitForIdle()
        compose.onNodeWithTag(LIST_TAG).assertExists()
        compose.onNodeWithText("Выбрано: 2").assertExists()
        checkedBoxes().assertCountEquals(2)
        assertEquals(setOf(jpeg.id, png.id), viewModel.uiState.value.selection!!.files.keys)
    }

    @Test
    fun menuButtonOnlyOnObjectsWithActions() {
        toGrid()

        // Действия плитки строятся теми же функциями, что у строки списка; кнопки нет у объектов без действий.
        // У Camera из действий только «Поделиться»: переименования, перемещения и удаления по-прежнему нет.
        listOf("photo.jpg", "doc.pdf", "Alpha", "Camera").forEach { menuOf(it).assertExists() }
        menuOf("AutoUploads").assertDoesNotExist()
        val camera = viewModel.uiState.value.folders.first { it.isCamera }
        assertTrue(viewModel.uiState.value.canShare(camera))
        assertFalse(viewModel.uiState.value.canRename(camera) || viewModel.uiState.value.canDelete(camera))
    }

    @Test
    fun activeSourceTreeKeepsRestrictions() {
        toGrid()
        open("AutoUploads")
        // Корень активного источника не меняется пользователем: в меню только «Поделиться».
        val phone = viewModel.uiState.value.folders.first { it.name == "Phone" }
        menuOf("Phone").assertExists()
        assertTrue(viewModel.uiState.value.canShare(phone))
        assertFalse(viewModel.uiState.value.canRename(phone) || viewModel.uiState.value.canMove(phone) ||
            viewModel.uiState.value.canDelete(phone))
        open("Phone")

        // В активном дереве объекты не выделяются; у файла остаётся только «Скачать», поэтому меню есть.
        tile("synced.jpg").performTouchInput { longClick() }
        compose.waitForIdle()
        compose.onNodeWithText("Выбрано", substring = true).assertDoesNotExist()
        menuOf("synced.jpg").assertExists()
        assertTrue(viewModel.uiState.value.inActiveSource)
        compose.onNodeWithContentDescription("Добавить").assertDoesNotExist()
    }

    @Test
    fun selectionFromGridFeedsGroupCommands() {
        toGrid()
        tile("photo.jpg").performTouchInput { longClick() }
        tile("doc.pdf").performClick()
        compose.waitForIdle()

        // Панель групповых команд та же, что в списке, и работает с выделением, сделанным в плитке.
        listOf("Переместить", "Копировать", "Удалить").forEach { compose.onNodeWithText(it).assertExists() }
        assertEquals(setOf(jpeg.id, pdf.id), viewModel.uiState.value.selection!!.files.keys)
        compose.onNodeWithText("Переместить").performClick()
        compose.waitForIdle()
        val group = viewModel.uiState.value.relocation!!.item as Relocated.Group
        assertEquals(setOf(jpeg.id, pdf.id), group.items.map { (it as LibraryItem.File).file.id }.toSet())
    }

    @Test
    fun gridLoadsNextPageNearEndOnce() {
        toGrid()
        open("Many")
        assertEquals(listOf("files:${many.id}:0"), repository.calls.filter { it.startsWith("files:${many.id}") })

        compose.onNodeWithTag(GRID_TAG).performScrollToIndex(49)
        compose.waitForIdle()
        compose.onNodeWithTag(GRID_TAG).performScrollToIndex(59)
        compose.waitForIdle()

        tile("n159.jpg").assertExists()
        assertEquals(listOf("files:${many.id}:0", "files:${many.id}:1"), repository.calls.filter { it.startsWith("files:${many.id}") })
    }

    @Test
    fun nextPageErrorIsShownInGridWithoutLosingTiles() {
        repository.failures["files:${many.id}:1"] = LibraryResult.NetworkError("Нет связи с сервером")
        toGrid()
        open("Many")

        compose.onNodeWithTag(GRID_TAG).performScrollToIndex(49)
        compose.waitForIdle()
        compose.onNodeWithTag(GRID_TAG).performScrollToIndex(50)
        compose.waitForIdle()

        compose.onNodeWithText("Повторить").assertExists()
        tile("n149.jpg").assertExists()
    }

    @Test
    fun emptyFolderAndCatalogErrorLookTheSameInGrid() {
        toGrid()
        open("Empty")
        compose.onNodeWithText("Папка пуста").assertExists()

        repository.failures["children:${root.id}"] = LibraryResult.NetworkError("Нет связи с сервером")
        compose.onNodeWithContentDescription("К родительской папке").performClick()
        compose.waitForIdle()

        compose.onNodeWithText("Повторить").assertExists()
        compose.onNodeWithTag(GRID_TAG).assertDoesNotExist()
    }

    @Test
    fun destinationPickerUsesListAndCancelReturnsGrid() {
        toGrid()
        tile("photo.jpg").performTouchInput { longClick() }
        compose.waitForIdle()
        compose.onNodeWithText("Переместить").performClick()
        compose.waitForIdle()

        compose.onNodeWithTag(LIST_TAG).assertExists()
        compose.onNodeWithTag(GRID_TAG).assertDoesNotExist()
        compose.onNodeWithContentDescription("Представление файлов").assertIsNotEnabled()
        compose.onNodeWithText("Отмена").performClick()
        compose.waitForIdle()

        compose.onNodeWithTag(GRID_TAG).assertExists()
        // Отмена возвращает и выделение.
        compose.onNodeWithText("Выбрано: 1").assertExists()
    }

    @Test
    fun backLeavesSelectionThenFolderInGrid() {
        toGrid()
        open("Alpha")
        compose.onNodeWithContentDescription("К родительской папке").assertExists()

        pressBack()

        compose.onNodeWithTag(GRID_TAG).assertExists()
        tile("Alpha").assertExists()
    }

    @Test
    fun accountAndServerChangeKeepGridAndReloadNewContext() {
        toGrid()
        tile("photo.jpg").performTouchInput { longClick() }
        compose.waitForIdle()

        tokens.saveTokens(tokensOf("bob"))
        compose.waitForIdle()
        compose.onNodeWithTag(GRID_TAG).assertExists()
        compose.onNodeWithText("Выбрано", substring = true).assertDoesNotExist()

        baseUrlProvider.baseUrl = "http://10.0.0.9:8080/"
        compose.waitForIdle()
        compose.onNodeWithTag(GRID_TAG).assertExists()
        assertEquals(3, repository.calls.count { it == "root" })
    }

    @Test
    fun galleryCameraDefaultAndOrdinaryPreferenceAreIndependent() {
        open("Camera")
        assertEquals(LibraryViewMode.GALLERY, viewModel.viewMode.value)
        selectView("Список")
        compose.onNodeWithContentDescription("К родительской папке").performClick()
        compose.waitForIdle()
        assertEquals(LibraryViewMode.TILES_3, viewModel.viewMode.value)
        selectView("Галерея")
        open("Camera")
        assertEquals(LibraryViewMode.LIST, viewModel.viewMode.value)
        selectView("Плитки в 2 столбца")
        compose.onNodeWithContentDescription("К родительской папке").performClick()
        compose.waitForIdle()
        assertEquals(LibraryViewMode.GALLERY, viewModel.viewMode.value)
    }

    @Test
    fun galleryHasSquareMediaNoLabelsAndKeepsMixedContentAndActions() {
        selectView("Галерея")
        tile("photo.jpg").assertExists()
        compose.onNodeWithText("photo.jpg").assertDoesNotExist()
        menuOf("photo.jpg").assertDoesNotExist()
        val bounds = tile("photo.jpg").fetchSemanticsNode().boundsInRoot
        assertEquals(bounds.width, bounds.height, 1f)
        compose.onNodeWithText("doc.pdf").assertExists()
        compose.onNodeWithText("Alpha").assertExists()
        compose.onNodeWithContentDescription("Видео", useUnmergedTree = true).assertExists()
        tile("fake.jpg").assertExists()
        compose.onNodeWithTag(FILE_ICON_TAG_PREFIX + heic.id, useUnmergedTree = true).assertExists()
        tile("photo.jpg").performTouchInput { longClick() }
        compose.onNodeWithText("Выбрано: 1").assertExists()
        compose.onNodeWithContentDescription("Действия").performClick()
        listOf("Скачать", "Поделиться", "Переименовать").forEach { compose.onNodeWithText(it).assertExists() }
        dismissMenu()
        tile("picture.png").performClick()
        compose.onNodeWithText("Выбрано: 2").assertExists()
        compose.onNodeWithContentDescription("Действия").assertDoesNotExist()
        compose.onNodeWithText("Копировать").assertExists()
        assertEquals(null, viewModel.viewerFileId.value)
    }

    @Test
    fun galleryLargeCatalogLoadsLazilyAndKeepsPositionAfterViewer() {
        selectView("Галерея")
        open("Many")
        assertEquals(1, repository.calls.count { it.startsWith("files:${many.id}") })
        assertTrue(server.requestCount < 50)
        compose.onNodeWithTag(GRID_TAG).performScrollToIndex(40)
        compose.waitForIdle()
        val before = compose.onNodeWithTag(TILE_TAG_PREFIX + "n140.jpg").fetchSemanticsNode().boundsInRoot
        compose.onNodeWithTag(TILE_TAG_PREFIX + "n140.jpg").performClick()
        compose.waitForIdle()
        assertEquals(140L, viewModel.viewerFileId.value)
        viewModel.closeViewer()
        compose.waitForIdle()
        assertEquals(before, compose.onNodeWithTag(TILE_TAG_PREFIX + "n140.jpg").fetchSemanticsNode().boundsInRoot)
        compose.onNodeWithTag(GRID_TAG).performScrollToIndex(59)
        compose.waitForIdle()
        assertEquals(2, repository.calls.count { it.startsWith("files:${many.id}") })
    }

    @Test
    fun galleryReadOnlyMediaKeepsDownloadOnLongPress() {
        selectView("Галерея")
        open("AutoUploads")
        open("Phone")
        tile("synced.jpg").performTouchInput { longClick() }
        compose.onNodeWithText("Скачать").assertExists()
        compose.onNodeWithText("Выбрано", substring = true).assertDoesNotExist()
        compose.onNodeWithText("Удалить").assertDoesNotExist()
    }

    private fun image(id: Long, name: String, mime: String) =
        FileItemDto(id = id, originalFilename = name, mimeType = mime, checksum = "c$id", fileType = "IMAGE")

    private fun tokensOf(subject: String): Tokens {
        val payload = """{"sub":"$subject"}""".toByteArray()
        return Tokens("header.${Base64.getUrlEncoder().withoutPadding().encodeToString(payload)}.signature", "refresh-$subject")
    }

    private class FakeDisableRemote : BackupSourceRemote(mock(ApiServiceFactory::class.java)) {
        override suspend fun disable(folderId: Long): DisableOutcome = DisableOutcome.Disabled
    }

    /** Каталог в памяти: ответы чтения и удаления, журнал вызовов. */
    private class FakeRepository(private val root: FolderDto) : LibraryRepository(mock(ApiServiceFactory::class.java)) {
        val calls = mutableListOf<String>()
        val children = HashMap<Long, List<FolderDto>>()
        val files = HashMap<String, FilePageDto>()
        val failures = HashMap<String, LibraryResult.Failure>()

        override suspend fun getRoot(): LibraryResult<FolderDto> = answer("root", root)

        override suspend fun getChildren(folderId: Long): LibraryResult<List<FolderDto>> =
            answer("children:$folderId", children[folderId].orEmpty())

        override suspend fun getFiles(folder: FolderDto, page: Int): LibraryResult<FilePageDto> =
            answer("files:${folder.id}:$page", files["${folder.id}:$page"] ?: FilePageDto(items = emptyList()))

        override suspend fun deleteFile(fileId: Long): LibraryResult<Unit> = answer("deleteFile:$fileId", Unit)

        override suspend fun deleteFolder(folderId: Long): LibraryResult<Unit> = answer("deleteFolder:$folderId", Unit)

        private fun <T> answer(key: String, value: T): LibraryResult<T> {
            calls += key
            return failures[key] ?: LibraryResult.Success(value)
        }
    }
}

// В JVM-сборке нет ресурсов AAR. Подставляем только служебный заголовок окна Popup;
// содержимое меню, обработчики и проверки экрана остаются настоящими.
@org.robolectric.annotation.Implements(android.content.res.Resources::class)
class PopupWindowResources : org.robolectric.shadows.ShadowResources() {
    @org.robolectric.annotation.RealObject
    private lateinit var resources: android.content.res.Resources

    @org.robolectric.annotation.Implementation
    protected fun getString(id: Int): String =
        if (id == androidx.compose.ui.R.string.default_popup_window_title) "Всплывающее окно"
        else if (id == androidx.compose.material3.R.string.m3c_dialog) "Диалог"
        else org.robolectric.util.reflector.Reflector.reflector(DirectResources::class.java, resources).getString(id)

    @org.robolectric.util.reflector.ForType(android.content.res.Resources::class)
    interface DirectResources {
        @org.robolectric.util.reflector.Direct
        fun getString(id: Int): String
    }
}
