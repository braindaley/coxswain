package svenmeier.coxswain;

import android.content.Context;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.util.List;

import propoid.db.Repository;
import svenmeier.coxswain.gym.Difficulty;
import svenmeier.coxswain.gym.Measurement;
import svenmeier.coxswain.gym.Program;
import svenmeier.coxswain.gym.Segment;
import svenmeier.coxswain.gym.Snapshot;
import svenmeier.coxswain.gym.Workout;
import svenmeier.coxswain.gym.WorkoutStatus;

import static org.junit.Assert.assertEquals;
import static svenmeier.coxswain.compose.workout.LiveRaceComparisonKt.liveRaceComparison;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.assertNotNull;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 34)
public class GymProgressTest {

    private Context context;
    private Gym gym;

    @Before
    public void setUp() throws Exception {
        context = RuntimeEnvironment.getApplication();
        context.deleteDatabase("gym");

        Constructor<Gym> constructor = Gym.class.getDeclaredConstructor(Context.class);
        constructor.setAccessible(true);
        gym = constructor.newInstance(context);
        gym.initialize();
    }

    @After
    public void tearDown() throws Exception {
        if (gym != null) {
            Field repositoryField = Gym.class.getDeclaredField("repository");
            repositoryField.setAccessible(true);
            ((Repository) repositoryField.get(gym)).close();
        }
        context.deleteDatabase("gym");
    }

    @Test
    public void distanceRaceScoresAtTargetRatherThanOvershootSample() {
        Program program = Program.meters("Boundary", 100, Difficulty.HARD);
        gym.mergeProgram(program);
        gym.select(program);
        gym.onMeasured(measurement(9, 90, 24));
        gym.onMeasured(measurement(10, 110, 24));
        Workout best = gym.complete();
        assertEquals(9.5f, gym.resultSeconds(best, program), .001f);
        gym.race(program, best);
        gym.onMeasured(measurement(10, 100, 24));
        Workout result = gym.complete();
        assertEquals(svenmeier.coxswain.gym.RaceOutcome.LOST, result.raceOutcome.get());
        assertEquals(-500, result.raceMargin.get().intValue());
    }

    @Test
    public void timedRaceScoresMetersAtRequestedTime() {
        Program program = Program.minutes("Boundary time", 1, Difficulty.MEDIUM);
        gym.mergeProgram(program);
        gym.select(program);
        gym.onMeasured(measurement(58, 580, 24));
        gym.onMeasured(measurement(62, 620, 24));
        Workout best = gym.complete();
        assertEquals(600, gym.activeDistance(best));
        gym.race(program, best);
        gym.onMeasured(measurement(60, 610, 24));
        Workout result = gym.complete();
        assertEquals(svenmeier.coxswain.gym.RaceOutcome.WON, result.raceOutcome.get());
        assertEquals(10, result.raceMargin.get().intValue());
    }

    @Test
    public void healthSyncMarkersSurviveBackupRestore() {
        context.getSharedPreferences("health_connect_exports", Context.MODE_PRIVATE).edit().putBoolean("1700000000000", true).commit();
        String backup = gym.createBackup();
        context.getSharedPreferences("health_connect_exports", Context.MODE_PRIVATE).edit().clear().commit();
        gym.restoreBackup(backup);
        assertTrue(context.getSharedPreferences("health_connect_exports", Context.MODE_PRIVATE).getBoolean("1700000000000", false));
    }

    @Test
    public void interruptedWorkoutIsRecoveredIntoHistory() throws Exception {
        gym.startFreeRow();
        gym.onMeasured(measurement(30, 99, 24));
        gym.onMeasured(measurement(30, 100, 24));
        gym.onMeasured(measurement(29, 150, 24));
        Field field = Gym.class.getDeclaredField("repository");
        field.setAccessible(true);
        ((Repository) field.get(gym)).close();
        Constructor<Gym> constructor = Gym.class.getDeclaredConstructor(Context.class);
        constructor.setAccessible(true);
        gym = constructor.newInstance(context);
        gym.initialize();
        Workout recovered = gym.getAllWorkouts().list().get(0);
        assertEquals(WorkoutStatus.ENDED_EARLY, recovered.status.get());
        assertEquals(100, recovered.distance.get().intValue());
        assertFalse(gym.hasActiveSession());
        assertTrue(gym.createBackup().contains("ENDED_EARLY"));
    }

