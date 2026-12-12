package com.snagly.app

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.os.Build
import com.google.android.gms.ads.MobileAds
import com.snagly.app.data.DownloadRepository
import com.snagly.app.data.VideoExtractor
import com.snagly.app.data.db.SnaglyDatabase

class SnaglyApplication : Application() {

    lateinit var database: SnaglyDatabase
        private set

    lateinit var extractor: VideoExtractor
        private set

    lateinit var repository: DownloadRepository
        private set

    override fun onCreate() {
        super.onCreate()
        createNotificationChannels()
        MobileAds.initialize(this) {}

        database = SnaglyDatabase.getInstance(this)
        extractor = VideoExtractor(this)
        repository = DownloadRepository(this, database.downloadDao())
    }

    private fun createNotificationChannels() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val manager = getSystemService(NotificationManager::class.java) ?: return

            val overlayChannel = NotificationChannel(
                CHANNEL_OVERLAY,
                getString(R.string.overlay_channel_name),
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Keeps the Snagly floating bubble ready on screen"
                setShowBadge(false)
            }

            val downloadChannel = NotificationChannel(
                CHANNEL_DOWNLOADS,
                getString(R.string.download_channel_name),
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Displays progress for active video downloads"
            }

            manager.createNotificationChannel(overlayChannel)
            manager.createNotificationChannel(downloadChannel)
        }
    }

    companion object {
        const val CHANNEL_OVERLAY = "snagly_overlay_channel"
        const val CHANNEL_DOWNLOADS = "snagly_downloads_channel"
    }
}
