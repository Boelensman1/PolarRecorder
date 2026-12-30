package com.wboelens.polarrecorder.services

import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Binder
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import com.polar.sdk.api.PolarBleApi
import com.wboelens.polarrecorder.PolarRecorderApplication
import com.wboelens.polarrecorder.dataSavers.InitializationState
import com.wboelens.polarrecorder.managers.DeviceInfoForDataSaver
import com.wboelens.polarrecorder.recording.EventLogEntry
import com.wboelens.polarrecorder.recording.RecordingOrchestrator
import com.wboelens.polarrecorder.recording.StartRecordingResult
import com.wboelens.polarrecorder.state.ConnectionState
import com.wboelens.polarrecorder.state.LogState
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Foreground service for background recording. This service handles Android lifecycle and
 * notification concerns, while delegating all recording business logic to RecordingOrchestrator.
 */
@Suppress("TooManyFunctions")
class RecordingService : Service() {
  companion object {
    const val ACTION_PREPARE_RECORDING = "com.wboelens.polarrecorder.PREPARE_RECORDING"
    const val ACTION_CANCEL_PREPARATION = "com.wboelens.polarrecorder.CANCEL_PREPARATION"
    const val ACTION_START_RECORDING = "com.wboelens.polarrecorder.START_RECORDING"
    const val ACTION_STOP_RECORDING = "com.wboelens.polarrecorder.STOP_RECORDING"
    const val EXTRA_RECORDING_NAME = "recording_name"
    const val EXTRA_DEVICE_IDS = "device_ids"
    const val ACTION_RECOVER = "com.wboelens.polarrecorder.RECOVER"
    private const val NOTIFICATION_ID = 1
    private const val HEALTH_CHECK_INTERVAL_MS = 30_000L
    private const val RECOVERY_ALARM_DELAY_MS = 300_000L
    private const val SAVER_TIMEOUT_MS = 60_000L

    fun recoverIntent(context: Context): Intent =
        Intent(context, RecordingService::class.java).apply { action = ACTION_RECOVER }
    private const val CHANNEL_ID = "RecordingServiceChannel"
  }

  private val executor = Executors.newSingleThreadScheduledExecutor()

  // Dependencies (initialized in onCreate)
  private lateinit var orchestrator: RecordingOrchestrator
  private lateinit var logState: LogState

  // Coroutine scope for state observation
  private val scope = CoroutineScope(Dispatchers.Main + Job())
  private var connectedDevicesJob: Job? = null
  private var logMessagesJob: Job? = null
  private var healthJob: Job? = null
  private var recoveryJob: Job? = null

  // Binder
  private val binder = LocalBinder()

  inner class LocalBinder : Binder() {
    val recordingState: StateFlow<RecordingState>
      get() = orchestrator.recordingState

    val lastData: StateFlow<Map<String, Map<PolarBleApi.PolarDeviceDataType, Float?>>>
      get() = orchestrator.lastData

    val lastDataTimestamps: StateFlow<Map<String, Long>>
      get() = orchestrator.lastDataTimestamps

    val eventLogEntries: StateFlow<List<EventLogEntry>>
      get() = orchestrator.eventLogEntries

    fun startRecording(recordingName: String) {
      this@RecordingService.doStartRecording(recordingName)
    }

    fun stopRecording() {
      this@RecordingService.doStopRecording()
    }

    fun addEvent() {
      orchestrator.addEvent()
    }

    fun updateEventLabel(index: Int, label: String) {
      orchestrator.updateEventLabel(index, label)
    }

    fun getService(): RecordingService = this@RecordingService
  }

  private val app: PolarRecorderApplication
    get() = application as PolarRecorderApplication

  override fun onCreate() {
    super.onCreate()
    createNotificationChannel()
    initializeDependencies()
    startObservingDeviceChanges()
    startObservingLogMessages()
    startHealthChecks()
  }

  private fun startHealthChecks() {
    healthJob =
        scope.launch {
          while (true) {
            delay(HEALTH_CHECK_INTERVAL_MS)
            if (orchestrator.recordingState.value.isRecording) {
              orchestrator.checkHealth()
              scheduleRecoveryAlarm()
            }
          }
        }
  }