    @Test
    public void interruptedRecoveryUsesLatestSampleOrPersistedPausesWithoutCountingDowntime() throws Exception {
        long start = System.currentTimeMillis() - 3600_000L;
        Field field = Gym.class.getDeclaredField("repository");
        field.setAccessible(true);
        Repository repository = (Repository) field.get(gym);
        for (int scenario = 0; scenario < 3; scenario++) {
            Workout workout = new Workout(null);
            workout.start.set(start + scenario * 1000L);
            workout.duration.set(120);
            workout.pausedDuration.set(60);
            workout.status.set(WorkoutStatus.ACTIVE);
            gym.mergeWorkout(workout);
            Snapshot sample = new Snapshot();
            sample.workout.set(workout);
            sample.recordedAt.set(scenario == 0 ? workout.start.get() + 200_000L
                    : scenario == 1 ? 0L : System.currentTimeMillis() + 3600_000L);
            repository.insert(sample);
        }
        repository.close();
        Constructor<Gym> constructor = Gym.class.getDeclaredConstructor(Context.class);
        constructor.setAccessible(true);
        gym = constructor.newInstance(context);
        gym.initialize();
        for (Workout recovered : gym.getAllWorkouts().list()) {
            int scenario = (int) ((recovered.start.get() - start) / 1000L);
            assertEquals(recovered.start.get() + (scenario == 0 ? 200_000L : 180_000L),
                    recovered.completed.get().longValue());
            assertEquals(WorkoutStatus.ENDED_EARLY, recovered.status.get());
            assertEquals(120, recovered.duration.get().intValue());
            assertEquals(60, recovered.pausedDuration.get().intValue());
        }
        assertEquals(3, gym.getAllWorkouts().count());
    }

    @Test
    public void finishedTargetCannotAccumulateMoreRaceMeters() {
        Program program = Program.minutes("Timed", 1, Difficulty.MEDIUM);
        gym.select(program);
        gym.onMeasured(measurement(60, 1000, 24));
        gym.onMeasured(measurement(90, 2000, 24));
        Workout result = gym.endEarly();
        assertEquals(1000, result.distance.get().intValue());
        assertEquals(60, result.duration.get().intValue());
    }

    @Test
    public void sameSecondBoundariesKeepRecordedWorkTotalsConsistent() {
        Program program = new Program("Exact boundaries");
        program.getSegment(0).setDistance(100);
        program.addSegment(new Segment(Difficulty.REST).setDuration(10));
        program.addSegment(new Segment(Difficulty.MEDIUM).setDistance(100));
        gym.select(program);
        gym.onMeasured(measurement(10, 99, 24));
        gym.onMeasured(measurement(10, 102, 24)); // Work ends in the same recorded second.
        gym.onMeasured(measurement(20, 122, 24));
        gym.onMeasured(measurement(30, 221, 24));
        gym.onMeasured(measurement(30, 222, 24)); // Final counters must also be recorded.
        Workout result = gym.complete();
        List<Snapshot> snapshots = new java.util.ArrayList<>(gym.getSnapshots(result).list());
        WorkoutStatistics statistics = new WorkoutStatistics(result, snapshots);
        Workout copy = new Workout();
        copy.duration.set(result.duration.get());
        copy.distance.set(result.distance.get());
        copy.strokes.set(result.strokes.get());
        WorkoutStatistics fromSamples = new WorkoutStatistics(copy, snapshots);
        assertEquals(statistics.getWorkMeters(), fromSamples.getWorkMeters());
        assertEquals(Integer.valueOf(200), fromSamples.getWorkMeters());
        assertEquals(Integer.valueOf(20), fromSamples.getWorkSeconds());
        WorkoutChartData chart = new WorkoutChartData(result, statistics);
        int workMeters = chart.getPhases().stream().filter(p -> p.getDifficulty() != Difficulty.REST)
                .mapToInt(p -> chart.intervalResult(p).getMeters()).sum();
        assertEquals(200, workMeters);
    }

