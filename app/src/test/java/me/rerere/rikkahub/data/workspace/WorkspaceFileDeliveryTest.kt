package me.rerere.rikkahub.data.workspace

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import me.rerere.rikkahub.AppScope
import me.rerere.rikkahub.R
import me.rerere.rikkahub.utils.exportViaTempFile
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.FileNotFoundException
import java.io.IOException
import java.util.concurrent.TimeUnit

class WorkspaceFileDeliveryTest {
    @get:Rule
    val temp = TemporaryFolder()

    private val info = WorkspaceFileInfo(
        reference = WorkspaceFileReference("/mnt/out.csv", WorkspaceFileReference.Source.TOOL),
        name = "out.csv",
        sizeBytes = 4L,
        mimeType = "text/csv",
    )

    @Test
    @OptIn(ExperimentalCoroutinesApi::class)
    fun inspectionsShareThreePermitsAndReleaseThemOnCancellation() = runTest {
        val resume = CompletableDeferred<Unit>()
        val started = mutableListOf<Int>()
        var active = 0
        var peak = 0
        val checks = List(20) { index ->
            async {
                inspectWorkspaceFile(info.reference.copy(path = "/workspace/$index.csv")) {
                    started += index
                    active++
                    peak = maxOf(peak, active)
                    try {
                        resume.await()
                        index.toLong()
                    } finally {
                        active--
                    }
                }
            }
        }
        runCurrent()
        assertEquals(listOf(0, 1, 2), started)
        checks[3].cancelAndJoin() // queued
        checks[0].cancelAndJoin() // running
        runCurrent()
        assertEquals(listOf(0, 1, 2, 4), started)
        resume.complete(Unit)
        val finished = checks.filterNot { it.isCancelled }.awaitAll()
        assertEquals((1..19).filterNot { it == 3 }.map { it.toLong() }, finished.map { it?.sizeBytes })
        assertEquals(3, peak)
        assertEquals(0, active)
    }

    @Test
    fun inspectionPropagatesCancellationAndDistinguishesMissingFromEmpty() = runTest {
        val cancelled = CancellationException("leave chat")
        val failure = runCatching { inspectWorkspaceFile(info.reference) { throw cancelled } }.exceptionOrNull()
        assertEquals(cancelled, failure)
        assertEquals(null, inspectWorkspaceFile(info.reference) { error("offline") })
        assertEquals(0L, inspectWorkspaceFile(info.reference) { 0L }?.sizeBytes)
    }

    @Test
    fun largeCacheCopiesReportLocalizedErrorBeforeExport() = runTest {
        val cache = temp.newFolder("cache")
        val large = info.copy(sizeBytes = WorkspaceFileDelivery.MAX_CACHE_BYTES + 1)
        val failure = runCatching {
            WorkspaceFileDelivery.provideFile(large, null, cache, { it }) { error("unexpected export") }
        }.exceptionOrNull()
        assertEquals(R.string.chat_workspace_file_too_large, (failure as Exception).workspaceFileError())
        assertTrue(cache.listFiles().orEmpty().isEmpty())
        assertEquals(
            R.string.chat_workspace_file_delivery_failed,
            IllegalStateException("internal").workspaceFileError()
        )
    }

    @Test
    fun cacheLimitCountsActualBytesAcrossWritesAndDeletesPartialCopies() = runTest {
        val cache = temp.newFolder("cache")
        val exact = WorkspaceFileDelivery.provideFile(info, null, cache, { it }, maxCacheBytes = 4) {
            it.write(0)
            it.write(byteArrayOf(8, 1, 2, 3), 1, 3)
        }
        assertArrayEquals(byteArrayOf(0, 1, 2, 3), exact.readBytes())
        for (single in listOf(false, true)) {
            val failure = runCatching {
                WorkspaceFileDelivery.provideFile(info, null, cache, { it }, maxCacheBytes = 4) {
                    it.write(byteArrayOf(1, 2, 3, 4))
                    if (single) it.write(5) else it.write(byteArrayOf(5, 6))
                }
            }.exceptionOrNull()
            assertEquals(R.string.chat_workspace_file_too_large, (failure as? Exception)?.workspaceFileError())
            assertEquals(listOf(exact), cache.listFiles().orEmpty().toList())
        }
    }

