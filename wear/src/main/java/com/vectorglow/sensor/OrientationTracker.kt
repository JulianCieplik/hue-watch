package com.vectorglow.sensor

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import com.vectorglow.data.model.ForearmAxis
import com.vectorglow.data.model.Vec3
import com.vectorglow.domain.math.VectorMath
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.callbackFlow

/**
 * Battery-safe Wear OS sensor listener around [Sensor.TYPE_ROTATION_VECTOR] that converts
 * fused watch orientation into world-space ENU forearm pointing vectors.
 */
class OrientationTracker(context: Context) {

    private val sensorManager = context.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
    private val rotationSensor: Sensor? = sensorManager?.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)

    private val _isAvailable = MutableStateFlow(rotationSensor != null)
    val isAvailable: StateFlow<Boolean> = _isAvailable.asStateFlow()

    fun observeOrientations(
        axisProvider: () -> ForearmAxis,
        samplingPeriodUs: Int = SensorManager.SENSOR_DELAY_GAME,
    ): Flow<VectorMath.OrientationSample> = callbackFlow {
        val manager = sensorManager
        val sensor = rotationSensor
        if (manager == null || sensor == null) {
            _isAvailable.value = false
            close()
            return@callbackFlow
        }
        _isAvailable.value = true

        val listener = object : SensorEventListener {
            override fun onSensorChanged(event: SensorEvent) {
                if (event.sensor.type == Sensor.TYPE_ROTATION_VECTOR && event.values.size >= 3) {
                    val sample = VectorMath.projectOrientation(event.values, axisProvider())
                    if (sample.forearmVector != Vec3.ZERO) {
                        trySend(sample)
                    }
                }
            }

            override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
        }

        manager.registerListener(listener, sensor, samplingPeriodUs)
        awaitClose {
            manager.unregisterListener(listener)
        }
    }
}