    @Test
    public void lateIntervalFinishKeepsAveragesInsideWorkBoundaries() {
        Program program = new Program("Delayed intervals");
        program.getSegment(0).setDuration(10);
        program.addSegment(new Segment(Difficulty.REST).setDuration(10));
        program.addSegment(new Segment(Difficulty.MEDIUM).setDuration(10));
        gym.select(program);
        gym.onMeasured(measurement(10, 100, 24));
        gym.onMeasured(measurement(20, 120, 24));
        gym.onMeasured(measurement(28, 200, 24));
        gym.onMeasured(measurement(34, 260, 24));
        assertEquals(30, gym.getMeasurement().getDuration());
        assertEquals(20, gym.getPlanActiveSeconds());
        assertEquals(200, gym.getPlanLiveDistance());
        Workout result = gym.complete();
        assertEquals(30, result.duration.get().intValue());
        assertEquals(220, result.distance.get().intValue());
        WorkoutStatistics statistics = new WorkoutStatistics(result, gym.getSnapshots(result).list());
        assertEquals(20, statistics.getWorkSeconds().intValue());
        assertEquals(200, statistics.getWorkMeters().intValue());
        assertEquals(Integer.valueOf(50), statistics.getAverageSplit());
    }

    @Test
    public void timedIntervalRaceIgnoresRestMeters() {
        Program program = new Program("Rest race");
        program.getSegment(0).setDuration(10);
        program.addSegment(new Segment(Difficulty.REST).setDuration(10));
        program.addSegment(new Segment(Difficulty.MEDIUM).setDuration(10));
        gym.mergeProgram(program);
        gym.select(program);
        gym.onMeasured(measurement(10, 100, 24));
        gym.onMeasured(measurement(20, 200, 24));
        gym.onMeasured(measurement(30, 300, 24));
        Workout best = gym.complete();
        gym.race(program, best);
        gym.onMeasured(measurement(10, 100, 24));
        gym.onMeasured(measurement(20, 100, 0));
        assertEquals(100f, gym.getPaceDistanceAt(20), .001f);
        gym.onMeasured(measurement(30, 200, 24));
        Workout result = gym.complete();
        assertEquals(200, gym.activeDistance(best));
        assertEquals(svenmeier.coxswain.gym.RaceOutcome.TIED, result.raceOutcome.get());
    }

    @Test
    public void racePreferencesStayIndependentAndPortableForIdenticalCopies() throws Exception {
        Program first = Program.meters("Same", 1000, Difficulty.MEDIUM);
        gym.mergeProgram(first);
        Program second = gym.duplicateProgram(first, "Same");
        gym.setRacePreferred(first, true);
        gym.setRacePreferred(second, false);
        assertTrue(gym.isRacePreferred(first));
        assertFalse(gym.isRacePreferred(second));
        Program detached = svenmeier.coxswain.gym.WorkoutDefinition.thaw(svenmeier.coxswain.gym.WorkoutDefinition.freeze(second));
        assertFalse(gym.isRacePreferred(detached));
        String backup = gym.createBackup();
        gym.delete(first); gym.delete(second);
        gym.restoreBackup(backup);
        assertTrue(gym.isRacePreferred(gym.resolveSavedProgram(first)));
        assertFalse(gym.isRacePreferred(gym.resolveSavedProgram(detached)));
    }

    @Test
    public void failedRestoreRollsBackAndRetryRestoresSnapshots() throws Exception {
        Program program = Program.meters("Atomic", 1000, Difficulty.HARD);
        gym.mergeProgram(program);
        Workout row = finish(program, measurement(100, 1000, 24));
        String valid = gym.createBackup();
        gym.delete(row); gym.delete(program);
        long programs = gym.getPrograms().count();
        org.json.JSONObject invalid = new org.json.JSONObject(valid);
        invalid.getJSONArray("workouts").getJSONObject(0).put("goalType", "INVALID");
        try { gym.restoreBackup(invalid.toString()); org.junit.Assert.fail("Must reject corrupt backup"); }
        catch (IllegalArgumentException expected) { }
        assertEquals(programs, gym.getPrograms().count());
        assertEquals(0, gym.getAllWorkouts().count());
        gym.restoreBackup(valid);
        assertEquals(1, gym.getAllWorkouts().count());
        assertTrue(gym.getSnapshots(gym.getAllWorkouts().list().get(0)).count() > 0);
    }

