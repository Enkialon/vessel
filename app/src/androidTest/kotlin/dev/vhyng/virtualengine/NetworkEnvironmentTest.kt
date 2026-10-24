package dev.vhyng.virtualengine

import android.net.ConnectivityManager
import android.net.wifi.WifiManager
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Test

class NetworkEnvironmentTest {
    @Test
    fun hostUidCanReadNetworkStateAndObserveConnectivity() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val connectivity = context.getSystemService(ConnectivityManager::class.java)
        // These operations must work even when the device is offline.
        connectivity.activeNetwork?.let { connectivity.getNetworkCapabilities(it) }
        val callback = object : ConnectivityManager.NetworkCallback() {}
        connectivity.registerDefaultNetworkCallback(callback)
        try {
            context.getSystemService(WifiManager::class.java).wifiState
        } finally {
            connectivity.unregisterNetworkCallback(callback)
        }
    }
}
