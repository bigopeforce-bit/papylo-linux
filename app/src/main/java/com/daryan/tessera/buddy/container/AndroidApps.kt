package com.daryan.tessera.buddy.container

import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.LauncherApps
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.net.Uri
import android.os.Build
import android.os.Process
import android.os.UserHandle
import android.os.UserManager
import android.provider.Settings
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream

/** An app installed on the Android device (a launchable activity). */
data class AndroidApp(
    val packageName: String,
    val activity: String,
    val label: String,
    /** User/profile serial; 0 is the primary user. */
    val userSerial: Long = 0L,
) {
    /** Stable id used inside PapyloLinux home layout/pins. */
    val id: String get() = if (userSerial == 0L) "android:$packageName/$activity" else "android:$userSerial:$packageName/$activity"

    val component: ComponentName get() = ComponentName(packageName, activity)
}

object AndroidApps {
    private const val TAG = "AndroidApps"

    /** Launchable Android apps (all enabled profiles), sorted by label. */
    fun list(context: Context): List<AndroidApp> {
        val pm = context.packageManager
        val myPkg = context.packageName
        val myUser = Process.myUserHandle()
        val um = context.getSystemService(UserManager::class.java)
        val launcherApps = context.getSystemService(LauncherApps::class.java)
        val profiles = runCatching { um?.userProfiles?.takeIf { it.isNotEmpty() } }.getOrNull() ?: listOf(myUser)

        val apps = ArrayList<AndroidApp>(128)
        if (launcherApps != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            for (user in profiles) {
                val serial = runCatching { um?.getSerialNumberForUser(user) ?: 0L }.getOrDefault(0L)
                val activities = runCatching { launcherApps.getActivityList(null, user) }.getOrDefault(emptyList())
                for (info in activities) {
                    runCatching {
                        val pkg = info.applicationInfo.packageName ?: return@runCatching
                        val act = info.name ?: return@runCatching
                        if (pkg == myPkg && user == myUser) return@runCatching
                        val label = info.label?.toString()?.trim().orEmpty().ifEmpty { pkg }
                        apps += AndroidApp(packageName = pkg, activity = act, label = label, userSerial = serial)
                    }
                }
            }
        } else {
            // Fallback: primary profile only.
            val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
            val resolves = query(pm, intent)
            for (ri in resolves) {
                runCatching {
                    val ai = ri.activityInfo ?: return@runCatching
                    val pkg = ai.packageName ?: return@runCatching
                    val act = ai.name ?: return@runCatching
                    if (pkg == myPkg) return@runCatching
                    val label = ri.loadLabel(pm)?.toString()?.trim().orEmpty().ifEmpty { pkg }
                    apps += AndroidApp(packageName = pkg, activity = act, label = label, userSerial = 0L)
                }
            }
        }
        return apps
            .distinctBy { it.id }
            .sortedWith(compareBy<AndroidApp, String>(String.CASE_INSENSITIVE_ORDER) { it.label }.thenBy { it.packageName }.thenBy { it.userSerial })
    }

