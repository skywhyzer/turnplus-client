// TURNPLUS Client — :engine-universal: вспомогательная платформа Android для libbox
// (мониторинг физической сети, локальный DNS через DnsResolver, обёртки PlatformInterface).
package com.turnplus.engine.universal

import android.content.Context
import android.net.ConnectivityManager
import android.net.DnsResolver
import android.net.IpPrefix
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiManager
import android.os.Build
import android.os.CancellationSignal
import android.os.Process
import android.system.ErrnoException
import android.system.OsConstants
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asExecutor
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.suspendCancellableCoroutine
import libbox.AutoRedirectHandler
import libbox.AutoRedirectSession
import libbox.BridgeOptions
import libbox.BridgeSession
import libbox.ConnectionOwner
import libbox.ExchangeContext
import libbox.InterfaceUpdateListener
import libbox.Libbox
import libbox.LocalDNSTransport
import libbox.NeighborUpdateListener
import libbox.NetworkInterfaceIterator
import libbox.Notification
import libbox.PlatformInterface
import libbox.PlatformUser
import libbox.RoutePrefix
import libbox.ShellSession
import libbox.StringIterator
import libbox.TunOptions
import libbox.WIFIState
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.InterfaceAddress
import java.net.NetworkInterface
import java.net.UnknownHostException
import java.util.concurrent.CancellationException
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import libbox.NetworkInterface as LibboxNetworkInterface

/**
 * Сетевой монитор реальной (NOT_VPN) сети для `libbox.PlatformInterface`.
 * Счётчик ссылок позволяет одновременно работать туннелю и ephemeral-тесту.
 */
internal object UniversalNetworkMonitor {
    private val lock = Any()
    private var refCount = 0
    private var cm: ConnectivityManager? = null
    private var callback: ConnectivityManager.NetworkCallback? = null

    @Volatile
    var defaultNetwork: Network? = null
        private set

    @Volatile
    private var listener: InterfaceUpdateListener? = null

    fun acquire(context: Context) {
        synchronized(lock) {
            refCount++
            if (refCount > 1) return
            val manager = context.applicationContext.getSystemService(ConnectivityManager::class.java)
                ?: return
            cm = manager
            defaultNetwork = manager.activeNetwork
            val request = NetworkRequest.Builder()
                .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                .build()
            val cb = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    defaultNetwork = network
                    notifyListener(network)
                }

                override fun onCapabilitiesChanged(
                    network: Network,
                    networkCapabilities: NetworkCapabilities,
                ) {
                    if (network == defaultNetwork || defaultNetwork == null) {
                        defaultNetwork = network
                        notifyListener(network)
                    }
                }

                override fun onLost(network: Network) {
                    if (defaultNetwork == network) {
                        val fallback = manager.activeNetwork
                        defaultNetwork = fallback
                        notifyListener(fallback)
                    }
                }
            }
            callback = cb
            runCatching { manager.registerNetworkCallback(request, cb) }
        }
    }

    fun release() {
        synchronized(lock) {
            if (refCount <= 0) return
            refCount--
            if (refCount > 0) return
            val cb = callback
            callback = null
            if (cb != null) {
                runCatching { cm?.unregisterNetworkCallback(cb) }
            }
            cm = null
            listener = null
        }
    }

    fun setListener(newListener: InterfaceUpdateListener?) {
        listener = newListener
        if (newListener != null) {
            notifyListener(defaultNetwork)
        }
    }

    private fun notifyListener(network: Network?) {
        val target = listener ?: return
        val manager = cm
        if (network == null || manager == null) {
            runCatching { target.updateDefaultInterface("", -1, false, false) }
            return
        }
        val linkProperties = manager.getLinkProperties(network)
        val caps = manager.getNetworkCapabilities(network)
        val ifName = linkProperties?.interfaceName.orEmpty()
        if (ifName.isBlank()) {
            runCatching { target.updateDefaultInterface("", -1, false, false) }
            return
        }
        val ifIndex = runCatching { NetworkInterface.getByName(ifName)?.index ?: -1 }.getOrDefault(-1)
        val isExpensive = caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED) == false
        runCatching { target.updateDefaultInterface(ifName, ifIndex, isExpensive, false) }
    }
}

