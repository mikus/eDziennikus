/*
 * Copyright (c) Mikolaj Olszewski 2026-11-23.
 */
package eu.mikus.edziennik.data.api

import android.os.Bundle
import eu.mikus.edziennik.App
import eu.mikus.edziennik.data.api.edziennik.EdziennikTask
import eu.mikus.edziennik.data.api.events.ApiTaskAllFinishedEvent
import eu.mikus.edziennik.data.api.events.ApiTaskErrorEvent
import eu.mikus.edziennik.data.api.events.ApiTaskFinishedEvent
import eu.mikus.edziennik.data.api.events.ApiTaskProgressEvent
import eu.mikus.edziennik.data.api.events.UserActionRequiredEvent
import eu.mikus.edziennik.data.api.events.requests.ServiceCloseRequest
import eu.mikus.edziennik.data.api.events.requests.TaskCancelRequest
import eu.mikus.edziennik.data.api.interfaces.EdziennikCallback
import eu.mikus.edziennik.data.api.models.ApiError
import org.greenrobot.eventbus.EventBus
import org.greenrobot.eventbus.Subscribe
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.android.controller.ServiceController
import org.robolectric.annotation.Config

/**
 * Pins which task's callbacks [ApiService] obeys, and that an enqueue into a closed service is still
 * answered with a terminal event (items 108, 112, 116).
 *
 * Every waiting caller - `bindAndAwait`, the two `setCancelable(false)` wait dialogs, `SyncStatus` -
 * reads these events as statements about the task the service is running. So a task the service has
 * stopped running (dropped as frozen, cancelled, closed) must not be able to post one, and a request
 * the service will never run must still be told the sync is over.
 *
 * Driven by DIRECT calls, never `EventBus.post`, for the reason [ApiServiceTerminalEventTest] gives:
 * the `@Subscribe` methods are `ThreadMode.ASYNC` and a swallowed exception would read as "nothing
 * was posted". A late callback is simulated by calling the callback a task captured in `run()`, on
 * the test thread - deterministic, where production would deliver it on an OkHttp thread.
 *
 * Boots the real [App], like the other `ApiService` tests: `ApiService.app` is
 * `applicationContext as App`. Several tests drain into the real `SzkolnyTask`, inert on the empty
 * test database. Nothing here writes a row: every task overrides `prepare` and `run`, and [Events]
 * subscribes to [UserActionRequiredEvent] so `UserActionManager.sendToUser` takes its EventBus branch
 * instead of parking the action in the shared config table.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ApiServiceTaskLifecycleTest {

    /**
     * Captures the callback it is handed, so the test can fire it later. `request` defaults to a fresh
     * `Any()`, which is equal only to itself, so the dedupe in `onApiTask` never folds two of these
     * together unless a test hands both the same or an equal request.
     */
    private class ProbeTask(
        profileId: Int,
        request: Any = Any(),
        private val completeOnRun: Boolean = false,
        private val throwOnRun: Boolean = false,
        private val errorOnRun: ApiError? = null,
    ) : EdziennikTask(profileId, request) {
        var callback: EdziennikCallback? = null
        var runCount = 0
        var cancelCount = 0
        var onCancel: (() -> Unit)? = null
        override fun prepare(app: App) { taskName = "probe $profileId" }
        override fun cancel() { cancelCount++; onCancel?.invoke() }
        override fun run(app: App, taskCallback: EdziennikCallback) {
            runCount++
            callback = taskCallback
            if (completeOnRun) taskCallback.onCompleted()
            errorOnRun?.let { taskCallback.onError(it) }
            if (throwOnRun) throw IllegalStateException("simulated failure after completing")
        }
    }

    /** Runs [onPrepare] inside runTask()'s `prepare()` call, which comes before the task is made the
     *  running one. Not `ProbeTask`'s subclass: that class is private and final. */
    private class PrepareHookTask(profileId: Int, private val onPrepare: () -> Unit) :
        EdziennikTask(profileId, Any()) {
        var runCount = 0
        override fun prepare(app: App) { taskName = "prepare hook $profileId"; onPrepare() }
        override fun cancel() {}
        override fun run(app: App, taskCallback: EdziennikCallback) { runCount++ }
    }

    /** Equal by value, as most of `EdziennikTask`'s request classes are. */
    private data class WeekRequest(val week: Int)

    /** POSTING mode, so deliveries land synchronously on the test thread. Public: EventBus invokes
     *  subscribers reflectively, and a private class fails with IllegalAccessException. */
    class Events {
        val finished = mutableListOf<Int>()
        var allFinished = 0
        val errors = mutableListOf<Int?>()
        val progress = mutableListOf<Int>()
        val userActions = mutableListOf<UserActionRequiredEvent>()
        @Subscribe fun onFinished(event: ApiTaskFinishedEvent) { finished += event.profileId }
        @Subscribe fun onAllFinished(event: ApiTaskAllFinishedEvent) { allFinished++ }
        @Subscribe fun onError(event: ApiTaskErrorEvent) { errors += event.error.profileId }
        @Subscribe fun onProgress(event: ApiTaskProgressEvent) { progress += event.profileId }
        @Subscribe fun onUserAction(event: UserActionRequiredEvent) { userActions += event }
    }

    private lateinit var controller: ServiceController<ApiService>
    private val service get() = controller.get()
    private val events = Events()

    @Before fun setUp() {
        EventBus.getDefault().removeAllStickyEvents()
        // A companion var shared across the JVM fork; see ApiServiceTerminalEventTest.
        ApiService.lastEventTime = System.currentTimeMillis()
        controller = Robolectric.buildService(ApiService::class.java).create()
    }

    @After fun tearDown() {
        runCatching { EventBus.getDefault().unregister(events) }
        // Robolectric's stopSelf() does not dispatch onDestroy.
        controller.destroy()
        EventBus.getDefault().removeAllStickyEvents()
    }

    /** Registered non-sticky AFTER the setup a test does not want counted. */
    private fun listen() = EventBus.getDefault().register(events)

    /** Starts [old], then lets it go silent past the 30 s freeze limit and enqueues [replacement],
     *  whose `runTask()` drops [old] and starts [replacement]. */
    private fun freezeAndReplace(old: ProbeTask, replacement: ProbeTask) {
        service.onApiTask(old)
        ApiService.lastEventTime = System.currentTimeMillis() - 31_000
        service.onApiTask(replacement)
        assertEquals("fixture: the replacement must be running", 1, replacement.runCount)
    }

    /* ---------- item 108: an enqueue the service will not run still ends the caller's sync ---------- */

    @Test fun `a request deduplicated into a finished service still ends the caller's sync`() {
        service.onApiTask(ProbeTask(PROFILE_A, WeekRequest(1), completeOnRun = true))
        listen()

        val again = ProbeTask(PROFILE_A, WeekRequest(1), completeOnRun = true)
        service.onApiTask(again)

        assertEquals("the equal request is still not run a second time", 0, again.runCount)
        assertEquals("but its caller must be told the sync is over", 1, events.allFinished)
    }

    /** The sibling route, already correct before item 108: a request that is NOT a duplicate. */
    @Test fun `a new request into a finished service ends the caller's sync`() {
        service.onApiTask(ProbeTask(PROFILE_A, WeekRequest(1), completeOnRun = true))
        listen()

        service.onApiTask(ProbeTask(PROFILE_A, WeekRequest(2), completeOnRun = true))

        assertEquals(1, events.allFinished)
    }

    /** A close leaves the cancelled task marked running, so runTask() returned before its closed arm. */
    @Test fun `a task enqueued into a service closed mid-task still ends the caller's sync`() {
        service.onApiTask(ProbeTask(PROFILE_A))
        service.onServiceCloseRequest(ServiceCloseRequest())
        listen()

        val late = ProbeTask(PROFILE_A)
        service.onApiTask(late)

        assertEquals("a closed service runs nothing", 0, late.runCount)
        assertEquals("but its caller must be told the sync is over", 1, events.allFinished)
    }

    /** What the dedupe was written for (`eae71899`): one task object delivered twice by EventBus. */
    @Test fun `the same task delivered twice is run once`() {
        val holder = ProbeTask(PROFILE_A)
        service.onApiTask(holder)
        val twice = ProbeTask(PROFILE_B, completeOnRun = true)
        service.onApiTask(twice)
        service.onApiTask(twice)

        holder.callback!!.onCompleted()

        assertEquals(1, twice.runCount)
    }

    /** The claim behind keeping request equality: a double-tapped Send of one message is sent once. */
    @Test fun `an equal message send queued behind a running one is not sent again`() {
        val holder = ProbeTask(PROFILE_A)
        service.onApiTask(holder)
        val first = ProbeTask(PROFILE_B, EdziennikTask.MessageSendRequest(emptySet(), "subject", "text"), completeOnRun = true)
        val again = ProbeTask(PROFILE_B, EdziennikTask.MessageSendRequest(emptySet(), "subject", "text"), completeOnRun = true)
        service.onApiTask(first)
        service.onApiTask(again)

        holder.callback!!.onCompleted()

        assertEquals(1, first.runCount)
        assertEquals(0, again.runCount)
    }

    /** `b7fc6fcc` widened the dedupe to request equality; that is kept, not narrowed back. */
    @Test fun `an equal request queued behind a running one is not run again`() {
        val holder = ProbeTask(PROFILE_A)
        service.onApiTask(holder)
        val first = ProbeTask(PROFILE_B, WeekRequest(5), completeOnRun = true)
        val equal = ProbeTask(PROFILE_B, WeekRequest(5), completeOnRun = true)
        service.onApiTask(first)
        service.onApiTask(equal)

        holder.callback!!.onCompleted()

        assertEquals(1, first.runCount)
        assertEquals(0, equal.runCount)
    }

    /* ---------- item 112: a task the service dropped as frozen no longer drives it ---------- */

    @Test fun `a frozen task's late completion does not finish the task that replaced it`() {
        val old = ProbeTask(PROFILE_A)
        val replacement = ProbeTask(PROFILE_B)
        freezeAndReplace(old, replacement)
        listen()

        old.callback!!.onCompleted()

        assertEquals("no task finished: the replacement is still running", emptyList<Int>(), events.finished)
        assertEquals("and the sync is not over", 0, events.allFinished)
    }

    @Test fun `a frozen task's late error is neither stamped on nor cancels the task that replaced it`() {
        val old = ProbeTask(PROFILE_A)
        val replacement = ProbeTask(PROFILE_B)
        freezeAndReplace(old, replacement)
        listen()

        old.callback!!.onError(ApiError("T", ERROR_REQUEST_FAILURE))

        assertEquals("no error may be reported against the replacement", emptyList<Int?>(), events.errors)
        assertEquals("the replacement must not be cancelled", 0, replacement.cancelCount)
        assertEquals("and the sync is not over", 0, events.allFinished)
    }

    @Test fun `a frozen task's late progress is not reported as the replacement's`() {
        val old = ProbeTask(PROFILE_A)
        val replacement = ProbeTask(PROFILE_B)
        freezeAndReplace(old, replacement)
        listen()

        old.callback!!.onProgress(10f)
        old.callback!!.onStartProgress(eu.mikus.edziennik.R.string.edziennik_progress_endpoint_student_info)

        assertEquals(emptyList<Int>(), events.progress)
    }

    @Test fun `a frozen task's late user-action request does not cancel the task that replaced it`() {
        val old = ProbeTask(PROFILE_A)
        val replacement = ProbeTask(PROFILE_B)
        freezeAndReplace(old, replacement)
        listen()

        old.callback!!.onRequiresUserAction(
            UserActionRequiredEvent(PROFILE_A, UserActionRequiredEvent.Type.RECAPTCHA, Bundle(), 0),
        )

        assertEquals("the replacement must not be cancelled", 0, replacement.cancelCount)
        assertEquals("and the sync is not over", 0, events.allFinished)
        assertEquals("nor is the abandoned task's action put to the user", 0, events.userActions.size)
    }

    /** Positive control for the four above: the task that IS running still drives the service. */
    @Test fun `the replacement's own callbacks are still obeyed`() {
        val old = ProbeTask(PROFILE_A)
        val replacement = ProbeTask(PROFILE_B)
        freezeAndReplace(old, replacement)
        listen()

        replacement.callback!!.onProgress(10f)
        replacement.callback!!.onError(ApiError("T", ERROR_REQUEST_FAILURE).setCritical(false))
        replacement.callback!!.onCompleted()

        assertEquals(listOf(PROFILE_B), events.progress)
        assertEquals(listOf<Int?>(PROFILE_B), events.errors)
        assertEquals("its own Finished, then the queue tail's", listOf(PROFILE_B, -1), events.finished)
        assertEquals(1, events.allFinished)
    }

    /* ---------- item 116: a task the service is cancelling reports no completion ---------- */

    /** The narrow race: the in-flight response lands during cancel()'s save, before clearTask(). */
    @Test fun `a task that completes while it is being cancelled reports no completion`() {
        val task = ProbeTask(PROFILE_A)
        service.onApiTask(task)
        task.onCancel = { task.callback!!.onCompleted() }
        listen()

        service.onTaskCancelRequest(TaskCancelRequest(1))

        assertEquals("only the queue tail finishes, not the cancelled task", listOf(-1), events.finished)
        assertEquals("one ending, one terminal event", 1, events.allFinished)
    }

    @Test fun `a cancelled task that completes after the cancel reports nothing`() {
        val task = ProbeTask(PROFILE_A)
        service.onApiTask(task)
        service.onTaskCancelRequest(TaskCancelRequest(1))
        listen()

        task.callback!!.onCompleted()

        assertEquals(emptyList<Int>(), events.finished)
        assertEquals(0, events.allFinished)
    }

    /** The fourth cancel site: a response landing during the cancel a ServiceCloseRequest starts. */
    @Test fun `a task that completes while the service is closing reports no completion`() {
        val task = ProbeTask(PROFILE_A)
        service.onApiTask(task)
        task.onCancel = { task.callback!!.onCompleted() }
        listen()

        service.onServiceCloseRequest(ServiceCloseRequest())

        assertEquals("fixture: the close cancels the task", 1, task.cancelCount)
        assertEquals("the closing task reports no completion", emptyList<Int>(), events.finished)
        assertEquals("one ending, one terminal event", 1, events.allFinished)
    }

    @Test fun `a task that completes after the service closed reports nothing`() {
        val task = ProbeTask(PROFILE_A)
        service.onApiTask(task)
        service.onServiceCloseRequest(ServiceCloseRequest())
        listen()

        task.callback!!.onCompleted()

        assertEquals(emptyList<Int>(), events.finished)
        assertEquals(0, events.allFinished)
    }

    /* ---------- the same rule on the routes the tests above do not reach ---------- */

    /**
     * A second completion from a task that already completed - Librus once ran two downloaders per
     * attachment, and the loser's late completed() did exactly this - landing while runTask() prepares
     * the next task, after clearTask() and before the next task becomes the owner.
     */
    @Test fun `a task's second completion while the next task is prepared is ignored`() {
        val first = ProbeTask(PROFILE_A)
        val next = PrepareHookTask(PROFILE_B) { first.callback!!.onCompleted() }
        service.onApiTask(first)
        service.onApiTask(next)
        listen()

        first.callback!!.onCompleted()

        assertEquals("fixture: the next task must be running", 1, next.runCount)
        assertEquals("one completion, reported once", listOf(PROFILE_A), events.finished)
        assertEquals("and the next task is still running", 0, events.allFinished)
    }

    /** A task that throws after it already completed: the `catch` in runTask() reports for the task
     *  that threw, which by then is no longer the one running. */
    @Test fun `a task that throws after completing does not fail the task that follows it`() {
        val holder = ProbeTask(PROFILE_A)
        val thrower = ProbeTask(PROFILE_A, completeOnRun = true, throwOnRun = true)
        val follower = ProbeTask(PROFILE_B)
        service.onApiTask(holder)
        service.onApiTask(thrower)
        service.onApiTask(follower)
        listen()

        holder.callback!!.onCompleted()

        assertEquals("fixture: the follower must be running", 1, follower.runCount)
        assertEquals("no error may be reported against the follower", emptyList<Int?>(), events.errors)
        assertEquals("the follower must not be cancelled", 0, follower.cancelCount)
    }

    @Test fun `a task that completes while it is cancelled for a user action reports no completion`() {
        val task = ProbeTask(PROFILE_A)
        service.onApiTask(task)
        task.onCancel = { task.callback!!.onCompleted() }
        listen()

        task.callback!!.onRequiresUserAction(
            UserActionRequiredEvent(PROFILE_A, UserActionRequiredEvent.Type.RECAPTCHA, Bundle(), 0),
        )

        assertEquals("fixture: the user action cancels the task", 1, task.cancelCount)
        assertEquals("only the queue tail finishes", listOf(-1), events.finished)
        assertEquals("one ending, one terminal event", 1, events.allFinished)
    }

    @Test fun `a task that completes while it is cancelled for a critical error reports no completion`() {
        val task = ProbeTask(PROFILE_A)
        service.onApiTask(task)
        task.onCancel = { task.callback!!.onCompleted() }
        listen()

        task.callback!!.onError(ApiError("T", ERROR_REQUEST_FAILURE))

        assertEquals("fixture: the critical error cancels the task", 1, task.cancelCount)
        assertEquals("only the queue tail finishes", listOf(-1), events.finished)
        assertEquals("one ending, one terminal event", 1, events.allFinished)
    }

    /**
     * A synchronous task completes INSIDE its own run(), so its completion - clearTask(), then a
     * nested runTask() - runs inside runTask()'s try for that task. A throw the nested runTask() does
     * not catch (the next task's prepare() reads Room) lands in the outer catch after ownership was
     * withdrawn, with nothing running. It must still end the sync, as it did before item 112's fix.
     */
    @Test fun `a throw from the next task's prepare after a synchronous completion still ends the sync`() {
        val holder = ProbeTask(PROFILE_A)
        service.onApiTask(holder)
        service.onApiTask(ProbeTask(PROFILE_A, completeOnRun = true))
        service.onApiTask(PrepareHookTask(PROFILE_B) { throw IllegalStateException("simulated Room failure") })
        listen()

        holder.callback!!.onCompleted()

        assertEquals("the failure is reported, as the service's own (no task is running)", listOf<Int?>(-1), events.errors)
        assertEquals("and the queue resumes to its end", 1, events.allFinished)
    }

    /**
     * cancel() reaches Data.saveData(), a multi-DAO flush that can throw. The cancel-request and
     * close-request handlers run clearTask() + runTask() in a finally for that reason; these two
     * arms must too, because the task's ownership is already withdrawn, so no later callback of its
     * own can resume the queue. Driven directly; production would deliver the throw to the task.
     */
    @Test fun `a throwing cancel after a critical error still ends the sync`() {
        val task = ProbeTask(PROFILE_A)
        service.onApiTask(task)
        task.onCancel = { throw IllegalStateException("simulated saveData() failure") }
        listen()

        runCatching { task.callback!!.onError(ApiError("T", ERROR_REQUEST_FAILURE)) }

        assertEquals("fixture: the cancel was attempted", 1, task.cancelCount)
        assertEquals("the flush threw, but the sync must still end", 1, events.allFinished)
    }

    /** The catch's oldest job, unpinned until now: a running task's own throw is its own error. */
    @Test fun `a task whose run throws is reported and ends the sync`() {
        val task = ProbeTask(PROFILE_A, throwOnRun = true)
        listen()

        service.onApiTask(task)

        assertEquals(listOf<Int?>(PROFILE_A), events.errors)
        assertEquals(1, events.allFinished)
    }

    /**
     * The two rules above meet when the critical error is reported synchronously, inside run(): the
     * finally ends the sync, then the flush's throw carries on out of run() into runTask()'s catch,
     * with no task running. Reporting it there again posted a second error and a second terminal
     * event into a sync that had already ended.
     */
    @Test fun `a throwing cancel after a synchronous critical error ends the sync once`() {
        val task = ProbeTask(PROFILE_A, errorOnRun = ApiError("T", ERROR_REQUEST_FAILURE))
        task.onCancel = { throw IllegalStateException("simulated saveData() failure") }
        listen()

        service.onApiTask(task)

        assertEquals("fixture: the cancel was attempted", 1, task.cancelCount)
        assertEquals("the task's own error, reported once", listOf<Int?>(PROFILE_A), events.errors)
        assertEquals("one ending, one terminal event", 1, events.allFinished)
    }

    @Test fun `a throwing cancel after a user action still ends the sync`() {
        val task = ProbeTask(PROFILE_A)
        service.onApiTask(task)
        task.onCancel = { throw IllegalStateException("simulated saveData() failure") }
        listen()

        runCatching {
            task.callback!!.onRequiresUserAction(
                UserActionRequiredEvent(PROFILE_A, UserActionRequiredEvent.Type.RECAPTCHA, Bundle(), 0),
            )
        }

        assertEquals("fixture: the cancel was attempted", 1, task.cancelCount)
        assertEquals("the flush threw, but the sync must still end", 1, events.allFinished)
    }

    private companion object {
        const val PROFILE_A = 101
        const val PROFILE_B = 102
    }
}
