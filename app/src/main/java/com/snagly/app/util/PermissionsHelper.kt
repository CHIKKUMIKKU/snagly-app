package com.snagly.app.util

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.ContextCompat

data class PermissionStatus(
    val overlayGranted: Boolean,
    val notificationsGranted: Boolean,
    val mediaStorageGranted: Boolean
) {
    val allGranted: Boolean
        get() = overlayGranted && notificationsGranted && mediaStorageGranted
}

object PermissionsHelper {

    fun checkStatus(context: Context): PermissionStatus {
        val overlay = Settings.canDrawOverlays(context)

        val notifications = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
        } else {
            true
        }

        // Android 10+ (API 29+) writes to Movies/Snagly via MediaStore without requiring broad storage permissions,
        // and Trimmer picks local videos through the system GetContent picker.
        val media = when {
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q -> true
            else -> ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.WRITE_EXTERNAL_STORAGE
            ) == PackageManager.PERMISSION_GRANTED &&
                ContextCompat.checkSelfPermission(
                    context,
                    Manifest.permission.READ_EXTERNAL_STORAGE
                ) == PackageManager.PERMISSION_GRANTED
        }

        return PermissionStatus(
            overlayGranted = overlay,
            notificationsGranted = notifications,
            mediaStorageGranted = media
        )
    }

    fun overlaySettingsIntent(context: Context): Intent = Intent(
        Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
        Uri.parse("package:${context.packageName}")
    )

    /**
     * Standard Android runtime popup permissions (no Settings screen required).
     */
    fun requiredRuntimePermissions(): Array<String> = buildList {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            add(Manifest.permission.POST_NOTIFICATIONS)
        } else if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            add(Manifest.permission.READ_EXTERNAL_STORAGE)
            add(Manifest.permission.WRITE_EXTERNAL_STORAGE)
        }
    }.toTypedArray()

    /**
     * Optional media library read permission when user wants in-app access to device library.
     */
    fun optionalMediaPermissions(): Array<String> = when {
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU -> arrayOf(
            Manifest.permission.POST_NOTIFICATIONS,
            Manifest.permission.READ_MEDIA_VIDEO,
            Manifest.permission.READ_MEDIA_AUDIO
        )
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q -> arrayOf(
            Manifest.permission.READ_EXTERNAL_STORAGE
        )
        else -> arrayOf(
            Manifest.permission.READ_EXTERNAL_STORAGE,
            Manifest.permission.WRITE_EXTERNAL_STORAGE
        )
    }

    /**
     * Extracts the first valid http(s) URL from shared text (e.g. browser Share Sheet payload).
     */
    fun extractFirstHttpUrl(rawText: String?): String? {
        if (rawText.isNullOrBlank()) return null
        val match = Regex("""https?://[^\s<>"']+""", RegexOption.IGNORE_CASE).find(rawText.trim())
        return match?.value?.trimEnd('.', ',', ';', ')', ']')
    }
}
