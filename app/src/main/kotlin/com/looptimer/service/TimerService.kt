package com.looptimer.service

import android.app.Notification
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.SystemClock
import com.looptimer.data.PresetsRepository
import com.looptimer.data.TimerSnapshot
import com.looptimer.data.TimerStateStore
import com.looptimer.domain.RunState
import com.looptimer.domain.TimerState
import com.looptimer.util.Logger
import kotlin.math.abs
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

/**
 * Owns the running timer.
 *
 * The timer used to live in a composable's `remember`, which meant the countdown died with the UI
 * while a foreground-service notification still claimed it was running. The service now holds the
 * [TimerController] and the UI merely observes [TimerBinder.controller].
 *
 * Phase boundaries are scheduled with `AlarmManager` and the visible countdown is drawn by the
 * notification's own chronometer, so the service does **no** per-second work and does not need to
 * stay in the foreground merely to count. It only enters the foreground while the alarm is actually
 * audible, which is genuine user-visible activity.
 *
 * A run in progress is snapshotted to [TimerStateStore] on every change, so the timer can be
 * re-adopted after the process is killed instead of silently resetting.
 */
class TimerService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private lateinit var controller: TimerController
    private lateinit var alarm: AlarmController
    private lateinit var stateStore: TimerStateStore
    private lateinit var notifier: TimerNotifier
    private var observerJob: Job? = null
    private var isForeground = false

    /** Number of currently bound UI clients. While non-zero the service must not stop itself. */
    private var boundClients = 0

    override fun onCreate() {
        super.onCreate()

        notifier = TimerNotifier(this)
        notifier.createChannels()
        stateStore = TimerStateStore(applicationContext)
        alarm = AlarmController(applicationContext)
        controller = TimerController(
            scope = serviceScope,
            clock = ElapsedClock.SYSTEM,
            scheduler = AlarmManagerDeadlineScheduler(applicationContext),
            // Start from what the user last configured, so the notification and the UI agree
            // even before the activity binds.
            initialConfig = PresetsRepository.getInstance(applicationContext).currentConfig()
        )
        binder.attach(controller)

        // Order matters. The events SharedFlow has no replay, so its collector must be
        // subscribed before restore() runs: an overdue deadline restored from the snapshot emits
        // StartAlarm/PhaseEnded immediately. The state collector, however, must start only AFTER
        // restore(): its initial emission is the controller's pre-restore IDLE state, whose
        // persistence would otherwise clear the very snapshot we are about to read.
        observerJob = serviceScope.launch {
            // Subscribed synchronously (Main.immediate) before restore so a deadline advanced
            // during restore cannot drop its StartAlarm/PhaseEnded event.
            launch { controller.events.collect(::onEvent) }
            restoreRunInProgress()
            // Started after restore so its initial pre-restore IDLE emission cannot persist over
            // (and clear) the snapshot before restore reads it.
            launch {
                combine(controller.state, controller.deadlineElapsedMs) { state, deadline ->
                    state to deadline
                }.collect { (state, deadline) -> onStateChanged(state, deadline) }
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder {
        boundClients += 1
        return binder
    }

    override fun onUnbind(intent: Intent?): Boolean {
        boundClients = (boundClients - 1).coerceAtLeast(0)
        // The last UI client left; if nothing is running there is no reason to stay alive.
        maybeStopWhenIdle()
        return false
    }

    /**
     * Stops the service once it has no work and no UI.
     *
     * A running, paused, awaiting-confirmation or ringing timer keeps the service alive (its
     * AlarmManager deadline and snapshot are what survive process death anyway). Once it is
     * idle/completed, silent and unbound, lingering only wastes the process, so release it.
     */
    private fun maybeStopWhenIdle() {
        if (boundClients > 0 || controller.alarmRinging.value) return
        val state = controller.state.value.runState
        if (state == RunState.IDLE || state == RunState.COMPLETED) {
            stopSelf()
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // A null intent means the system recreated us after the process was killed. The original
        // code fell through `when (intent?.action)` without ever calling startForeground(), which
        // trips ForegroundServiceDidNotStartInTimeException.
        if (intent == null) {
            Logger.w(TAG, "Recreated by system with null intent; re-publishing restored state")
            controller.refresh()
            return START_NOT_STICKY
        }

        when (intent.action) {
            ACTION_START -> controller.start()
            ACTION_PAUSE -> controller.pause()
            ACTION_TOGGLE -> controller.toggle()
            ACTION_SKIP -> controller.skip()
            ACTION_RESET -> controller.reset()
            ACTION_RESTART -> controller.restart()
            ACTION_STOP_ALARM -> controller.stopAlarm()
            ACTION_REFRESH -> controller.refresh()
            // Delivered straight from AlarmManager via getForegroundService. After a process
            // kill the exact-alarm exemption lets the system launch this FGS from the background;
            // we must call startForeground promptly. The type is chosen up front from whether the
            // boundary actually rings (a ringing boundary needs mediaPlayback immediately - a
            // shortService cannot be re-typed later and would time out a long/forever alarm).
            ACTION_DEADLINE_REACHED -> {
                promoteForDeadlineDispatch(controller.config.value.alarm.isEnabled)
                controller.onDeadlineReached()
                // A silent boundary (or a spurious early wake) owes no foreground slot.
                if (!controller.alarmRinging.value) leaveForeground()
            }
            ACTION_SHUTDOWN -> {
                controller.reset()
                stopSelf()
            }
            else -> Logger.w(TAG, "Unknown action: ${intent.action}")
        }

        // A reset / stop-alarm delivered with no UI bound (e.g. from a notification) may leave
        // nothing to do; release the service then. Running/paused/awaiting states keep it alive.
        maybeStopWhenIdle()

        // Not sticky: an empty redelivery carries no timer state, and the AlarmManager deadline
        // plus the persisted snapshot already cover recovery.
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        observerJob?.cancel()
        controller.dispose()
        alarm.release()
        serviceScope.cancel()
        binder.detach()
        super.onDestroy()
    }

    // ------------------------------------------------------------------ restore

    /**
     * Re-adopts a run that was interrupted by process death.
     *
     * Without this the service rebuilt itself from the configuration alone and jumped back to the
     * full duration, while the pending `AlarmManager` wake-up still pointed at the original
     * boundary - so the restored UI disagreed with the alarm that was about to fire.
     */
    private fun restoreRunInProgress() {
        val snapshot = stateStore.load() ?: return

        // elapsedRealtime restarts at zero on boot, so a stored monotonic deadline is only
        // meaningful if the device has not rebooted since it was written.
        if (snapshot.deadlineElapsedMs != null && !isMonotonicClockConsistent(snapshot)) {
            Logger.w(TAG, "Discarding snapshot written before a reboot")
            stateStore.clear()
            return
        }

        runCatching { controller.restore(snapshot.toState(), snapshot.deadlineElapsedMs) }
            .onFailure {
                Logger.w(TAG, "Snapshot could not be applied; starting fresh", it)
                stateStore.clear()
            }
    }

    private fun isMonotonicClockConsistent(snapshot: TimerSnapshot): Boolean {
        val deadlineElapsed = snapshot.deadlineElapsedMs ?: return false
        val deadlineWall = snapshot.deadlineWallClockMs ?: return false
        val impliedWall = System.currentTimeMillis() +
            (deadlineElapsed - SystemClock.elapsedRealtime())
        return abs(impliedWall - deadlineWall) < CLOCK_DRIFT_TOLERANCE_MS
    }

    // ------------------------------------------------------------------ reactions

    private fun onStateChanged(state: TimerState, deadlineElapsedMs: Long?) {
        // Persist first, so a kill immediately after this point still leaves a usable snapshot.
        persist(state, deadlineElapsedMs)

        when (state.runState) {
            RunState.RUNNING, RunState.PAUSED, RunState.AWAITING_CONFIRMATION ->
                notify(TimerNotifications.ID_ONGOING, notifier.ongoing(state, deadlineElapsedMs))
            // Nothing to count: withdraw the notification entirely.
            RunState.IDLE, RunState.COMPLETED -> {
                leaveForeground()
                notificationManager()?.cancel(TimerNotifications.ID_ONGOING)
            }
        }
    }

    private fun persist(state: TimerState, deadlineElapsedMs: Long?) {
        if (state.runState == RunState.IDLE || state.runState == RunState.COMPLETED) {
            stateStore.clear()
            return
        }
        stateStore.save(
            TimerSnapshot.of(
                state = state,
                deadlineElapsedMs = deadlineElapsedMs,
                nowElapsedMs = SystemClock.elapsedRealtime(),
                nowWallClockMs = System.currentTimeMillis()
            )
        )
    }

    private fun onEvent(event: TimerEvent) {
        when (event) {
            is TimerEvent.StartAlarm -> {
                // Audible output is user-visible work, so it justifies a foreground slot.
                enterForegroundForAlarm()
                alarm.start(event.setting)
            }
            is TimerEvent.StopAlarm -> {
                alarm.stop()
                leaveForeground()
                // A fixed-duration alarm finishing at completion, with no UI open, is the end.
                maybeStopWhenIdle()
            }
            is TimerEvent.PhaseEnded ->
                notify(TimerNotifications.ID_PHASE_END, notifier.phaseEnd(event))
        }
    }

    // ------------------------------------------------------------------ plumbing

    private fun notify(id: Int, notification: Notification) {
        try {
            notificationManager()?.notify(id, notification)
        } catch (e: SecurityException) {
            Logger.w(TAG, "Notification permission not granted", e)
        }
    }

    private fun notificationManager(): NotificationManager? =
        getSystemService(NotificationManager::class.java)

    private fun enterForegroundForAlarm() {
        if (isForeground) return
        val state = controller.state.value
        val notification = notifier.ongoing(state, controller.deadlineElapsedMs.value)
        try {
            // mediaPlayback is claimed only while actually audible. A cold-started deadline that
            // rings is already promoted with this type; this path covers the process-alive case.
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(
                    TimerNotifications.ID_ONGOING,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
                )
            } else {
                startForeground(TimerNotifications.ID_ONGOING, notification)
            }
            isForeground = true
        } catch (e: Exception) {
            // Android 12+ throws ForegroundServiceStartNotAllowedException when started from the
            // background. Degrade to a plain notification rather than crashing.
            Logger.w(TAG, "Could not enter foreground; alarm continues without it", e)
            notify(TimerNotifications.ID_ONGOING, notification)
        }
    }

    /**
     * Satisfies the getForegroundService contract for a deadline alarm that may have cold-started
     * the process from the background (allowed by the exact-alarm exemption).
     *
     * The type is fixed on this first call because a `shortService` cannot be re-typed later while
     * in the background: a ringing boundary is promoted straight to `mediaPlayback` (which is what
     * plays the alarm sound and must outlast the 3-minute short-service cap), while a silent
     * boundary uses `shortService` and the caller releases it immediately afterwards.
     */
    private fun promoteForDeadlineDispatch(rings: Boolean) {
        if (isForeground) return
        val state = controller.state.value
        val notification = notifier.ongoing(state, controller.deadlineElapsedMs.value)
        val type = if (rings) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
        } else {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_SHORT_SERVICE
        }
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(TimerNotifications.ID_ONGOING, notification, type)
            } else {
                startForeground(TimerNotifications.ID_ONGOING, notification)
            }
            isForeground = true
        } catch (e: Exception) {
            // Refused by policy: the transition below still runs and posts a plain notification.
            Logger.w(TAG, "Could not promote for deadline dispatch", e)
            notify(TimerNotifications.ID_ONGOING, notification)
        }
    }

    /**
     * Safety net for a lingering shortService (Android 14+). A silent deadline releases the
     * foreground immediately; this only fires if something kept it alive.
     */
    override fun onTimeout(startId: Int, foregroundServiceType: Int) {
        if (foregroundServiceType and ServiceInfo.FOREGROUND_SERVICE_TYPE_SHORT_SERVICE != 0 &&
            !controller.alarmRinging.value
        ) {
            stopSelf(startId)
        }
        super.onTimeout(startId, foregroundServiceType)
    }

    private fun leaveForeground() {
        if (!isForeground) return
        stopForeground(STOP_FOREGROUND_DETACH)
        isForeground = false
    }

    // ------------------------------------------------------------------ binding

    private val binder = TimerBinder()

    /** Exposes the service-owned controller to the UI. */
    class TimerBinder : android.os.Binder() {
        private val _controller = MutableStateFlow<TimerController?>(null)
        val controller: StateFlow<TimerController?> = _controller.asStateFlow()

        internal fun attach(controller: TimerController) { _controller.value = controller }
        internal fun detach() { _controller.value = null }
    }

    companion object {
        private const val TAG = "TimerService"

        /** Tolerance when checking whether the monotonic clock survived since the snapshot. */
        private const val CLOCK_DRIFT_TOLERANCE_MS = 5_000L

        const val ACTION_START = "com.looptimer.action.START"
        const val ACTION_PAUSE = "com.looptimer.action.PAUSE"
        const val ACTION_TOGGLE = "com.looptimer.action.TOGGLE"
        const val ACTION_SKIP = "com.looptimer.action.SKIP"
        const val ACTION_RESET = "com.looptimer.action.RESET"
        const val ACTION_RESTART = "com.looptimer.action.RESTART"
        const val ACTION_STOP_ALARM = "com.looptimer.action.STOP_ALARM"
        const val ACTION_SHUTDOWN = "com.looptimer.action.SHUTDOWN"
        const val ACTION_REFRESH = "com.looptimer.action.REFRESH"
        const val ACTION_DEADLINE_REACHED = "com.looptimer.action.DEADLINE_REACHED"

        /** Delivers [action] to the service. */
        fun send(context: Context, action: String) {
            try {
                context.startService(
                    Intent(context, TimerService::class.java).setAction(action)
                )
            } catch (e: Exception) {
                Logger.w(TAG, "Could not deliver $action", e)
            }
        }
    }
}
