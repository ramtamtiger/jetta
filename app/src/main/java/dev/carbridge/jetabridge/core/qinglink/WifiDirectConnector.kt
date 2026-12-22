package dev.carbridge.jetabridge.core.qinglink

import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.wifi.WifiManager
import android.net.wifi.p2p.WifiP2pConfig
import android.net.wifi.p2p.WifiP2pDevice
import android.net.wifi.p2p.WifiP2pDeviceList
import android.net.wifi.p2p.WifiP2pGroup
import android.net.wifi.p2p.WifiP2pInfo
import android.net.wifi.p2p.WifiP2pManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.core.content.ContextCompat
import dev.carbridge.jetabridge.core.diagnostics.Diag
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.SocketException

/**
 * Joins the head unit's Wi-Fi Direct group using the target from its QR code.
 *
 * The working Jetta Link connects this way: the QR carries the P2P device name and
 * usually its MAC; the phone discovers that device, connects to it as a client
 * (the head unit is the group owner), and only then opens TCP 31313 for QingLink.
 *
 * This is a Kotlin reimplementation of the same flow; the state machine is guarded
 * so that one connector instance handles one attempt and can be closed cleanly.
 */
class WifiDirectConnector(
    context: Context,
    private val targetName: String,
    private val targetAddress: String,
    private val main: Handler,
    private val events: Events,
) {
    interface Events {
        fun status(text: String)
        fun ready(owner: InetAddress, local: InetAddress)
        fun failed(reason: String)
    }

    private val context: Context = context.applicationContext
    private val poll: Runnable

    private var manager: WifiP2pManager? = null
    private var channel: WifiP2pManager.Channel? = null
    private var receiver: BroadcastReceiver? = null

    private var registered = false
    private var closed = false
    private var failed = false
    private var delivered = false
    private var connecting = false
    private var connectRequested = false
    private var groupPoll = false
    private var initialChecked = false
    private var resetting = false
    private var resetDeadline = 0L
    private var attempts = 0
    private var lastDiscovery = 0L
    private var started = 0L
    private var lastStatus = ""

    init {
        poll = object : Runnable {
            override fun run() {
                if (closed || failed) return
                if (delivered) {
                    main.postDelayed(this, 2500L)
                    return
                }
                val now = SystemClock.elapsedRealtime()
                if (now - started > TIMEOUT_MS) {
                    trace("TIMEOUT", "elapsedMs=${now - started} attempts=$attempts")
                    fail("ГУ не подключилось за 90 секунд. Оставьте «Android Wi-Fi» с QR на ГУ и повторите попытку.")
                    return
                }
                checkGroup()
                if (!connecting && !delivered && initialChecked && now - lastDiscovery > DISCOVERY_INTERVAL_MS) {
                    discover()
                }
                main.postDelayed(this, 2500L)
            }
        }
    }

    /** Starts discovery; all callbacks are delivered on [main]. */
    fun start() {
        started = SystemClock.elapsedRealtime()
        trace(
            "START",
            "targetName=\"$targetName\" targetMac=\"$targetAddress\" api=${Build.VERSION.SDK_INT} " +
                "permission=${requiredPermission()} granted=${hasPermission(context)}",
        )
        try {
            if (!hasPermission(context)) {
                trace("PERMISSION_MISSING", "permission=${requiredPermission()}")
                fail("Нет разрешения на поиск Wi-Fi Direct. Разрешите «Устройства поблизости» (Android 13+) или «Местоположение» (Android 12 и ниже).")
                return
            }
            val wifi = context.getSystemService(WifiManager::class.java)
            if (wifi != null && !wifi.isWifiEnabled) {
                trace("WIFI_DISABLED")
                fail("Wi-Fi выключен. Включите Wi-Fi и повторите подключение.")
                return
            }
            val p2p = context.getSystemService(WifiP2pManager::class.java)
            if (p2p == null) {
                trace("NO_P2P_MANAGER", "android.hardware.wifi.direct unavailable")
                fail("Телефон не поддерживает Wi-Fi Direct.")
                return
            }
            manager = p2p
            trace("MANAGER_CREATED")
            val ch = p2p.initialize(context, main.looper) {
                if (!closed) fail("Служба Wi-Fi Direct завершилась. Повторите подключение.")
            }
            channel = ch
            trace("CHANNEL_INITIALIZED", "ok=${ch != null}")
            if (ch == null) {
                fail("Не удалось открыть Wi-Fi Direct.")
                return
            }

            val filter = IntentFilter().apply {
                addAction(WifiP2pManager.WIFI_P2P_PEERS_CHANGED_ACTION)
                addAction(WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION)
                addAction(WifiP2pManager.WIFI_P2P_STATE_CHANGED_ACTION)
            }
            val r = object : BroadcastReceiver() {
                override fun onReceive(ctx: Context, intent: Intent) {
                    if (closed || failed) return
                    trace("BROADCAST", "action=${intent.action}")
                    try {
                        when (intent.action) {
                            WifiP2pManager.WIFI_P2P_PEERS_CHANGED_ACTION -> peers()
                            WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION -> {
                                trace("CONNECTION_CHANGED")
                                checkGroup()
                            }
                            WifiP2pManager.WIFI_P2P_STATE_CHANGED_ACTION -> {
                                val state = intent.getIntExtra(WifiP2pManager.EXTRA_WIFI_STATE, -1)
                                trace("P2P_STATE", "state=$state")
                                trace("STATE_CHANGED", "state=$state")
                                if (state == WifiP2pManager.WIFI_P2P_STATE_DISABLED) {
                                    fail("Wi-Fi Direct выключен. Включите Wi-Fi телефона.")
                                }
                            }
                        }
                    } catch (e: SecurityException) {
                        traceError("BROADCAST_SECURITY", e)
                        fail("Android не разрешил Wi-Fi Direct. Проверьте разрешения приложения.")
                    } catch (e: RuntimeException) {
                        traceError("BROADCAST", e)
                    }
                }
            }
            receiver = r
            if (Build.VERSION.SDK_INT >= 33) {
                context.registerReceiver(r, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                context.registerReceiver(r, filter)
            }
            registered = true
            trace("RECEIVER_REGISTERED", "api=${Build.VERSION.SDK_INT}")
            status("Ищу магнитолу " + targetLabel() + ". Оставьте «Android Wi-Fi» открытым на ГУ. Домашний Wi-Fi может отключиться — это нормально.")
            checkGroup()
            main.postDelayed(poll, 2500L)
        } catch (e: RuntimeException) {
            traceError("START", e)
            fail("Не удалось запустить Wi-Fi Direct: " + e.javaClass.simpleName)
        }
    }

    private fun targetLabel(): String = if (targetName.isBlank()) "из QR" else targetName

    private fun status(text: String) {
        if (closed || text == lastStatus) return
        lastStatus = text
        Diag.markStep("Wi-Fi Direct: $text")
        events.status(text)
        Diag.log.info(TAG, "WIFI_DIRECT_STATE $text")
    }

    private fun trace(step: String, details: String = "") {
        val suffix = if (details.isBlank()) "" else " $details"
        Diag.log.info(TAG, "WIFI_DIRECT_$step$suffix")
    }

    private fun traceError(step: String, error: Throwable) {
        Diag.log.error(TAG, "WIFI_DIRECT_${step}_ERROR ${error.javaClass.name}: ${error.message}")
        error.stackTraceToString().lineSequence().take(25).forEach { line ->
            Diag.log.error(TAG, "  $line")
        }
    }

    private fun discover() {
        if (closed || failed || delivered || connecting || !initialChecked) return
        val mgr = manager ?: return
        val ch = channel ?: return
        lastDiscovery = SystemClock.elapsedRealtime()
        trace("DISCOVER_CALL")
        trace("DISCOVER_PEERS_START")
        try {
            mgr.discoverPeers(ch, object : WifiP2pManager.ActionListener {
                override fun onSuccess() {
                    if (closed) return
                    trace("DISCOVER_SUCCESS")
                    trace("DISCOVER_PEERS_SUCCESS")
                    peers()
                }

                override fun onFailure(reason: Int) {
                    if (closed || failed) return
                    trace("DISCOVER_FAILURE", "code=$reason")
                    trace("DISCOVER_PEERS_FAILURE", "reason=$reason")
                    if (reason == WifiP2pManager.ERROR || reason == WifiP2pManager.P2P_UNSUPPORTED) {
                        fail("Wi-Fi Direct не поддерживается телефоном (код $reason).")
                    } else {
                        status("Поиск Wi-Fi Direct пока недоступен (код $reason). Проверьте Wi-Fi и геолокацию; повторяю поиск…")
                    }
                }
            })
        } catch (e: SecurityException) {
            traceError("DISCOVER_SECURITY", e)
            fail("Нет разрешения на поиск. Проверьте «Устройства поблизости» и геолокацию.")
        } catch (e: RuntimeException) {
            traceError("DISCOVER", e)
            fail("Не удалось запустить поиск Wi-Fi Direct: ${e.javaClass.simpleName}")
        }
    }

    private fun peers() {
        if (closed || failed || delivered || connecting || !initialChecked) return
        val mgr = manager ?: return
        val ch = channel ?: return
        try {
            trace("REQUEST_PEERS_CALL")
            mgr.requestPeers(ch) { list: WifiP2pDeviceList ->
                onPeers(list)
            }
        } catch (e: RuntimeException) {
            traceError("REQUEST_PEERS", e)
            fail("Не удалось получить список Wi-Fi Direct: " + e.javaClass.simpleName)
        }
    }

    private fun onPeers(list: WifiP2pDeviceList) {
        if (closed || failed || delivered || connecting) return
        val devices = list.deviceList
        val matches = devices.filter { matchesDevice(it) }
        trace(
            "PEERS_RESULT",
            "total=${devices.size} matched=${matches.size} names=${devices.joinToString(",") { it.deviceName }}",
        )
        trace(
            "PEERS_FOUND",
            "count=${devices.size} names=[${devices.joinToString(",") { it.deviceName }}] " +
                "matched=${matches.size} targetFound=${matches.isNotEmpty()}",
        )
        val device = when {
            matches.isEmpty() -> {
                Diag.log.info(TAG, "WIFI_DIRECT_PEERS count=${devices.size} targetFound=false")
                return
            }
            matches.size > 1 -> {
                // Ambiguous name-only target: prefer the one with a non-empty MAC match if any.
                matches.firstOrNull { targetAddress.isNotBlank() && it.deviceAddress.equals(targetAddress, ignoreCase = true) }
                    ?: run {
                        fail("Найдено несколько ГУ с таким именем. Пересканируйте QR магнитолы.")
                        return
                    }
            }
            else -> matches.first()
        }
        if (device.status == WifiP2pDevice.CONNECTED) {
            checkGroup()
            return
        }
        attempts++
        if (attempts > MAX_ATTEMPTS) {
            fail("Wi-Fi Direct не соединился после $MAX_ATTEMPTS попыток. Пересканируйте QR и повторите.")
            return
        }
        val config = WifiP2pConfig().apply {
            deviceAddress = device.deviceAddress
            groupOwnerIntent = 0 // head unit must stay the group owner
            @Suppress("DEPRECATION")
            wps.setup = 0 // WPS is not used; same as the working app
        }
        connecting = true
        connectRequested = true
        trace(
            "CONNECT_CALL",
            "device=\"${device.deviceName}\" mac=${device.deviceAddress} status=${device.status} attempt=$attempts",
        )
        trace(
            "CONNECT_START",
            "device=\"${device.deviceName}\" mac=${device.deviceAddress} wps=${config.wps.setup}",
        )
        status("Магнитола найдена. Подключаю Wi-Fi Direct…")
        try {
            manager?.connect(channel, config, object : WifiP2pManager.ActionListener {
                override fun onSuccess() {
                    if (closed) return
                    trace("CONNECT_SUCCESS")
                    status("Ожидаю подтверждение Wi-Fi Direct. Подтвердите запрос, если он появился.")
                    checkGroup()
                }

                override fun onFailure(reason: Int) {
                    if (closed || failed) return
                    connecting = false
                    trace("CONNECT_FAILURE", "code=$reason")
                    status("Wi-Fi Direct пока не подключился (код $reason). Повторяю поиск…")
                }
            })
        } catch (e: SecurityException) {
            connecting = false
            traceError("CONNECT_SECURITY", e)
            fail("Нет разрешения на подключение Wi-Fi Direct.")
        } catch (e: RuntimeException) {
            connecting = false
            traceError("CONNECT", e)
            fail("Не удалось подключиться по Wi-Fi Direct: ${e.javaClass.simpleName}")
        }
    }

    private fun matchesDevice(device: WifiP2pDevice): Boolean {
        if (targetAddress.isNotBlank() && targetAddress.equals(device.deviceAddress, ignoreCase = true)) return true
        return targetName.isNotBlank() && targetName == device.deviceName
    }

    private fun matchesGroup(group: WifiP2pGroup?): Boolean {
        val owner = group?.owner ?: return false
        return matchesDevice(owner)
    }

    private fun checkGroup() {
        if (closed || failed || groupPoll) return
        val mgr = manager ?: return
        val ch = channel ?: return
        groupPoll = true
        trace("REQUEST_GROUP_INFO")
        try {
            mgr.requestGroupInfo(ch) { group ->
                groupPoll = false
                onGroup(group)
            }
        } catch (e: RuntimeException) {
            groupPoll = false
            traceError("REQUEST_GROUP_INFO", e)
            fail("Android не разрешил проверку Wi-Fi Direct: " + e.javaClass.simpleName)
        }
    }

    private fun onGroup(group: WifiP2pGroup?) {
        if (closed || failed) return
        trace(
            "GROUP_RESULT",
            "group=${group != null} owner=${group?.owner?.deviceName} " +
                "mac=${group?.owner?.deviceAddress} iface=${group?.getInterface()}",
        )
        trace(
            "GROUP_INFO",
            "formed=${group != null} owner=${group?.owner?.deviceName} " +
                "mac=${group?.owner?.deviceAddress} iface=${group?.getInterface()}",
        )
        if (group == null) {
            if (resetting) {
                resetting = false
                initialChecked = true
                Diag.log.info(TAG, "WIFI_DIRECT_GROUP_RESET confirmed=true")
                discover()
            } else if (delivered) {
                fail("Соединение Wi-Fi Direct с магнитолой потеряно.")
            } else if (!initialChecked) {
                initialChecked = true
                discover()
            }
            return
        }
        if (!matchesGroup(group)) {
            if (connecting || delivered) return
            if (!resetting) {
                resetting = true
                status("Телефон уже в другой группе Wi-Fi Direct. Отключаю её…")
                val mgr = manager
                val ch = channel
                trace("REMOVE_GROUP_CALL")
                try {
                    mgr?.removeGroup(ch, object : WifiP2pManager.ActionListener {
                        override fun onSuccess() {
                            if (closed) return
                            Diag.log.info(TAG, "WIFI_DIRECT_GROUP_REMOVED")
                            checkGroup()
                        }

                        override fun onFailure(reason: Int) {
                            if (closed || failed) return
                            resetting = false
                            trace("REMOVE_GROUP_FAILURE", "code=$reason")
                            fail("Не удалось отключить старую группу Wi-Fi Direct (код $reason). Повторите подключение.")
                        }
                    })
                } catch (e: RuntimeException) {
                    resetting = false
                    traceError("REMOVE_GROUP", e)
                    fail("Не удалось отключить старую группу Wi-Fi Direct.")
                }
            }
            return
        }
        if (resetting) {
            status("Ожидаю завершение сброса группы Wi-Fi Direct…")
            return
        }
        initialChecked = true
        if (delivered) return
        val mgr = manager
        val ch = channel
        try {
            trace("REQUEST_CONNECTION_INFO")
            mgr?.requestConnectionInfo(ch) { info ->
                onConnection(info, group)
            }
        } catch (e: RuntimeException) {
            traceError("REQUEST_CONNECTION_INFO", e)
            fail("Не удалось получить параметры Wi-Fi Direct: " + e.javaClass.simpleName)
        }
    }

    private fun onConnection(info: WifiP2pInfo?, group: WifiP2pGroup) {
        if (closed || failed || delivered) return
        trace(
            "CONNECTION_INFO",
            "formed=${info?.groupFormed} isOwner=${info?.isGroupOwner} owner=${info?.groupOwnerAddress?.hostAddress}",
        )
        if (info == null || !info.groupFormed) return
        if (info.isGroupOwner) {
            fail("Телефон стал владельцем группы. Повторите подключение к QR магнитолы.")
            return
        }
        val owner = info.groupOwnerAddress
        if (owner !is Inet4Address || owner.isAnyLocalAddress || owner.isLoopbackAddress) {
            fail("ГУ не передало адрес Wi-Fi Direct.")
            return
        }
        val groupInterface = group.getInterface()
        val local = localIpv4(groupInterface) ?: localIpv4AnyP2p()
        trace("LOCAL_IP", "iface=$groupInterface local=${local?.hostAddress} owner=${owner.hostAddress}")
        trace(
            "GOT_IP",
            "ip=${local?.hostAddress} gateway=${owner.hostAddress} iface=$groupInterface",
        )
        if (local == null) {
            status("Wi-Fi Direct создан. Ожидаю сетевой адрес телефона…")
            return
        }
        delivered = true
        connecting = false
        try {
            manager?.stopPeerDiscovery(channel, null)
        } catch (e: RuntimeException) {
            traceError("STOP_PEER_DISCOVERY", e)
        }
        status("Wi-Fi Direct подключён. Магнитола: ${owner.hostAddress}. Проверяю J-Link…")
        trace("RELAY_TO", "gateway=${owner.hostAddress}:31313 local=${local.hostAddress} iface=$groupInterface")
        Diag.log.info(
            TAG,
            "WIFI_DIRECT_READY host=${owner.hostAddress} local=${local.hostAddress} iface=$groupInterface",
        )
        events.ready(owner, local)
    }

    private fun localIpv4(ifaceName: String?): InetAddress? {
        if (ifaceName.isNullOrBlank()) return null
        return try {
            val nif = NetworkInterface.getByName(ifaceName) ?: return null
            nif.inetAddresses.toList().firstOrNull {
                it is Inet4Address && !it.isLoopbackAddress && !it.isAnyLocalAddress
            }
        } catch (_: SocketException) {
            null
        }
    }

    private fun localIpv4AnyP2p(): InetAddress? {
        return try {
            NetworkInterface.getNetworkInterfaces().toList()
                .filter { it.name.startsWith("p2p") || it.name.contains("p2p", ignoreCase = true) }
                .flatMap { it.inetAddresses.toList() }
                .firstOrNull { it is Inet4Address && !it.isLoopbackAddress }
        } catch (_: SocketException) {
            null
        }
    }

    private fun fail(reason: String) {
        if (closed || failed) return
        failed = true
        trace("FAILED", "reason=\"$reason\"")
        trace("ERROR", "reason=\"$reason\"")
        events.failed(reason)
    }

    fun close() {
        if (closed) return
        closed = true
        trace("CLOSE", "delivered=$delivered connectRequested=$connectRequested")
        main.removeCallbacks(poll)
        val r = receiver
        if (registered && r != null) {
            runCatching { context.unregisterReceiver(r) }
                .onFailure { traceError("UNREGISTER_RECEIVER", it) }
            registered = false
        }
        receiver = null
        val mgr = manager
        val ch = channel
        channel = null
        manager = null
        if (mgr != null && ch != null) {
            runCatching { mgr.stopPeerDiscovery(ch, null) }
                .onFailure { traceError("CLOSE_STOP_DISCOVERY", it) }
            if (connectRequested && !delivered) {
                runCatching { mgr.cancelConnect(ch, null) }
                    .onFailure { traceError("CLOSE_CANCEL_CONNECT", it) }
            }
            if (connectRequested && delivered) {
                runCatching { mgr.removeGroup(ch, null) }
                    .onFailure { traceError("CLOSE_REMOVE_GROUP", it) }
            }
            runCatching { ch.close() }
                .onFailure { traceError("CLOSE_CHANNEL", it) }
        }
    }

    companion object {
        private const val TAG = "WifiDirect"
        private const val TIMEOUT_MS = 90_000L
        private const val DISCOVERY_INTERVAL_MS = 12_000L
        private const val MAX_ATTEMPTS = 3

        /** Permission Android requires for Wi-Fi Direct peer discovery. */
        fun requiredPermission(): String =
            if (Build.VERSION.SDK_INT >= 33) Manifest.permission.NEARBY_WIFI_DEVICES
            else Manifest.permission.ACCESS_FINE_LOCATION

        fun hasPermission(context: Context): Boolean =
            ContextCompat.checkSelfPermission(context, requiredPermission()) == PackageManager.PERMISSION_GRANTED
    }
}
