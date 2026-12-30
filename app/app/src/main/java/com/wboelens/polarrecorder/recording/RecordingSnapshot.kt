package com.wboelens.polarrecorder.recording

import android.content.Context
import com.google.gson.Gson
import com.google.gson.JsonParseException
import com.polar.sdk.api.PolarBleApi.PolarDeviceDataType
import com.polar.sdk.api.model.PolarDeviceInfo
import com.polar.sdk.api.model.PolarSensorSetting
import com.wboelens.polarrecorder.state.ConnectionState
import com.wboelens.polarrecorder.state.Device

/** Everything needed to continue a recording after the app process died. */
data class RecordingSnapshot(
    val recordingName: String,
    val recordingStartTime: Long,
    val devices: List<DeviceSnapshot>,
    val events: List<EventLogEntry> = emptyList(),
)

data class DeviceSnapshot(
    val deviceId: String,
    val address: String,
    val name: String,
    val dataTypes: List<String>,
    val sensorSettings: Map<String, Map<String, Int>>,
) {
  fun toDevice(): Device =
      Device(
          info = PolarDeviceInfo(deviceId, address, 0, name, true),
          isSelected = true,
          connectionState = ConnectionState.DISCONNECTED,
          dataTypes = dataTypes.map { PolarDeviceDataType.valueOf(it) }.toSet(),
          sensorSettings =
              sensorSettings.entries.associate { (type, settings) ->
                PolarDeviceDataType.valueOf(type) to
                    PolarSensorSetting(
                        settings.mapKeys { PolarSensorSetting.SettingType.valueOf(it.key) }
                    )
              },
      )

  companion object {
    fun from(device: Device) =
        DeviceSnapshot(
            deviceId = device.info.deviceId,
            address = device.info.address,
            name = device.info.name,
            dataTypes = device.dataTypes.map { it.name },
            sensorSettings =
                device.sensorSettings.entries.associate { (type, setting) ->
                  type.name to
                      setting.settings
                          .filterValues { it.isNotEmpty() }
                          .entries
                          .associate { (key, values) -> key.name to values.max() }
                },
        )
  }
}

interface RecordingSnapshotStore {
  fun save(snapshot: RecordingSnapshot, now: Long)

  /** Marks the recording as still running. */
  fun touch(now: Long)

  /** Returns the interrupted recording, or null if there is none or it is too old to continue. */
  fun load(now: Long): RecordingSnapshot?

  fun clear()
}

class PreferencesSnapshotStore(context: Context) : RecordingSnapshotStore {
  companion object {
    private const val KEY_SNAPSHOT = "snapshot"
    private const val KEY_LAST_ALIVE = "last_alive"
    private const val MAX_AGE_MS = 6 * 60 * 60 * 1000L
  }

  private val prefs = context.getSharedPreferences("recording_recovery", Context.MODE_PRIVATE)
  private val gson = Gson()

  override fun save(snapshot: RecordingSnapshot, now: Long) {
    // commit: this has to be on disk before anything can kill the process
    prefs
        .edit()
        .putString(KEY_SNAPSHOT, gson.toJson(snapshot))
        .putLong(KEY_LAST_ALIVE, now)
        .commit()
  }

  override fun touch(now: Long) {
    prefs.edit().putLong(KEY_LAST_ALIVE, now).apply()
  }

  override fun load(now: Long): RecordingSnapshot? {
    val json = prefs.getString(KEY_SNAPSHOT, null) ?: return null
    if (now - prefs.getLong(KEY_LAST_ALIVE, 0) > MAX_AGE_MS) return null
    return try {
      gson.fromJson(json, RecordingSnapshot::class.java)
    } catch (_: JsonParseException) {
      null
    }
  }

  override fun clear() {
    prefs.edit().clear().commit()
  }
}
