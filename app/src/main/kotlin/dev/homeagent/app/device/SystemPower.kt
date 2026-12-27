package dev.homeagent.app.device

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.PowerManager
import android.provider.Settings

/** Optional access to the system's battery saver. Everything else works without it. */
interface SystemBatterySaver {
    val isAvailable: Boolean

    /** @return false if the system ignored the request. */
    fun set(on: Boolean): Boolean
}

/**
 * Needs a permission that only ADB can grant:
 * `adb shell pm grant dev.homeagent.app android.permission.WRITE_SECURE_SETTINGS`
 *
 * `low_power` is an internal setting. HyperOS may ignore it or reset it, hence the check.
 */
class SecureSettingsBatterySaver(private val context: Context) : SystemBatterySaver {
    private val power = context.getSystemService(PowerManager::class.java)

    override val isAvailable: Boolean
        get() = context.checkSelfPermission(Manifest.permission.WRITE_SECURE_SETTINGS) == PackageManager.PERMISSION_GRANTED

    override fun set(on: Boolean): Boolean {
        if (!isAvailable) return false
        Settings.Global.putInt(context.contentResolver, "low_power", if (on) 1 else 0)
        return power.isPowerSaveMode == on
    }
}

object PowerScreens {
    fun batterySaver() = Intent(Settings.ACTION_BATTERY_SAVER_SETTINGS)

    fun appDetails(context: Context) =
        Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", context.packageName, null))

    /** Allowed for a sideloaded app. Google Play permits this request only in special cases. */
    @SuppressLint("BatteryLife")
    fun ignoreOptimizations(context: Context) =
        Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.fromParts("package", context.packageName, null))

    fun isIgnoringOptimizations(context: Context) =
        context.getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(context.packageName)

    /** HyperOS's autostart list. Not a public API, so it can be missing. */
    fun hyperOsAutostart() = Intent().setClassName(
        "com.miui.securitycenter",
        "com.miui.permcenter.autostart.AutoStartManagementActivity",
    )
}