  /**
   * Dead man's switch: pushed back for as long as the service is alive, so it only does something
   * when the process was killed and Android did not restart the service by itself.
   */
  private fun scheduleRecoveryAlarm() {
    val alarmManager = getSystemService(AlarmManager::class.java)
    val triggerAt = SystemClock.elapsedRealtime() + RECOVERY_ALARM_DELAY_MS
    val type = AlarmManager.ELAPSED_REALTIME_WAKEUP
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S || alarmManager.canScheduleExactAlarms()) {
      alarmManager.setExactAndAllowWhileIdle(type, triggerAt, recoveryPendingIntent())
    } else {
      alarmManager.setAndAllowWhileIdle(type, triggerAt, recoveryPendingIntent())
    }
  }

  private fun recoveryPendingIntent(): PendingIntent =
      PendingIntent.getForegroundService(this, 1, recoverIntent(this), PendingIntent.FLAG_IMMUTABLE)

  private fun recoverRecording() {
    try {
      startForeground(NOTIFICATION_ID, createNotification())
    } catch (e: IllegalStateException) {
      // Not allowed to start from the background right now, the alarm tries again
      logState.addLogError("Could not resume recording yet: ${e.message}", false)
      scheduleRecoveryAlarm()
      stopSelf()
      return
    }
    if (orchestrator.recordingState.value.isRecording || recoveryJob?.isActive == true) return

    val snapshot = orchestrator.getInterruptedRecording()
    if (snapshot == null) {
      stopServiceAfterRecordingEnded()
      return
    }

    recoveryJob =
        scope.launch {
          snapshot.devices.forEach { app.deviceState.restoreDevice(it.toDevice()) }
          val savers = app.dataSavers!!.asList().filter { it.isEnabled.value }
          val deviceInfo =
              snapshot.devices.associate {
                val types = it.dataTypes + "LOG" + RecordingOrchestrator.EVENT_LOG_DATA_TYPE
                it.deviceId to DeviceInfoForDataSaver(it.name, types.toSet())
              }
          withContext(Dispatchers.IO) {
            savers.forEach { it.resumeSaving(snapshot.recordingName, deviceInfo) }
          }
          val ready =
              withTimeoutOrNull(SAVER_TIMEOUT_MS) {
                savers.forEach { saver ->
                  saver.isInitialized.first { it == InitializationState.SUCCESS }
                }
                true
              }
          if (ready == true && savers.isNotEmpty()) {
            orchestrator.resumeRecording(snapshot)
            startForeground(NOTIFICATION_ID, createNotification())
            scheduleNotificationUpdates()
            scheduleRecoveryAlarm()
          } else {
            stopServiceAfterRecordingEnded()
            scheduleRecoveryAlarm()
          }
        }
  }

  private fun initializeDependencies() {
    app.ensureManagersInitialized()
    orchestrator = app.recordingOrchestrator!!
    logState = app.logState
  }

  private fun startObservingDeviceChanges() {
    connectedDevicesJob =
        scope.launch {
          app.deviceState.connectedDevices.collect { devices ->
            val recordingStopped = orchestrator.handleDevicesChanged(devices)
            if (recordingStopped) {
              stopServiceAfterRecordingEnded()
            }
          }
        }
  }

  private fun startObservingLogMessages() {
    logMessagesJob =
        scope.launch {
          logState.logMessages.collect { messages ->
            orchestrator.handleLogMessagesChanged(messages)
          }
        }
  }

  override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
    when (intent?.action) {
      // Being a started foreground service keeps this alive (and the data savers open) if the user
      // leaves the app while the data savers are still initializing.
      ACTION_PREPARE_RECORDING -> startForeground(NOTIFICATION_ID, createNotification())
      ACTION_CANCEL_PREPARATION -> stopIfNotRecording()
      ACTION_START_RECORDING -> {
        // Must happen on every path: Android crashes the app if startForegroundService() is not
        // followed by startForeground(), even when the recording itself is refused.
        startForeground(NOTIFICATION_ID, createNotification())
        recoveryJob?.cancel()
        doStartRecording(intent.getStringExtra(EXTRA_RECORDING_NAME).orEmpty())
        stopIfNotRecording()
      }
      ACTION_STOP_RECORDING -> doStopRecording()
      // ACTION_RECOVER, or no intent at all when Android restarts the service after a crash or kill
      else -> recoverRecording()
    }
    return START_STICKY
  }

  override fun onBind(intent: Intent?): IBinder = binder

  // Called by Android 15+ when a foreground service type hits its runtime limit. The service must
  // stop within a few seconds or the app crashes, so end the recording cleanly.
  override fun onTimeout(startId: Int, fgsType: Int) {
    if (orchestrator.recordingState.value.isRecording) {
      logState.addLogError("Recording stopped: Android foreground service time limit reached")
      doStopRecording()
    } else {
      stopServiceAfterRecordingEnded()
    }
  }

  private fun doStartRecording(recordingName: String) {
    val result = orchestrator.startRecording(recordingName)

    if (result is StartRecordingResult.Success) {
      // Service-specific: start foreground notification
      val notification = createNotification()
      startForeground(NOTIFICATION_ID, notification)
      scheduleNotificationUpdates()
      scheduleRecoveryAlarm()
    }
    // Errors are already logged by orchestrator
  }

  private fun doStopRecording() {
    logState.requestFlushQueue()

    Handler(Looper.getMainLooper()).post {
      orchestrator.stopRecording()
      stopServiceAfterRecordingEnded()
    }
  }

  private fun stopIfNotRecording() {
    if (!orchestrator.recordingState.value.isRecording) {
      stopServiceAfterRecordingEnded()
    }
  }

  private fun stopServiceAfterRecordingEnded() {
    getSystemService(AlarmManager::class.java).cancel(recoveryPendingIntent())
    stopForeground(STOP_FOREGROUND_REMOVE)
    stopSelf()
  }

  private fun scheduleNotificationUpdates() {
    executor.scheduleWithFixedDelay(
        {
          if (orchestrator.recordingState.value.isRecording) {
            val notification = createNotification()
            val notificationManager =
                getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            notificationManager.notify(NOTIFICATION_ID, notification)
          }
        },
        1,
        1,
        TimeUnit.MINUTES,
    )
  }

  private fun createNotificationChannel() {
    if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
      val channel =
          NotificationChannel(
              CHANNEL_ID,
              "Recording Service Channel",
              NotificationManager.IMPORTANCE_LOW,
          )
      val manager = getSystemService(NotificationManager::class.java)
      manager.createNotificationChannel(channel)
    }
  }

  private fun createNotification(): Notification {
    val isRecording = orchestrator.recordingState.value.isRecording
    val durationMs =
        System.currentTimeMillis() - orchestrator.recordingState.value.recordingStartTime
    val minutes = TimeUnit.MILLISECONDS.toMinutes(durationMs)
    val durationText =
        if (minutes == 1L) {
          "1 minute"
        } else {
          "$minutes minutes"
        }

    val pendingIntent =
        PendingIntent.getActivity(
            this,
            0,
            packageManager.getLaunchIntentForPackage(packageName),
            PendingIntent.FLAG_IMMUTABLE,
        )

    val selectedDevices = app.deviceState.allDevices.value.filter { it.isSelected }
    val title =
        when {
          !isRecording -> "Preparing recording"
          selectedDevices.any { it.connectionState != ConnectionState.CONNECTED } ->
              "Recording: reconnecting to sensor"
          else -> "Recording in progress"
        }

    return NotificationCompat.Builder(this, CHANNEL_ID)
        .setContentTitle(title)
        .setContentText(if (isRecording) "Recording for $durationText" else "Not recording yet")
        .setSmallIcon(android.R.drawable.ic_media_play)
        .setOngoing(true)
        .setContentIntent(pendingIntent)
        .build()
  }

  override fun onDestroy() {
    // Cancel coroutine jobs
    connectedDevicesJob?.cancel()
    logMessagesJob?.cancel()
    healthJob?.cancel()
    recoveryJob?.cancel()

    // Cleanup orchestrator resources
    orchestrator.cleanup()

    executor.shutdownNow()
    super.onDestroy()
  }
}
