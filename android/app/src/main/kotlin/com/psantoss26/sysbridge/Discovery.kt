package com.psantoss26.sysbridge

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume

/** Busca el PC por mDNS (`_sysbridge._tcp`, TXT `id=<server_id>`) cuando las direcciones guardadas fallan. */
object Discovery {
    private const val TYPE = "_sysbridge._tcp"

    suspend fun find(ctx: Context, serverId: String, timeoutMs: Long = 3_000): List<String> {
        val nsd = ctx.getSystemService(NsdManager::class.java) ?: return emptyList()
        val found = Channel<NsdServiceInfo>(Channel.UNLIMITED)
        val listener = object : NsdManager.DiscoveryListener {
            override fun onServiceFound(info: NsdServiceInfo) {
                found.trySend(info)
            }

            override fun onStartDiscoveryFailed(type: String, code: Int) {
                found.close()
            }

            override fun onStopDiscoveryFailed(type: String, code: Int) = Unit
            override fun onDiscoveryStarted(type: String) = Unit
            override fun onDiscoveryStopped(type: String) = Unit
            override fun onServiceLost(info: NsdServiceInfo) = Unit
        }
        try {
            nsd.discoverServices(TYPE, NsdManager.PROTOCOL_DNS_SD, listener)
        } catch (e: Exception) {
            return emptyList()
        }
        val hosts = mutableListOf<String>()
        try {
            withTimeoutOrNull(timeoutMs) {
                for (info in found) {
                    val r = resolve(nsd, info) ?: continue
                    if (r.attributes["id"]?.toString(Charsets.UTF_8) != serverId) continue
                    @Suppress("DEPRECATION")
                    r.host?.hostAddress?.let { hosts += it }
                    break
                }
            }
        } finally {
            runCatching { nsd.stopServiceDiscovery(listener) }
        }
        return hosts
    }

    @Suppress("DEPRECATION") // registerServiceInfoCallback es de Android 14
    private suspend fun resolve(nsd: NsdManager, info: NsdServiceInfo): NsdServiceInfo? =
        suspendCancellableCoroutine { c ->
            nsd.resolveService(info, object : NsdManager.ResolveListener {
                override fun onResolveFailed(i: NsdServiceInfo, code: Int) {
                    if (c.isActive) c.resume(null)
                }

                override fun onServiceResolved(i: NsdServiceInfo) {
                    if (c.isActive) c.resume(i)
                }
            })
        }
}
