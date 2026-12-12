package svenmeier.coxswain.google

import android.content.Context
import android.widget.Toast
import androidx.health.connect.client.HealthConnectClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import svenmeier.coxswain.DiagnosticsLog
import svenmeier.coxswain.Gym
import svenmeier.coxswain.R
import java.util.concurrent.atomic.AtomicBoolean

/** One permission check and one set of workout samples in memory at a time, across activity recreation. */
internal object HealthConnectHistorySync {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val running = AtomicBoolean()

    @JvmStatic fun start(context: Context) {
        val app = context.applicationContext
        fun show(message: String) = Toast.makeText(app, message, Toast.LENGTH_LONG).show()
        if (!running.compareAndSet(false, true)) {
            show(app.getString(R.string.ui_health_sync_running))
            return
        }
        scope.launch {
            try {
                if (HealthConnectClient.getSdkStatus(app) != HealthConnectClient.SDK_AVAILABLE) {
                    show(app.getString(R.string.ui_health_unavailable))
                    return@launch
                }
                val client = HealthConnectClient.getOrCreate(app)
                val granted = client.permissionController.getGrantedPermissions()
                    .intersect(HealthConnectBridge.getWritePermissions())
                if ("android.permission.health.WRITE_EXERCISE" !in granted) {
                    show(app.getString(R.string.ui_health_grant_in_settings))
                    return@launch
                }
                val gym = Gym.instance(app)
                val (pending, emptyMessage) = withContext(Dispatchers.IO) {
                    val workouts = ArrayList(gym.getAllWorkouts().list())
                    val eligible = workouts.filter { it.duration.get() > 0 }
                    val message = when {
                        workouts.isEmpty() -> R.string.ui_health_no_history
                        eligible.isEmpty() -> R.string.ui_health_no_data
                        else -> R.string.ui_health_up_to_date
                    }
                    eligible.filter { HealthConnectExport.needsExport(app, it, granted) } to message
                }
                if (pending.isEmpty()) {
                    show(app.getString(emptyMessage))
                    return@launch
                }
                show(app.resources.getQuantityString(R.plurals.ui_health_syncing_history, pending.size, pending.size))
                val completed = withContext(Dispatchers.IO) {
                    var count = 0
                    for (workout in pending) {
                        try {
                            val missing = granted - HealthConnectExport.exportedPermissions(app, workout)
                            if (missing.isNotEmpty()) {
                                val samples = ArrayList(gym.getSnapshots(workout).list())
                                val records = Workout2HealthConnect().map(workout, samples, missing)
                                // A newly allowed sensor may have no readings in this workout.
                                if (records.isNotEmpty()) client.insertRecords(records)
                                HealthConnectExport.markExported(app, workout, missing)
                            }
                            count++
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (error: Exception) {
                            DiagnosticsLog.record(app, "Health Connect history sync failed: ${error.message}")
                            if (error is SecurityException) break
                        }
                    }
                    count
                }
                show(app.getString(R.string.ui_health_sync_summary, completed, pending.size - completed))
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                DiagnosticsLog.record(app, "Health Connect history sync failed: ${error.message}")
                show(app.getString(R.string.healthconnect_export_failed))
            } finally {
                running.set(false)
            }
        }
    }
}
