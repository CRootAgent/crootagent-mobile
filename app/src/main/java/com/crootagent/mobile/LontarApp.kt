package com.crootagent.mobile

import android.app.Application
import androidx.appcompat.app.AppCompatDelegate
import com.crootagent.mobile.data.repository.AgentRepository
import com.crootagent.mobile.data.storage.LocalSessionStore
import com.crootagent.mobile.data.storage.SecureConfigStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

class LontarApp : Application() {

    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    val secureConfigStore: SecureConfigStore by lazy { SecureConfigStore(applicationContext) }
    val localSessionStore: LocalSessionStore by lazy { LocalSessionStore(applicationContext) }
    val agentRepository: AgentRepository by lazy { AgentRepository() }

    override fun onCreate() {
        super.onCreate()
        AppCompatDelegate.setDefaultNightMode(AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM)

        // Pre-warm Android Keystore EncryptedSharedPreferences and session JSON on background thread
        // so the first Activity frame never stalls on IO/crypto.
        appScope.launch {
            secureConfigStore.warmUp()
            localSessionStore.warmUp()
        }
    }
}
