package spike.android

import spike.android.storage.JVal

/**
 * Normative control messages exchanged over authenticated BLE session for the SAS ceremony.
 * Conforms to SPEC-010 §68-72 / Scenario C.
 */
data class SasControlPayload(
    val type: String,
    val sessionId: String,
    val verificationSessionId: String,
    val sessionBindingHash: String,
    val timestamp: Long,
    val reason: String? = null
)

object SasControlProtocol {
    const val TYPE_CONFIRM = "SAS_CONFIRM"
    const val TYPE_REJECT = "SAS_REJECT"

    fun encodeConfirm(
        sessionId: String,
        verificationSessionId: String,
        sessionBindingHash: String
    ): ByteArray {
        val obj = JVal.JObj(mapOf(
            "type" to JVal.JStr(TYPE_CONFIRM),
            "sessionId" to JVal.JStr(sessionId),
            "verificationSessionId" to JVal.JStr(verificationSessionId),
            "sessionBindingHash" to JVal.JStr(sessionBindingHash),
            "timestamp" to JVal.JNum(System.currentTimeMillis())
        ))
        return obj.toJsonString().encodeToByteArray()
    }

    fun encodeReject(
        sessionId: String,
        verificationSessionId: String,
        reason: String
    ): ByteArray {
        val obj = JVal.JObj(mapOf(
            "type" to JVal.JStr(TYPE_REJECT),
            "sessionId" to JVal.JStr(sessionId),
            "verificationSessionId" to JVal.JStr(verificationSessionId),
            "reason" to JVal.JStr(reason),
            "timestamp" to JVal.JNum(System.currentTimeMillis())
        ))
        return obj.toJsonString().encodeToByteArray()
    }

    fun decode(bytes: ByteArray): SasControlPayload? {
        return try {
            val json = bytes.decodeToString()
            val obj = JVal.parse(json).asObjOrNull() ?: return null
            val type = obj["type"].asStrOrNull() ?: return null
            val sessionId = obj["sessionId"].asStrOrNull() ?: return null
            val vSessionId = obj["verificationSessionId"].asStrOrNull() ?: return null
            val bindingHash = obj["sessionBindingHash"].asStrOrNull() ?: ""
            val timestamp = obj["timestamp"].asLongOrNull() ?: 0L
            val reason = obj["reason"].asStrOrNull()
            SasControlPayload(type, sessionId, vSessionId, bindingHash, timestamp, reason)
        } catch (_: Exception) {
            null
        }
    }
}
