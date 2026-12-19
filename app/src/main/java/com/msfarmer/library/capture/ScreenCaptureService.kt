package com.msfarmer.library.capture

import android.app.Activity
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.IBinder
import com.msfarmer.library.engine.AutomationRuntime
import com.msfarmer.library.model.FarmState
import com.msfarmer.library.ui.NotificationHelper

class ScreenCaptureService : Service() {

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                AutomationRuntime.get(applicationContext).screenCaptureManager.stop()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_START -> {
                val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
                val data: Intent? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableExtra(EXTRA_DATA, Intent::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra(EXTRA_DATA)
                }

                if (resultCode != Activity.RESULT_OK || data == null) {
                    stopSelf()
                    return START_NOT_STICKY
                }

                startForegroundSafely()

                val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
                val projection = mpm.getMediaProjection(resultCode, data)
                if (projection == null) {
                    stopSelf()
                    return START_NOT_STICKY
                }

                val runtime = AutomationRuntime.get(applicationContext)
                runtime.screenCaptureManager.start(projection) {
                    runtime.logRepository.append(FarmState.STOPPED, "螢幕擷取權限已停止", "WARN")
                    runtime.stopAutomation("螢幕擷取已中斷")
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelf()
                }
                runtime.logRepository.append(
                    FarmState.IDLE,
                    "螢幕擷取已啟動 (${runtime.screenCaptureManager.screenWidth}x${runtime.screenCaptureManager.screenHeight})"
                )
            }
        }
        return START_STICKY
    }

    private fun startForegroundSafely() {
        val notification = NotificationHelper.buildServiceNotification(
            context = this,
            title = "書庫自動農珠：螢幕擷取運作中",
            text = "使用本機離線比對，畫面絕不上傳"
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NotificationHelper.CAPTURE_NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            )
        } else {
            startForeground(NotificationHelper.CAPTURE_NOTIFICATION_ID, notification)
        }
    }

    override fun onDestroy() {
        AutomationRuntime.get(applicationContext).screenCaptureManager.stop()
        super.onDestroy()
    }

    companion object {
        const val ACTION_START = "com.msfarmer.library.capture.START"
        const val ACTION_STOP = "com.msfarmer.library.capture.STOP"
        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_DATA = "result_data"

        fun start(context: Context, resultCode: Int, data: Intent) {
            val intent = Intent(context, ScreenCaptureService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_RESULT_CODE, resultCode)
                putExtra(EXTRA_DATA, data)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun stop(context: Context) {
            val intent = Intent(context, ScreenCaptureService::class.java).apply {
                action = ACTION_STOP
            }
            context.startService(intent)
        }
    }
}
