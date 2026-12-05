package skidworks.app.simpleboot

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import skidworks.app.simpleboot.util.MountController
import skidworks.app.simpleboot.util.MountStateStore

/**
 * Keeps the configfs mass-storage gadget alive while a host device is booting.
 *
 * Android's USB stack re-applies its own function set when the host starts
 * supplying VBUS (ARM boxes power their ports at boot). SimpleBoot owns the UDC
 * with its own gadget, so Android cannot steal it, but it can still unbind or
 * tear the gadget down. This service notices within a second and restores it.
 */
class MountGuardService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var guardJob: Job? = null

    override fun onCreate() {
        super.onCreate()
        startForeground(NOTIFICATION_ID, buildNotification())
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }
        if (guardJob?.isActive != true) guardJob = scope.launch { guard() }
        return START_STICKY
    }

    private suspend fun guard() {
        while (scope.isActive) {
            delay(1000)
            val state = MountStateStore.load(this) ?: break
            if (!state.ownedGadget) break
            if (MountController.verify(this)) continue
            if (!MountController.reassert(this)) {
                delay(1500)
                if (MountStateStore.load(this) == null) break
            }
        }
        stopSelf()
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun buildNotification(): Notification {
        val manager = getSystemService(NotificationManager::class.java)
        if (manager.getNotificationChannel(CHANNEL_ID) == null) {
            manager.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "USB gadget guard", NotificationManager.IMPORTANCE_LOW)
            )
        }
        val intent = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_usb)
            .setContentTitle("SimpleBoot is sharing an image")
            .setContentText("Keeping the USB drive connected to the host")
            .setOngoing(true)
            .setContentIntent(intent)
            .build()
    }

    companion object {
        private const val CHANNEL_ID = "simpleboot_usb"
        private const val NOTIFICATION_ID = 1
        private const val ACTION_STOP = "skidworks.app.simpleboot.STOP_GUARD"

        fun start(context: Context) {
            val intent = Intent(context, MountGuardService::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, MountGuardService::class.java))
        }
    }
}
