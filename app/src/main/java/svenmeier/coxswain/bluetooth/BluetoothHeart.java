package svenmeier.coxswain.bluetooth;

import android.Manifest;
import android.annotation.TargetApi;
import android.app.Notification;
import android.app.NotificationManager;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothGatt;
import android.bluetooth.BluetoothGattCharacteristic;
import android.bluetooth.BluetoothGattDescriptor;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothProfile;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.location.Criteria;
import android.location.LocationManager;
import android.os.Build;
import android.os.Handler;
import android.provider.Settings;
import android.util.Log;
import android.widget.Toast;

import androidx.annotation.WorkerThread;

import java.util.ArrayDeque;

import propoid.util.content.Preference;
import svenmeier.coxswain.Coxswain;
import svenmeier.coxswain.Heart;
import svenmeier.coxswain.DiagnosticsLog;
import svenmeier.coxswain.R;
import svenmeier.coxswain.gym.Measurement;
import svenmeier.coxswain.util.PermissionBlock;

/**
 * {@link Heart} reading from a connected Bluetooth device.
 */
public class BluetoothHeart extends Heart {

	private static final int CONNECT_TIMEOUT_MILLIS = 10000;
    private static final int REMEMBERED_CONNECT_TIMEOUT_MILLIS = 15000;
    private static final int RETRY_MILLIS = 5000;
    private static final int READING_TIMEOUT_MILLIS = 15000;
    private static final int SERVICE_TIMEOUT_MILLIS = 30000;
    private static final int FIRST_READING_TIMEOUT_MILLIS = 45000;

	private static final int BATTERY_LEVEL_NOTIFICATION_THRESHOLD = 25;

	private Handler handler = new Handler();

	private ArrayDeque<Connection> connections = new ArrayDeque<>();

	private Preference<String> devicePreference;
    private int attempts;

	public BluetoothHeart(Context context, Measurement measurement, Callback callback) {
		super(context, measurement, callback);
        setState(State.CONNECTING);

		if (Build.VERSION.SDK_INT < Build.VERSION_CODES.JELLY_BEAN_MR2) {
			toast(context.getString(R.string.bluetooth_heart_no_bluetooth));
			return;
		}

		devicePreference = Preference.getString(context, R.string.preference_bluetooth_heart_device);

		push(new Permissions());
	}

	private void unavailable(String reason) {
        DiagnosticsLog.recordHeartFailure(context, reason);
        setState(State.READY_TO_RETRY);
    }

	@Override
	public void destroy() {
		while (connections.isEmpty() == false) {
			pop();
		}
	}

	private void toast(final String text) {
		handler.post(new Runnable() {
			@Override
			public void run() {
				Toast.makeText(context, text, Toast.LENGTH_LONG).show();
			}
		});
	}

	private void push(Connection connection) {
		this.connections.push(connection);

		connection.open();
	}

    private void pop() {
        this.connections.pop().close();
    }

    private interface Connection {

		void open();

		void close();
	}

	private class Permissions extends PermissionBlock implements Connection {

		public Permissions() {
			super(context);
		}

		@Override
		public void open() {
			if (Build.VERSION.SDK_INT >= 31) {
				acquirePermissions(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT);
			} else {
				acquirePermissions(Manifest.permission.ACCESS_FINE_LOCATION);
			}
		}

		@Override
		public void close() {
			abortPermissions();
		}

        @Override
        protected void onRejected() {
            unavailable("Bluetooth permission denied");
        }

		@Override
		protected void onPermissionsApproved() {
			if (Build.VERSION.SDK_INT >= 31) {
				push(new Bluetooth());
			} else {
				push(new LocationServices());
			}
		}
	}

	private class LocationServices extends BroadcastReceiver implements Connection {

		private boolean registered;

		public void open() {
			if (isRequired()) {
				if (isEnabled() == false) {
					toast(context.getString(R.string.bluetooth_heart_no_location));

					Intent intent = new Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS);
					intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
					context.startActivity(intent);

					IntentFilter filter = new IntentFilter();
					filter.addAction(LocationManager.MODE_CHANGED_ACTION);
					if (Build.VERSION.SDK_INT >= 33) {
						context.registerReceiver(this, filter, Context.RECEIVER_NOT_EXPORTED);
					} else {
						context.registerReceiver(this, filter);
					}
					registered = true;

					return;
				}
			}

