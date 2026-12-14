package com.botillon.flowscribe

import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.PowerManager
import android.provider.Settings
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import android.view.inputmethod.InputMethodManager
import com.botillon.flowscribe.service.DictationAccessibilityService
import com.botillon.flowscribe.service.JoynixKeyboardService

object Permissions {

    fun hasMicrophone(context: Context): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED

    fun canDrawOverlays(context: Context): Boolean = Settings.canDrawOverlays(context)

    fun isAccessibilityEnabled(context: Context): Boolean {
        if (DictationAccessibilityService.isConnected) return true
        val expected = ComponentName(context, DictationAccessibilityService::class.java)
        val enabled = runCatching {
            Settings.Secure.getString(
                context.contentResolver,
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
            )
        }.getOrNull().orEmpty()
        return enabled.split(':').any { entry ->
            ComponentName.unflattenFromString(entry) == expected
        }
    }

    fun notificationsEnabled(context: Context): Boolean =
        NotificationManagerCompat.from(context).areNotificationsEnabled()

    fun ignoresBatteryOptimizations(context: Context): Boolean {
        val manager = context.getSystemService(PowerManager::class.java) ?: return false
        return manager.isIgnoringBatteryOptimizations(context.packageName)
    }

    fun overlayIntent(context: Context): Intent = Intent(
        Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
        Uri.parse("package:${context.packageName}"),
    )

    fun accessibilityIntent(): Intent = Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)

    // ------------------------------------------------- clavier JoynixScribe

    private fun keyboardComponent(context: Context): ComponentName =
        ComponentName(context, JoynixKeyboardService::class.java)

    /** Le clavier JoynixScribe est activé dans les réglages système. */
    fun isKeyboardEnabled(context: Context): Boolean {
        val manager = context.getSystemService(InputMethodManager::class.java) ?: return false
        val expected = keyboardComponent(context).flattenToString()
        return runCatching {
            manager.enabledInputMethodList.any { it.id == expected }
        }.getOrDefault(false)
    }

    /** Le clavier JoynixScribe est le clavier actuellement sélectionné. */
    fun isKeyboardSelected(context: Context): Boolean {
        val current = runCatching {
            Settings.Secure.getString(
                context.contentResolver,
                Settings.Secure.DEFAULT_INPUT_METHOD,
            )
        }.getOrNull() ?: return false
        return ComponentName.unflattenFromString(current) == keyboardComponent(context)
    }

    fun inputMethodSettingsIntent(): Intent = Intent(Settings.ACTION_INPUT_METHOD_SETTINGS)

    /** Ouvre le sélecteur de clavier système. */
    fun showInputMethodPicker(context: Context) {
        runCatching {
            val manager = context.getSystemService(InputMethodManager::class.java)
            manager?.showInputMethodPicker()
        }
    }

    fun batteryIntent(context: Context): Intent = Intent(
        Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
        Uri.parse("package:${context.packageName}"),
    )

    fun appDetailsIntent(context: Context): Intent = Intent(
        Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
        Uri.parse("package:${context.packageName}"),
    )

    fun notificationSettingsIntent(context: Context): Intent = Intent(
        Settings.ACTION_APP_NOTIFICATION_SETTINGS,
    ).putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)

    @Suppress("DEPRECATION")
    fun canRequestBatteryExemption(context: Context): Boolean {
        val manager = context.getSystemService(PowerManager::class.java) ?: return false
        return !manager.isIgnoringBatteryOptimizations(context.packageName)
    }
}
