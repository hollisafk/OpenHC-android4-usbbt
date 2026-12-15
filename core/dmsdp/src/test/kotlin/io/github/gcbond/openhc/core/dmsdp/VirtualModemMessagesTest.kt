package io.github.gcbond.openhc.core.dmsdp

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * 手机的 virtualModem 能力询问（module 1 / type 523）。
 *
 * 应答里的 `errorCode` 必须是 100000：手机侧把它原样存进 `DeviceInfo["virtualModem"]`，再用
 * `"100000".equals(...)` 判定支持。写成 100003 会让手机算成不支持，通话音频仍留在手机自己身上。
 */
class VirtualModemMessagesTest {

    private val query = """{"service":"virtualModem","subService":"capability","command":0}"""
        .toByteArray(Charsets.UTF_8)

    private fun parse(data: ByteArray): JsonObject =
        Json.parseToJsonElement(String(data, Charsets.UTF_8)) as JsonObject

    @Test
    fun `识别手机发来的能力询问`() {
        assertTrue(VirtualModemMessages.isCapabilityQuery(query))
    }

    @Test
    fun `别的 service 或 subService 不算能力询问`() {
        assertFalse(
            VirtualModemMessages.isCapabilityQuery(
                """{"service":"photo","subService":"capability","command":0}""".toByteArray(),
            ),
        )
        assertFalse(
            VirtualModemMessages.isCapabilityQuery(
                """{"service":"virtualModem","subService":"state","command":0}""".toByteArray(),
            ),
        )
    }

    @Test
    fun `不是 JSON 对象时不算能力询问`() {
        assertFalse(VirtualModemMessages.isCapabilityQuery("not json".toByteArray()))
        assertFalse(VirtualModemMessages.isCapabilityQuery(ByteArray(0)))
        assertFalse(VirtualModemMessages.isCapabilityQuery("""["virtualModem"]""".toByteArray()))
    }

    @Test
    fun `应答原样回显 service subService command 并给出能力值`() {
        val reply = parse(VirtualModemMessages.capabilityReply(query))

        assertEquals("virtualModem", reply["service"]!!.jsonPrimitive.content)
        assertEquals("capability", reply["subService"]!!.jsonPrimitive.content)
        assertEquals(0, reply["command"]!!.jsonPrimitive.int)
        assertEquals(100000, reply["errorCode"]!!.jsonPrimitive.int)
        assertNull(reply["modelId"])
    }

    @Test
    fun `给了车机型号时挂上 modelId`() {
        val reply = parse(VirtualModemMessages.capabilityReply(query, "Smartisan TNT go"))

        assertEquals("Smartisan TNT go", reply["modelId"]!!.jsonPrimitive.content)
        assertEquals(100000, reply["errorCode"]!!.jsonPrimitive.int)
    }

    @Test
    fun `command 不是 0 时照手机给的回来`() {
        val reply = parse(
            VirtualModemMessages.capabilityReply(
                """{"service":"virtualModem","subService":"capability","command":7}""".toByteArray(),
            ),
        )

        assertEquals(7, reply["command"]!!.jsonPrimitive.int)
    }
}
