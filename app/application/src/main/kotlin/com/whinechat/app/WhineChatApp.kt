package com.whinechat.app

import android.app.Application
import com.whinechat.data.KeystoreKeyManager
import com.whinechat.data.LocalIdentityRepository
import com.whinechat.data.PassiveSignalReader
import com.whinechat.data.TagEngine
import com.whinechat.data.WhineChatDatabase
import com.whinechat.network.RustBackedEngine
import com.whinechat.network.WhineChatEngine
import org.koin.android.ext.koin.androidContext
import org.koin.core.context.GlobalContext
import org.koin.core.context.startKoin
import org.koin.core.module.dsl.viewModel
import org.koin.dsl.module

val appModule = module {
    single { KeystoreKeyManager(androidContext()) }
    single {
        val manager: KeystoreKeyManager = get()
        WhineChatDatabase.build(androidContext(), manager.loadOrCreateDbPassphrase())
    }
    single {
        val raw = androidContext().assets.open("tags_dictionary.json").bufferedReader().use { it.readText() }
        TagEngine.fromJson(raw)
    }
    single { PassiveSignalReader(androidContext()) }
    single { LocalIdentityRepository(androidContext(), get()) }
    single<WhineChatEngine> { RustBackedEngine(androidContext()) }
    viewModel {
        MainViewModel(
            appContext = androidContext(),
            identityRepo = get(),
            db = get(),
            tagEngine = get(),
            signalReader = get(),
            engine = get(),
        )
    }
}

class WhineChatApp : Application() {
    override fun onCreate() {
        super.onCreate()
        if (GlobalContext.getOrNull() == null) {
            startKoin {
                androidContext(this@WhineChatApp)
                modules(appModule)
            }
        }
    }
}
