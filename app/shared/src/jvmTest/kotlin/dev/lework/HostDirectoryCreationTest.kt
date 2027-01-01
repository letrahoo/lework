package dev.lework

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asSkiaBitmap
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.dp
import dev.lework.platform.JvmPlatformTestHooks
import dev.lework.protocol.ErrorCode
import dev.lework.protocol.HostDirBrowseResult
import dev.lework.protocol.ProtocolJson
import dev.lework.protocol.ViewerRole
import dev.lework.store.ConsoleStore
import dev.lework.store.ConsoleUiState
import dev.lework.transport.HubTransport
import dev.lework.transport.RpcCallException
import dev.lework.ui.ConsoleApp
import kotlinx.coroutines.CompletableDeferred
import org.jetbrains.skia.EncodedImageFormat
import org.jetbrains.skia.Image
import java.io.File
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class HostDirectoryCreationTest {
    @BeforeTest
    fun setup() {
        JvmPlatformTestHooks.reset()
        JvmPlatformTestHooks.simulateDesktopLayout = true
        JvmPlatformTestHooks.savedToken = "test_picker_token"
        JvmPlatformTestHooks.savedUserName = "Tester"
        JvmPlatformTestHooks.candidateUrls = listOf("https://192.0.2.1:64450")
    }

    @AfterTest
    fun tearDown() = JvmPlatformTestHooks.reset()

    @Test
    fun createEntersNewDirectoryButOnlyConfirmAddsIt() = runComposeUiTest {
        val home = "/home/dev"
        val base = FakeHubTransport()
        val created = mutableListOf<Pair<String, String>>()
        val finishCreate = CompletableDeferred<Unit>()
        val transport = object : HubTransport by base {
            override suspend fun browseHostDirectories(path: String?): HostDirBrowseResult =
                base.browseHostDirectories(path).copy(canCreateDirectory = true)

            override suspend fun createHostDirectory(parentPath: String, name: String): HostDirBrowseResult {
                created.add(parentPath to name)
                if (name == "work") throw RpcCallException(ErrorCode.CONFLICT, "目录「work」已存在")
                finishCreate.await()
                return HostDirBrowseResult(path = "$parentPath/$name", parentPath = parentPath, homePath = home, canCreateDirectory = true)
            }
        }
        lateinit var store: ConsoleStore
        setContent {
            val scope = rememberCoroutineScope()
            store = remember { ConsoleStore(scope, transport) }
            Box(Modifier.size(1280.dp, 820.dp)) { ConsoleApp(externalStore = store, autoBootstrap = true) }
        }
        waitUntil(timeoutMillis = 5_000) { store.state.value.hasEnteredWorkspace }
        onNodeWithTag("drawer_btn_add_directory").performClick()
        onNodeWithTag("host_dir_browser_confirm_btn").assertIsNotEnabled()
        System.getenv("LEWORK_CAPTURE_DIR")?.let { dir ->
            val bitmap = onNodeWithTag("desktop_host_dir_browser_dialog").captureToImage().asSkiaBitmap()
            val png = Image.makeFromBitmap(bitmap).encodeToData(EncodedImageFormat.PNG)
            File(dir, "host-directory-picker.png").writeBytes(checkNotNull(png).bytes)
        }
        onNodeWithTag("host_dir_new_btn").assertIsDisplayed().performClick()
        val input = onNodeWithTag("host_dir_new_name")
        input.performTextInput("放弃创建")
        input.performKeyInput { pressKey(Key.Escape) }
        input.assertDoesNotExist()
        assertTrue(created.isEmpty())
        onNodeWithTag("host_dir_new_btn").performClick()
        val confirm = onNodeWithTag("host_dir_new_confirm")
        input.assertIsFocused().performTextReplacement("one/two")
        confirm.assertIsNotEnabled()
        input.performTextReplacement("work")
        confirm.performClick()
        onNodeWithText("目录「work」已存在").assertIsDisplayed()
        input.assertTextContains("work")
        assertEquals(home, store.state.value.hostDirBrowserPath)

        input.performTextReplacement(" 新项目 ")
        input.performKeyInput { pressKey(Key.Enter) }
        confirm.assertIsNotEnabled()
        onNodeWithText("正在创建…").assertIsDisplayed()
        // A second submit while the RPC is pending must not touch the host a second time.
        runOnIdle { store.createHostDirectory(home, "新项目") { error(it) } }
        assertEquals(listOf(home to "work", home to "新项目"), created)
        runOnIdle { finishCreate.complete(Unit) }
        waitUntil(timeoutMillis = 5_000) { store.state.value.hostDirBrowserPath == "$home/新项目" }
        input.assertDoesNotExist()
        assertTrue(base.addedWorkspacePaths.isEmpty())
        onNodeWithTag("host_dir_browser_confirm_btn").assertIsEnabled().performClick()
        waitUntil(timeoutMillis = 5_000) { !store.state.value.hostDirBrowserOpen }
        assertEquals(listOf("$home/新项目"), base.addedWorkspacePaths)
    }

    @Test
    fun writePermissionBelongsOnlyToTheHostThatReturnedTheListing() {
        val legacy = ProtocolJson.decodeFromString(HostDirBrowseResult.serializer(), """{"path":"/home/dev","homePath":"/home/dev","entries":[]}""")
        assertFalse(legacy.canCreateDirectory)
        val readOnly = ConsoleUiState(activeHostId = "a")
        assertFalse(readOnly.canCreateHostDirectory)
        val writable = readOnly.copy(hostDirBrowserWritableHostId = "a")
        assertTrue(writable.canCreateHostDirectory)
        assertFalse(writable.copy(activeHostId = "b").canCreateHostDirectory)
        assertFalse(writable.copy(viewerRole = ViewerRole.FAMILY_MEMBER).canCreateHostDirectory)
    }
}
