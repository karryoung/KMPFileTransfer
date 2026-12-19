package com.kmp.filetransfer.agent

import com.kmp.filetransfer.agent.dto.ChatStreamChunk
import com.kmp.filetransfer.agent.dto.StreamChoice
import com.kmp.filetransfer.agent.dto.StreamDelta
import com.kmp.filetransfer.agent.dto.StreamFunctionDelta
import com.kmp.filetransfer.agent.dto.StreamToolCallDelta
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class StreamAccumulatorTest {

    private fun textChunk(text: String) =
        ChatStreamChunk(choices = listOf(StreamChoice(delta = StreamDelta(content = text))))

    private fun toolChunk(index: Int, id: String? = null, name: String? = null, args: String? = null) =
        ChatStreamChunk(
            choices = listOf(
                StreamChoice(
                    delta = StreamDelta(
                        toolCalls = listOf(
                            StreamToolCallDelta(
                                index = index,
                                id = id,
                                function = StreamFunctionDelta(name = name, arguments = args),
                            )
                        )
                    )
                )
            )
        )

    @Test
    fun contentAccrues_andDeltaReturned() {
        val acc = StreamAccumulator()
        assertEquals("你", acc.onChunk(textChunk("你")))
        assertEquals("好", acc.onChunk(textChunk("好")))

        val msg = acc.build().firstChoiceMessage
        assertNotNull(msg)
        assertEquals("你好", msg.content)
        assertNull(msg.toolCalls)
    }

    @Test
    fun toolCalls_assembleAcrossFragments() {
        val acc = StreamAccumulator()
        assertNull(acc.onChunk(toolChunk(0, id = "call_a", name = "send_files_to_peer", args = "{\"peerId\":")))
        assertNull(acc.onChunk(toolChunk(0, args = "\"d1\"}")))

        val msg = acc.build().firstChoiceMessage
        assertNotNull(msg)
        assertNull(msg.content)
        val call = msg.toolCalls?.single()
        assertNotNull(call)
        assertEquals("call_a", call.id)
        assertEquals("send_files_to_peer", call.function.name)
        assertEquals("{\"peerId\":\"d1\"}", call.function.arguments)
    }

    @Test
    fun multipleToolCalls_sortedByIndex() {
        val acc = StreamAccumulator()
        acc.onChunk(toolChunk(1, id = "call_b", name = "list_peers", args = "{}"))
        acc.onChunk(toolChunk(0, id = "call_a", name = "list_local_files", args = "{}"))

        val calls = acc.build().firstChoiceMessage?.toolCalls
        assertNotNull(calls)
        assertEquals(listOf("call_a", "call_b"), calls.map { it.id })
    }

    @Test
    fun missingId_getsFallback() {
        val acc = StreamAccumulator()
        acc.onChunk(toolChunk(2, name = "list_peers", args = "{}"))

        val call = acc.build().firstChoiceMessage?.toolCalls?.single()
        assertNotNull(call)
        assertEquals("call_2", call.id)
    }

    @Test
    fun emptyChunks_areIgnored() {
        val acc = StreamAccumulator()
        assertNull(acc.onChunk(ChatStreamChunk()))
        assertNull(acc.onChunk(textChunk("")))

        val msg = acc.build().firstChoiceMessage
        assertNotNull(msg)
        assertNull(msg.content)
        assertNull(msg.toolCalls)
    }
}