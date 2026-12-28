package com.crootagent.mobile

import android.app.Application
import androidx.appcompat.app.AppCompatDelegate
import com.crootagent.mobile.data.repository.AgentRepository
import com.crootagent.mobile.data.storage.LocalSessionStore
import com.crootagent.mobile.data.storage.LontarRoomDb
import com.crootagent.mobile.data.storage.RoomSessionStorage
import com.crootagent.mobile.data.storage.SecureConfigStore
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

class LontarApp : Application() {

    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    val secureConfigStore: SecureConfigStore by lazy { SecureConfigStore(applicationContext) }
    val localSessionStore: RoomSessionStorage by lazy {
        val db = LontarRoomDb.getInstance(applicationContext)
        RoomSessionStorage(
            normalizedDao = db.normalizedSessionDao(),
            legacySnapshotDao = db.sessionSnapshotDao(),
            legacyFallback = LocalSessionStore(applicationContext)
        )
    }
    val agentRepository: AgentRepository by lazy { AgentRepository() }

    override fun onCreate() {
        super.onCreate()
        AppCompatDelegate.setDefaultNightMode(AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM)
        runCatching { PDFBoxResourceLoader.init(applicationContext) }

        // Pre-warm Android Keystore EncryptedSharedPreferences and session JSON on background thread
        // so the first Activity frame never stalls on IO/crypto.
        appScope.launch {
            secureConfigStore.warmUp()
            localSessionStore.warmUp()
        }
    }
}
