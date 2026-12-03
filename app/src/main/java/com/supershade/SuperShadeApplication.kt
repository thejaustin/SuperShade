package com.supershade

import android.app.Application
import com.supershade.di.appModule
import com.supershade.haptics.SuperHaptics
import com.supershade.integration.OhoBridge
import com.supershade.settings.ShadeSettings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import org.koin.android.ext.koin.androidContext
import org.koin.core.context.startKoin
import org.lsposed.hiddenapibypass.HiddenApiBypass

class SuperShadeApplication : Application() {

    override fun onCreate() {
        super.onCreate()
        HiddenApiBypass.setHiddenApiExemptions("")
        com.supershade.util.ClockFormat.init(this)
        startKoin {
            androidContext(this@SuperShadeApplication)
            modules(appModule)
        }
        // Keep every SuperHaptics instance in step with the strength setting.
        val settings: ShadeSettings = org.koin.java.KoinJavaComponent.get(ShadeSettings::class.java)
        settings.hapticStrength
            .onEach { SuperHaptics.strength = it.scale }
            .launchIn(appScope)

        // While SuperShade is on, One Hand Operation+ panel gestures open it instead of the
        // system panel; turning it off (or the option) puts OHO+ back the way it was.
        val oho: OhoBridge = org.koin.java.KoinJavaComponent.get(OhoBridge::class.java)
        combine(settings.isActive, settings.ohoAutoLink) { active, auto -> active && auto }
            .distinctUntilChanged()
            .onEach { link -> if (link) oho.link() else oho.restore() }
            .launchIn(appScope)
    }

    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
}
