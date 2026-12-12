package svenmeier.coxswain;

import svenmeier.coxswain.gym.Measurement;

/** Turn device counters into continuous totals before the gym subtracts pauses. */
final class RowingCounters {
    private Measurement last = new Measurement();
    private Measurement pending;

    void restart() {
        last = new Measurement();
        pending = null;
    }

    Measurement accept(Measurement sample, Measurement total) {
        if (sample.getDuration() < 0 || sample.getDistance() < 0
                || sample.getStrokes() < 0 || sample.getEnergy() < 0) {
            return null;
        }
        if (backwards(sample, last)) {
            // Repeated notifications (including heartbeats) cannot confirm a reset.
            // A small out-of-order reading must catch up to the last good packet.
            if (pending == null || backwards(sample, pending) || !resetConfirmed(sample)) {
                pending = sample;
                return null;
            }
        }
        Measurement result = new Measurement(sample);
        result.setDuration(total.getDuration() + increment(sample.getDuration(), last.getDuration()));
        result.setDistance(total.getDistance() + increment(sample.getDistance(), last.getDistance()));
        result.setStrokes(total.getStrokes() + increment(sample.getStrokes(), last.getStrokes()));
        result.setEnergy(total.getEnergy() + increment(sample.getEnergy(), last.getEnergy()));
        if (backwards(result, total)) return null; // Counter overflow.
        last = sample;
        pending = null;
        return result;
    }

    private static boolean backwards(Measurement sample, Measurement previous) {
        return sample.getDuration() < previous.getDuration()
                || sample.getDistance() < previous.getDistance()
                || sample.getStrokes() < previous.getStrokes()
                || sample.getEnergy() < previous.getEnergy();
    }

    private boolean resetConfirmed(Measurement sample) {
        boolean restartedCounterAdvanced =
                (sample.getDuration() < last.getDuration() && sample.getDuration() > pending.getDuration())
                || (sample.getDistance() < last.getDistance() && sample.getDistance() > pending.getDistance())
                || (sample.getStrokes() < last.getStrokes() && sample.getStrokes() > pending.getStrokes())
                || (sample.getEnergy() < last.getEnergy() && sample.getEnergy() > pending.getEnergy());
        return restartedCounterAdvanced
                && consistent(sample.getDuration(), pending.getDuration(), last.getDuration())
                && consistent(sample.getDistance(), pending.getDistance(), last.getDistance())
                && consistent(sample.getStrokes(), pending.getStrokes(), last.getStrokes())
                && consistent(sample.getEnergy(), pending.getEnergy(), last.getEnergy());
    }

    private static boolean consistent(int value, int candidate, int previous) {
        return value >= previous || (candidate <= previous / 2 && value <= previous / 2);
    }

    private static int increment(int value, int previous) {
        return value < previous ? value : value - previous;
    }
}
