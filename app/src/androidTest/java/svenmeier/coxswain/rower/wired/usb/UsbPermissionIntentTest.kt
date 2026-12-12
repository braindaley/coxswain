package svenmeier.coxswain.rower.wired.usb

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbManager
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class UsbPermissionIntentTest {
    @Test fun permissionRequestAcceptsUsbResultExtrasOnModernAndroid() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val received = CountDownLatch(1)
        var granted = false
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)
                received.countDown()
            }
        }
        context.registerReceiver(receiver, IntentFilter("svenmeier.coxswain.usb.lister"), Context.RECEIVER_NOT_EXPORTED)
        try {
            val request = UsbConnector.permissionIntent(context)
            assertEquals(context.packageName, request.creatorPackage)
            request.send(context, 0, Intent().putExtra(UsbManager.EXTRA_PERMISSION_GRANTED, true))
            assertTrue(received.await(5, TimeUnit.SECONDS))
            assertTrue(granted)
        } finally {
            context.unregisterReceiver(receiver)
        }
    }
}