    @Test
    public void structuredBenchmarkSurvivesCompaction() {
        Program program = Program.meters("Old best", 1000, Difficulty.MEDIUM);
        Workout row = finish(program, measurement(100, 1000, 24));
        row.start.set(1L); gym.mergeWorkout(row);
        gym.compact(10);
        assertTrue(gym.getSnapshots(row).count() > 0);
    }

    @Test
    public void backwardsPacketCannotPartiallyUpdateOrDiscardWorkout() {
        gym.startFreeRow();
        gym.onMeasured(measurement(30, 100, 24));
        Workout row = gym.current;
        long count = gym.getSnapshots(row).count();
        assertEquals(Event.REJECTED, gym.onMeasured(measurement(29, 150, 24)));
        assertEquals(100, row.distance.get().intValue());
        assertEquals(100, gym.getMeasurement().getDistance());
        assertEquals(count, gym.getSnapshots(row).count());
        assertEquals(Event.REJECTED, gym.onMeasured(measurement(0, 0, 0)));
        assertEquals(Event.REJECTED, gym.onMeasured(measurement(0, 0, 0)));
        gym.onMeasured(measurement(31, 104, 24));
        assertEquals(104, gym.complete().distance.get().intValue());
    }

    @Test
    public void changingClockAloneCannotConfirmMissingDistanceAsReset() {
        gym.startFreeRow();
        gym.onMeasured(measurement(30, 100, 24));
        gym.onMeasured(measurement(31, 0, 24));
        gym.onMeasured(measurement(32, 0, 24));
        gym.onMeasured(measurement(33, 110, 24));
        assertEquals(110, gym.complete().distance.get().intValue());
    }

    @Test
    public void confirmedResetContinuesTheSameIntervalAndKeepsCounters() {
        gym.select(Program.meters("200 m", 200, Difficulty.EASY));
        Measurement before = measurement(30, 100, 24);
        before.setEnergy(12);
        before.setStrokes(13);
        gym.onMeasured(before);
        Workout row = gym.current;
        gym.onMeasured(measurement(0, 0, 0));
        Measurement after = measurement(2, 7, 24);
        after.setStrokes(1);
        after.setEnergy(1);
        gym.onMeasured(after);
        assertEquals(107, gym.progress.achieved());
        assertEquals(32, gym.getMeasurement().getDuration());
        assertEquals(14, gym.getMeasurement().getStrokes());
        assertEquals(13, gym.getMeasurement().getEnergy());
        after.setDistance(100);
        after.setDuration(30);
        assertEquals(Event.PROGRAM_FINISHED, gym.onMeasured(after));
        assertTrue(row == gym.complete());
        assertEquals(200, row.distance.get().intValue());
    }

    @Test
    public void pausedResetAndReconnectExcludeAllPausedMovement() {
        gym.startFreeRow();
        gym.onMeasured(measurement(30, 100, 24));
        gym.pause();
        gym.onMeasured(measurement(35, 115, 24));
        gym.onMeasured(measurement(0, 0, 0));
        gym.onMeasured(measurement(3, 12, 24));
        gym.connectionLost();
        gym.connectionRestarted();
        gym.onMeasured(measurement(2, 5, 24));
        gym.resume();
        gym.onMeasured(measurement(5, 15, 24));
        Workout result = gym.complete();
        assertEquals(33, result.duration.get().intValue());
        assertEquals(110, result.distance.get().intValue());
        assertEquals(10, result.pausedDuration.get().intValue());
    }

    @Test
    public void reconnectRebasesResetCountersWithoutDiscardingWorkout() {
        gym.startFreeRow();
        gym.onMeasured(measurement(30, 100, 24));
        gym.connectionLost();
        gym.connectionRestarted();
        gym.onMeasured(measurement(0, 0, 0));
        gym.resume();
        gym.onMeasured(measurement(10, 40, 24));
        Workout result = gym.complete();
        assertEquals(40, result.duration.get().intValue());
        assertEquals(140, result.distance.get().intValue());
    }

    @Test
    public void incompleteDistanceRaceHasNoWinningOutcome() {
        Program program = Program.meters("Race", 100, Difficulty.HARD);
        gym.mergeProgram(program);
        finish(program, measurement(30, 100, 24));
        gym.setRacePreferred(program, true);
        gym.startPreferredProgram(program);
        gym.onMeasured(measurement(10, 20, 24));
        Workout result = gym.endEarly();
        assertEquals(svenmeier.coxswain.gym.RaceOutcome.NONE, result.raceOutcome.get());
        assertEquals(0, result.raceMargin.get().intValue());
    }

