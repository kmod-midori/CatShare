package moe.reimu.catshare.utils

import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.net.wifi.p2p.WifiP2pManager
import android.os.IBinder
import android.util.Log
import kotlinx.coroutines.CompletableDeferred
import moe.reimu.catshare.AppSettings
import moe.reimu.catshare.BuildConfig
import moe.reimu.catshare.IMacAddressService
import moe.reimu.catshare.services.MacAddressService
import rikka.shizuku.Shizuku
import java.net.NetworkInterface
import kotlin.collections.iterator

object ShizukuUtils {
    private val binderLock = Object()
    private val serviceNotify = Object()
    private var macService: IMacAddressService? = null

    init {
        Shizuku.addBinderReceivedListenerSticky {
            bindService()
        }
    }

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, service: IBinder?) {
            if (service != null && service.pingBinder()) {
                Log.d(ShizukuUtils.TAG, "Got service connection for $name")

                synchronized(binderLock) {
                    macService = IMacAddressService.Stub.asInterface(service)
                }

                synchronized(serviceNotify) {
                    serviceNotify.notifyAll()
                }
            }
        }

        override fun onServiceDisconnected(name: ComponentName) {
            Log.d(ShizukuUtils.TAG, "Connection lost for $name")
            synchronized(binderLock) {
                macService = null
            }
        }
    }

    fun unsafeBindService() {
        val cn = ComponentName(
            BuildConfig.APPLICATION_ID, MacAddressService::class.java.name
        )
        val args = Shizuku.UserServiceArgs(cn)
            .daemon(false)
            .processNameSuffix("service")
            .debuggable(BuildConfig.DEBUG)
            .version(BuildConfig.VERSION_CODE)
        Shizuku.bindUserService(args, serviceConnection)
    }

    fun bindService() {
        try {
            unsafeBindService()
        } catch (e: Throwable) {
            Log.e(TAG, "Failed to bind service", e)
        }
    }

    fun unsafeGetMacAddress(name: String): String? {
        synchronized(binderLock) {
            val svc = macService
            if (svc == null) {
                Log.d(TAG, "MAC service is null, trying to bind")
                unsafeBindService()
            } else {
                return svc.getMacAddressByName(name)
            }
        }

        synchronized(serviceNotify) {
            serviceNotify.wait(1000 * 20)
        }

        synchronized(binderLock) {
            return macService?.p2pMacAddress
        }
    }

    fun getMacAddress(context: Context, name: String, l: (String?) -> Unit) {
        if (name == "p2p0") {
            val manualMac = AppSettings(context).manualMacAddress
            if (manualMac.isNotEmpty()) {
                Log.d(TAG, "Using manually configured MAC address for $name: $manualMac")
                l(manualMac)
                return
            }
        }

        if (context.checkSelfPermission("android.permission.LOCAL_MAC_ADDRESS") == PackageManager.PERMISSION_GRANTED) {
            Log.d(TAG, "Permission granted, using native method")
            l(nativeGetMacAddressByName(name))
            return
        }

        val th = Thread {
            val res = try {
                unsafeGetMacAddress(name)
            } catch (e: Throwable) {
                Log.e(ShizukuUtils.TAG, "Failed to obtain MAC address for $name", e)
                null
            }

            l(res)
        }
        th.start()
    }

    @OptIn(ExperimentalStdlibApi::class)
    private fun nativeGetMacAddressByName(name: String): String? {
        val ifs = NetworkInterface.getNetworkInterfaces()
        for (intf in ifs) {
            if (intf.name == name) {
                return intf.hardwareAddress?.toHexString(HexFormat {
                    bytes.byteSeparator = ":"
                })
            }
        }
        return null
    }

    suspend fun getMacAddress(context: Context, name: String): String? {
        val fut = CompletableDeferred<String?>()
        getMacAddress(context, name) {
            fut.complete(it)
        }
        return fut.await()
    }

    /**
     * Returns the P2P device address to advertise for a group we own. Receivers look for the
     * group owner by this address; on devices with a p2p0 interface it is the address of p2p0.
     *
     * Two cases leave p2p0 unreadable. Apps cannot read interface addresses through
     * NetworkInterface, even with LOCAL_MAC_ADDRESS: bionic only requests link information from
     * the kernel for UIDs below FIRST_APPLICATION_UID. And when the Wi-Fi driver provides a
     * dedicated P2P Device, wpa_supplicant manages it without a network interface (it appears as
     * p2p-dev-wlan0), so there is no p2p0 at all. WifiP2pManager reports the device address to
     * holders of LOCAL_MAC_ADDRESS, so ask it in these cases.
     */
    suspend fun getP2pDeviceAddress(
        context: Context,
        p2pManager: WifiP2pManager,
        channel: WifiP2pManager.Channel
    ): String? {
        getMacAddress(context, "p2p0")?.let { return it }

        if (context.checkSelfPermission("android.permission.LOCAL_MAC_ADDRESS") != PackageManager.PERMISSION_GRANTED) {
            return null
        }
        Log.d(TAG, "Asking WifiP2pManager for the device address")
        // Defensive: the framework reports 02:00:00:00:00:00 to callers without
        // LOCAL_MAC_ADDRESS, and an empty or previously stored address before P2P has been
        // brought up.
        return p2pManager.requestDeviceInfo(channel)?.deviceAddress
            ?.takeIf { it.isNotEmpty() && it != "02:00:00:00:00:00" }
    }
}