/** Локальный DNS-транспорт через Android [DnsResolver] (minSdk 29+). */
internal object UniversalLocalDns : LocalDNSTransport {
    override fun raw(): Boolean = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q

    override fun exchange(ctx: ExchangeContext, message: ByteArray) {
        val network = UniversalNetworkMonitor.defaultNetwork
            ?: error("missing default interface")
        runBlocking {
            suspendCancellableCoroutine<Unit> { cont ->
                val signal = CancellationSignal()
                ctx.onCancel {
                    signal.cancel()
                    cont.safeResumeWithException(CancellationException())
                }
                val callback = object : DnsResolver.Callback<ByteArray> {
                    override fun onAnswer(answer: ByteArray, rcode: Int) {
                        if (rcode == 0) ctx.rawSuccess(answer) else ctx.errorCode(rcode)
                        cont.safeResume(Unit)
                    }

                    override fun onError(error: DnsResolver.DnsException) {
                        val cause = error.cause
                        if (cause is ErrnoException) {
                            ctx.errnoCode(cause.errno)
                            cont.safeResume(Unit)
                            return
                        }
                        cont.safeResumeWithException(error)
                    }
                }
                DnsResolver.getInstance().rawQuery(
                    network,
                    message,
                    DnsResolver.FLAG_NO_RETRY,
                    Dispatchers.IO.asExecutor(),
                    signal,
                    callback,
                )
            }
        }
    }

    override fun lookup(ctx: ExchangeContext, network: String, domain: String) {
        val activeNetwork = UniversalNetworkMonitor.defaultNetwork
            ?: error("missing default interface")
        runBlocking {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                suspendCancellableCoroutine<Unit> { cont ->
                    val signal = CancellationSignal()
                    ctx.onCancel {
                        signal.cancel()
                        cont.safeResumeWithException(CancellationException())
                    }
                    val callback = object : DnsResolver.Callback<Collection<InetAddress>> {
                        override fun onAnswer(answer: Collection<InetAddress>, rcode: Int) {
                            if (rcode == 0) {
                                ctx.success(
                                    answer.mapNotNull { it.hostAddress }.joinToString("\n"),
                                )
                            } else {
                                ctx.errorCode(rcode)
                            }
                            cont.safeResume(Unit)
                        }

                        override fun onError(error: DnsResolver.DnsException) {
                            val cause = error.cause
                            if (cause is ErrnoException) {
                                ctx.errnoCode(cause.errno)
                                cont.safeResume(Unit)
                                return
                            }
                            cont.safeResumeWithException(error)
                        }
                    }
                    val type = when {
                        network.endsWith("4") -> DnsResolver.TYPE_A
                        network.endsWith("6") -> DnsResolver.TYPE_AAAA
                        else -> null
                    }
                    if (type != null) {
                        DnsResolver.getInstance().query(
                            activeNetwork,
                            domain,
                            type,
                            DnsResolver.FLAG_NO_RETRY,
                            Dispatchers.IO.asExecutor(),
                            signal,
                            callback,
                        )
                    } else {
                        DnsResolver.getInstance().query(
                            activeNetwork,
                            domain,
                            DnsResolver.FLAG_NO_RETRY,
                            Dispatchers.IO.asExecutor(),
                            signal,
                            callback,
                        )
                    }
                }
            } else {
                try {
                    val addresses = activeNetwork.getAllByName(domain)
                    ctx.success(addresses.mapNotNull { it.hostAddress }.joinToString("\n"))
                } catch (_: UnknownHostException) {
                    ctx.errorCode(3)
                }
            }
        }
    }

    private fun <T> CancellableContinuation<T>.safeResume(value: T) {
        if (isActive) resume(value)
    }

    private fun <T> CancellableContinuation<T>.safeResumeWithException(e: Throwable) {
        if (isActive) resumeWithException(e)
    }
}

