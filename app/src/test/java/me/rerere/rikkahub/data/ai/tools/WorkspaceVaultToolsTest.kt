package me.rerere.rikkahub.data.ai.tools

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.R
import me.rerere.rikkahub.TestPlatformSupport
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.db.dao.WorkspaceDAO
import me.rerere.rikkahub.data.db.entity.WorkspaceEntity
import me.rerere.rikkahub.data.model.StorageMountKind
import me.rerere.rikkahub.data.model.WorkspaceStorageMount
import me.rerere.rikkahub.data.repository.WorkspaceRepository
import me.rerere.rikkahub.data.workspace.WorkspaceFileDelivery
import me.rerere.rikkahub.data.workspace.WorkspaceFileReference
import me.rerere.rikkahub.data.workspace.workspaceFileError
import me.rerere.rikkahub.ui.pages.extensions.workspace.saveWorkspaceEditorText
import me.rerere.rikkahub.utils.JsonInstant
import me.rerere.workspace.RootfsInstaller
import me.rerere.workspace.WorkspaceFileEntry
import me.rerere.workspace.WorkspaceManager
import me.rerere.workspace.WorkspaceShellStatus
import me.rerere.workspace.WorkspaceType
import me.rerere.workspace.ssh.SshConnectionPool
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardWatchEventKinds.ENTRY_CREATE
import java.util.concurrent.TimeUnit

private class InMemoryWorkspaceDao : WorkspaceDAO {
    private val store = MutableStateFlow<Map<String, WorkspaceEntity>>(emptyMap())

    override fun listFlow(): Flow<List<WorkspaceEntity>> =
        store.map { map -> map.values.sortedByDescending { it.updatedAt } }

    override suspend fun getById(id: String): WorkspaceEntity? = store.value[id]

    override suspend fun upsert(workspace: WorkspaceEntity) {
        store.value = store.value + (workspace.id to workspace)
    }

    override suspend fun getAll(): List<WorkspaceEntity> = store.value.values.toList()

    override suspend fun updateShellStatus(id: String, shellStatus: String, updatedAt: Long): Int {
        val current = store.value[id] ?: return 0
        store.value = store.value + (id to current.copy(shellStatus = shellStatus, updatedAt = updatedAt))
        return 1
    }

    override suspend fun setShellCompatibilityMode(id: String, enabled: Boolean, updatedAt: Long): Int {
        val current = store.value[id] ?: return 0
        store.value = store.value + (id to current.copy(shellCompatibilityMode = enabled, updatedAt = updatedAt))
        return 1
    }

    override suspend fun deleteById(id: String): Int {
        val existed = id in store.value
        store.value = store.value - id
        return if (existed) 1 else 0
    }
}

private class FakePreferencesDataStore : DataStore<Preferences> {
    private val state = MutableStateFlow(emptyPreferences())
    override val data: Flow<Preferences> = state
    override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences {
        val next = transform(state.value)
        state.value = next
        return next
    }
}

class WorkspaceVaultToolsTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var storeScope: CoroutineScope
    private lateinit var sshPool: SshConnectionPool
    private lateinit var dao: InMemoryWorkspaceDao
    private lateinit var manager: WorkspaceManager
    private lateinit var repository: WorkspaceRepository
    private lateinit var vaultDir: File
    private val workspaceId = "ws-vault-test"

    @Before
    fun setUp() = runTest {
        storeScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        sshPool = SshConnectionPool()
        dao = InMemoryWorkspaceDao()
        manager = WorkspaceManager(baseDir = tempFolder.newFolder("workspaces"))
        val settingsStore = SettingsStore(FakePreferencesDataStore(), storeScope) { _, _ -> }
        repository = WorkspaceRepository(
            dao = dao,
            manager = manager,
            rootfsInstaller = RootfsInstaller(manager),
            settingsStore = settingsStore,
            sshPool = sshPool,
        )

        vaultDir = tempFolder.newFolder("ObsidianVault")
        File(vaultDir, ".obsidian").apply {
            mkdirs()
            File(this, "app.json").writeText("""{"vimMode":true}""")
            File(this, "workspace.json").writeText("""{"main":"secret-obsidian-token"}""")
        }

        manager.ensureWorkspace(workspaceId)
        val mount = WorkspaceStorageMount(
            path = vaultDir.absolutePath,
            writable = true,
            alias = "vault",
            kind = StorageMountKind.OBSIDIAN_VAULT,
        )
        dao.upsert(
            WorkspaceEntity(
                id = workspaceId,
                name = "知识库",
                root = workspaceId,
                shellStatus = WorkspaceShellStatus.READY.name,
                createdAt = 1_000L,
                updatedAt = 1_000L,
                storageMounts = JsonInstant.encodeToString(listOf(mount)),
            )
        )
    }

    @After
    fun tearDown() {
        sshPool.close()
        storeScope.cancel()
    }

    @Test
    fun workspaceDeliveryRechecksDeletedFilesAndAcceptsEmptyFiles() = runTest {
        // Test /workspace independently of the vault fixture's host-specific bind mount.
        val id = "ws-delivery"
        manager.ensureWorkspace(id)
        dao.upsert(WorkspaceEntity(id = id, name = "Delivery", root = id, createdAt = 1L, updatedAt = 1L))
        assertEquals("/workspace", repository.layout(id)?.workspaceDir)
        val delivery = WorkspaceFileDelivery(repository)
        val reference = WorkspaceFileReference("/workspace/a+b%20.txt", WorkspaceFileReference.Source.TOOL)
        val file = File(manager.filesDir(id), "a+b%20.txt")
        assertNull(delivery.inspect(id, reference))
        file.writeText("")
        assertEquals(0L, delivery.inspect(id, reference)?.sizeBytes)
        file.writeText("ready")
        val output = ByteArrayOutputStream()
        delivery.writeTo(id, reference, output)
        assertEquals("ready", output.toString(Charsets.UTF_8.name()))
        assertTrue(file.delete())
        assertNull(delivery.inspect(id, reference))
        val failure = runCatching { delivery.writeTo(id, reference, output) }.exceptionOrNull()
        assertTrue(failure is FileNotFoundException)
        assertEquals(R.string.chat_workspace_file_unavailable, (failure as Exception).workspaceFileError())
        assertEquals("ready", output.toString(Charsets.UTF_8.name()))
    }

    @Test
    fun workspaceSearchNotesMatchesTitleFrontmatterTagsHeadingsAndSkipsIgnoredAndBinary() = runTest {
        assumeTrue(
            "WorkspaceStorageMount 使用 POSIX 绝对路径作为 PRoot guest 挂载点，Windows 盘符路径不适用",
            TestPlatformSupport.isPosixHost,
        )
        File(vaultDir, "Projects").apply {
            mkdirs()
            File(this, "minis-roadmap.md").writeText(
                """
                ---
                title: "Minis 知识库路线图"
                tags: [obsidian, #second-brain, roadmap]
                ---

                # 架构里程碑

                ```markdown
                # 代码块内的伪标题不应被识别为章节
                ```

                ## 分享闭环设计
                支持从系统分享一键归档 Markdown 到 Inbox 目录。
                """.trimIndent()
            )
        }
        File(vaultDir, "Daily").apply {
            mkdirs()
            File(this, "2026-12-30.markdown").writeText(
                """
                ---
                tags:
                  - journal
                  - deep-work
                ---
                # 今日复盘
                完成了笔记检索工具与原子写入测试。
                """.trimIndent()
            )
        }
        // 受保护/忽略目录与含 NUL 字节的二进制伪 .md 必须全部跳过
        File(vaultDir, ".obsidian/plugins/secret").apply {
            mkdirs()
            File(this, "README.md").writeText("# HiddenTokenAlpha\nsecret-obsidian-token")
        }
        File(vaultDir, ".git/info").apply {
            mkdirs()
            File(this, "git-hidden.md").writeText("# HiddenTokenAlpha")
        }
        File(vaultDir, "node_modules/pkg").apply {
            mkdirs()
            File(this, "README.md").writeText("# HiddenTokenAlpha")
        }
        File(vaultDir, "Corrupt").apply {
            mkdirs()
            File(this, "binary.md").writeBytes(
                "HiddenTokenAlpha\u0000binary-payload".toByteArray(Charsets.UTF_8)
            )
        }

        val tools = createWorkspaceTools(
            workspaceId = workspaceId,
            workspaceRepository = repository,
        )
        val searchTool = tools.firstOrNull { it.name == "workspace_search_notes" }
        assertNotNull("workspace_search_notes should be registered", searchTool)
        assertFalse(searchTool!!.needsApproval(buildJsonObject { put("query", "roadmap") }))

        // 1) 按 YAML frontmatter tag 命中，返回完整章节大纲（不含代码块围栏内伪标题）
        val tagResult = executeJsonTool(searchTool, buildJsonObject { put("query", "second-brain") })
        assertEquals(1, tagResult["totalMatches"]!!.jsonPrimitive.int)
        val firstMatch = tagResult["results"]!!.jsonArray.single().jsonObject
        assertEquals("Minis 知识库路线图", firstMatch["title"]!!.jsonPrimitive.content)
        val matchedOn = firstMatch["matchedOn"]!!.jsonArray.map { it.jsonPrimitive.content }
        assertTrue("Expected tag match, got $matchedOn", "tag" in matchedOn)
        val outlineHeadings = firstMatch["headings"]!!.jsonArray.map { it.jsonPrimitive.content }
        assertEquals(listOf("# 架构里程碑", "## 分享闭环设计"), outlineHeadings)

        // 2) 按 # heading 精确命中章节，且代码块围栏内的 `# 伪标题` 不会被误判为 heading 命中
        val headingResult = executeJsonTool(searchTool, buildJsonObject { put("query", "分享闭环设计") })
        assertEquals(1, headingResult["totalMatches"]!!.jsonPrimitive.int)
        val headingMatchObj = headingResult["results"]!!.jsonArray.single().jsonObject
        val headingMatchedOn = headingMatchObj["matchedOn"]!!.jsonArray.map { it.jsonPrimitive.content }
        assertTrue("heading" in headingMatchedOn)
        assertEquals(
            listOf("## 分享闭环设计"),
            headingMatchObj["headings"]!!.jsonArray.map { it.jsonPrimitive.content }
        )

        val fencedQueryResult = executeJsonTool(searchTool, buildJsonObject { put("query", "代码块内的伪标题") })
        val fencedMatchedOn = fencedQueryResult["results"]!!.jsonArray.single().jsonObject["matchedOn"]!!
            .jsonArray.map { it.jsonPrimitive.content }
        assertFalse("Fenced code comment must not match as heading", "heading" in fencedMatchedOn)

        // 3) 多行 YAML tag 与 .markdown 扩展名命中
        val multilineTagResult = executeJsonTool(searchTool, buildJsonObject { put("query", "deep-work") })
        assertEquals(1, multilineTagResult["totalMatches"]!!.jsonPrimitive.int)
        assertTrue(
            multilineTagResult["results"]!!.jsonArray.single().jsonObject["path"]!!
                .jsonPrimitive.content.endsWith("/Daily/2026-12-30.markdown")
        )

        // 4) .obsidian / .git / node_modules / 二进制 NUL 文件绝不泄露到检索结果
        val hiddenResult = executeJsonTool(searchTool, buildJsonObject { put("query", "HiddenTokenAlpha") })
        assertEquals(0, hiddenResult["totalMatches"]!!.jsonPrimitive.int)

        // 5) max_results 与单条 snippet 长度边界
        File(vaultDir, "Projects/long.md").writeText("# Long\n" + "长段落内容验证".repeat(120))
        val boundedResult = executeJsonTool(
            searchTool,
            buildJsonObject {
                put("query", "长段落内容验证")
                put("max_results", 1)
            },
        )
        assertEquals(1, boundedResult["results"]!!.jsonArray.size)
        val snippet = boundedResult["results"]!!.jsonArray.single().jsonObject["snippet"]!!.jsonPrimitive.content
        assertTrue("Snippet should be bounded, length=${snippet.length}", snippet.length <= 240)
    }

    @Test
    fun workspaceWriteAndEditRejectObsidianPathsIncludingTraversalCaseAndSymlink() = runTest {
        assumeTrue(
            "WorkspaceStorageMount 使用 POSIX 绝对路径作为 PRoot guest 挂载点，Windows 盘符路径不适用",
            TestPlatformSupport.isPosixHost,
        )
        val notesDir = File(vaultDir, "Notes").apply { mkdirs() }
        // 在挂载目录内创建指向 .obsidian 的真实符号链接，验证软链逃逸同样被拒绝
        val symlinkToObsidian = File(notesDir, "obsidian-link")
        Files.createSymbolicLink(symlinkToObsidian.toPath(), File(vaultDir, ".obsidian").toPath())

        val tools = createWorkspaceTools(
            workspaceId = workspaceId,
            workspaceRepository = repository,
        )
        val writeTool = tools.first { it.name == "workspace_write_file" }
        val editTool = tools.first { it.name == "workspace_edit_file" }

        val forbiddenPaths = listOf(
            "${vaultDir.absolutePath}/.obsidian/app.json",
            "${vaultDir.absolutePath}/Notes/../.obsidian/app.json",
            "${vaultDir.absolutePath}/.Obsidian/plugins/evil.json",
            "${vaultDir.absolutePath}/Notes/obsidian-link/app.json",
        )

        for (badPath in forbiddenPaths) {
            assertThrows("write should reject $badPath", ObsidianProtectedPathException::class.java) {
                kotlinx.coroutines.runBlocking {
                    writeTool.execute(
                        buildJsonObject {
                            put("path", badPath)
                            put("text", """{"vimMode":false}""")
                            put("overwrite", true)
                        }
                    )
                }
            }
            assertThrows("edit should reject $badPath", ObsidianProtectedPathException::class.java) {
                kotlinx.coroutines.runBlocking {
                    editTool.execute(
                        buildJsonObject {
                            put("path", badPath)
                            put("old_text", "true")
                            put("new_text", "false")
                        }
                    )
                }
            }
        }

        // 原有 .obsidian/app.json 毫发无损
        assertEquals("""{"vimMode":true}""", File(vaultDir, ".obsidian/app.json").readText())
    }

    @Test
    fun editorRoutesMarkdownToLocalStagingOrSftpAndRejectsProtectedPaths() = runTest {
        val local = checkNotNull(repository.getById(workspaceId))
        val ssh = local.copy(id = "remote", type = WorkspaceType.SSH.name, root = "remote")
        dao.upsert(ssh)
        for (path in listOf("Inbox/note.md", "Inbox/中文.MARKDOWN")) {
            saveWorkspaceEditorText(repository, local.id, path, "# Local") { _, _, _, _ ->
                error("Local Markdown must not use the direct backend writer")
            }
            assertEquals("# Local", manager.filesDir(local.root).resolve(path).readText())
            val saved =
                saveWorkspaceEditorText(repository, ssh.id, path, "# Remote") { id, target, content, overwrite ->
                    assertEquals(ssh.id, id)
                    assertEquals(path, target)
                    assertEquals("# Remote", content)
                    assertTrue(overwrite)
                    WorkspaceFileEntry(target, target.substringAfterLast('/'), false, content.length.toLong(), 0L)
                }
            assertEquals(path, saved.path)
            assertFalse(manager.filesDir(ssh.root).exists())
        }
        for (id in listOf(local.id, ssh.id)) {
            val failure = runCatching {
                saveWorkspaceEditorText(repository, id, "notes/.Obsidian/config.md", "denied") { _, _, _, _ ->
                    error("Protected path reached the backend")
                }
            }.exceptionOrNull()
            assertTrue(failure is ObsidianProtectedPathException)
        }
    }

    @Test
    fun localMarkdownWriteStagesWithoutCreatingProbeFiles() = runTest {
        val dir = manager.filesDir(workspaceId).toPath()
        dir.fileSystem.newWatchService().use { watcher ->
            dir.register(watcher, ENTRY_CREATE)
            val caller = Thread.currentThread()
            var stagedOffCaller = false
            writeLocalWorkspaceAreaMarkdownAtomically(
                repository,
                workspaceId,
                "note.md",
                text = "# 新笔记"
            ) { file, bytes ->
                stagedOffCaller = Thread.currentThread() !== caller
                defaultAtomicStageWriter(file, bytes)
            }
            assertTrue("fsync must not run on the caller thread", stagedOffCaller)
            assertEquals("# 新笔记", dir.resolve("note.md").toFile().readText())
            val created = checkNotNull(watcher.poll(2, TimeUnit.SECONDS)).pollEvents().map { it.context().toString() }
            assertFalse("Unexpected probe: $created", created.any { ".probe-" in it })
            assertTrue("Expected atomic staging: $created", created.any { ".stage-" in it })
        }
    }

    @Test
    fun atomicMarkdownWriteAndEditNeverTruncateExistingNoteWhenStageFails() = runTest {
        assumeTrue(
            "WorkspaceStorageMount 使用 POSIX 绝对路径作为 PRoot guest 挂载点，Windows 盘符路径不适用",
            TestPlatformSupport.isPosixHost,
        )
        val tools = createWorkspaceTools(
            workspaceId = workspaceId,
            workspaceRepository = repository,
        )
        val writeTool = tools.first { it.name == "workspace_write_file" }
        val editTool = tools.first { it.name == "workspace_edit_file" }

        val noteFile = File(vaultDir, "Inbox/atomic-note.md")
        val targetGuestPath = "${vaultDir.absolutePath}/Inbox/atomic-note.md"
        val initialMarkdown = "# 初始笔记\n\n这是非常重要、绝不能丢失成 0 字节的既有笔记正文。\n"

        // 1) 正常原子写入与编辑
        writeTool.execute(
            buildJsonObject {
                put("path", targetGuestPath)
                put("text", initialMarkdown)
            }
        )
        assertEquals(initialMarkdown, noteFile.readText())

        editTool.execute(
            buildJsonObject {
                put("path", targetGuestPath)
                put("old_text", "初始笔记")
                put("new_text", "已修订笔记")
            }
        )
        val editedMarkdown = noteFile.readText()
        assertTrue(editedMarkdown.contains("# 已修订笔记"))
        assertFalse(
            "Stage temp files must be cleaned up",
            noteFile.parentFile!!.listFiles()!!.any { it.name.contains(".stage-") }
        )

        // 2) 模拟写盘中途异常 (0 字节后抛 IOException): 既有笔记内容必须 100% 保持原样
        assertThrows(IOException::class.java) {
            writeMarkdownFileAtomically(
                targetFile = noteFile,
                guestPath = targetGuestPath,
                text = "# 新内容写到一半崩溃",
                overwrite = true,
                stageWriter = { stageFile, _ ->
                    stageFile.writeBytes(ByteArray(0))
                    throw IOException("Simulated ENOSPC during Markdown write")
                },
            )
        }
        assertEquals(editedMarkdown, noteFile.readText())
        assertTrue(noteFile.length() > 0L)
        assertFalse(noteFile.parentFile!!.listFiles()!!.any { it.name.contains(".stage-") })

        // 3) 模拟截断半截写入 (未抛异常但字节长度不完整): 阶段校验必须拦截并保留原文件
        assertThrows(IOException::class.java) {
            writeMarkdownFileAtomically(
                targetFile = noteFile,
                guestPath = targetGuestPath,
                text = "# 完整预期内容应该很长很长",
                overwrite = true,
                stageWriter = { stageFile, bytes ->
                    stageFile.writeBytes(bytes.copyOf(3))
                },
            )
        }
        assertEquals(editedMarkdown, noteFile.readText())
        assertFalse(noteFile.parentFile!!.listFiles()!!.any { it.name.contains(".stage-") })
    }

    private suspend fun executeJsonTool(
        tool: me.rerere.ai.core.Tool,
        args: JsonObject,
    ): JsonObject {
        val parts = tool.execute(args)
        val textPart = parts.single() as UIMessagePart.Text
        return JsonInstant.parseToJsonElement(textPart.text).jsonObject
    }
}
