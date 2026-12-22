package dev.carbridge.jetabridge.core.qinglink

import android.app.Service
import android.content.Intent
import android.os.IBinder

/**
 * Hosts the QingLink SDK service core. The SDK's managers bind to this service
 * using "com.qinggan.qinglink.*" actions, so the intent filters are declared in
 * the manifest and calls are delegated to [QingLinkClient].
 */
class QingLinkHostService : Service() {
    override fun onCreate() {
        super.onCreate()
        QingLinkClient.initialize(this)
    }

    override fun onBind(intent: Intent?): IBinder? =
        QingLinkClient.serviceCore()?.onBind(intent)

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        QingLinkClient.serviceCore()?.onStartCommand(intent, flags, startId)
        return START_STICKY
    }
}