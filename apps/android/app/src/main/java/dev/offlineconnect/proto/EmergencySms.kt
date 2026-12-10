package dev.offlineconnect.proto

import org.json.JSONException
import org.json.JSONObject

const val SMS_REQUEST_TTL_MS = 15 * 60 * 1000L
const val SMS_AVAILABILITY_TTL_MS = 3 * 60 * 1000L
internal const val SMS_RELAY_READY = "ready"
internal const val SMS_RELAY_UNAVAILABLE = "unavailable"
private const val MAX_SMS_FIELD_LENGTH = 100

private val testNumber = Regex("\\+[1-9][0-9]{7,14}")

fun normalizeTestNumber(value: String): String? =
    value.filterNot { it in " -()" }.takeIf(testNumber::matches)

data class SmsRequest(val number: String, val name: String, val location: String, val need: String) {
    init {
        require(testNumber.matches(number))
        require(listOf(name, location, need).all { it.isNotBlank() && it.length <= MAX_SMS_FIELD_LENGTH && it.none(Char::isISOControl) })
    }

    val text: String get() = "TEST SOS\nName: $name\nLocation: $location\nNeed: $need"

    fun encode(): String = JSONObject().put("number", number).put("name", name).put("location", location).put("need", need).toString()

    companion object {
        fun decode(payload: String): SmsRequest? {
            return try {
                val json = JSONObject(payload)
                SmsRequest(
                    json.opt("number") as? String ?: return null, json.opt("name") as? String ?: return null,
                    json.opt("location") as? String ?: return null, json.opt("need") as? String ?: return null,
                )
            } catch (_: JSONException) {
                null
            } catch (_: IllegalArgumentException) {
                null
            }
        }
    }
}

enum class SmsOutcome { SENT, REJECTED, FAILED, UNCONFIRMED }

data class SmsReport(val requestId: String, val outcome: SmsOutcome) {
    fun encode(): String = "$requestId:${outcome.name}"

    companion object {
        fun decode(payload: String): SmsReport? {
            val id = payload.substringBefore(':')
            val outcome = SmsOutcome.entries.firstOrNull { it.name == payload.substringAfter(':', "") }
            return if (isValidMessageId(id) && outcome != null) SmsReport(id, outcome) else null
        }
    }
}
