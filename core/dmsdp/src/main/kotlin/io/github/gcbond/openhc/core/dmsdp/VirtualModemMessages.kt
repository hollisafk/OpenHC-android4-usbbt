package io.github.gcbond.openhc.core.dmsdp

import io.github.gcbond.openhc.core.common.MalformedMessageException
import io.github.gcbond.openhc.core.common.codec.JsonCodec
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put

/**
 * 手机的虚拟调制解调器（virtualModem）能力询问：设备消息 module 1、type 523，UTF-8 JSON。
 *
 * 手机连上后发一次 `{"service":"virtualModem","subService":"capability","command":0}`，问车机能不能
 * 代它收发通话声音。车机必须应答，否则手机把 `DeviceInfo["virtualModem"]` 记成不支持，通话音频就留在
 * 手机自己身上，车机上听不到也说不进去。应答走同一个 type 523：
 *
 * ```json
 * {"service":"virtualModem","subService":"capability","command":0,"errorCode":100000}
 * ```
 *
 * `errorCode` 就是能力值，手机侧只有两个取值有意义（反编译 HiCar 的 `BluetoothCallImpl` 得到）：
 *
 * - 100000：支持。手机把它记进设备信息，`isSupportVirtualModem()` 返回 true；
 * - 100003：支持，并且由车机自己决定要不要显示通话界面。手机额外读 `data.showCallUI`（缺省 1），
 *   但记进设备信息的仍是 100003，而手机判定支持的比较是精确等于 100000，所以本机不用这个值；
 * - 其它值或缺席：不支持。
 *
 * 其余字段原样回显手机发来的 `service`、`subService`、`command`。手机把整段 JSON 丢进
 * `JSONObject` 逐键 `optString` / `optInt`，多给的键不会出错，但没必要。
 */
internal object VirtualModemMessages {
    const val TYPE_CAPABILITY = 523

    /** 应答里的能力值：支持虚拟调制解调器。 */
    const val ABILITY_SUPPORTED = 100000

    /** 手机发来的询问里的 `service` 取值。 */
    private const val SERVICE = "virtualModem"

    /** 手机发来的询问里的 `subService` 取值。 */
    private const val SUB_SERVICE = "capability"

    /**
     * 这条消息是不是 virtualModem 的能力询问。[data] 不是 JSON 对象或字段不匹配时返回 false，
     * 让调用方按未处理消息交出去（[DmsdpEvent.UnhandledDeviceData]），和别的未知 type 一样。
     */
    fun isCapabilityQuery(data: ByteArray): Boolean {
        val json = parse(data) ?: return false
        return json.string("service") == SERVICE && json.string("subService") == SUB_SERVICE
    }

    /**
     * 组应答：原样回显询问里的 `service`、`subService`、`command`，再补能力值和设备型号。
     *
     * [modelId] 是车机型号，手机拿它做展示和埋点；给 null 时不挂这个键（手机侧 `optString` 取空串）。
     */
    fun capabilityReply(query: ByteArray, modelId: String? = null): ByteArray {
        val json = parse(query) ?: throw MalformedMessageException("virtualModem 能力询问不是 JSON 对象")
        val service = json.string("service") ?: throw MalformedMessageException("virtualModem 能力询问缺少 service")
        val subService = json.string("subService") ?: throw MalformedMessageException("virtualModem 能力询问缺少 subService")
        val command = json.int("command") ?: 0
        val reply = buildJsonObject {
            put("service", service)
            put("subService", subService)
            put("command", command)
            put("errorCode", ABILITY_SUPPORTED)
            modelId?.let { put("modelId", it) }
        }
        return reply.toString().toByteArray(Charsets.UTF_8)
    }

    private fun parse(data: ByteArray): JsonObject? = try {
        JsonCodec.parseObject(String(data, Charsets.UTF_8), "virtualModem 消息")
    } catch (e: MalformedMessageException) {
        null
    }

    private fun JsonObject.string(key: String): String? {
        val value = this[key] as? JsonPrimitive ?: return null
        return value.takeIf { it.isString }?.content
    }

    private fun JsonObject.int(key: String): Int? = (this[key] as? JsonPrimitive)?.intOrNull
}
