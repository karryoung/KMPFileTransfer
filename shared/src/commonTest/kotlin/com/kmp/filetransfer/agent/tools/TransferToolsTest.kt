package com.kmp.filetransfer.agent.tools

import com.kmp.filetransfer.agent.AgentDataSource
import com.kmp.filetransfer.agent.ToolContext
import com.kmp.filetransfer.model.DevicePeer
import com.kmp.filetransfer.model.TransferFile
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

private class FakeDataSource(
    override val discoveredPeers: List<DevicePeer> = emptyList(),
    override val receivedFiles: List<TransferFile> = emptyList(),
    override val storageDirectory: String = "/tmp/storage",
    private val filesByPath: Map<String, TransferFile> = emptyMap(),
    private val listedFiles: List<TransferFile> = emptyList(),
    private val sendFailure: Exception? = null,
) : AgentDataSource {

    var sentPeerId: String? = null
    var sentFiles: List<TransferFile> = emptyList()

    override fun fileInfo(path: String): TransferFile? = filesByPath[path]

    override suspend fun listLocalFiles(
        dir: String,
        extensions: List<String>?,
        since: Long?,
        limit: Int
    ): List<TransferFile> = listedFiles

    override suspend fun sendFiles(
        peerId: String,
        files: List<TransferFile>,
        onProgress: (Float) -> Unit
    ): String {
        sendFailure?.let { throw it }
        sentPeerId = peerId
        sentFiles = files
        onProgress(1f)
        return "已发送 ${files.size} 个文件到 $peerId"
    }
}

private fun ctx(dataSource: AgentDataSource) = ToolContext(dataSource = dataSource)

private fun args(build: kotlinx.serialization.json.JsonObjectBuilder.() -> Unit): JsonObject =
    buildJsonObject(build)

class TransferToolsTest {

    @Test
    fun listLocalFiles_returnsFiles() = runTest {
        val files = listOf(
            TransferFile(name = "a.jpg", path = "/tmp/storage/a.jpg", size = 100),
            TransferFile(name = "b.png", path = "/tmp/storage/b.png", size = 200),
        )
        val tool = ListLocalFilesTool()
        val result = tool.execute(args { }, ctx(FakeDataSource(listedFiles = files)))

        assertTrue(result.ok)
        assertTrue(result.content.contains("a.jpg"))
        assertTrue(result.content.contains("b.png"))
        assertTrue(result.content.contains("/tmp/storage/a.jpg"))
    }

    @Test
    fun listLocalFiles_empty_reportsNotFound() = runTest {
        val result = ListLocalFilesTool().execute(args { }, ctx(FakeDataSource(listedFiles = emptyList())))

        assertTrue(result.ok)
        assertTrue(result.content.contains("没有找到"))
    }

    @Test
    fun sendFiles_unknownPeer_returnsError() = runTest {
        val tool = SendFilesToPeerTool()
        val result = tool.execute(
            args {
                put("peerId", "10.0.0.9:9527")
                put("filePaths", kotlinx.serialization.json.buildJsonArray {
                    add(kotlinx.serialization.json.JsonPrimitive("/tmp/storage/a.jpg"))
                })
            },
            ctx(FakeDataSource()),
        )

        assertFalse(result.ok)
        assertTrue(result.content.contains("未找到设备"))
    }

    @Test
    fun sendFiles_missingFile_refusesWholeBatch() = runTest {
        val peer = DevicePeer(deviceName = "Pixel", ipAddress = "10.0.0.2")
        val ds = FakeDataSource(discoveredPeers = listOf(peer))
        val tool = SendFilesToPeerTool()
        val result = tool.execute(
            args {
                put("peerId", peer.id)
                put("filePaths", kotlinx.serialization.json.buildJsonArray {
                    add(kotlinx.serialization.json.JsonPrimitive("/tmp/storage/missing.jpg"))
                })
            },
            ctx(ds),
        )

        assertFalse(result.ok)
        assertTrue(result.content.contains("无法访问"))
        assertEquals(null, ds.sentPeerId)
    }

    @Test
    fun sendFiles_success_passesResolvedFiles() = runTest {
        val peer = DevicePeer(deviceName = "Pixel", ipAddress = "10.0.0.2")
        val file = TransferFile(name = "a.jpg", path = "/tmp/storage/a.jpg", size = 100)
        val ds = FakeDataSource(
            discoveredPeers = listOf(peer),
            filesByPath = mapOf(file.path to file),
        )
        val tool = SendFilesToPeerTool()
        val result = tool.execute(
            args {
                put("peerId", peer.id)
                put("filePaths", kotlinx.serialization.json.buildJsonArray {
                    add(kotlinx.serialization.json.JsonPrimitive(file.path))
                })
            },
            ctx(ds),
        )

        assertTrue(result.ok)
        assertEquals(peer.id, ds.sentPeerId)
        assertEquals(listOf(file), ds.sentFiles)
    }

    @Test
    fun sendFiles_failure_returnsError() = runTest {
        val peer = DevicePeer(deviceName = "Pixel", ipAddress = "10.0.0.2")
        val file = TransferFile(name = "a.jpg", path = "/tmp/storage/a.jpg", size = 100)
        val ds = FakeDataSource(
            discoveredPeers = listOf(peer),
            filesByPath = mapOf(file.path to file),
            sendFailure = IllegalStateException("连接超时"),
        )
        val result = SendFilesToPeerTool().execute(
            args {
                put("peerId", peer.id)
                put("filePaths", kotlinx.serialization.json.buildJsonArray {
                    add(kotlinx.serialization.json.JsonPrimitive(file.path))
                })
            },
            ctx(ds),
        )

        assertFalse(result.ok)
        assertTrue(result.content.contains("连接超时"))
    }
}