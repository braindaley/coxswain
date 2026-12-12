package svenmeier.coxswain.gym;

import java.util.ArrayList;
import java.util.List;

/** Recorded cumulative distance, interpolated between samples rather than averaged over the row. */
public final class RaceReplay {
    private final List<Float> times = new ArrayList<>();
    private final List<Float> distances = new ArrayList<>();

    public RaceReplay(Workout workout, List<Snapshot> samples) {
        this(workout, samples, false);
    }

    public RaceReplay(Workout workout, List<Snapshot> samples, boolean rowingOnly) {
        times.add(0f);
        distances.add(0f);
        int duration = Math.max(0, workout.duration.get());
        boolean timed = !samples.isEmpty() && samples.stream().allMatch(s -> s.duration.get() != null && s.duration.get() > 0);
        float restDistance = 0f;
        float previousRaw = 0f;
        for (int i = 0; i < samples.size(); i++) {
            Snapshot sample = samples.get(i);
            float time = timed ? sample.duration.get() : duration * (i + 1f) / samples.size();
            time = Math.min(duration, Math.max(times.get(times.size() - 1), time));
            float raw = Math.max(previousRaw, sample.distance.get());
            if (rowingOnly && sample.difficulty.get() == Difficulty.REST) restDistance += raw - previousRaw;
            previousRaw = raw;
            float distance = Math.max(distances.get(distances.size() - 1), Math.min(workout.distance.get(), raw - restDistance));
            if (time <= 0f) continue;
            if (time == times.get(times.size() - 1)) distances.set(distances.size() - 1, distance);
            else { times.add(time); distances.add(distance); }
        }
        Integer activeSeconds = workout.planActiveSeconds.get();
        Integer activeDistance = workout.planActiveDistance.get();
        boolean hasActiveTotals = activeSeconds != null && activeSeconds > 0 && activeDistance != null;
        float finalDistance = rowingOnly
                ? (hasActiveTotals ? activeDistance : workout.distance.get() - restDistance)
                : workout.distance.get();
        // Legacy snapshots can include recovery metres missing from the saved
        // work total. Never let a final correction make the replay run backwards.
        finalDistance = Math.max(0f, finalDistance);
        for (int i = distances.size() - 1; i > 0 && distances.get(i) > finalDistance; i--) {
            distances.set(i, finalDistance);
        }
        if (duration > times.get(times.size() - 1)) {
            times.add((float) duration); distances.add(finalDistance);
        } else if (duration > 0) distances.set(distances.size() - 1, finalDistance);
    }

    public float distanceAt(float seconds) {
        return interpolate(times, distances, seconds);
    }

    public float timeAtDistance(float meters) {
        return interpolate(distances, times, meters);
    }

    // Find the first crossing, including the start of any flat recovery section.
    // Both lookups run on every live update, even late in a long recording.
    private static float interpolate(List<Float> axis, List<Float> values, float target) {
        if (target <= 0) return 0;
        int low = 1, high = axis.size();
        while (low < high) {
            int mid = low + (high - low) / 2;
            if (axis.get(mid) < target) low = mid + 1;
            else high = mid;
        }
        if (low == axis.size()) return values.get(low - 1);
        float before = axis.get(low - 1);
        float ratio = (target - before) / (axis.get(low) - before);
        return values.get(low - 1) + ratio * (values.get(low) - values.get(low - 1));
    }
}