/** Базовая реализация [PlatformInterface] для Android без root-зависимостей. */
internal open class BasePlatformInterface(
    protected val appContext: Context,
) : PlatformInterface {

    private val connectivity: ConnectivityManager?
        get() = appContext.getSystemService(ConnectivityManager::class.java)

    override fun usePlatformAutoDetectInterfaceControl(): Boolean = true

    override fun autoDetectInterfaceControl(fd: Int) {
        // Переопределяется в UniversalVpnService через VpnService.protect(fd).
    }

    override fun openTun(options: TunOptions): Int {
        error("android: tun inbound requires UniversalVpnService")
    }

    override fun findConnectionOwner(
        ipProtocol: Int,
        sourceAddress: String,
        sourcePort: Int,
        destinationAddress: String,
        destinationPort: Int,
    ): ConnectionOwner {
        val cm = connectivity ?: error("ConnectivityManager unavailable")
        val owner = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val uid = cm.getConnectionOwnerUid(
                ipProtocol,
                InetSocketAddress(sourceAddress, sourcePort),
                InetSocketAddress(destinationAddress, destinationPort),
            )
            if (uid == Process.INVALID_UID) error("android: connection owner not found")
            ConnectionOwner().apply { userId = uid }
        } else {
            Libbox.findConnectionOwner(
                ipProtocol,
                sourceAddress,
                sourcePort,
                destinationAddress,
                destinationPort,
            )
        }
        val packages = appContext.packageManager.getPackagesForUid(owner.userId)
        owner.userName = packages?.firstOrNull().orEmpty()
        owner.setAndroidPackageNames(
            LibboxStringIterator((packages?.toList() ?: emptyList()).iterator()),
        )
        return owner
    }

    override fun startDefaultInterfaceMonitor(listener: InterfaceUpdateListener) {
        UniversalNetworkMonitor.setListener(listener)
    }

    override fun closeDefaultInterfaceMonitor(listener: InterfaceUpdateListener) {
        UniversalNetworkMonitor.setListener(null)
    }

    override fun getInterfaces(): NetworkInterfaceIterator {
        val cm = connectivity ?: return LibboxInterfaceIterator(emptyList<LibboxNetworkInterface>().iterator())
        val networks = cm.allNetworks
        val sysIfaces = NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
        val result = ArrayList<LibboxNetworkInterface>(networks.size)

        for (network in networks) {
            val lp = cm.getLinkProperties(network) ?: continue
            val caps = cm.getNetworkCapabilities(network) ?: continue
            val ifaceName = lp.interfaceName ?: continue
            val sysIface = sysIfaces.find { it.name == ifaceName } ?: continue

            val boxIface = LibboxNetworkInterface().apply {
                name = ifaceName
                index = sysIface.index
                runCatching { mtu = sysIface.mtu }
                dnsServer = LibboxStringIterator(lp.dnsServers.mapNotNull { it.hostAddress }.iterator())
                dnsSearchDomain = LibboxStringIterator(
                    lp.domains?.split(Regex("""[,\s]+"""))?.filter { it.isNotEmpty() }.orEmpty().iterator(),
                )
                gateway = LibboxStringIterator(
                    lp.routes
                        .filter { it.destination.prefixLength == 0 }
                        .mapNotNull { it.gateway }
                        .filterNot { it.isAnyLocalAddress }
                        .mapNotNull { it.hostAddress }
                        .iterator(),
                )
                type = when {
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> Libbox.InterfaceTypeWIFI
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> Libbox.InterfaceTypeCellular
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> Libbox.InterfaceTypeEthernet
                    else -> Libbox.InterfaceTypeOther
                }
                addresses = LibboxStringIterator(
                    sysIface.interfaceAddresses.map { it.toPrefixString() }.iterator(),
                )
                var flagsVal = 0
                if (caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) {
                    flagsVal = OsConstants.IFF_UP or OsConstants.IFF_RUNNING
                }
                if (sysIface.isLoopback) flagsVal = flagsVal or OsConstants.IFF_LOOPBACK
                if (sysIface.isPointToPoint) flagsVal = flagsVal or OsConstants.IFF_POINTOPOINT
                if (sysIface.supportsMulticast()) flagsVal = flagsVal or OsConstants.IFF_MULTICAST
                flags = flagsVal
                metered = !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
            }
            result.add(boxIface)
        }
        return LibboxInterfaceIterator(result.iterator())
    }

    override fun underNetworkExtension(): Boolean = false

    override fun includeAllNetworks(): Boolean = false

    override fun clearDNSCache() = Unit

    @Suppress("DEPRECATION")
    override fun readWIFIState(): WIFIState? {
        val wm = appContext.getSystemService(WifiManager::class.java) ?: return null
        val info = wm.connectionInfo ?: return null
        var ssid = info.ssid ?: return WIFIState("", "")
        if (ssid == "<unknown ssid>") return WIFIState("", "")
        if (ssid.startsWith("\"") && ssid.endsWith("\"") && ssid.length >= 2) {
            ssid = ssid.substring(1, ssid.length - 1)
        }
        return WIFIState(ssid, info.bssid.orEmpty())
    }

    override fun localDNSTransport(): LocalDNSTransport = UniversalLocalDns

    override fun registerMyInterface(name: String?) = Unit

    override fun sendNotification(notification: Notification?) = Unit

    override fun cancelNotification(identifier: String?, typeID: Int) = Unit

    override fun startNeighborMonitor(listener: NeighborUpdateListener?) = Unit

    override fun closeNeighborMonitor(listener: NeighborUpdateListener?) = Unit

    override fun usePlatformShell(): Boolean = false

    override fun checkPlatformShell() = error("not supported")

    override fun openShellSession(
        user: PlatformUser?,
        command: String?,
        environ: StringIterator?,
        term: String?,
        rows: Int,
        cols: Int,
    ): ShellSession = error("not supported")

    override fun readSystemSSHHostKey(): String = error("not supported")

    override fun lookupSFTPServer(): String = error("not supported")

    override fun lookupUser(username: String?): PlatformUser = error("not supported")

    override fun tailscaleHostname(): String = "${Build.MANUFACTURER} ${Build.MODEL}"

    override fun usePlatformBridge(): Boolean = false

    override fun createBridge(options: BridgeOptions?): BridgeSession = error("not supported")

    override fun usePlatformAutoRedirect(): Boolean = false

    override fun createAutoRedirect(
        options: ByteArray?,
        handler: AutoRedirectHandler?,
    ): AutoRedirectSession = error("not supported")
}

internal class LibboxStringIterator(private val iterator: Iterator<String>) : StringIterator {
    override fun len(): Int = 0
    override fun hasNext(): Boolean = iterator.hasNext()
    override fun next(): String = iterator.next()
}

internal class LibboxInterfaceIterator(
    private val iterator: Iterator<LibboxNetworkInterface>,
) : NetworkInterfaceIterator {
    override fun hasNext(): Boolean = iterator.hasNext()
    override fun next(): LibboxNetworkInterface = iterator.next()
}

internal fun RoutePrefix.toIpPrefix(): IpPrefix =
    IpPrefix(InetAddress.getByName(address()), prefix())

private fun InterfaceAddress.toPrefixString(): String = if (address is Inet6Address) {
    "${Inet6Address.getByAddress(address.address).hostAddress}/$networkPrefixLength"
} else {
    "${address.hostAddress}/$networkPrefixLength"
}
