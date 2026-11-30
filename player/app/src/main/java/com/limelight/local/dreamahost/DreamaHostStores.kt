package com.limelight.local.dreamahost

import com.limelight.local.stream.PrefsStore
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put

/**
 * Paired Macs, kept as one JSON array in a [PrefsStore] (SharedPreferences on the headset). The record
 * holds the Mac's certificate fingerprint and its name only; this headset's own key stays in
 * AndroidCryptoProvider. Thread-safe within the process.
 */
class SharedPrefsTrustStore(private val store: PrefsStore, private val key: String = KEY) : TrustStore {
    private val lock = Any()

    override fun get(hostId: String): TrustRecord? = synchronized(lock) { load()[hostId] }

    override fun put(record: TrustRecord) = synchronized(lock) {
        val all = load()
        all[record.hostId] = record
        save(all)
    }

    override fun remove(hostId: String) = synchronized(lock) {
        val all = load()
        if (all.remove(hostId) != null) save(all)
    }

    override fun all(): List<TrustRecord> = synchronized(lock) { load().values.toList() }

    private fun load(): LinkedHashMap<String, TrustRecord> {
        val out = LinkedHashMap<String, TrustRecord>()
        val raw = store.getString(key, null) ?: return out
        val arr = try {
            Json.parseToJsonElement(raw).jsonArray
        } catch (_: Exception) {
            return out
        }
        for (e in arr) {
            try {
                val o = e.jsonObject
                val id = o["id"]!!.jsonPrimitive.content
                val fp = Hex.decode(o["fp"]!!.jsonPrimitive.content)
                if (id.isEmpty() || fp.size != 32) continue
                out[id] = TrustRecord(id, o["name"]?.jsonPrimitive?.content ?: "", fp,
                    o["at"]?.jsonPrimitive?.long ?: 0L)
            } catch (_: Exception) {
                // Skip a damaged entry rather than lose every pairing.
            }
        }
        return out
    }

    private fun save(all: Map<String, TrustRecord>) {
        val arr = buildJsonArray {
            for (r in all.values) add(buildJsonObject {
                put("id", r.hostId)
                put("name", r.hostName)
                put("fp", Hex.encode(r.hostFingerprint))
                put("at", r.pairedAtMs)
            })
        }
        store.putString(key, arr.toString())
    }

    companion object {
        const val KEY = "dreama_host_trust"
    }
}

/** A Mac added by address (no mDNS). hostId and name are learnt from HELLO_ACK on the first connect. */
data class ManualHost(val host: String, val port: Int = DreamaProtocol.DEFAULT_CONTROL_PORT,
                      val hostId: String? = null, val name: String? = null) {
    val key: String get() = "$host:$port"

    companion object {
        /**
         * Parses what the user typed: `host`, `host:port`, `[v6]` or `[v6]:port`. Returns null when it is not
         * an address at all. A bare IPv6 address without brackets is taken whole.
         */
        fun parse(text: String): ManualHost? {
            val t = text.trim()
            if (t.isEmpty() || t.any { it.isWhitespace() }) return null
            var host: String
            var port = DreamaProtocol.DEFAULT_CONTROL_PORT
            if (t.startsWith("[")) {
                val end = t.indexOf(']')
                if (end < 2) return null
                host = t.substring(1, end)
                val rest = t.substring(end + 1)
                if (rest.isNotEmpty()) {
                    if (!rest.startsWith(":")) return null
                    port = rest.substring(1).toIntOrNull() ?: return null
                }
            } else if (t.count { it == ':' } == 1) {
                host = t.substringBefore(':')
                port = t.substringAfter(':').toIntOrNull() ?: return null
            } else {
                host = t
            }
            if (host.isEmpty() || port !in 1..65535) return null
            if (!host.all { it.isLetterOrDigit() || it == '.' || it == '-' || it == ':' || it == '%' || it == '_' }) return null
            return ManualHost(host, port)
        }
    }
}

/** Macs added by address, in a [PrefsStore]. */
class ManualHostStore(private val store: PrefsStore, private val key: String = KEY) {
    private val lock = Any()

    fun all(): List<ManualHost> = synchronized(lock) { load() }

    /** Adds or replaces the entry with the same address; returns the list. */
    fun put(host: ManualHost): List<ManualHost> = synchronized(lock) {
        val list = load().filterNot { it.key == host.key } + host
        save(list)
        list
    }

    fun remove(key: String): List<ManualHost> = synchronized(lock) {
        val list = load().filterNot { it.key == key }
        save(list)
        list
    }

    /** Forgets every entry that resolved to [hostId]. */
    fun removeHostId(hostId: String) = synchronized(lock) {
        save(load().filterNot { it.hostId == hostId })
    }

    private fun load(): List<ManualHost> {
        val raw = store.getString(key, null) ?: return emptyList()
        val arr: JsonArray = try {
            Json.parseToJsonElement(raw).jsonArray
        } catch (_: Exception) {
            return emptyList()
        }
        return arr.mapNotNull { e ->
            try {
                val o: JsonObject = e.jsonObject
                ManualHost(o["host"]!!.jsonPrimitive.content, o["port"]!!.jsonPrimitive.int,
                    o["id"]?.jsonPrimitive?.content?.takeIf { it.isNotEmpty() },
                    o["name"]?.jsonPrimitive?.content?.takeIf { it.isNotEmpty() })
            } catch (_: Exception) {
                null
            }
        }
    }

    private fun save(list: List<ManualHost>) {
        val arr = buildJsonArray {
            for (h in list) add(buildJsonObject {
                put("host", h.host)
                put("port", h.port)
                put("id", h.hostId ?: "")
                put("name", h.name ?: "")
            })
        }
        store.putString(key, arr.toString())
    }

    companion object {
        const val KEY = "dreama_host_manual"
    }
}