    @Test
    public void progressUsesValuesRelativeToSegmentStart() {
        Segment segment = new Segment(Difficulty.HARD).setDistance(1000).setStrokeRate(24);
        Measurement start = measurement(20, 100, 20);
        gym.onMeasured(start);
        Gym.Progress progress = gym.new Progress(segment, start);
        gym.progress = progress;

        gym.onMeasured(measurement(80, 350, 23));
        assertEquals(250, progress.achieved());
        assertEquals(0.25f, progress.completion(), 0.001f);
        assertFalse(progress.inLimit());

        gym.onMeasured(measurement(260, 1200, 24));
        assertEquals(1.0f, progress.completion(), 0.001f);
        assertTrue(progress.inLimit());
    }

    @Test
    public void transitionsAcrossDistanceAndDurationSegments() {
        Program program = new Program("Mixed");
        program.getSegments().clear();
        program.addSegment(new Segment(Difficulty.HARD).setDistance(100));
        program.addSegment(new Segment(Difficulty.REST).setDuration(10));
        gym.select(program);

        assertEquals(Event.PROGRAM_START, gym.onMeasured(measurement(1, 10, 24)));
        assertEquals(Event.SEGMENT_CHANGED, gym.onMeasured(measurement(5, 100, 24)));
        assertEquals(Event.PROGRAM_FINISHED, gym.onMeasured(measurement(15, 110, 24)));
        assertEquals(15, gym.current.duration.get().intValue());
        assertEquals(110, gym.current.distance.get().intValue());
    }

    @Test
    public void freeRowFinalizesIntoHistory() {
        gym.startFreeRow();
        gym.onMeasured(measurement(30, 125, 24));

        Workout finished = gym.endEarly();

        assertEquals(WorkoutStatus.COMPLETED, finished.status.get());
        assertTrue(finished.completed.get() > 0);
        assertFalse(gym.hasActiveSession());
        assertEquals(1, gym.getWorkouts().count());
    }

    @Test
    public void pausedMeasurementsDoNotAdvanceWorkoutOrSnapshots() {
        gym.startFreeRow();
        gym.onMeasured(measurement(10, 100, 24));
        Workout workout = gym.current;

        gym.pause();
        gym.onMeasured(measurement(20, 200, 24));
        assertEquals(10, workout.duration.get().intValue());
        assertEquals(100, workout.distance.get().intValue());

        gym.resume();
        gym.onMeasured(measurement(25, 250, 24));
        assertEquals(15, workout.duration.get().intValue());
        assertEquals(150, workout.distance.get().intValue());
        assertEquals(10, workout.pausedDuration.get().intValue());
        assertEquals(15, gym.getSnapshots(workout).count());
    }

    @Test
    public void pausedMeasurementsDoNotAdvanceTargetProgress() {
        gym.select(Program.meters("200 m", 200, Difficulty.EASY));
        gym.onMeasured(measurement(5, 50, 24));
        assertEquals(50, gym.progress.achieved());

        gym.pause();
        gym.onMeasured(measurement(10, 150, 24));
        assertEquals(50, gym.progress.achieved());

        gym.resume();
        gym.onMeasured(measurement(15, 200, 24));
        assertEquals(100, gym.progress.achieved());
        assertEquals(0.5f, gym.progress.completion(), 0.001f);
    }

    @Test
    public void connectionLossPausesAndPreservesActiveWorkout() {
        gym.startFreeRow();
        gym.connected = true;
        gym.connectedRowerName = "Test rower";
        gym.onMeasured(measurement(10, 100, 24));
        Workout workout = gym.current;

        gym.connectionLost();

        assertTrue(gym.hasActiveSession());
        assertTrue(gym.isPaused());
        assertFalse(gym.connected);
        assertEquals(null, gym.connectedRowerName);
        assertEquals(WorkoutStatus.ACTIVE, workout.status.get());
        assertEquals(0, gym.getWorkouts().count());

        gym.onMeasured(measurement(20, 200, 24));
        assertEquals(10, workout.duration.get().intValue());
        assertEquals(100, workout.distance.get().intValue());
    }