    @Test
    fun previewRetriesTransientFailureOnceAndPropagatesCancellation() = runTest {
        var calls = 0
        val recovered = inspectWorkspaceFile(info.reference, preview = true) {
            if (++calls == 1) throw IOException("offline")
            5L
        }
        assertEquals(5L, recovered?.sizeBytes)
        assertEquals(2, calls)
        calls = 0
        val offline = inspectWorkspaceFile(info.reference, preview = true) {
            calls++
            throw IOException()
        }
        assertEquals(null, offline)
        assertEquals(2, calls)
        calls = 0
        val cancelled = runCatching {
            inspectWorkspaceFile(info.reference, preview = true) {
                calls++
                throw CancellationException()
            }
        }.exceptionOrNull()
        assertTrue(cancelled is CancellationException)
        assertEquals(1, calls)
    }

    @Test
    fun shellPreviewCanRecoverButMissingFilesAndDirectActionsAreNotRetried() = runTest {
        val shell = info.reference.copy(source = WorkspaceFileReference.Source.SHELL)
        var calls = 0
        val result = inspectWorkspaceFile(shell, preview = true) {
            if (++calls == 1) throw IOException("reconnecting")
            8L
        }
        assertEquals(8L, result?.sizeBytes)
        assertEquals(2, calls)
        val missing = inspectWorkspaceFile(shell, preview = true) {
            calls++
            throw FileNotFoundException()
        }
        assertEquals(null, missing)
        val action = inspectWorkspaceFile(shell) {
            calls++
            throw IOException("offline")
        }
        assertEquals(null, action)
        assertEquals(4, calls)
    }

    @Test
    @OptIn(ExperimentalCoroutinesApi::class)
    fun previewBackoffReleasesAllPermitsAndStopsWhenLeavingChat() = runTest {
        var calls = 0
        val waiting = List(3) {
            launch {
                inspectWorkspaceFile(info.reference, preview = true) {
                    calls++
                    throw IOException()
                }
            }
        }
        runCurrent()
        val ready = async { inspectWorkspaceFile(info.reference) { 1L } }
        runCurrent()
        assertTrue(ready.isCompleted)
        waiting.forEach { it.cancelAndJoin() }
        assertEquals(3, calls)
    }

    @Test
    fun cacheFailureWrappedBySftpStillReportsSizeAndRemovesPartialFile() = runTest {
        val cache = temp.newFolder("cache")
        val failure = runCatching {
            WorkspaceFileDelivery.provideFile(info, null, cache, { it }, maxCacheBytes = 4) {
                try {
                    it.write(ByteArray(5))
                } catch (error: IOException) {
                    throw IOException("wrapped", error)
                }
            }
        }.exceptionOrNull()
        assertEquals(R.string.chat_workspace_file_too_large, (failure as? Exception)?.workspaceFileError())
        assertTrue(cache.listFiles().orEmpty().isEmpty())
    }

    @Test
    fun fileProviderUsesCoveredFilesDirectlyAndCachesUncoveredMounts() = runTest {
        val cache = temp.newFolder("cache")
        val local = temp.newFile("out.csv").apply { writeText("data") }
        val direct = WorkspaceFileDelivery.provideFile(info, local, cache, { it }) {
            error("A covered file should not be copied")
        }
        assertEquals(local, direct)
        val copied = WorkspaceFileDelivery.provideFile(
            info = info,
            local = local,
            cacheDir = cache,
            uriForFile = { file ->
                require(file.parentFile == cache) { "Failed to find configured root" }
                file
            },
            export = { output -> local.inputStream().use { it.copyTo(output) } },
        )
        assertEquals(cache, copied.parentFile)
        assertEquals("csv", copied.extension)
        assertEquals("data", copied.readText())
    }

