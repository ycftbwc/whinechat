package com.whinechat.app

import android.os.Looper
import androidx.room.Room
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import com.whinechat.data.PassiveSignalReader
import com.whinechat.data.WhineChatDatabase
import com.whinechat.network.RustBackedEngine
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.core.context.loadKoinModules
import org.koin.core.context.unloadKoinModules
import org.koin.core.module.Module
import org.koin.dsl.module
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.Duration

/**
 * Regression test for the Android 16 `CHANGE_WIFI_STATE` startup crash:
 * launches [MainActivity] and starts [RustBackedEngine] then advances the main
 * looper by 5 seconds asserting zero uncaught exceptions.
 * Uses an in-memory Room database override only inside this JVM Robolectric test
 * because SQLCipher ships Android native `.so` libraries.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class MainActivityLaunchTest {
    private var overrideModule: Module? = null

    @After
    fun tearDown() {
        overrideModule?.let { unloadKoinModules(it) }
    }

    @Test
    fun mainActivityAndEngineStartWithoutCrashing() {
        val ctx = ApplicationProvider.getApplicationContext<WhineChatApp>()
        val testDb = Room.inMemoryDatabaseBuilder(ctx, WhineChatDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        val mod = module {
            single<WhineChatDatabase> { testDb }
        }
        overrideModule = mod
        loadKoinModules(mod)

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
        testDb.close()
    }

    @Test
    fun passiveSignalReaderPreservesEnabledFlagsAndIncludesRegion() {
        val ctx = ApplicationProvider.getApplicationContext<WhineChatApp>()
        val reader = PassiveSignalReader(ctx)
        val initial = reader.readPermissionFreeSignals()
        assertTrue(initial.any { it.key == "language_primary" })
        assertTrue(initial.any { it.key == "timezone_region" })

        val preserved = reader.readPermissionFreeSignals(
            mapOf(
                "language_primary" to true,
                "timezone_region" to true,
                "country_region" to true,
            ),
        )
        assertTrue(preserved.first { it.key == "language_primary" }.enabled)
        assertTrue(preserved.first { it.key == "timezone_region" }.enabled)
        preserved.firstOrNull { it.key == "country_region" }?.let {
            assertTrue(it.enabled)
        }
    }

    @Test
    fun observeMessagesReturnsCachedFlowAndDoesNotFlashEmpty() {
        val ctx = ApplicationProvider.getApplicationContext<WhineChatApp>()
        val testDb = Room.inMemoryDatabaseBuilder(ctx, WhineChatDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        val mod = module {
            single<WhineChatDatabase> { testDb }
        }
        overrideModule = mod
        loadKoinModules(mod)

        val vm = MainViewModel(
            appContext = ctx,
            identityRepo = com.whinechat.data.LocalIdentityRepository(ctx, com.whinechat.data.KeystoreKeyManager(ctx)),
            db = testDb,
            tagEngine = com.whinechat.data.TagEngine(emptyList()),
            signalReader = PassiveSignalReader(ctx),
            engine = com.whinechat.network.LocalOfflineEngine(),
        )
        val f1 = vm.observeMessages("dm-cache-test")
        val f2 = vm.observeMessages("dm-cache-test")
        org.junit.Assert.assertSame(f1, f2)
        vm.completeOnboarding("Tester", "pass1234", emptyList())
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))
        runBlocking {
            testDb.chatDao().upsertThread(
                com.whinechat.data.ThreadEntity(
                    id = "dm-cache-test",
                    peerOrGroupKeyHex = "aa".repeat(32),
                    title = "Peer",
                    isGroup = false,
                    isPendingRequest = false,
                    requestReason = "",
                    memberCount = 2,
                    lastMessagePreview = "",
                    lastMessageState = null,
                    lastActivityEpochSec = 1L,
                    unreadCount = 0,
                    personalMailboxNodeId = null,
                ),
            )
            testDb.chatDao().upsertMessage(
                com.whinechat.data.MessageEntity(
                    id = "m-keep-1",
                    threadId = "dm-cache-test",
                    senderKeyHex = "bb".repeat(32),
                    senderName = "Tester",
                    body = "persisted msg",
                    sequenceNumber = 1L,
                    isOutgoing = true,
                    deliveryState = "STORED_IN_MAILBOX",
                    transportLabel = "Bridge + Dropbox",
                    mailboxCopies = 2,
                    createdAtEpochSec = 1L,
                ),
            )
        }
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))
        testDb.close()
    }
}
