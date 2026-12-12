/*
 * Copyright 2015 Sven Meier
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package svenmeier.coxswain;

import android.app.Notification;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.hardware.usb.UsbDevice;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.widget.Toast;
import android.util.Log;

import androidx.annotation.NonNull;

import propoid.util.content.Preference;
import svenmeier.coxswain.bluetooth.BluetoothHeart;
import svenmeier.coxswain.gym.Measurement;
import svenmeier.coxswain.gym.Program;
import svenmeier.coxswain.motivator.DefaultMotivator;
import svenmeier.coxswain.motivator.Motivator;
import svenmeier.coxswain.rower.Rower;
import svenmeier.coxswain.rower.mock.MockRower;
import svenmeier.coxswain.rower.wireless.BluetoothRower;
import svenmeier.coxswain.rower.wired.UsbRower;

public class GymService extends Service implements Gym.Listener, Rower.Callback, Heart.Callback {

    private static final String CONNECTOR_USB = "CONNECTOR_USB";

    public static final String CONNECTOR_BLUETOOTH = "CONNECTOR_BLUETOOTH";

    public static final String CONNECTOR_MOCK = "CONNECTOR_MOCK";

    public static final String CONNECTOR_NONE = "CONNECTOR_NONE";

    private static final int NOTIFICATION_ID = 1;

    private Gym gym;

    private Handler handler = new Handler();

    private Preference<Boolean> endWorkout;

    private Foreground foreground;

    private Rower rower;
    private Rower.Callback activeConnection;

    // Callbacks can already be queued when the previous transport is closed.
    private final class Connection implements Rower.Callback {
        @Override public void onConnected() {
            if (activeConnection == this) GymService.this.onConnected();
        }

        @Override public void onMeasurement(Measurement measurement) {
            if (activeConnection == this) GymService.this.onMeasurement(measurement);
        }

        @Override public void onDisconnected() {
            if (activeConnection == this) GymService.this.onDisconnected();
        }
    }

    private Heart heart;

    private Motivator motivator;

    private Program program;

    private long sessionGeneration = -1;

    @Override
    public void onCreate() {
        gym = Gym.instance(this);

        endWorkout = Preference.getBoolean(this, R.string.preference_end_workout);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {

        if (this.rower != null) {
            endRowing();
        }
        
        try {
            if (intent == null || !startRowing(intent)) stopSelf();
        } catch (SecurityException revoked) {
            DiagnosticsLog.record(this, "Connection permission unavailable: " + revoked.getMessage());
            if (rower != null) endRowing();
            else gym.connectionLost();
            Toast.makeText(this, R.string.ui_connection_permission_needed, Toast.LENGTH_LONG).show();
            stopSelf();
        }

        return START_NOT_STICKY;
    }

    @Override
    public IBinder onBind(Intent intent) {
        throw new UnsupportedOperationException("Not yet implemented");
    }

    private boolean startRowing(Intent intent) {

        if (intent.getBooleanExtra(CONNECTOR_NONE, false)) {
            return false;
        }
        activeConnection = new Connection();
        if (intent.getBooleanExtra(CONNECTOR_BLUETOOTH, false)) {
            rower = new BluetoothRower(this, activeConnection);
        } else if (intent.getBooleanExtra(CONNECTOR_MOCK, false)) {
            rower = new MockRower(this, activeConnection);
        } else {
            UsbDevice device;
            if (Build.VERSION.SDK_INT >= 33) {
                device = intent.getParcelableExtra(CONNECTOR_USB, UsbDevice.class);
            } else {
                device = intent.getParcelableExtra(CONNECTOR_USB);
            }
            rower = new UsbRower(this, device, activeConnection);
        }

        this.foreground = new Foreground();
        gym.connecting = true;

        this.motivator = new DefaultMotivator(getApplicationContext());

        gym.addListener(this);

        rower.open();

        return true;
    }

    private void endRowing() {
        activeConnection = null;
        gym.connectionLost();
        this.rower.close();
        this.rower = null;

        this.motivator.destroy();
        this.motivator = null;

        if (this.heart != null) {
            this.heart.stop();
            this.heart = null;
        }

        this.foreground.stop();
        this.foreground = null;

        this.program = null;

        gym.removeListener(this);

    }

    @Override
    public void changed(Object scope) {
        if (rower == null) {
            return;
        }

        if (gym.getSessionGeneration() != this.sessionGeneration) {
            this.sessionGeneration = gym.getSessionGeneration();
            this.program = gym.program;

            rower.getMeasurement().reset();

            foreground.changed();
        }
    }

    @Override
    public void onConnected() {
        if (rower == null) {
            return;
        }

        gym.connected = true;
        gym.connecting = false;
        gym.connectedRowerName = rower.getName();
        connectHeart();
        // The base Heart reads from the rower itself and has no separate connection.
        gym.setHeartRateRetry(heart.getClass() == Heart.class ? null : this::retryHeartRate);

        foreground.connected();

        this.program = gym.program;
        this.sessionGeneration = gym.getSessionGeneration();
        if (gym.hasActiveSession()) {
            gym.connectionRestarted();
            rower.getMeasurement().reset();

            foreground.changed();
        }
        onHeartStateChanged(heart);
    }

    private void connectHeart() {
        if (heart != null) heart.stop();
        heart = Heart.create(this, rower.getMeasurement(), this);
        gym.heartSourceName = heart.getClass().getSimpleName();
    }

    @Override
    public void onHeartStateChanged(Heart source) {
        if (source == heart && rower != null) gym.updateHeartState(source.getState(), source.getLastPulse());
    }

    private void retryHeartRate() {
        if (rower == null) return;
        if (heart instanceof BluetoothHeart bluetooth) {
            bluetooth.retry();
            onHeartStateChanged(bluetooth);
        } else if (rower.getMeasurement().getPulse() <= 0) {
            connectHeart();
            onHeartStateChanged(heart);
        }
    }

    @Override
    public void onMeasurement(Measurement measurement) {
        if (rower == null) {
            return;
        }

        if (heart instanceof BluetoothHeart) onHeartStateChanged(heart);
        Event event = gym.onMeasured(measurement);
        if (event == Event.REJECTED) {
            Log.d(Coxswain.TAG, "Ignoring inconsistent rower counters");
            return;
        }
        motivator.onEvent(event, rower.getMeasurement(), gym.progress);

        if (event == Event.PROGRAM_FINISHED && (gym.isPlanSession() || endWorkout.get() == true)) {
            Toast.makeText(this, R.string.rowing_program_finished, Toast.LENGTH_LONG).show();
            gym.complete();
        } else if (program != null){
            foreground.progress();
        }
    }

    @Override
    public void onDisconnected() {
        if (rower == null) {
            return;
        }

        gym.connected = false;
        DiagnosticsLog.record(this, "Rower connection was lost");
        endRowing();

        stopSelf();
    }

    @Override
    public void onDestroy() {
        if (rower != null) endRowing();
        super.onDestroy();
    }

    private class Foreground {

        private String text;

        private int progress = -1;

        private NotificationManager notificationManager = (NotificationManager)getSystemService(NOTIFICATION_SERVICE);

        private Notification.Builder builder;

        public Foreground() {
            builder = new Notification.Builder(GymService.this)
                    .setOngoing(true)
                    .setContentText(getString(R.string.gym_notification_connecting, rower.getName()))
                    .setOnlyAlertOnce(false);

            Coxswain.initNotification(GymService.this, builder, "Gym");

            PendingIntent intent = PendingIntent.getService(getApplicationContext(), 0,
                    createIntent(getApplicationContext(), CONNECTOR_NONE), Coxswain.pendingIntentFlag(PendingIntent.FLAG_UPDATE_CURRENT));
            builder.addAction(0, getString(R.string.gym_notification_disconnect),intent);

            if (Build.VERSION.SDK_INT >= 34) {
                int type = ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE;
                startForeground(NOTIFICATION_ID, builder.build(), type);
            } else {
                startForeground(NOTIFICATION_ID, builder.build());
            }
        }

        public void connected() {
            GymService service = GymService.this;

            String text = String.format(getString(R.string.gym_notification_connected), rower.getName());

            if (text.equals(this.text)) {
                return;
            }

            builder.setContentIntent(PendingIntent.getActivity(service, 1, new Intent(service, MainActivity.class), Coxswain.pendingIntentFlag(PendingIntent.FLAG_UPDATE_CURRENT)));
            builder.setContentText(text);
            builder.setProgress(0, 0, false);
            builder.setOnlyAlertOnce(true);

            notificationManager.notify(NOTIFICATION_ID, builder.build());

            this.text = text;
            this.progress = -1;
        }

        public void progress() {
            String text = program.name.get();
            float completion = 0;
            if (gym.progress != null) {
                text += " - " +  gym.progress.describe();
                completion = gym.progress.completion();
            }

            GymService service = GymService.this;

            int progress = (int)(completion * 100);

            if (text.equals(this.text) && progress == this.progress) {
                return;
            }

            builder.setContentIntent(PendingIntent.getActivity(service, 1, new Intent(service, WorkoutActivity.class), Coxswain.pendingIntentFlag(PendingIntent.FLAG_UPDATE_CURRENT)));
            builder.setContentText(text);
            builder.setProgress(100, progress, false);
            builder.setOnlyAlertOnce(text.equals(this.text));

            notificationManager.notify(NOTIFICATION_ID, builder.build());

            this.text = text;
            this.progress = progress;
        }

        public void changed() {
            if (progress != -1 && program == null) {
                connected();
            }
        }

        public void stop() {
            text = null;
            progress = -1;

            stopForeground(true);
        }
    }

    @NonNull
    private static Intent createIntent(Context context, Object connector) {
        Intent intent = new Intent(context, GymService.class);

        if (connector instanceof UsbDevice) {
            intent.putExtra(CONNECTOR_USB, (UsbDevice)connector);
        } else if (connector instanceof String){
            intent.putExtra((String)connector, true);
        } else {
            throw new IllegalArgumentException(connector.toString());
        }
        return intent;
    }

    public static void start(Context context, Object connector) {
        if (CONNECTOR_BLUETOOTH.equals(connector)) {
            Intent setup = new Intent(context, svenmeier.coxswain.bluetooth.BluetoothConnectActivity.class);
            if (!(context instanceof android.app.Activity)) setup.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            context.startActivity(setup);
            return;
        }
        startConnector(context, connector);
    }

    public static void startBluetoothReady(Context context) {
        startConnector(context, CONNECTOR_BLUETOOTH);
    }

    private static void startConnector(Context context, Object connector) {
        Intent intent = createIntent(context, connector);

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            context.startForegroundService(intent);
        } else {
            context.startService(intent);
        }
    }
}
