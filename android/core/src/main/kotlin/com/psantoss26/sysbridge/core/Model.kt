package com.psantoss26.sysbridge.core

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import java.io.IOException
import java.net.URI
import java.net.URLDecoder
import java.util.Base64

const val PROTOCOL_VERSION = 1
const val DEFAULT_PORT = 52525

/** Error del protocolo con el código que manda el PC (`bad_token`, `unknown_device`…) o uno local. */
class SysBridgeException(val code: String, message: String = code) : IOException(message)

/** Firma con una clave EC P-256: en Android, el Keystore; en las pruebas, una clave software. */
interface Signer {
    /** X.509 SubjectPublicKeyInfo DER (`PublicKey.getEncoded()`). */
    val publicKey: ByteArray

    /** Firma ECDSA-SHA256 en DER. */
    fun sign(data: ByteArray): ByteArray
}

data class DeviceInfo(val id: String, val name: String, val model: String, val os: String)

/** Lo que el móvil guarda de un PC emparejado. */
data class ServerConfig(
    val serverId: String,
    val name: String,
    val user: String,
    val port: Int,
    /** SHA-256 en hex del certificado DER del PC. */
    val fingerprint: String,
    val hosts: List<String>,
) {
    fun toJson(): JsonObject = buildJsonObject {
        put("server_id", serverId)
        put("name", name)
        put("user", user)
        put("port", port)
        put("fingerprint", fingerprint)
        putJsonArray("hosts") { hosts.forEach { add(JsonPrimitive(it)) } }
    }

    companion object {
        fun fromJson(o: JsonObject) = ServerConfig(
            serverId = o.str("server_id")!!,
            name = o.str("name") ?: "PC",
            user = o.str("user") ?: "",
            port = o.int("port") ?: DEFAULT_PORT,
            fingerprint = o.str("fingerprint")!!,
            hosts = o.arr("hosts").mapNotNull { (it as? JsonPrimitive)?.content },
        )
    }
}

/** Contenido del QR: `sysbridge://pair?v=1&id=…&n=…&u=…&p=…&fp=…&t=…&h=ip,ip`. */
data class PairInfo(val server: ServerConfig, val token: String) {
    companion object {
        fun parse(text: String): PairInfo {
            val uri = try {
                URI(text.trim())
            } catch (e: Exception) {
                throw SysBridgeException("bad_uri", "No es un enlace de emparejado")
            }
            if (uri.scheme != "sysbridge" || uri.host != "pair" || uri.rawQuery == null)
                throw SysBridgeException("bad_uri", "No es un enlace de emparejado")
            val q = uri.rawQuery.split('&').mapNotNull {
                val i = it.indexOf('=')
                if (i <= 0) null
                else URLDecoder.decode(it.substring(0, i), "UTF-8") to URLDecoder.decode(it.substring(i + 1), "UTF-8")
            }.toMap()
            val v = q["v"]?.toIntOrNull() ?: 1
            if (v > PROTOCOL_VERSION) throw SysBridgeException("version", "Actualiza la app: el PC usa una versión más nueva")
            val id = q["id"]
            val fp = q["fp"]?.lowercase()
            val token = q["t"]
            if (id.isNullOrBlank() || token.isNullOrBlank() || fp == null || !fp.matches(Regex("[0-9a-f]{64}")))
                throw SysBridgeException("bad_uri", "Al QR le faltan datos")
            return PairInfo(
                ServerConfig(
                    serverId = id,
                    name = q["n"] ?: "PC",
                    user = q["u"] ?: "",
                    port = q["p"]?.toIntOrNull() ?: DEFAULT_PORT,
                    fingerprint = fp,
                    hosts = q["h"].orEmpty().split(',').map { it.trim() }.filter { it.isNotEmpty() },
                ),
                token,
            )
        }
    }
}

data class CommandResult(val ok: Boolean, val error: String?, val data: JsonObject?)

/** Bytes que firma la clave de identidad para entrar. */
fun authPayload(serverId: String, deviceId: String, nonce: String): ByteArray =
    "sysbridge-auth-v1\n$serverId\n$deviceId\n$nonce".toByteArray()

/** Bytes que firma la clave de desbloqueo (solo tras la huella). */
fun unlockPayload(serverId: String, deviceId: String, requestId: String, nonce: String, user: String): ByteArray =
    "sysbridge-unlock-v1\n$serverId\n$deviceId\n$requestId\n$nonce\n$user".toByteArray()

fun ByteArray.b64(): String = Base64.getEncoder().encodeToString(this)

// --- acceso cómodo a JSON -------------------------------------------------------

fun JsonObject.str(key: String): String? = (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content
fun JsonObject.num(key: String): Double? = (this[key] as? JsonPrimitive)?.takeIf { !it.isString }?.doubleOrNull
fun JsonObject.long(key: String): Long? = (this[key] as? JsonPrimitive)?.takeIf { !it.isString }?.let { it.longOrNull ?: it.doubleOrNull?.toLong() }
fun JsonObject.int(key: String): Int? = long(key)?.toInt()
fun JsonObject.bool(key: String): Boolean? = (this[key] as? JsonPrimitive)?.booleanOrNull
fun JsonObject.obj(key: String): JsonObject? = this[key] as? JsonObject
fun JsonObject.arr(key: String): List<JsonElement> = (this[key] as? JsonArray).orEmpty()
val JsonObject.type: String? get() = str("type")

fun JsonElement?.isNull() = this == null || this is JsonNull
