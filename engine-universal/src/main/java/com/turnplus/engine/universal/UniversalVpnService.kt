// TURNPLUS Client — :engine-universal: VpnService для режима Universal (sing-box libbox).
package com.turnplus.engine.universal

import android.content.Intent
import android.content.pm.PackageManager.NameNotFoundException
import android.net.ProxyInfo
import android.net.VpnService
import android.os.Build
import android.os.ParcelFileDescriptor
import android.util.Log
import libbox.Libbox
import libbox.PlatformInterface
import libbox.TunOptions

/**
 * Системный VpnService для движка Universal.
 * Управляется из [UniversalEngine]: поднимает TUN по [TunOptions] из libbox,
 * защищает исходящие сокеты (`protect(fd)`) и уведомляет движок при `onRevoke()`.
 */
class UniversalVpnService : VpnService() {

    @Volatile
    private var tunPfd: ParcelFileDescriptor? = null

    internal val platformInterface: PlatformInterface by lazy {
        object : BasePlatformInterface(applicationContext) {
            override fun autoDetectInterfaceControl(fd: Int) {
                protect(fd)
            }

            override fun openTun(options: TunOptions): Int = this@UniversalVpnService.openTun(options)
        }
    }

    override fun onCreate() {
        super.onCreate()
        instance = this
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        return START_NOT_STICKY
    }

    override fun onRevoke() {
        Log.w(TAG, "Universal VPN revoked by system")
        closeTun()
        revokeCallback?.invoke()
        stopSelf()
    }

    override fun onDestroy() {
        closeTun()
        if (instance === this) {
            instance = null
        }
        super.onDestroy()
    }

    fun closeTun() {
        val pfd = tunPfd
        tunPfd = null
        if (pfd != null) {
            runCatching { pfd.close() }
        }
    }

    private fun openTun(options: TunOptions): Int {
        if (prepare(this) != null) {
            error("android: missing vpn permission")
        }

        val builder = Builder()
            .setSession("TURNPLUS-universal")
            .setMtu(options.mtu)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            builder.setMetered(false)
        }

        val inet4Address = options.inet4Address
        while (inet4Address.hasNext()) {
            val addr = inet4Address.next()
            builder.addAddress(addr.address(), addr.prefix())
        }

        val inet6Address = options.inet6Address
        while (inet6Address.hasNext()) {
            val addr = inet6Address.next()
            builder.addAddress(addr.address(), addr.prefix())
        }

        val dnsMode = options.dnsMode?.value.orEmpty()
        if (dnsMode != Libbox.DNSModeDisabled && (options.autoRoute || dnsMode.isNotEmpty())) {
            val dnsServerAddress = options.dnsServerAddress
            while (dnsServerAddress.hasNext()) {
                val dns = dnsServerAddress.next()
                builder.addDnsServer(dns)
                if (!options.autoRoute) {
                    builder.addRoute(dns, if (dns.contains(':')) 128 else 32)
                }
            }
        }

        if (options.autoRoute) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                val inet4RouteAddress = options.inet4RouteAddress
                if (inet4RouteAddress.hasNext()) {
                    while (inet4RouteAddress.hasNext()) {
                        builder.addRoute(inet4RouteAddress.next().toIpPrefix())
                    }
                } else if (options.inet4Address.hasNext()) {
                    builder.addRoute("0.0.0.0", 0)
                }

                val inet6RouteAddress = options.inet6RouteAddress
                if (inet6RouteAddress.hasNext()) {
                    while (inet6RouteAddress.hasNext()) {
                        builder.addRoute(inet6RouteAddress.next().toIpPrefix())
                    }
                } else if (options.inet6Address.hasNext()) {
                    builder.addRoute("::", 0)
                }

                val inet4Exclude = options.inet4RouteExcludeAddress
                while (inet4Exclude.hasNext()) {
                    builder.excludeRoute(inet4Exclude.next().toIpPrefix())
                }

                val inet6Exclude = options.inet6RouteExcludeAddress
                while (inet6Exclude.hasNext()) {
                    builder.excludeRoute(inet6Exclude.next().toIpPrefix())
                }
            } else {
                val inet4RouteRange = options.inet4RouteRange
                while (inet4RouteRange.hasNext()) {
                    val route = inet4RouteRange.next()
                    builder.addRoute(route.address(), route.prefix())
                }
                val inet6RouteRange = options.inet6RouteRange
                while (inet6RouteRange.hasNext()) {
                    val route = inet6RouteRange.next()
                    builder.addRoute(route.address(), route.prefix())
                }
            }

            val includePackages = options.includePackage
            while (includePackages.hasNext()) {
                val pkg = includePackages.next()
                try {
                    builder.addAllowedApplication(pkg)
                } catch (e: NameNotFoundException) {
                    Log.w(TAG, "addAllowedApplication skipped ($pkg): ${e.message}")
                }
            }

            val excludePackages = options.excludePackage
            while (excludePackages.hasNext()) {
                val pkg = excludePackages.next()
                try {
                    builder.addDisallowedApplication(pkg)
                } catch (e: NameNotFoundException) {
                    Log.w(TAG, "addDisallowedApplication skipped ($pkg): ${e.message}")
                }
            }
        }

        if (options.isHTTPProxyEnabled && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val bypass = ArrayList<String>()
            val iter = options.httpProxyBypassDomain
            while (iter.hasNext()) bypass.add(iter.next())
            builder.setHttpProxy(
                ProxyInfo.buildDirectProxy(
                    options.httpProxyServer,
                    options.httpProxyServerPort,
                    bypass,
                ),
            )
        }

        closeTun()
        val pfd = builder.establish()
            ?: error("android: VpnService.Builder.establish() failed")
        tunPfd = pfd
        return pfd.fd
    }

    companion object {
        private const val TAG = "UniversalVpnService"

        @Volatile
        var instance: UniversalVpnService? = null
            private set

        @Volatile
        var revokeCallback: (() -> Unit)? = null
    }
}
