package com.sindonga.imjangrecorder

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.MediaRecorder
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 화면 꺼짐/다른 앱 전환에도 끊기지 않는 백그라운드 녹음(ForegroundService + PARTIAL_WAKE_LOCK).
 * 녹음 파일은 앱 전용 저장소(filesDir/recordings/imjang_*.m4a)에 남는다.
 */
class RecordingService : Service() {
    companion object {
        const val ACTION_START = "com.sindonga.imjangrecorder.action.START"
        const val ACTION_STOP = "com.sindonga.imjangrecorder.action.STOP"
        const val ACTION_STOPPED = "com.sindonga.imjangrecorder.action.STOPPED"
        const val EXTRA_PATH = "path"
        const val EXTRA_START_MS = "start_ms"
        const val EXTRA_DURATION_MS = "duration_ms"
        const val EXTRA_ERROR = "error"

        private const val CHANNEL_ID = "imjang_recording"
        private const val NOTI_ID = 1001

        @Volatile var isRecording: Boolean = false
        @Volatile var startedAtMs: Long = 0L
        @Volatile var currentPath: String = ""

        fun newOutputFile(ctx: Context): File {
            val dir = File(ctx.filesDir, "recordings")
            if (!dir.exists()) dir.mkdirs()
            val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
            return File(dir, "imjang_$stamp.m4a")
        }
    }

    private var recorder: MediaRecorder? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var outputPath: String = ""
    private var startMs: Long = 0L

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> {
                if (!isRecording) {
                    val path = intent.getStringExtra(EXTRA_PATH) ?: newOutputFile(this).absolutePath
                    startRecording(path)
                }
            }
            ACTION_STOP -> {
                stopRecordingAndNotify()
            }
        }
        return START_NOT_STICKY
    }

    private fun startRecording(path: String) {
        startMs = System.currentTimeMillis()
        outputPath = path
        try {
            val noti = buildNotification()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(NOTI_ID, noti, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
            } else {
                startForeground(NOTI_ID, noti)
            }
        } catch (e: Exception) {
            isRecording = false
            stopSelf()
            broadcastStopped(path, startMs, 0L, "알림/포그라운드 시작 실패: " + (e.message ?: e.javaClass.simpleName))
            return
        }

        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "ImjangRecorder:recording").apply {
            setReferenceCounted(false)
            acquire(12 * 60 * 60 * 1000L)
        }

        try {
            @Suppress("DEPRECATION")
            val mr = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) MediaRecorder(this) else MediaRecorder()
            mr.setAudioSource(MediaRecorder.AudioSource.MIC)
            mr.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            mr.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
            mr.setAudioSamplingRate(16000)
            mr.setAudioEncodingBitRate(64000)
            mr.setOutputFile(path)
            mr.prepare()
            mr.start()
            recorder = mr
            isRecording = true
            startedAtMs = startMs
            currentPath = path
        } catch (e: Exception) {
            try {
                recorder?.release()
            } catch (_: Exception) {
            }
            recorder = null
            releaseWake()
            isRecording = false
            startedAtMs = 0L
            currentPath = ""
            try {
                stopForeground(STOP_FOREGROUND_REMOVE)
            } catch (_: Exception) {
            }
            stopSelf()
            broadcastStopped(path, startMs, 0L, "녹음 시작 실패: " + (e.message ?: e.javaClass.simpleName))
        }
    }

    private fun stopRecordingAndNotify() {
        if (recorder == null && !isRecording) {
            stopSelf()
            return
        }
        val path = outputPath
        val st = startMs
        var err: String? = null
        try {
            recorder?.stop()
        } catch (e: Exception) {
            err = "녹음 저장 실패: " + (e.message ?: e.javaClass.simpleName)
        }
        try {
            recorder?.reset()
        } catch (_: Exception) {
        }
        try {
            recorder?.release()
        } catch (_: Exception) {
        }
        recorder = null
        releaseWake()
        val duration = if (st > 0) (System.currentTimeMillis() - st).coerceAtLeast(0L) else 0L
        isRecording = false
        startedAtMs = 0L
        currentPath = ""
        try {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } catch (_: Exception) {
        }
        stopSelf()
        broadcastStopped(path, st, duration, err)
    }

    private fun releaseWake() {
        try {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        } catch (_: Exception) {
        }
        wakeLock = null
    }

    private fun broadcastStopped(path: String, start: Long, duration: Long, error: String?) {
        val i = Intent(ACTION_STOPPED).setPackage(packageName)
            .putExtra(EXTRA_PATH, path)
            .putExtra(EXTRA_START_MS, start)
            .putExtra(EXTRA_DURATION_MS, duration)
            .putExtra(EXTRA_ERROR, error)
        sendBroadcast(i)
    }

    private fun buildNotification(): Notification {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (nm.getNotificationChannel(CHANNEL_ID) == null) {
            val ch = NotificationChannel(CHANNEL_ID, "임장 녹음", NotificationManager.IMPORTANCE_LOW)
            ch.description = "임장 현장 녹음 진행 상태"
            ch.setShowBadge(false)
            nm.createNotificationChannel(ch)
        }
        val open = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pi = PendingIntent.getActivity(
            this, 0, open,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_mic)
            .setContentTitle("임장 녹음 중")
            .setContentText("화면을 꺼도 녹음이 계속됩니다 · 탭해서 앱 열기")
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .setWhen(startMs)
            .setUsesChronometer(true)
            .setContentIntent(pi)
            .build()
    }

    override fun onDestroy() {
        if (recorder != null || isRecording) {
            try {
                recorder?.stop()
            } catch (_: Exception) {
            }
            try {
                recorder?.release()
            } catch (_: Exception) {
            }
            recorder = null
            isRecording = false
            startedAtMs = 0L
            currentPath = ""
        }
        releaseWake()
        super.onDestroy()
    }
}
