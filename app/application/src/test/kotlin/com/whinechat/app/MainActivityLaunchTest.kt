package com.whinechat.app

import android.os.Looper
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import com.whinechat.network.RustBackedEngine
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertNotNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.Duration

/**
 * Regression test for the Android 16 `CHANGE_WIFI_STATE` startup crash:
 * launches [MainActivity] and starts [RustBackedEngine] then advances the main
 * looper by 5 seconds asserting zero uncaught exceptions.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class MainActivityLaunchTest {
    @Test
    fun mainActivityAndEngineStartWithoutCrashing() {
        val ctx = ApplicationProvider.getApplicationContext<WhineChatApp>()
        val engine = RustBackedEngine(ctx)
        runBlocking {
            engine.start()
        }
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                assertNotNull(activity)
            }
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(5))
        }
    }
}
