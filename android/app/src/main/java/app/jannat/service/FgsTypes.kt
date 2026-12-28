package app.jannat.service

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import androidx.core.content.ContextCompat

/**
 * foregroundServiceType resolution for Android 12 (API 31) .. Android 16 (API 36).
 *
 * Android 14+ throws SecurityException if startForeground() is given a camera/microphone type
 * while the matching runtime permission is not granted, and mediaProjection while there is no
 * projection consent. So a type is only ever included when its prerequisite is currently met.
 */
object FgsTypes {
    /** Always-allowed base type: specialUse on 14+, dataSync before. */
    fun base(): Int =
        if (Build.VERSION.SDK_INT >= 34) ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
        else ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC

    fun cameraGranted(context: Context): Boolean = granted(context, Manifest.permission.CAMERA)

    fun micGranted(context: Context): Boolean = granted(context, Manifest.permission.RECORD_AUDIO)

    fun compute(context: Context, projectionConsented: Boolean): Int {
        var types = base()
        if (cameraGranted(context)) types = types or ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
        if (micGranted(context)) types = types or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
        if (projectionConsented) types = types or ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
        return types
    }

    fun has(types: Int, flag: Int): Boolean = types and flag == flag

    private fun granted(context: Context, permission: String): Boolean =
        ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED
}
