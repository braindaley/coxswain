package svenmeier.coxswain;

import android.content.Context;
import android.os.Handler;
import android.util.Log;

import java.lang.reflect.Constructor;

import propoid.util.content.Preference;
import svenmeier.coxswain.gym.Measurement;


/**
 */
public class Heart {

	private final Handler handler = new Handler();
    private boolean stopped;

    public enum State { UNTRACKED, CONNECTING, RETRYING, RECONNECTING, READY_TO_RETRY, STREAMING }

    private volatile int lastPulse;

    public final int getLastPulse() {
        return lastPulse;
    }

    private volatile State state = State.UNTRACKED;

    public final State getState() {
        return state;
    }

    protected final synchronized void setState(State next) {
        if (stopped || state == next) return;
        state = next;
        handler.post(() -> callback.onHeartStateChanged(this));
    }
	
	protected final Context context;

	private final Measurement measurement;

	protected final Callback callback;

	public Heart(Context context, Measurement measurement, Callback callback) {
		this.context = context;
		this.measurement = measurement;
		this.callback = callback;
	}

	public void destroy() {
	}

	public final void stop() {
        synchronized (this) {
            stopped = true;
            handler.removeCallbacksAndMessages(null);
        }
        destroy();
    }

    protected synchronized void onHeartRate(int heartRate) {
        if (stopped) return;
        lastPulse = heartRate;
        measurement.setPulse(heartRate);

		handler.post(new Runnable() {
			@Override
			public void run() {
				callback.onMeasurement(measurement);
			}
		});
	}

	public static Heart create(Context context, Measurement measurement, Callback callback) {
		Preference<String> sensors = Preference.getString(context, R.string.preference_hardware_heart_sensor);

		String name = sensors.get();
		try {
			Constructor<?> constructor = Class.forName(name).getConstructor(Context.class, Measurement.class, Callback.class);
			return (Heart) constructor.newInstance(context, measurement, callback);
		} catch (Exception ex) {
			Log.e(Coxswain.TAG, "cannot create sensor " + name);
			return new Heart(context, measurement, callback);
		}
	}

	public interface Callback {
		void onMeasurement(Measurement measurement);

        default void onHeartStateChanged(Heart source) {}
	}
}
