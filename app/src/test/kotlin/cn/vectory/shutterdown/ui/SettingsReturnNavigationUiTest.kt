// SPDX-License-Identifier: GPL-3.0-only
package cn.vectory.shutterdown.ui

import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isSelectable
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.NavHostController
import androidx.navigation.compose.rememberNavController
import cn.vectory.shutterdown.core.PrivateAssetInspector
import cn.vectory.shutterdown.core.RawCaptureTags
import cn.vectory.shutterdown.core.ImportedInspection
import cn.vectory.shutterdown.core.Server
import cn.vectory.shutterdown.core.SourceAccess
import cn.vectory.shutterdown.core.VaultResult
import cn.vectory.shutterdown.platform.media.AndroidMediaSource
import cn.vectory.shutterdown.storage.VaultRepository
import com.kyant.backdrop.backdrops.LayerBackdrop
import java.io.File
import java.lang.reflect.Field
import java.nio.channels.FileChannel
import java.nio.file.StandardOpenOption
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w480dp-h900dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class SettingsReturnNavigationUiTest {
    private val compose = createComposeRule()
    private val queueScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private lateinit var syncerField: Field
    private lateinit var originalSyncer: Any
    private lateinit var repository: VaultRepository

    @get:Rule
    val rule = withComposeTestActivity(compose)

    @Before fun openRepository() {
        val app = RuntimeEnvironment.getApplication()
        syncerField = Class.forName("cn.vectory.shutterdown.storage.PrivateVaultFiles")
            .getDeclaredField("directorySyncer").apply { isAccessible = true }
        originalSyncer = requireNotNull(syncerField.get(null))
        val hostSyncer: (File) -> Unit = { dir -> FileChannel.open(dir.toPath(), StandardOpenOption.READ).use { it.force(true) } }
        syncerField.set(null, hostSyncer)
        repository = VaultRepository(app)
    }

    @After fun stopQueue() {
        queueScope.cancel()
        if (::repository.isInitialized) repository.close()
        if (::originalSyncer.isInitialized) syncerField.set(null, originalSyncer)
    }

    private fun <V : ViewModel> singleFactory(createVm: () -> V): ViewModelProvider.Factory =
        object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T = createVm() as T
        }

    @Test fun `new server is selected once on return and rebuild restores drafts without the password`() {
        val app = RuntimeEnvironment.getApplication()
        val queue = UploadQueueRuntime(hostScope = queueScope, remoteOverride = { error("No remote calls in this test") })
        val restoration = StateRestorationTester(compose)
        lateinit var navController: NavHostController
        val noInspector = PrivateAssetInspector { ImportedInspection("image/jpeg", 1, 1, 1, RawCaptureTags(null, null, null)) }
        restoration.setContent {
            val session = viewModel<SessionViewModel>()
            val library = viewModel<LibraryViewModel>(factory = singleFactory { LibraryViewModel(app, session, repository, AtomicBoolean(true)) })
            val imports = viewModel<ImportFlowViewModel>(factory = singleFactory {
                ImportFlowViewModel(app, session, repository, noInspector, { error("unused") }, { SourceAccess.DENIED }, { VaultResult.Rejected("unused") }, { _, _ -> VaultResult.Rejected("unused") })
            })
            val sourceDelete = viewModel<SourceDeleteViewModel>(factory = singleFactory {
                SourceDeleteViewModel(app, session, repository, AndroidMediaSource(app)) { _, _ -> VaultResult.Rejected("unused") }
            })
            val upload = viewModel<UploadViewModel>(factory = UploadViewModel.factory(app, session, repository, queue))
            val settings = viewModel<SettingsViewModel>(factory = SettingsViewModel.factory(app, repository))
            val servers by library.servers.collectAsStateWithLifecycle()
            val nav = rememberNavController()
            SideEffect { navController = nav }
            val scope = rememberCoroutineScope()
            val feedback = remember(scope) { FeedbackController(scope, SnackbarHostState()) }
            val backdrops = remember { PageBackdrops<LayerBackdrop>() }
            ShutterDownTheme {
                AppNavHost(
                    navController = nav,
                    pageChrome = PageChrome(0.dp, 0.dp, chromeVisible = true, chromeFraction = { 1f }),
                    model = library,
                    ui = LibraryUiState(),
                    photos = emptyList(),
                    photosLoaded = true,
                    serversOrNull = servers,
                    targetsOrNull = emptyList(),
                    settingsLaunchError = null,
                    onDismissSettingsLaunchError = {},
                    importFlow = imports,
                    sourceDelete = sourceDelete,
                    upload = upload,
                    uploadUi = UploadUiState(),
                    settings = settings,
                    feedback = feedback,
                    lockEnabled = true,
                    onToggleLock = {},
                    pageBackdrops = backdrops,
                )
            }
        }

        val addServer = compose.onNodeWithText("添加服务器")
        compose.runOnIdle { navController.navigate(AppDestination.TargetEdit.route(null)) }
        compose.waitUntil(5_000) { compose.onAllNodes(hasText("添加服务器")).fetchSemanticsNodes().size == 1 }
        addServer.assertIsDisplayed().performClick()
        compose.runOnIdle { assertEquals(AppDestination.ServerEdit.route, navController.currentDestination?.route) }

        val serverName = "New server"
        val host = "nas.local"
        val user = "photo-user"
        val password = "test-only-draft"
        field("昵称（必填）").performScrollTo().performTextReplacement(serverName)
        field("服务器地址").performScrollTo().performTextReplacement(host)
        field("用户名").performScrollTo().performTextReplacement(user)
        field("密码").performScrollTo().performTextReplacement(password)
        assertEquals(password.length, field("密码").editableText().length)

        restoration.emulateSavedInstanceStateRestore()

        compose.runOnIdle { assertEquals(AppDestination.ServerEdit.route, navController.currentDestination?.route) }
        assertEquals(serverName, field("昵称（必填）").editableText())
        assertEquals(host, field("服务器地址").editableText())
        assertEquals(user, field("用户名").editableText())
        assertEquals("", field("密码").editableText())

        // A second server makes the returned selection distinguishable from selecting the first available row.
        val other = Server(id = "other-server", displayName = "Another server", host = "other.local", username = user)
        assertTrue(runBlocking { repository.saveServer(other) } is VaultResult.Success)
        compose.onNodeWithContentDescription("保存").performScrollTo().performClick()
        val newRow = isSelectable() and hasText(serverName)
        compose.waitUntil(5_000) { compose.onAllNodes(newRow).fetchSemanticsNodes().size == 1 }
        val newServer = runBlocking { repository.servers.first().single { it.displayName == serverName } }
        val otherRow = isSelectable() and hasText(other.displayName)
        val targetDraft = field("目标昵称（必填）")
        compose.onNode(newRow).assertIsSelected()
        compose.onNode(otherRow).assertIsNotSelected()
        compose.runOnIdle {
            val target = requireNotNull(navController.currentBackStackEntry)
            assertEquals(AppDestination.TargetEdit.route, target.destination.route)
            assertNull(target.savedStateHandle.get<String>("addedServerId"))
        }
        assertEquals(host, newServer.host)
        assertNull(newServer.secretRef)

        targetDraft.performScrollTo().performTextReplacement("Target draft")
        compose.onNode(otherRow).performScrollTo().performClick()
        restoration.emulateSavedInstanceStateRestore()

        compose.onNode(otherRow).assertIsSelected()
        compose.onNode(newRow).assertIsNotSelected()
        assertEquals("Target draft", targetDraft.editableText())
    }

    private fun field(label: String) = compose.onNode(hasSetTextAction() and hasText(label))

    private fun SemanticsNodeInteraction.editableText(): String =
        fetchSemanticsNode().config[SemanticsProperties.EditableText].text
}