    @Test
    public void connectionLossKeepsPausedWorkoutPaused() {
        gym.startFreeRow();
        gym.onMeasured(measurement(10, 100, 24));
        Workout workout = gym.current;
        gym.pause();

        gym.connectionLost();

        assertTrue(gym.hasActiveSession());
        assertTrue(gym.isPaused());
        assertEquals(WorkoutStatus.ACTIVE, workout.status.get());
        assertEquals(0, gym.getWorkouts().count());
    }

    @Test
    public void backupRestorePreservesProgramsResultsSnapshotsAndPreferences() {
        Program program = Program.meters("Backup 1K", 1000, Difficulty.HARD);
        gym.mergeProgram(program);
        gym.select(program);
        gym.onMeasured(measurement(12, 1000, 26));
        Workout workout = gym.complete();
        long start = workout.start.get();
        androidx.preference.PreferenceManager.getDefaultSharedPreferences(context).edit().putBoolean("backup_test", true).commit();

        String backup = gym.createBackup();
        gym.delete(workout);
        gym.delete(program);
        androidx.preference.PreferenceManager.getDefaultSharedPreferences(context).edit().putBoolean("backup_test", false).commit();

        gym.restoreBackup(backup);

        Workout restored = gym.getWorkouts().list().stream().filter(value -> value.start.get() == start).findFirst().orElse(null);
        assertNotNull(restored);
        assertEquals("Backup 1K", restored.programName("Missing"));
        assertEquals(1000, restored.distance.get().intValue());
        assertTrue(gym.getSnapshots(restored).count() > 0);
        assertTrue(androidx.preference.PreferenceManager.getDefaultSharedPreferences(context).getBoolean("backup_test", false));
        Program restoredProgram = gym.getPrograms().list().stream().filter(value -> "Backup 1K".equals(value.name.get())).findFirst().orElse(null);
        assertNotNull(restoredProgram);
        assertTrue(gym.hasWorkoutHistory(restoredProgram));
    }

    @Test
    public void everyFinalizationPathClearsTheActiveSession() {
        gym.startFreeRow();
        gym.onMeasured(measurement(5, 20, 20));
        assertNotNull(gym.endEarly());
        assertFalse(gym.hasActiveSession());

        gym.select(Program.meters("Finish", 20, Difficulty.EASY));
        gym.onMeasured(measurement(5, 20, 20));
        assertNotNull(gym.complete());
        assertFalse(gym.hasActiveSession());

        gym.startFreeRow();
        gym.onMeasured(measurement(5, 20, 20));
        assertNotNull(gym.discard());
        assertFalse(gym.hasActiveSession());
        assertEquals(2, gym.getWorkouts().count());
    }

    @Test
    public void deletingWorkoutDeletesSnapshotsButPreservesProgram() {
        Program program = Program.meters("Keep source", 100, Difficulty.EASY);
        gym.mergeProgram(program);
        gym.select(program);
        gym.onMeasured(measurement(10, 100, 22));
        Workout workout = gym.complete();
        assertTrue(gym.getSnapshots(workout).count() > 0);

        gym.delete(workout);

        assertEquals(0, gym.getSnapshots(workout).count());
        assertTrue(gym.getPrograms().list().stream().anyMatch(value -> "Keep source".equals(value.name.get())));
    }

    @Test
    public void duplicateDeleteAndFinalProgramFallbackRefreshRepository() {
        Program source = gym.getPrograms().list().get(0);
        long originalCount = gym.getPrograms().count();
        Program duplicate = gym.duplicateProgram(source, "A copy");
        assertEquals(originalCount + 1, gym.getPrograms().count());
        gym.delete(duplicate);
        assertEquals(originalCount, gym.getPrograms().count());

        for (Program value : new java.util.ArrayList<>(gym.getPrograms().list())) gym.delete(value);
        assertEquals(1, gym.getPrograms().count());
    }

