package ru.tbcarus.photo_cloud_client

import android.security.NetworkSecurityPolicy
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class DebugHttpPolicyTest {
    @Test fun debugAllowsLanHttpAndConnectsToIsolatedServer() {
        check(BuildConfig.DEBUG)
        val policy = NetworkSecurityPolicy.getInstance()
        assertTrue(policy.isCleartextTrafficPermitted)
        listOf("192.168.1.100", "172.16.42.7", "10.1.2.3", "127.0.0.1").forEach {
            assertTrue("HTTP must be allowed for $it", policy.isCleartextTrafficPermitted(it))
        }
        // Порт отдельного loopback fixture пробрасывается через adb reverse.
        val port = requireNotNull(InstrumentationRegistry.getArguments().getString("httpPort")).toInt()
        require(port in 1024..65535 && port != 8080)
        OkHttpClient().newCall(Request.Builder().url("http://127.0.0.1:$port/").build()).execute().use {
            assertTrue(it.isSuccessful)
            assertTrue(requireNotNull(it.body).string().contains("OK"))
        }
    }
}
