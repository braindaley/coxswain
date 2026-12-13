package svenmeier.coxswain

import android.Manifest
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothGatt
import android.content.Intent
import android.os.Looper
import androidx.preference.PreferenceManager
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import svenmeier.coxswain.bluetooth.BluetoothHeart
import svenmeier.coxswain.gym.Measurement
import svenmeier.coxswain.rower.Rower
import java.time.Duration
import java.util.ArrayDeque

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[34])
class GymServiceHeartLifecycleTest {
    @Test fun oldTransportAndSensorCannotChangeTheReplacementWorkout() {
        val context = RuntimeEnvironment.getApplication()
        val controller = Robolectric.buildService(GymService::class.java).create()
        val service = controller.get()
        val gym = Gym.instance(context)
        val mock = Intent().putExtra(GymService.CONNECTOR_MOCK, true)
        val main = shadowOf(Looper.getMainLooper())
        try {
            service.onStartCommand(mock, 0, 1)
            main.idleFor(Duration.ofSeconds(4))
            val callback = GymService::class.java.getDeclaredField("activeConnection")
                .apply { isAccessible = true }.get(service) as Rower.Callback
            gym.startFreeRow()
            service.onMeasurement(Measurement().apply { duration = 10; distance = 30 })
            val workout = gym.current
            service.onMeasurement(Measurement().apply { duration = 9; distance = 31 })
            assertSame(workout, gym.current)
            service.onStartCommand(mock, 0, 2)
            main.idleFor(Duration.ofSeconds(4))
            gym.resume()
            callback.onMeasurement(Measurement().apply { duration = 500; distance = 1500 })
            callback.onDisconnected()
            assertTrue(gym.connected)
            assertFalse(gym.isPaused)
            assertEquals(30, gym.measurement.distance)
            val sample = Measurement()
            var deliveries = 0
            val sensor = object : Heart(context, sample, { deliveries++ }) {
                fun emit(pulse: Int) = onHeartRate(pulse)
            }
            sensor.emit(95)
            sensor.stop()
            sample.pulse = 110
            sensor.emit(80)
            main.idle()
            assertEquals(0, deliveries)
            assertEquals(110, sample.pulse)
        } finally {
            gym.discard()
            controller.destroy()
        }
    }

    @Test fun transportReconnectReplacesWatchClientAndServiceShutdownCancelsRetries() {
        val context=RuntimeEnvironment.getApplication()
        shadowOf(context).grantPermissions(Manifest.permission.BLUETOOTH_SCAN,Manifest.permission.BLUETOOTH_CONNECT)
        BluetoothAdapter.getDefaultAdapter().enable()
        val prefs=PreferenceManager.getDefaultSharedPreferences(context)
        prefs.edit().putString(context.getString(R.string.preference_hardware_heart_sensor),BluetoothHeart::class.java.name)
            .putString(context.getString(R.string.preference_bluetooth_heart_device),"AA:BB:CC:DD:EE:FF").commit()
        val controller=Robolectric.buildService(GymService::class.java).create()
        val service=controller.get()
        fun gatt(): BluetoothGatt {
            val heart=GymService::class.java.getDeclaredField("heart").apply { isAccessible=true }.get(service)
            val stack=BluetoothHeart::class.java.getDeclaredField("connections").apply { isAccessible=true }.get(heart) as ArrayDeque<*>
            val current=stack.peek()!!
            return current.javaClass.getDeclaredField("connected").apply { isAccessible=true }.get(current) as BluetoothGatt
        }
        var destroyed=false
        try {
            service.onStartCommand(Intent().putExtra(GymService.CONNECTOR_MOCK,true),0,1)
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(4))
            val original=gatt()
            val gym=Gym.instance(context)
            val rower=GymService::class.java.getDeclaredField("rower").apply { isAccessible=true }
            val transport=rower.get(service)
            val generation=gym.sessionGeneration
            assertFalse(gym.retryHeartRate()) // Do not interrupt an active attempt.
            assertSame(original,gatt())
            shadowOf(original).gattCallback.onConnectionStateChange(original,133,android.bluetooth.BluetoothProfile.STATE_DISCONNECTED)
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(gym.canRetryHeartRate())
            assertTrue(gym.retryHeartRate())
            val manual=gatt()
            assertTrue(shadowOf(original).isClosed)
            assertNotSame(original,manual)
            assertFalse(gym.retryHeartRate())
            assertSame(manual,gatt())
            assertSame(transport,rower.get(service))
            assertEquals(generation,gym.sessionGeneration)
            assertTrue(gym.connected)
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(3))
            gym.onMeasured(Measurement().apply { pulse=104 })
            assertFalse(gym.retryHeartRate())
            assertSame(manual,gatt())
            service.onConnected() // The rower transport reconnects while the service stays alive.
            val replacement=gatt()
            assertNotSame(manual,replacement)
            assertTrue(shadowOf(manual).isClosed)
            controller.destroy();destroyed=true
            assertFalse(gym.canRetryHeartRate())
            assertTrue(shadowOf(replacement).isClosed)
            val device=shadowOf(replacement.device)
            val attempts=device.bluetoothGatts.size
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(61))
            assertEquals(attempts,device.bluetoothGatts.size)
        } finally {
            if (!destroyed) controller.destroy()
            prefs.edit().clear().commit()
        }
    }
}
