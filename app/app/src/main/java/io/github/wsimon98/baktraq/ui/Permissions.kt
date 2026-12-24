package io.github.wsimon98.baktraq.ui

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.core.app.ActivityCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.currentStateAsState
import io.github.wsimon98.baktraq.data.Prefs

object Perms {
    const val MIC = "mic"
    const val NOTIFY = "notify"
    const val NEARBY = "nearby"

    val mic = arrayOf(Manifest.permission.RECORD_AUDIO)

    /** Only Android 13 and later have a notification permission. */
    val notify = arrayOf(Manifest.permission.POST_NOTIFICATIONS)

    /** What joining the gadget's set-up hotspot asks for: Nearby devices on 13+, location on 12 and earlier. */
    val nearby: Array<String> = if (Build.VERSION.SDK_INT >= 33) arrayOf(Manifest.permission.NEARBY_WIFI_DEVICES)
        else arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)

    val nearbyName: String = if (Build.VERSION.SDK_INT >= 33) "Nearby devices" else "Location"

    fun granted(ctx: Context, perm: String) =
        ContextCompat.checkSelfPermission(ctx, perm) == PackageManager.PERMISSION_GRANTED

    fun hasMic(ctx: Context) = granted(ctx, Manifest.permission.RECORD_AUDIO)

    fun notificationsOn(ctx: Context) = NotificationManagerCompat.from(ctx).areNotificationsEnabled()

    fun openAppSettings(ctx: Context) = ctx.startActivity(
        Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", ctx.packageName, null))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    )

    fun openNotificationSettings(ctx: Context) = ctx.startActivity(
        Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, ctx.packageName)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    )
}

fun Context.findActivity(): Activity? {
    var c: Context? = this
    while (c is ContextWrapper) { if (c is Activity) return c; c = c.baseContext }
    return null
}

/**
 * A runtime permission as the screen sees it. [blocked] means Android will no longer show its dialog
 * (refused twice), so the only way left is this app's page in the system settings.
 */
class PermissionHandle(val granted: Boolean, val blocked: Boolean, private val launch: () -> Unit) {
    fun request() = launch()
}

/** Re-checked whenever the screen comes back (for example from the system settings). */
@Composable
fun rememberPermission(perms: Array<String>, key: String, onResult: (Boolean) -> Unit = {}): PermissionHandle {
    val ctx = LocalContext.current
    val prefs = remember { Prefs(ctx) }
    val life by LocalLifecycleOwner.current.lifecycle.currentStateAsState()
    var tick by remember { mutableIntStateOf(0) }
    val granted = remember(life, tick) { Perms.granted(ctx, perms[0]) }
    val blocked = remember(life, tick, granted) {
        val a = ctx.findActivity()
        !granted && prefs.wasAsked(key) && a != null &&
            perms.none { ActivityCompat.shouldShowRequestPermissionRationale(a, it) }
    }
    val latest by rememberUpdatedState(onResult)
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { r ->
        tick++
        latest(r[perms[0]] == true || Perms.granted(ctx, perms[0]))
    }
    return PermissionHandle(granted, blocked) { prefs.markAsked(key); launcher.launch(perms) }
}

/** Notifications on or off, re-checked when the screen comes back. */
@Composable
fun notificationsOnState(): Boolean {
    val ctx = LocalContext.current
    val life by LocalLifecycleOwner.current.lifecycle.currentStateAsState()
    return remember(life) { Perms.notificationsOn(ctx) }
}
