package me.rerere.rikkahub.data.workspace

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessagePart
import me.rerere.workspace.WorkspaceLayout
import me.rerere.workspace.ssh.SshWorkspaceBackend
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WorkspaceFileReferencesTest {
    private val local = WorkspaceLayout(
        workspaceDir = "/workspace",
        writableRoots = listOf("/workspace", "/tmp", "/skills"),
        localDeliveryRoots = listOf("/upload", "/skills", "/builtin_skills", "/tool_outputs", "/mnt/docs", "/tmp"),
    )
    private val ssh = SshWorkspaceBackend.layoutOf("/home/test/project/")

    @Test
    fun localMountsAndShellWritePermissionsDoNotExtendSshDelivery() {
        for (root in listOf(local.workspaceDir) + local.localDeliveryRoots) {
            val path = "$root/out.pdf"
            assertEquals(path, WorkspaceFileReferences.resolve("sandbox:$path", local))
            assertNull(WorkspaceFileReferences.resolve(path, ssh))
            assertNull(WorkspaceFileReferences.resolve("sandbox:$path", ssh))
            assertNull(WorkspaceFileReferences.resolve(path, null))
        }
        assertTrue(ssh.isWritable("/tmp/out.pdf"))
        assertNull(WorkspaceFileReferences.resolve("/mnt/docs-other/out.pdf", local))
        assertNull(WorkspaceFileReferences.resolve("/upload/../etc/secret", local))
        assertNull(WorkspaceFileReferences.resolve("/skills/out.pdf", SshWorkspaceBackend.layoutOf("/workspace")))
        assertEquals("/out.pdf", WorkspaceFileReferences.resolve("sandbox:/out.pdf", SshWorkspaceBackend.layoutOf("/")))
    }

    @Test
    fun resolvesOnlyBoundRemotePathsAfterDecodingAndNormalization() {
        val path = "/home/test/project/report.csv"
        assertEquals(path, WorkspaceFileReferences.resolve("sandbox:$path", ssh))
        assertEquals(path, WorkspaceFileReferences.resolve("/home/test/project/a/.././report.csv?q=1#page", ssh))
        for (invalid in listOf(
            "https://example.com/a",
            "//home/test/project/file",
            "sandbox://home/test/project/file",
            "/etc/passwd",
            "/home/test/project-old/private",
            "/home/test/project/../other",
            "/home/test/project/%2e%2E%2fother",
            "/home/test/project/..%5Cother",
            "/home/test/project/%00",
            "/home/test/project/%xx",
        )) {
            assertNull(invalid, WorkspaceFileReferences.resolve(invalid, ssh))
        }
        assertFalse(WorkspaceFileReferences.isWorkspaceLike("/docs/readme.md"))
    }

    @Test
    fun markdownFilenamesKeepParenthesesPlusAndEncodedDelimiters() {
        val text = """
            [CSV](sandbox:/workspace/a+b%2B%20c.csv "download")
            [PDF](/workspace/report(1).pdf)
            ![image](/workspace/a(b(c)).png)
            [literal](/workspace/100%25%23%3F.txt)
            `[code](/workspace/ignored.txt)`
        """.trimIndent()
        val expected = listOf(
            "/workspace/a+b+ c.csv",
            "/workspace/report(1).pdf",
            "/workspace/a(b(c)).png",
            "/workspace/100%#?.txt",
        )
        assertEquals(expected, WorkspaceFileReferences.collect(listOf(UIMessagePart.Text(text)), local).map { it.path })
    }

    @Test
    fun extractsAndDeduplicatesMarkdownToolAndShellPaths() {
        val file = "/home/test/project/report(1)+v2.csv"
        val parts = listOf(
            UIMessagePart.Text("[CSV](sandbox:$file) and [again]($file)"),
            fileTool(buildJsonObject { put("path", file) }.toString()),
            UIMessagePart.Tool(
                toolCallId = "2",
                toolName = "workspace_shell",
                input = "{}",
                output = listOf(
                    UIMessagePart.Text("wrote /workspace/other.xlsx and $file /home/test/project/remote.pdf")
                ),
            ),
        )
        assertEquals(
            listOf(file, "/home/test/project/remote.pdf"),
            WorkspaceFileReferences.collect(parts, ssh).map { it.path },
        )
        assertEquals(listOf("/workspace/other.xlsx"), WorkspaceFileReferences.collect(parts, local).map { it.path })
    }

    @Test
    fun longShellLogCannotDisplaceLaterLinksOrExecutedWrites() {
        val root = "/home/test/project"
        val log = (1..20_000).joinToString("\n") { "$root/noise-$it" }
        val parts = listOf(
            shell("$root/report.pdf $root/out.txt $log"),
            UIMessagePart.Text("[report](sandbox:$root/report.pdf)"),
            fileTool("""{"path":"$root/out.txt"}"""),
            shell("$root/another", "workspace_shell_output"),
        )
        val found = WorkspaceFileReferences.collect(parts, ssh)
        assertEquals(WorkspaceFileReference("$root/report.pdf", WorkspaceFileReference.Source.MARKDOWN), found[0])
        assertEquals(WorkspaceFileReference("$root/out.txt", WorkspaceFileReference.Source.TOOL, lastWriteId = "1"), found[1])
        assertEquals((1..12).map { "$root/noise-$it" }, found.drop(2).map { it.path })
    }

    @Test
    fun shellBudgetCountsOnlyDistinctNormalizedInBoundsPathsAcrossTools() {
        val duplicate = "/workspace/a/../same.txt /workspace/same.txt /etc/passwd "
        val paths = (1..30).joinToString(" ") { "/workspace/$it" }
        val found = WorkspaceFileReferences.collect(
            listOf(shell(duplicate.repeat(500)), shell(paths, "workspace_shell_output")),
            local,
        )
        assertEquals(listOf("/workspace/same.txt") + (1..11).map { "/workspace/$it" }, found.map { it.path })
        assertTrue(found.all { it.source == WorkspaceFileReference.Source.SHELL })
    }

    @Test
    fun scanStopsAcrossOutputsWithoutInventingATruncatedFilename() {
        val first = "/workspace/known "
        val prefix = "/workspace/partial"
        val padding = " ".repeat(WorkspaceFileReferences.MAX_SHELL_CHARS - first.length - prefix.length)
        val parts = listOf(
            shell(first),
            shell("$padding$prefix.txt", "workspace_shell_output"),
            shell("/workspace/further"),
            UIMessagePart.Text("[final](/workspace/final)"),
        )
        val found = WorkspaceFileReferences.collect(parts, local)
        assertEquals(listOf("/workspace/final", "/workspace/known"), found.map { it.path })
    }

    @Test
    fun explicitCardsBeyondTheFirstPageStayInMessageOrder() {
        val writes = (1..18).map { fileTool("""{"path":"/workspace/$it"}""") }
        val parts = listOf(shell("/workspace/log")) + writes + UIMessagePart.Text("[last](/workspace/last)")
        val found = WorkspaceFileReferences.collect(parts, local)
        assertEquals(
            (1..18).map { "/workspace/$it" } + listOf("/workspace/last", "/workspace/log"),
            found.map { it.path }
        )
    }

    @Test
    fun malformedAndPendingToolsDoNotHideValidOldMessages() {
        val path = "/workspace/100%+done.txt"
        val valid = fileTool(buildJsonObject { put("path", path) }.toString())
        val parts = listOf(
            fileTool("{"),
            fileTool("[]"),
            fileTool("null"),
            fileTool("""{"path":{}}"""),
            fileTool("""{"path":"/workspace/pending.txt"}""").copy(output = emptyList()),
            valid,
            valid.copy(toolName = "workspace_edit_file"),
            fileTool("""{"path":"sandbox:/workspace/100%25+done.txt"}"""),
            UIMessagePart.Text("[same file](sandbox:/workspace/100%25+done.txt)"),
        )
        assertEquals(
            listOf(WorkspaceFileReference(path, WorkspaceFileReference.Source.TOOL, lastWriteId = "1")),
            WorkspaceFileReferences.collect(parts, local),
        )
    }

    @Test
    fun shellReadsEscapedForegroundAndBackgroundJsonWithoutTreatingMetadataAsFiles() {
        val foreground = buildJsonObject {
            put("exitCode", 0)
            put("stdout", "header\n/workspace/a+b.csv\r\n/workspace/100%25.csv\n\"/workspace/quoted.csv\"")
            put("stderr", "warning\t/workspace/err.log\n")
            put("timedOut", false)
        }
        val background = buildJsonObject {
            put("taskId", "1")
            put("status", "completed")
            put("logPath", "/tmp/internal.log")
            put("output", "/workspace/a+b.csv\n/workspace/end.csv\n")
        }
        val parts = listOf(
            shell(foreground.toString()),
            shell(background.toString(), "workspace_shell_output"),
            shell("/workspace/legacy.txt\n/workspace/second.txt"),
        )
        assertEquals(
            listOf("a+b.csv", "100%25.csv", "quoted.csv", "err.log", "end.csv", "legacy.txt", "second.txt")
                .map { "/workspace/$it" },
            WorkspaceFileReferences.collect(parts, local).map { it.path },
        )
    }

    @Test
    fun truncatedJsonKeepsCompleteLinesWithinTheSharedRawScanBudget() {
        val first = """{"exitCode":0,"stdout":"log\n/workspace/ok.csv\n"""
        val tail = "/workspace/cut"
        val padding = " ".repeat(WorkspaceFileReferences.MAX_SHELL_CHARS - first.length - tail.length)
        val json = first + padding + tail + """.csv","stderr":"","timedOut":false}"""
        val parts = listOf(shell(json), shell("/workspace/later.csv"))
        assertEquals(listOf("/workspace/ok.csv"), WorkspaceFileReferences.collect(parts, local).map { it.path })
    }

    @Test
    fun shellDecodesJsonEscapesOnlyOnceAndNeverScansThroughTheCutoff() {
        val text = """{"exitCode":0,"stdout":"\u002fworkspace/a.csv\n/workspace/b.csv\\n/workspace/not-a-new-line.csv"}"""
        assertEquals(
            listOf("/workspace/a.csv", "/workspace/b.csv"),
            WorkspaceFileReferences.collect(listOf(shell(text)), local).map { it.path },
        )
        for (cut in listOf("\\", "\\u00")) {
            val prefix = """{"exitCode":0,"stdout":"line\n/workspace/kept.csv\n"""
            val padding = " ".repeat(WorkspaceFileReferences.MAX_SHELL_CHARS - prefix.length - cut.length)
            val suffix = if (cut == "\\") "n" else "0a"
            val log = prefix + padding + cut + suffix + """/workspace/too-late.csv"}"""
            assertEquals(
                listOf("/workspace/kept.csv"),
                WorkspaceFileReferences.collect(listOf(shell(log)), local).map { it.path },
            )
        }
    }

    @Test
    fun failedAndDeniedToolsDoNotAdvertiseExistingFiles() {
        val failed = fileTool("""{"path":"/workspace/old.csv"}""").copy(
            output = listOf(UIMessagePart.Text("""{"error":"File already exists: /workspace/old.csv"}""")),
        )
        val edit = failed.copy(toolName = "workspace_edit_file")
        val denied = fileTool("""{"path":"/workspace/denied.csv"}""").copy(approvalState = ToolApprovalState.Denied())
        val cancelled = fileTool("""{"path":"/workspace/cancelled.csv"}""").copy(
            output = listOf(UIMessagePart.Text("""{"status":"cancelled"}""")),
        )
        val parts = listOf(failed, edit, denied, cancelled, failed.copy(toolName = "workspace_shell"))
        assertTrue(WorkspaceFileReferences.collect(parts, local).isEmpty())
        val link = UIMessagePart.Text("[explicit](/workspace/old.csv)")
        assertEquals(WorkspaceFileReference.Source.MARKDOWN, WorkspaceFileReferences.collect(parts + link, local).single().source)
    }

    @Test
    fun laterSuccessfulWriteInvalidatesOnlyTheMatchingPreviewEvenWhenLinkedFirst() {
        val link = UIMessagePart.Text("[a](/workspace/a) [b](/workspace/b)")
        val write = fileTool("""{"path":"/workspace/a"}""")
        val before = WorkspaceFileReferences.collect(listOf(link), local)
        val after = WorkspaceFileReferences.collect(listOf(link, write), local)
        assertEquals(before.map { it.path }, after.map { it.path })
        assertNotEquals(before[0], after[0])
        assertEquals(before[1], after[1])
        assertEquals(after, WorkspaceFileReferences.collect(listOf(link, write, UIMessagePart.Text("more")), local))
        val edit = write.copy(toolName = "workspace_edit_file", toolCallId = "2")
        assertNotEquals(after[0], WorkspaceFileReferences.collect(listOf(link, write, edit), local).first())
    }

    private fun shell(log: String, name: String = "workspace_shell") =
        fileTool("{}").copy(toolName = name, output = listOf(UIMessagePart.Text(log)))

    private fun fileTool(input: String) = UIMessagePart.Tool(
        toolCallId = "1",
        toolName = "workspace_write_file",
        input = input,
        output = listOf(UIMessagePart.Text("ok")),
    )
}