    @Test
    public void raceCandidatesSelectBestDistanceDurationAndCompletedIntervals() {
        Program distance = Program.meters("Race distance", 100, Difficulty.HARD);
        gym.mergeProgram(distance);
        finish(distance, measurement(30, 100, 24));
        finish(distance, measurement(25, 100, 24));
        assertEquals(25, gym.getRaceCandidates(distance).get(0).duration.get().intValue());

        Program duration = Program.minutes("Race duration", 1, Difficulty.HARD);
        gym.mergeProgram(duration);
        finish(duration, measurement(60, 1000, 24));
        finish(duration, measurement(60, 1100, 24));
        assertEquals(1100, gym.getRaceCandidates(duration).get(0).distance.get().intValue());

        Program intervals = new Program("Race intervals");
        intervals.getSegments().clear();
        intervals.addSegment(new Segment(Difficulty.HARD).setDistance(10));
        intervals.addSegment(new Segment(Difficulty.REST).setDuration(5));
        intervals.addSegment(new Segment(Difficulty.HARD).setDistance(10));
        gym.mergeProgram(intervals);
        gym.select(intervals);
        gym.onMeasured(measurement(1, 10, 24));
        gym.onMeasured(measurement(6, 10, 20));
        gym.onMeasured(measurement(7, 20, 24));
        Workout completed = gym.complete();
        gym.select(intervals);
        gym.onMeasured(measurement(1, 5, 24));
        gym.endEarly();
        List<Workout> candidates = gym.getRaceCandidates(intervals);
        assertEquals(1, candidates.size());
        assertEquals(completed.start.get(), candidates.get(0).start.get());
    }

    @Test
    public void preferredRaceStartHonorsSavedToggleAndRequiresCompletedBenchmark() {
        Program program = Program.meters("Saved race", 100, Difficulty.HARD);
        gym.mergeProgram(program);
        gym.setRacePreferred(program, true);
        gym.startPreferredProgram(program);
        assertTrue(gym.pace == null);
        gym.onMeasured(measurement(20, 50, 24));
        gym.endEarly();
        gym.startPreferredProgram(program);
        assertTrue(gym.pace == null);
        Workout best = finish(program, measurement(30, 100, 24));
        gym.startPreferredProgram(program);
        assertNotNull(gym.pace);
        assertEquals(best.start.get(), gym.pace.start.get());
        gym.setRacePreferred(program, false);
        gym.startPreferredProgram(program);
        assertTrue(gym.pace == null);
        assertFalse(gym.isRacePreferred(program));
    }

    @Test
    public void timedIntervalRaceUsesDistanceForBestAndOutcome() {
        Program program = new Program("Timed intervals");
        program.getSegment(0).setDuration(10);
        program.addSegment(new Segment(Difficulty.REST).setDuration(5));
        program.addSegment(new Segment(Difficulty.HARD).setDuration(10));
        gym.mergeProgram(program);
        gym.select(program);
        gym.onMeasured(measurement(10, 100, 24));
        gym.onMeasured(measurement(15, 100, 0));
        gym.onMeasured(measurement(25, 200, 24));
        Workout baseline = gym.complete();
        gym.race(program, baseline);
        assertEquals(50f, gym.getPaceDistanceAt(5), .001f);
        assertEquals(100f, gym.getPaceDistanceAt(12), .001f);
        assertEquals(100f, gym.getPaceDistanceAt(15), .001f);
        gym.onMeasured(measurement(10, 250, 24));
        gym.onMeasured(measurement(15, 250, 0));
        gym.onMeasured(measurement(25, 500, 24));
        Workout result = gym.complete();
        assertEquals(svenmeier.coxswain.gym.RaceOutcome.WON, result.raceOutcome.get());
        assertEquals(300, result.raceMargin.get().intValue());
        assertEquals(result.start.get(), gym.getRaceCandidates(program).get(0).start.get());
    }

    private Workout finish(Program program, Measurement measurement) {
        gym.select(program);
        gym.onMeasured(measurement);
        return gym.complete();
    }