    private fun query(pm: PackageManager, intent: Intent): List<android.content.pm.ResolveInfo> {
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.queryIntentActivities(intent, PackageManager.ResolveInfoFlags.of(0))
            } else {
                @Suppress("DEPRECATION")
                pm.queryIntentActivities(intent, 0)
            }
        } catch (e: Exception) {
            Log.w(TAG, "queryIntentActivities failed", e)
            emptyList()
        }
    }

    /** Emits the changed package name (or null for unknown) whenever installed packages change. */
    fun changes(context: Context): Flow<String?> = callbackFlow {
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_PACKAGE_ADDED)
            addAction(Intent.ACTION_PACKAGE_REMOVED)
            addAction(Intent.ACTION_PACKAGE_CHANGED)
            addAction(Intent.ACTION_PACKAGE_REPLACED)
            addDataScheme("package")
        }
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(c: Context?, i: Intent?) { trySend(i?.data?.schemeSpecificPart) }
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            context.registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED)
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            context.registerReceiver(receiver, filter)
        }
        // Also listen via LauncherApps when available (covers work profile changes better).
        val lApps = context.getSystemService(LauncherApps::class.java)
        val cb = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && lApps != null) {
            object : LauncherApps.Callback() {
                override fun onPackageRemoved(packageName: String, user: UserHandle) { trySend(packageName) }
                override fun onPackageAdded(packageName: String, user: UserHandle) { trySend(packageName) }
                override fun onPackageChanged(packageName: String, user: UserHandle) { trySend(packageName) }
                override fun onPackagesAvailable(packageNames: Array<out String>, user: UserHandle, replacing: Boolean) { packageNames.forEach { trySend(it) } }
                override fun onPackagesUnavailable(packageNames: Array<out String>, user: UserHandle, replacing: Boolean) { packageNames.forEach { trySend(it) } }
            }.also { lApps.registerCallback(it, android.os.Handler(android.os.Looper.getMainLooper())) }
        } else null
        awaitClose {
            runCatching { context.unregisterReceiver(receiver) }
            if (cb != null && lApps != null) runCatching { lApps.unregisterCallback(cb) }
        }
    }.onStart { emit(null) }.flowOn(Dispatchers.Default)

    /** Remove cached icons for [packageName] (or all when null). */
    fun invalidateIconCache(cacheDir: File, packageName: String? = null) {
        val files = cacheDir.listFiles() ?: return
        for (f in files) {
            val name = f.name
            val match = if (packageName == null) true else {
                // ids are sanitized to [A-Za-z0-9._-] and include package/activity components.
                name == "android_${sanitize(packageName)}.png" ||
                    name.startsWith("android_${sanitize(packageName)}_") ||
                    name.contains("_${sanitize(packageName)}_") ||
                    name.startsWith("android_0_${sanitize(packageName)}_") ||
                    Regex("^android_\\d+_${Regex.escape(sanitize(packageName))}_.+").matches(name)
            }
            if (match) runCatching { f.delete() }
        }
    }

    private fun sanitize(s: String): String = s.replace(Regex("[^A-Za-z0-9._-]"), "_")

    /** Resolve a launchable icon for [app], cached as a PNG under [cacheDir]. */
    suspend fun icon(context: Context, app: AndroidApp, cacheDir: File): File? = withContext(Dispatchers.IO) {
        val safe = app.id.replace(Regex("[^A-Za-z0-9._-]"), "_")
        val out = File(cacheDir, "$safe.png")
        if (out.isFile && out.length() > 0) return@withContext out
        val drawable = loadDrawable(context, app) ?: return@withContext null
        val bmp = toBitmap(drawable, 192)
        runCatching {
            cacheDir.mkdirs()
            FileOutputStream(out).use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
        }.onFailure { Log.w(TAG, "icon cache failed for ${app.id}", it) }
        out.takeIf { it.isFile }
    }

    private fun loadDrawable(context: Context, app: AndroidApp): Drawable? {
        val pm = context.packageManager
        val launcherApps = context.getSystemService(LauncherApps::class.java)
        val um = context.getSystemService(UserManager::class.java)
        val handle = userHandleFor(um, app.userSerial)
        if (launcherApps != null && handle != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            val d = runCatching {
                launcherApps.getActivityList(app.packageName, handle)
                    .firstOrNull { it.componentName.className == app.activity }
                    ?.getBadgedIcon(0)
            }.getOrNull()
            if (d != null) return d
        }
        return runCatching { pm.getActivityIcon(app.component) }.getOrNull()
            ?: runCatching { pm.getApplicationIcon(app.packageName) }.getOrNull()
    }

    private fun toBitmap(drawable: Drawable, size: Int): Bitmap {
        if (drawable is BitmapDrawable && drawable.bitmap != null) {
            val b = drawable.bitmap
            if (b.width == size && b.height == size) return b
            return Bitmap.createScaledBitmap(b, size, size, true)
        }
        val w = if (drawable.intrinsicWidth > 0) drawable.intrinsicWidth else size
        val h = if (drawable.intrinsicHeight > 0) drawable.intrinsicHeight else size
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        drawable.setBounds(0, 0, canvas.width, canvas.height)
        drawable.draw(canvas)
        return if (w == size && h == size) bmp else Bitmap.createScaledBitmap(bmp, size, size, true)
    }

    private fun userHandleFor(um: UserManager?, serial: Long): UserHandle? {
        if (um == null) return null
        return runCatching { um.getUserForSerialNumber(serial) }.getOrNull()
    }

    fun launch(context: Context, app: AndroidApp): Boolean {
        val launcherApps = context.getSystemService(LauncherApps::class.java)
        val um = context.getSystemService(UserManager::class.java)
        val handle = userHandleFor(um, app.userSerial)
        if (launcherApps != null && handle != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            val ok = runCatching {
                launcherApps.startMainActivity(app.component, handle, null, null)
                true
            }.getOrDefault(false)
            if (ok) return true
        }
        val intent = Intent(Intent.ACTION_MAIN)
            .addCategory(Intent.CATEGORY_LAUNCHER)
            .setComponent(app.component)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return runCatching { context.startActivity(intent); true }.getOrElse {
            // Fallback: package launch intent.
            val fallback = context.packageManager.getLaunchIntentForPackage(app.packageName)
                ?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            runCatching { if (fallback != null) { context.startActivity(fallback); true } else false }.getOrDefault(false)
        }
    }

    fun appInfo(context: Context, app: AndroidApp) {
        val launcherApps = context.getSystemService(LauncherApps::class.java)
        val um = context.getSystemService(UserManager::class.java)
        val handle = userHandleFor(um, app.userSerial)
        if (launcherApps != null && handle != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            val ok = runCatching {
                launcherApps.startAppDetailsActivity(app.component, handle, null, null)
                true
            }.getOrDefault(false)
            if (ok) return
        }
        val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS)
            .setData(Uri.fromParts("package", app.packageName, null))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        runCatching { context.startActivity(intent) }
    }

    fun uninstall(context: Context, app: AndroidApp) {
        val intent = Intent(Intent.ACTION_DELETE)
            .setData(Uri.fromParts("package", app.packageName, null))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        runCatching { context.startActivity(intent) }
    }
}