    @Test
    fun cancelledRemoteCopyRemovesItsPartialFile() = runTest {
        val cache = temp.newFolder("cache")
        val error = runCatching {
            WorkspaceFileDelivery.provideFile(info, null, cache, { it }) { output ->
                output.write(1)
                throw CancellationException("cancelled")
            }
        }.exceptionOrNull()
        assertTrue(error is CancellationException)
        assertTrue(cache.listFiles().orEmpty().isEmpty())
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun leavingMessageDoesNotCancelInFlightDelivery() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val appScope = AppScope()
        try {
            val cache = temp.newFolder("cache")
            val started = CompletableDeferred<Unit>()
            val resume = CompletableDeferred<Unit>()
            lateinit var delivery: Job
            val message = launch {
                delivery = appScope.launchWorkspaceDelivery(onFailure = { throw it }) {
                    WorkspaceFileDelivery.provideFile(info, null, cache, { assertEquals(2L, it.length()) }) { output ->
                        output.write(1)
                        started.complete(Unit)
                        resume.await()
                        output.write(2)
                    }
                }
                awaitCancellation()
            }
            started.await()
            message.cancelAndJoin()
            assertTrue(delivery.isActive)
            resume.complete(Unit)
            delivery.join()
            assertFalse(delivery.isCancelled)
            assertEquals(listOf<Byte>(1, 2), cache.listFiles().orEmpty().single().readBytes().toList())
        } finally {
            appScope.cancel()
            Dispatchers.resetMain()
        }
    }

    @Test
    @OptIn(ExperimentalCoroutinesApi::class)
    fun stagedSaveCompletesAfterLeavingChatWithoutTouchingTheTargetEarly() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        val appScope = AppScope()
        try {
            val target = temp.newFile("target.bin").apply { writeText("original") }
            val staging = temp.newFile("staging")
            val bytes = ByteArray(8 * 1024 * 1024) { it.toByte() }
            val resume = CompletableDeferred<Unit>()
            lateinit var save: Job
            val page = launch {
                save = appScope.launchWorkspaceDelivery(onFailure = { throw it }) {
                    exportViaTempFile(
                        newTempFile = { staging },
                        fillTempFile = { file ->
                            file.outputStream().use {
                                it.write(bytes, 0, bytes.size / 2)
                                resume.await()
                                it.write(bytes, bytes.size / 2, bytes.size / 2)
                            }
                        },
                        openTarget = { target.outputStream() },
                        deleteTarget = { target.delete() },
                        ioDispatcher = dispatcher,
                    )
                }
                awaitCancellation()
            }
            runCurrent()
            page.cancelAndJoin()
            assertTrue(save.isActive)
            assertEquals(bytes.size / 2L, staging.length())
            assertEquals("original", target.readText())
            resume.complete(Unit)
            save.join()
            assertFalse(save.isCancelled)
            assertArrayEquals(bytes, target.readBytes())
            assertFalse(staging.exists())
        } finally {
            appScope.cancel()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun knownMimeTypesUseStableFallbacks() {
        assertEquals("text/csv", WorkspaceFileDelivery.mimeTypeFor("/workspace/report.csv"))
        assertEquals("application/pdf", WorkspaceFileDelivery.mimeTypeFor("/workspace/report.pdf"))
        assertEquals("application/octet-stream", WorkspaceFileDelivery.mimeTypeFor("/workspace/report.unknown"))
    }

    @Test
    fun cleanupRemovesOnlyExpiredCacheEntries() {
        val dir = temp.newFolder("cache")
        val old = dir.resolve("old.bin").apply { writeText("old") }
        val fresh = dir.resolve("fresh.bin").apply { writeText("fresh") }
        val now = System.currentTimeMillis()
        old.setLastModified(now - WorkspaceFileDelivery.CACHE_MAX_AGE_MILLIS - TimeUnit.MINUTES.toMillis(1))
        fresh.setLastModified(now)

        WorkspaceFileDelivery.cleanupCache(dir, now)

        assertFalse(old.exists())
        assertTrue(fresh.exists())
    }
}