    @Test
    public void backupMergesMetricMarkersWithoutReplacingLocalDevices() throws Exception {
        android.content.SharedPreferences prefs = androidx.preference.PreferenceManager.getDefaultSharedPreferences(context);
        android.content.SharedPreferences sync = context.getSharedPreferences("health_connect_exports", Context.MODE_PRIVATE);
        String heart = context.getString(R.string.preference_bluetooth_heart_device);
        String rower = context.getString(R.string.preference_bluetooth_rower_device);
        String exercise = "android.permission.health.WRITE_EXERCISE";
        String power = "android.permission.health.WRITE_POWER";
        String marker = "permissions:123";
        prefs.edit().putString(heart, "old-watch").putString(rower, "old-rower").commit();
        sync.edit().putStringSet(marker, java.util.Set.of(exercise)).commit();
        org.json.JSONObject backup = new org.json.JSONObject(gym.createBackup());
        assertFalse(backup.getJSONObject("preferences").has(heart));
        assertFalse(backup.getJSONObject("preferences").has(rower));
        backup.getJSONObject("preferences").put(heart, "old-watch").put(rower, "old-rower");
        prefs.edit().putString(heart, "local-watch").putString(rower, "local-rower").commit();
        sync.edit().putStringSet(marker, java.util.Set.of(power)).commit();
        gym.restoreBackup(backup.toString());
        assertEquals("local-watch", prefs.getString(heart, null));
        assertEquals("local-rower", prefs.getString(rower, null));
        assertEquals(java.util.Set.of(exercise, power), sync.getStringSet(marker, null));
        backup.getJSONObject("healthConnectPermissions").getJSONArray("123").put("unknown");
        try {
            gym.restoreBackup(backup.toString());
            org.junit.Assert.fail("Invalid permission must be rejected");
        } catch (IllegalArgumentException expected) {
            assertEquals(java.util.Set.of(exercise, power), sync.getStringSet(marker, null));
        }
    }

    @Test
    public void delayedPacketCrossesWorkAndRestWithoutMovingTheNextStart() {
        Program p = Program.meters("Delayed", 100, Difficulty.MEDIUM);
        p.addSegment(new Segment(Difficulty.REST).setDuration(10));
        p.addSegment(new Segment(Difficulty.HARD).setDistance(100));
        gym.select(p);
        gym.onMeasured(measurement(45, 225, 24));
        assertEquals(30, gym.progress.getStartMeasurement().getDuration());
        assertEquals(150, gym.progress.getStartMeasurement().getDistance());
        assertEquals(175, gym.getPlanLiveDistance());
        gym.onMeasured(measurement(52, 260, 24));
        Workout result = gym.complete();
        assertEquals(50, (int) result.duration.get());
        assertEquals(200, (int) result.planActiveDistance.get());
        assertEquals(40, (int) result.planActiveSeconds.get());
    }

    @Test
    public void raceGapsWaitForComparableWorkWithoutMovingTheRestClock() {
        Program p = Program.meters("Independent clocks", 500, Difficulty.HARD);
        p.addSegment(new Segment(Difficulty.REST).setDuration(120));
        p.addSegment(new Segment(Difficulty.HARD).setDistance(500));
        gym.select(p);
        gym.onMeasured(measurement(120, 500, 24));
        gym.onMeasured(measurement(240, 520, 0));
        gym.onMeasured(measurement(360, 1020, 24));
        gym.race(p, gym.complete());
        org.junit.Assert.assertNull(liveRaceComparison(gym).getSeconds());
        gym.onMeasured(measurement(150, 480, 24));
        assertEquals("Resting", liveRaceComparison(gym).getSavedState());
        org.junit.Assert.assertNull(liveRaceComparison(gym).getMeters());
        org.junit.Assert.assertNull(liveRaceComparison(gym).getSeconds());
        gym.onMeasured(measurement(160, 500, 24));
        gym.onMeasured(measurement(245, 505, 0));
        assertEquals("Row 2", liveRaceComparison(gym).getSavedState());
        assertEquals(85, gym.progress.achieved());
        org.junit.Assert.assertNull(liveRaceComparison(gym).getSeconds());
        gym.onMeasured(measurement(280, 510, 0));
        org.junit.Assert.assertNull(liveRaceComparison(gym).getSeconds());
        gym.onMeasured(measurement(300, 590, 24));
        assertEquals(Integer.valueOf(-170), liveRaceComparison(gym).getMeters());
        assertEquals(Integer.valueOf(41), liveRaceComparison(gym).getSeconds());
        gym.onMeasured(measurement(400, 1010, 24));
        assertEquals(Integer.valueOf(-40000), gym.complete().raceMargin.get());
    }

    private Measurement measurement(int duration, int distance, int strokeRate) {
        Measurement measurement = new Measurement();
        measurement.setDuration(duration);
        measurement.setDistance(distance);
        measurement.setStrokeRate(strokeRate);
        return measurement;
    }
}