			proceed();
		}

		/**
		 * Location services must be enabled for Apps built for M and running on M or later.
		 */
		private boolean isRequired() {
			boolean builtForM = context.getApplicationInfo().targetSdkVersion >= Build.VERSION_CODES.M;
			boolean runningOnM = Build.VERSION.SDK_INT >= Build.VERSION_CODES.M;

			return builtForM && runningOnM;
		}

		private boolean isEnabled() {
			LocationManager manager = (LocationManager)context.getSystemService(Context.LOCATION_SERVICE);

			Criteria criteria = new Criteria();
			criteria.setAccuracy(Criteria.ACCURACY_COARSE);
			criteria.setAltitudeRequired(false);
			criteria.setBearingRequired(false);
			criteria.setCostAllowed(true);
			criteria.setPowerRequirement(Criteria.NO_REQUIREMENT);

			String provider = manager.getBestProvider(criteria, true);

			return provider != null && LocationManager.PASSIVE_PROVIDER.equals(provider) == false;
		}

		@Override
		public void onReceive(Context context, Intent intent) {
			if (connections.peek() == this && isEnabled()) {
				proceed();
			}
		}

		private void proceed() {
			push(new Bluetooth());
		}

		@Override
		public void close() {
			if (registered) {
				context.unregisterReceiver(this);
				registered = false;
			}
		}
	}

	@TargetApi(Build.VERSION_CODES.JELLY_BEAN_MR2)
	private class Bluetooth extends BroadcastReceiver implements Connection {

		private BluetoothAdapter adapter;

		private boolean registered;

		@Override
		public void open() {
			BluetoothManager manager = (BluetoothManager) context.getSystemService(Context.BLUETOOTH_SERVICE);
			adapter = manager.getAdapter();

			if (adapter == null) {
                unavailable("Bluetooth unavailable");
				toast(context.getString(R.string.bluetooth_heart_no_bluetooth));
				return;
			}

			IntentFilter filter = new IntentFilter();
			filter.addAction(BluetoothAdapter.ACTION_STATE_CHANGED);
			filter.addAction(LocationManager.MODE_CHANGED_ACTION);
			if (Build.VERSION.SDK_INT >= 33) {
				context.registerReceiver(this, filter, Context.RECEIVER_NOT_EXPORTED);
			} else {
				context.registerReceiver(this, filter);
			}
			registered = true;

			if (adapter.isEnabled() == false) {
				unavailable("Bluetooth is switched off");
			} else {
				proceed();
			}
		}

		@Override
		public void onReceive(Context context, Intent intent) {
			int state = intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, 0);
			if (state == BluetoothAdapter.STATE_ON) {
				if (connections.peek() == this) {
					proceed();
				}
			} else if (state == BluetoothAdapter.STATE_OFF) {
                Connection current = connections.peek();
                if (current instanceof GattConnection client) client.failed("Bluetooth is switched off");
                else unavailable("Bluetooth is switched off");
			}
		}

		private void proceed() {
			push(new SelectionConnection());
		}

		@Override
		public void close() {
			if (registered) {
				context.unregisterReceiver(this);
				registered = false;
			}

			adapter = null;
		}
	}

	private class SelectionConnection extends BroadcastReceiver implements Connection {

		private boolean registered;
        private final boolean forceSelection;

        SelectionConnection() { this(false); }
        SelectionConnection(boolean forceSelection) { this.forceSelection = forceSelection; }

        @Override
        public void open() {
            String address = devicePreference.get();
            if (address != null && !forceSelection) {
				proceed(address);
				return;
			}

			String name = context.getString(R.string.bluetooth_heart);
			IntentFilter filter = BluetoothActivity.start(context, name, BlueWriter.SERVICE_HEART_RATE.toString(), address != null);
			if (Build.VERSION.SDK_INT >= 33) {
				context.registerReceiver(this, filter, Context.RECEIVER_NOT_EXPORTED);
			} else {
				context.registerReceiver(this, filter);
			}
			registered = true;
		}

		@Override
		public final void onReceive(Context context, Intent intent) {
			if (connections.peek() == this) {
				String address = intent.getStringExtra(BluetoothActivity.DEVICE_ADDRESS);
				if (address == null) {
					unavailable("Heart-rate sensor selection cancelled");
				} else {
					boolean remember = intent.getBooleanExtra(BluetoothActivity.DEVICE_REMEMBER, false);
					if (remember) {
						devicePreference.set(address);
					} else {
						devicePreference.set(null);
					}

					proceed(address);
				}
			}
		}

		private void proceed(String address) {
			push(new GattConnection(address));
		}

		@Override
		public void close()
		{
			if (registered) {
				context.unregisterReceiver(this);
				registered = false;
			}

			BluetoothActivity.cancel(context);
		}
	}

    @androidx.annotation.UiThread
    public void retry() {
        Connection current = connections.peek();
        if (current == null || getState() != State.READY_TO_RETRY) return;
        if (current instanceof GattConnection client) {
            synchronized (client) {
                // A reading can arrive between drawing the tile and handling the tap.
                if (!client.retrying) return;
                setState(State.RETRYING);
                // Retire even a pending automatic retry. Keep the selected address
                // for this row, including when Remember was unchecked.
                pop();
                DiagnosticsLog.recordHeartEvent(context, "Manual heart-rate retry");
                push(new GattConnection(client.address));
            }
        } else {
            // The sensor picker or permission prompt may have been dismissed.
            setState(State.RETRYING);
            DiagnosticsLog.recordHeartEvent(context, "Manual heart-rate setup retry");
            destroy();
            push(new Permissions());
        }
    }

    private class GattConnection extends BlueWriter implements Connection, Runnable {
        private final String address;
        private BluetoothAdapter adapter;
        private BluetoothGatt connected;
        private BluetoothGattCharacteristic heartRateMeasurement;
        private BluetoothGattCharacteristic batteryLevel;
        private boolean receivedReading;
        private boolean retrying;
        private String phase = "connecting";
        private boolean discovering;
        private long timeoutAt;
        private final Runnable rediscover = this::discoverServices;
        private final Runnable retry = this::startAttempt;

        private GattConnection(String address) { this.address = address; }
        private boolean remembered() { return address.equals(devicePreference.get()); }
        private boolean active(BluetoothGatt gatt) {
            return adapter != null && !retrying && gatt == connected;
        }

        private void select() {
            handler.post(() -> {
                synchronized (GattConnection.this) {
                    if (connections.peek() != this || adapter == null) return;
                    pop();
                    pop();
                    push(new SelectionConnection(true));
                }
            });
        }

        private void scheduleTimeout(int millis) {
            handler.removeCallbacks(this);
            timeoutAt = android.os.SystemClock.uptimeMillis() + millis;
            handler.postAtTime(this, timeoutAt);
        }
        private int connectionTimeout() {
            return remembered() ? REMEMBERED_CONNECT_TIMEOUT_MILLIS : CONNECT_TIMEOUT_MILLIS;
        }

        @Override public synchronized void open() {
            BluetoothManager manager = (BluetoothManager) context.getSystemService(Context.BLUETOOTH_SERVICE);
            adapter = manager.getAdapter();
            startAttempt();
        }

        private synchronized void startAttempt() {
            if (adapter == null || connections.peek() != this) return;
            retrying = false;
            receivedReading = false;
            phase = "connecting";
            if (getState() != State.RETRYING) {
                setState(attempts > 0 ? State.RECONNECTING : State.CONNECTING);
            }
            attempts++;
            DiagnosticsLog.recordHeartEvent(context, "Attempt " + attempts + (remembered() ? ": connecting to saved sensor" : ": connecting to selected sensor"));
            if (!adapter.isEnabled()) {
                failed("Bluetooth is switched off");
                return;
            }
            try {
                BluetoothDevice device = adapter.getRemoteDevice(address);
                Log.d(Coxswain.TAG, "bluetooth heart connecting over LE " + address);
                connected = device.connectGatt(context, false, this, BluetoothDevice.TRANSPORT_LE);
                if (connected == null) failed("Connection could not be started");
                else scheduleTimeout(connectionTimeout());
            } catch (IllegalArgumentException invalid) {
                failed("Saved heart-rate device address is invalid");
            }
        }

        private synchronized void failed(String reason) {
            if (adapter == null || retrying) return;
            retrying = true;
            handler.removeCallbacks(this);
            handler.removeCallbacks(rediscover);
            Log.w(Coxswain.TAG, "bluetooth heart: " + reason);
            DiagnosticsLog.recordHeartFailure(context, reason + " · Attempt " + attempts + " · " + phase);
            setState(receivedReading && remembered() ? State.RECONNECTING : State.READY_TO_RETRY);
            onHeartRate(0); // Never keep showing a cached BPM after the stream stops.
            handler.post(() -> {
                synchronized (GattConnection.this) {
                    if (adapter == null || connections.peek() != this) return;
                    releaseGatt();
                    if (remembered()) handler.postDelayed(retry, RETRY_MILLIS);
                    else select();
                }
            });
        }

        private void releaseGatt() {
            if (connected != null) {
                connected.disconnect();
                connected.close();
                connected = null;
            }
            heartRateMeasurement = null;
            batteryLevel = null;
            discovering = false;
            clearRequests();
        }

        @Override public synchronized void close() {
            handler.removeCallbacks(this);
            handler.removeCallbacks(retry);
            handler.removeCallbacks(rediscover);
            DiagnosticsLog.recordHeartEvent(context, "Heart-rate connection closed");
            adapter = null;
            releaseGatt();
            onHeartRate(0);
        }

        @Override public synchronized void onConnectionStateChange(BluetoothGatt gatt, int status, int newState) {
            if (!active(gatt)) return;
            if (status != BluetoothGatt.GATT_SUCCESS) {
                failed("Heart-rate connection failed (status " + status + ")");
            } else if (newState == BluetoothProfile.STATE_CONNECTED) {
                beginDiscovery();
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                failed("Heart-rate connection was lost");
            }
        }

        private void beginDiscovery() {
            handler.removeCallbacks(rediscover);
            receivedReading = false;
            heartRateMeasurement = null;
            batteryLevel = null;
            clearRequests();
            phase = "discovering services";
            DiagnosticsLog.recordHeartEvent(context, "Watch connected; discovering heart-rate service");
            scheduleTimeout(SERVICE_TIMEOUT_MILLIS);
            discoverServices();
        }

        private synchronized void discoverServices() {
            if (!active(connected) || connected == null || discovering) return;
            discovering = true;
            if (!connected.discoverServices()) failed("Heart-rate service discovery could not start");
        }

        @Override public synchronized void onServiceChanged(BluetoothGatt gatt) {
            if (!active(gatt)) return;
            DiagnosticsLog.recordHeartEvent(context, "Watch services changed; refreshing heart-rate subscription");
            onHeartRate(0);
            if (receivedReading) setState(State.RECONNECTING);
            // Android invalidates the service cache before this callback. Rediscover on
            // this connection so enabling watch sharing can recover without re-pairing.
            beginDiscovery();
        }

        @Override public synchronized void onServicesDiscovered(BluetoothGatt gatt, int status) {
            if (!active(gatt)) return;
            discovering = false;
            if (status != BluetoothGatt.GATT_SUCCESS) {
                failed("Heart-rate service discovery failed (status " + status + ")");
                return;
            }
            heartRateMeasurement = get(gatt, SERVICE_HEART_RATE, CHARACTERISTIC_HEART_RATE_MEASUREMENT);
            if (heartRateMeasurement == null) {
                phase = "discovering services (waiting for heart-rate sharing)";
                DiagnosticsLog.recordHeartEvent(context, "Heart-rate service not available yet; waiting for watch sharing");
                handler.removeCallbacks(rediscover);
                handler.postDelayed(rediscover, RETRY_MILLIS);
                return;
            }
            batteryLevel = get(gatt, SERVICE_BATTERY, CHARACTERISTIC_BATTERY_LEVEL);
            BluetoothGattDescriptor descriptor = heartRateMeasurement.getDescriptor(CLIENT_CHARACTERISTIC_DESCRIPTOR);
            if (descriptor == null || !gatt.setCharacteristicNotification(heartRateMeasurement, true)) {
                failed("Heart-rate notifications could not be enabled");
                return;
            }
            handler.removeCallbacks(rediscover);
            phase = "enabling notifications";
            DiagnosticsLog.recordHeartEvent(context, "Heart-rate service found; enabling notifications");
            scheduleTimeout(connectionTimeout());
            descriptor.setValue(BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE);
            if (!gatt.writeDescriptor(descriptor)) failed("Heart-rate notification subscription could not start");
            // Finding a service is not proof of a working data stream. Keep the timeout
            // until an actual heart-rate packet arrives, including after subscription succeeds.
        }

        @Override public synchronized void onDescriptorWrite(BluetoothGatt gatt, BluetoothGattDescriptor descriptor, int status) {
            if (!active(gatt)) return;
            super.onDescriptorWrite(gatt, descriptor, status);
            if (heartRateMeasurement == null || descriptor.getCharacteristic() != heartRateMeasurement) return;
            if (status != BluetoothGatt.GATT_SUCCESS) {
                failed("Heart-rate notification subscription failed (status " + status + ")");
                return;
            }
            Log.d(Coxswain.TAG, "bluetooth heart subscribed; waiting for readings");
            if (!receivedReading) {
                phase = "waiting for first reading";
                DiagnosticsLog.recordHeartEvent(context, "Subscribed; waiting for first heart-rate reading");
                scheduleTimeout(FIRST_READING_TIMEOUT_MILLIS);
            }
            if (batteryLevel != null) read(gatt, batteryLevel);
        }

        @Override @WorkerThread
        public synchronized void onCharacteristicChanged(BluetoothGatt gatt, BluetoothGattCharacteristic characteristic) {
            handleReading(gatt, characteristic, characteristic.getValue());
        }

        @Override @WorkerThread
        public synchronized void onCharacteristicChanged(BluetoothGatt gatt, BluetoothGattCharacteristic characteristic, byte[] value) {
            handleReading(gatt, characteristic, value);
        }

        private void handleReading(BluetoothGatt gatt, BluetoothGattCharacteristic characteristic, byte[] value) {
            if (!active(gatt) || heartRateMeasurement == null || characteristic != heartRateMeasurement) return;
            if (value == null || value.length < 2) return;
            boolean wide = (value[0] & 1) != 0;
            if (wide && value.length < 3) return;
            int bpm = value[1] & 0xff;
            if (wide) bpm |= (value[2] & 0xff) << 8;
            if (bpm <= 0) return;
            if (!receivedReading) {
                receivedReading = true;
                setState(State.STREAMING);
                phase = "receiving readings";
                DiagnosticsLog.recordHeart(context, "Heart-rate readings received");
            }
            onHeartRate(bpm);
            scheduleTimeout(READING_TIMEOUT_MILLIS);
        }

        @Override public synchronized void onCharacteristicRead(BluetoothGatt gatt, BluetoothGattCharacteristic characteristic, int status) {
            if (!active(gatt)) return;
            if (status == BluetoothGatt.GATT_SUCCESS && batteryLevel != null &&
                    characteristic.getUuid().equals(batteryLevel.getUuid()) && characteristic.getValue() != null &&
                    characteristic.getValue().length > 0) {
                onBatteryLevel(characteristic.getValue()[0] & 0xff);
            }
            super.onCharacteristicRead(gatt, characteristic, status);
        }

        @Override public synchronized void run() {
            // A packet can renew the deadline while a queued timeout waits for this lock.
            if (adapter != null && !retrying && android.os.SystemClock.uptimeMillis() >= timeoutAt) {
                failed(receivedReading ? "Heart-rate readings stopped arriving" :
                        "No heart-rate reading arrived before timeout");
            }
        }
    }

	private void onBatteryLevel(int level) {
		if (level <= BATTERY_LEVEL_NOTIFICATION_THRESHOLD) {
			NotificationManager notificationManager = (NotificationManager)context.getSystemService(Context.NOTIFICATION_SERVICE);

			Notification.Builder builder = new Notification.Builder(context)
					.setContentText(context.getString(R.string.bluetooth_heart_battery_level, level));

			Coxswain.initNotification(context, builder, "Hardware");

			notificationManager.notify(R.string.bluetooth_heart_battery_level, builder.build());
		} else {
			Log.i(Coxswain.TAG, "bluetooth heart battery level " + level);
		}
	}
}
