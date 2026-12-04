package com.laserremote.tv.service

import android.app.Service
import android.content.Intent
import android.os.IBinder

/**
 * Background Service that boots [LaserReceiverEngine] immediately when the user opens the TV app,
 * guaranteeing that the laser overlay dot and UDP/TCP servers are active even before Accessibility
 * permissions are configured.
 */
class StandaloneLaserReceiverService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        LaserReceiverEngine.ensureStarted(this, a11yService = null)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        LaserReceiverEngine.ensureStarted(this, a11yService = null)
        return START_STICKY
    }
}
