package eu.hxreborn.biometricapplock.hook

import android.app.Notification
import android.app.TaskInfo
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.os.Build
import android.os.Handler
import android.widget.Toast
import eu.hxreborn.biometricapplock.BiometricAuthActivity
import eu.hxreborn.biometricapplock.R
import eu.hxreborn.biometricapplock.receiver.packageEventsReceiver
import eu.hxreborn.biometricapplock.receiver.registerConfigSync
import eu.hxreborn.biometricapplock.receiver.registerPackageEvents
import eu.hxreborn.biometricapplock.util.Logger
import io.github.libxposed.api.XposedModule
import java.util.concurrent.atomic.AtomicBoolean

@Volatile
internal var atmsRef: Any? = null

private val packageEventsRegistered = AtomicBoolean(false)

private fun captureAtms(interceptor: Any): Any? =
    runCatching {
        val r = reflection ?: return null
        val sup = r.supervisorField.get(interceptor) ?: return null
        r.activityTaskManagerServiceField.get(sup)
    }.getOrNull()

private fun atmsHandler(): Handler? {
    val atms = atmsRef ?: return null
    return reflection?.handlerField?.get(atms) as? Handler
}

private fun atmsContext(): Context? {
    val atms = atmsRef ?: return null
    return reflection?.contextField?.get(atms) as? Context
}

private fun ensurePackageEventsRegistered() {
    val ctx = atmsContext() ?: return
    val handler = atmsHandler() ?: return
    if (!packageEventsRegistered.compareAndSet(false, true)) return
    registerPackageEvents(ctx, handler)
    registerConfigSync(ctx, handler)
}

// unregister before reload so its strong ref does not pin the old module classloader
internal fun unregisterPackageEvents() {
    if (!packageEventsRegistered.compareAndSet(true, false)) return
    val ctx = atmsContext() ?: return
    runCatching { ctx.unregisterReceiver(packageEventsReceiver) }
        .onFailure { Logger.warn("unregister package events failed: ${it.message}") }
}

// replays loadHookPrefs once the system is up since the install/uninstall handler resolve
// comes back empty at boot, before PackageManager is published
private fun postBootPrefsRefresh() {
    val handler = atmsHandler() ?: return
    val prefs = hookPrefs ?: return
    handler.post {
        runCatching { loadHookPrefs(prefs) }
            .onFailure { Logger.warn("post-boot prefs refresh failed: ${it.message}") }
    }
}

// shows the toast on the ATMS handler since the PMS lock is held here
private fun postUninstallBlockedToast() {
    val handler = atmsHandler() ?: return
    val ctx = atmsContext() ?: return
    handler.post {
        runCatching {
            val pkgCtx = ctx.createPackageContext(BiometricAuthActivity.MODULE_PACKAGE, 0)
            val message = pkgCtx.getString(R.string.uninstall_blocked_toast)
            Toast.makeText(pkgCtx, message, Toast.LENGTH_LONG).show()
        }.onFailure { Logger.warn("uninstall toast failed: ${it.message}") }
    }
}

internal fun refreshSecureSurfaces() {
    val r = reflection ?: return
    val atms = atmsRef ?: return
    val rwc = r.rootWindowContainerField.get(atms) ?: return
    val handler = atmsHandler() ?: return
    handler.post {
        runCatching { r.refreshSecureSurfaceState.invoke(rwc) }
            .onFailure { Logger.warn("refreshSecureSurfaceState failed: ${it.message}", it) }
    }
}

/**
 * Wires up all the system_server hooks. A locked app can hit the foreground five ways, through
 * four framework methods:
 * - launcher tap, deep link, notification -> ActivityStarter.intercept ([hookLaunchIntercept])
 * - recents card tap -> ActivityTaskSupervisor.startActivityFromRecents ([hookRecentsLaunch])
 * - nav-bar quick switch -> ActivityTaskSupervisor.startActivityFromRecents ([hookRecentsLaunch])
 * - screen pinning -> ActivityTaskManagerService.startSystemLockTaskMode ([hookScreenPinning])
 * - return to the task recents was opened from, which launches nothing ->
 *   ActivityTaskManagerService.setLastResumedActivityUncheckLocked ([hookTopResumedActivity])
 */
internal fun XposedModule.registerSystemServerHooks(
    classLoader: ClassLoader,
    locked: Set<String>,
) {
    lockedPackages = locked
    Logger.info("registering system_server hooks sdk=${Build.VERSION.SDK_INT}")
    reflection =
        runCatching { SystemServerReflection(classLoader) }
            .onFailure {
                Logger.error(
                    "reflection init failed: ${it.message}",
                    it,
                )
            }.getOrNull()
    reflection?.taskLookup?.let { Logger.info(it.capability()) }

    // one line naming which framework target each hook found, the first thing to read on an
    // unfamiliar ROM. a false points straight at the hook whose method moved or vanished
    val installed =
        mapOf(
            "intercept" to hookLaunchIntercept(classLoader),
            "onActivityLaunched" to hookActivityLaunched(classLoader),
            "startActivityFromRecents" to hookRecentsLaunch(classLoader),
            "startSystemLockTaskMode" to hookScreenPinning(classLoader),
            "cleanUpRemovedTask" to hookTaskRemoved(classLoader),
            "setLastResumedActivity" to hookTopResumedActivity(classLoader),
            "onScreenAwakeChanged" to hookScreenAwake(classLoader),
            "keyguardGoingAway" to hookKeyguardGoingAway(classLoader),
            "isSecureLocked" to hookFlagSecure(classLoader),
            "deletePackageX" to hookUninstall(classLoader),
            "enqueueNotificationInternal" to hookNotificationEnqueue(classLoader),
        )
    val summary = installed.entries.joinToString(" ") { "${it.key}=${it.value}" }
    Logger.info("hooks installed $summary")
}

// runs once on the first intercept, the earliest point where the supervisor is reachable
private fun bootstrapFromIntercept(interceptor: Any) {
    atmsRef = captureAtms(interceptor)
    ensurePackageEventsRegistered()
    postBootPrefsRefresh()
}

// install and uninstall dialogs share one OS package, so the action picks which toggle applies
private fun interceptSystemHandlerLaunch(
    interceptor: Any,
    packageName: String,
    className: String,
    action: String?,
): Boolean {
    if (!shouldInterceptSystemHandler(action)) {
        Logger.debug { "intercept skip system-handler pkg=$packageName action=$action" }
        return false
    }
    if (isSystemHandlerGrantFresh(action)) {
        Logger.debug { "intercept pass system-handler pkg=$packageName action=$action" }
        return false
    }
    Logger.debug { "intercept gating system-handler pkg=$packageName action=$action" }
    return tryRedirect(interceptor, packageName, className)
}

// decides whether a locked package's launch gets redirected to the prompt
private fun interceptLockedLaunch(
    interceptor: Any,
    intent: Intent?,
    activityInfo: ActivityInfo,
    userId: Int,
): Boolean {
    val packageName = activityInfo.packageName
    if ("$packageName:$userId" !in lockedPackages) return false
    if (intent?.hasCategory(Intent.CATEGORY_HOME) == true) return false
    if (isActivityExempt(packageName, userId, activityInfo.name, activityInfo.targetActivity)) {
        Logger.debug {
            "intercept exempt pkg=$packageName user=$userId comp=${activityInfo.name}"
        }
        return false
    }
    if (isUnlocked(packageName, userId)) {
        refreshUnlock(packageName, userId)
        Logger.debug { "intercept pass pkg=$packageName user=$userId comp=${activityInfo.name}" }
        return false
    }
    if (recentsSurfaceKey.get() == "$packageName:$userId") {
        Logger.debug { "intercept pass pkg=$packageName user=$userId reason=recents-auth" }
        return false
    }
    Logger.debug {
        "intercept gating pkg=$packageName user=$userId comp=${activityInfo.name} " +
            "action=${intent?.action}"
    }
    return tryRedirect(interceptor, packageName, activityInfo.name)
}

// launcher path: swaps the launch for the prompt and replays the original once auth passes
private fun XposedModule.hookLaunchIntercept(classLoader: ClassLoader): Boolean =
    runHookCatching {
        val method =
            classLoader.findMethod(
                "com.android.server.wm.ActivityStartInterceptor",
                "intercept",
                11,
            )
        // grabs the arg indices once up front since the framework shuffles them between versions
        val intentIdx = method.firstArgIndexOfType("Intent").let { if (it >= 0) it else 0 }
        val actInfoIdx = method.firstArgIndexOfType("ActivityInfo").let { if (it >= 0) it else 2 }
        Logger.info(
            "intercept indices intent=$intentIdx aInfo=$actInfoIdx args=${method.parameterCount}",
        )
        hook(method).intercept { chain ->
            if (atmsRef == null) bootstrapFromIntercept(chain.thisObject)

            val intent = chain.args[intentIdx] as? Intent
            val activityInfo = chain.args[actInfoIdx] as? ActivityInfo
            val packageName = activityInfo?.packageName
            val userId = reflection?.userIdField?.get(chain.thisObject) as? Int ?: 0

            val auth = resolveAuthToken(intent, packageName, userId)
            if (auth != null) {
                val canResumeTask =
                    auth.existingTaskReplay &&
                        auth.taskId != null &&
                        reflection?.startActivityFromRecents != null
                if (auth.launch == null && !canResumeTask) {
                    if (packageName == BiometricAuthActivity.MODULE_PACKAGE &&
                        redirectToHome(chain.thisObject, userId)
                    ) {
                        return@intercept true
                    }
                    return@intercept chain.proceed()
                }
                Logger.debug { "resume original pkg=${auth.packageName} user=${auth.userId}" }
                if (isSystemHandler(auth.packageName) &&
                    resumeInPlace(chain.thisObject, auth)
                ) {
                    return@intercept true
                }
                resumeOriginalLaunch(auth)
                return@intercept true
            }

            val result = chain.proceed()
            if (result == true) return@intercept true
            if (activityInfo == null || packageName == null) return@intercept false
            if (isSystemHandler(packageName)) {
                return@intercept interceptSystemHandlerLaunch(
                    chain.thisObject,
                    packageName,
                    activityInfo.name,
                    intent?.action,
                )
            }
            interceptLockedLaunch(chain.thisObject, intent, activityInfo, userId)
        }
        Logger.info("hooked intercept args=${method.parameterCount}")
    }.onFailure { Logger.error("hookLaunchIntercept failed: ${it.message}", it) }.isSuccess

// bookkeeping: taskId -> package so the recents and task-removed hooks can find it
private fun XposedModule.hookActivityLaunched(classLoader: ClassLoader): Boolean =
    runHookCatching {
        val method =
            classLoader.findMethod(
                "com.android.server.wm.ActivityStartInterceptor",
                "onActivityLaunched",
                2,
            )
        hook(method).intercept { chain ->
            val taskInfo = chain.args[0] as? TaskInfo ?: return@intercept chain.proceed()
            val topActivity = taskInfo.topActivity ?: return@intercept chain.proceed()
            val packageName = topActivity.packageName
            val userId = reflection?.taskInfoUserIdField?.get(taskInfo) as? Int ?: 0
            val pkgKey = "$packageName:$userId"
            if (pkgKey in lockedPackages) {
                taskCache[taskInfo.taskId] =
                    TaskEntry(
                        packageName = packageName,
                        userId = userId,
                        topActivity = topActivity.className,
                        taskId = taskInfo.taskId,
                    )
                Logger.debug {
                    "launched pkg=$packageName user=$userId taskId=${taskInfo.taskId} top=${topActivity.shortClassName}"
                }
            }
            chain.proceed()
        }
        Logger.info("hooked onActivityLaunched args=${method.parameterCount}")
    }.onFailure { Logger.error("hookActivityLaunched failed: ${it.message}", it) }.isSuccess

// walks visible activities top-to-bottom so a non-occluding unrestricted/exempt/unlocked top
// cannot hide a still-locked app underneath, and ignores stale cache entries not in the live task
private fun taskEntryFromTask(
    task: Any,
    taskId: Int? = null,
): TaskEntry? {
    val lookup = reflection?.taskLookup ?: return null
    val cached = taskId?.let { taskCache[it] }
    val activities = lookup.activitiesOf(task)
    if (activities != null) {
        var firstLocked: TaskLookup.TaskActivity? = null
        var firstNonExemptLocked: TaskLookup.TaskActivity? = null
        for (act in activities) {
            val isLocked = "${act.packageName}:${act.userId}" in lockedPackages
            if (isLocked) {
                if (firstLocked == null) firstLocked = act
                val exempt = isActivityExempt(act.packageName, act.userId, act.className, null)
                if (!exempt && firstNonExemptLocked == null) firstNonExemptLocked = act
                val needsAuth = !isUnlocked(act.packageName, act.userId) && !exempt
                if (needsAuth) {
                    return TaskEntry(
                        packageName = act.packageName,
                        userId = act.userId,
                        topActivity = act.className,
                        taskId = taskId,
                    )
                }
            }
            if (act.occludesParent) break
        }
        val chosen = firstNonExemptLocked ?: firstLocked ?: return null
        return TaskEntry(
            packageName = chosen.packageName,
            userId = chosen.userId,
            topActivity = chosen.className,
            taskId = taskId,
        )
    }
    val taskUserId = runCatching { lookup.userIdField?.getInt(task) }.getOrNull() ?: 0
    val topComponent = lookup.topActivityOf(task)
    val topPkg = topComponent?.packageName
    val rootPkg = lookup.packageOf(task)
    val topLocked = topPkg != null && "$topPkg:$taskUserId" in lockedPackages
    val rootLocked = rootPkg != null && "$rootPkg:$taskUserId" in lockedPackages
    val cachedMatchesLive =
        cached != null &&
            (cached.packageName == topPkg || cached.packageName == rootPkg) &&
            "${cached.packageName}:${cached.userId}" in lockedPackages
    val pkg: String
    val userId: Int
    when {
        topLocked -> {
            pkg = topPkg
            userId = if (cached != null && cached.packageName == pkg) cached.userId else taskUserId
        }

        rootLocked -> {
            pkg = rootPkg
            userId = taskUserId
        }

        cachedMatchesLive -> {
            pkg = cached.packageName
            userId = cached.userId
        }

        else -> {
            return null
        }
    }
    val realActivity = lookup.realActivityOf(task)?.takeIf { it.packageName == pkg }
    val cachedForPkg = cached?.takeIf { it.packageName == pkg }
    val topForPkg = topComponent?.takeIf { it.packageName == pkg }
    return TaskEntry(
        packageName = pkg,
        userId = userId,
        topActivity =
            topForPkg?.className ?: cachedForPkg?.topActivity ?: realActivity?.className,
        taskId = taskId ?: cachedForPkg?.taskId,
    )
}

private fun atmsOf(supervisor: Any): Any? =
    runCatching { reflection?.activityTaskManagerServiceField?.get(supervisor) }.getOrNull()

// prefers the live task subject and falls back to taskCache without overwriting policy state
private fun resolveTaskEntry(
    supervisor: Any,
    taskId: Int,
): TaskEntry? {
    val atms = atmsOf(supervisor) ?: return taskCache[taskId]
    return resolveTaskEntryFromAtms(atms, taskId)
}

private fun resolveTaskEntryFromAtms(
    atms: Any,
    taskId: Int,
): TaskEntry? {
    val cached = taskCache[taskId]
    val r = reflection ?: return cached
    val lookup = r.taskLookup ?: return cached
    val anyTaskForId = lookup.anyTaskForId ?: return cached
    val matchMode = lookup.matchAttachedOrRecents ?: return cached
    val rwc =
        runCatching { r.rootWindowContainerField.get(atms) }.getOrNull() ?: return cached
    val lookupResult = runCatching { anyTaskForId.invoke(rwc, taskId, matchMode) }
    if (lookupResult.isFailure) return cached
    val task = lookupResult.getOrNull() ?: return null
    val resolved = taskEntryFromTask(task, taskId)
    if (resolved != null) {
        taskCache.putIfAbsent(taskId, resolved)
    }
    return resolved
}

/**
 * recents path: card taps and the nav-bar quick switch, which skip ActivityStarter.
 * - translucent: let the task come up, then drop the prompt over it (old 1.3 behavior)
 * - opaque: keep the task off-screen, return START_SUCCESS, let auth own the screen
 */
private fun XposedModule.hookRecentsLaunch(classLoader: ClassLoader): Boolean =
    runHookCatching {
        val method =
            classLoader.findMethod(
                "com.android.server.wm.ActivityTaskSupervisor",
                "startActivityFromRecents",
                4,
            )
        hook(method).intercept { chain ->
            val taskId = chain.args[2] as? Int
            // don't touch unknown tasks since a null keep key wipes the resumed app's unlock
            val initialEntry =
                taskId?.let { resolveTaskEntry(chain.thisObject, it) }
                    ?: return@intercept chain.proceed()

            relockOtherPackages(initialEntry.packageName, initialEntry.userId)
            val entry = resolveTaskEntry(chain.thisObject, taskId) ?: initialEntry

            if (isActivityExempt(entry.packageName, entry.userId, entry.topActivity, null)) {
                Logger.debug {
                    "recents pass pkg=${entry.packageName} user=${entry.userId} " +
                        "top=${entry.topActivity} reason=exempt"
                }
                return@intercept chain.proceed()
            }

            if (isUnlocked(entry.packageName, entry.userId)) {
                refreshUnlock(entry.packageName, entry.userId)
                Logger.debug {
                    "recents pass pkg=${entry.packageName} user=${entry.userId} " +
                        "taskId=$taskId ${recentsGesture(chain.args.getOrNull(3))}"
                }
                return@intercept chain.proceed()
            }

            val opaque = shouldUseOpaqueUnlockPrompt()
            Logger.debug {
                "recents gate pkg=${entry.packageName} user=${entry.userId} taskId=$taskId " +
                    "pid=${chain.args[0]} uid=${chain.args[1]} " +
                    "${recentsGesture(chain.args.getOrNull(3))} " +
                    "mode=${if (opaque) "block" else "surface"}"
            }
            // opaque returns START_SUCCESS without surfacing the task so the prompt keeps focus
            val result =
                if (opaque) {
                    0
                } else {
                    recentsSurfaceKey.set("${entry.packageName}:${entry.userId}")
                    try {
                        chain.proceed()
                    } finally {
                        recentsSurfaceKey.remove()
                    }
                }
            val recentsEntry =
                if (entry.taskId == taskId) {
                    entry
                } else {
                    TaskEntry(
                        entry.packageName,
                        entry.userId,
                        entry.topActivity,
                        entry.intent,
                        taskId,
                    )
                }
            atmsOf(chain.thisObject)?.let { atms ->
                runCatching { postAuthLaunch(atms, recentsEntry, canUpgradeWake = true) }
                    .onFailure { Logger.error("recents auth failed: ${it.message}", it) }
            }
            result
        }
        Logger.info("hooked startActivityFromRecents args=${method.parameterCount}")
    }.onFailure { Logger.error("hookRecentsLaunch failed: ${it.message}", it) }.isSuccess

// screen pinning fronts the task through startSystemLockTaskMode and skips both launch hooks.
// swallowing the call keeps a still-locked app off-screen under the prompt recents already posted
private fun XposedModule.hookScreenPinning(classLoader: ClassLoader): Boolean =
    runHookCatching {
        val method =
            classLoader.findMethod(
                "com.android.server.wm.ActivityTaskManagerService",
                "startSystemLockTaskMode",
                1,
            )
        hook(method).intercept { chain ->
            val taskId = chain.args.getOrNull(0) as? Int ?: return@intercept chain.proceed()
            val entry =
                resolveTaskEntryFromAtms(chain.thisObject, taskId)
                    ?: return@intercept chain.proceed()
            if (isActivityExempt(entry.packageName, entry.userId, entry.topActivity, null)) {
                return@intercept chain.proceed()
            }
            if (isUnlocked(entry.packageName, entry.userId)) {
                refreshUnlock(entry.packageName, entry.userId)
                return@intercept chain.proceed()
            }
            stashPendingPin(entry.packageName, entry.userId, taskId)
            Logger.info("blocked pin pkg=${entry.packageName} user=${entry.userId} taskId=$taskId")
            null
        }
        Logger.info("hooked startSystemLockTaskMode args=${method.parameterCount}")
    }.onFailure { Logger.warn("hookScreenPinning unavailable: ${it.message}") }.isSuccess

// drops the unlock when a locked task gets swiped off recents
private fun XposedModule.hookTaskRemoved(classLoader: ClassLoader): Boolean =
    runHookCatching {
        val supervisorClass =
            classLoader.anyClassFromNames(
                "com.android.server.wm.ActivityTaskSupervisor",
                "com.android.server.wm.ActivityStackSupervisor",
            )
        // the method got renamed between A13 and A14, so try both
        val method =
            supervisorClass.declaredMethods.firstOrNull {
                it.name == "cleanUpRemovedTask" || it.name == "cleanUpRemovedTaskLocked"
            } ?: error("cleanUpRemovedTask not found")
        val taskIdField =
            classLoader
                .loadClass("com.android.server.wm.Task")
                .getDeclaredField("mTaskId")
                .apply { isAccessible = true }
        hook(method).intercept { chain ->
            val task = chain.args.getOrNull(0)
            val taskId = task?.let { runCatching { taskIdField.getInt(it) }.getOrNull() }
            // resolve the task's lock subject before cleanUpRemovedTask finishes activities,
            // falling back to the task's root package when it has no live activities
            val preRemovalKey =
                if (task != null && taskId != null) {
                    runCatching {
                        val entry = taskEntryFromTask(task, taskId)
                        if (entry != null) {
                            "${entry.packageName}:${entry.userId}"
                        } else {
                            val lookup = reflection?.taskLookup
                            val rootPkg = lookup?.packageOf(task)
                            val taskUserId =
                                runCatching { lookup?.userIdField?.getInt(task) }.getOrNull() ?: 0
                            rootPkg?.let { "$it:$taskUserId" }?.takeIf { it in lockedPackages }
                        }
                    }.getOrNull()
                } else {
                    null
                }
            val result = chain.proceed()
            // runs after proceed since mGlobalLock is held in here
            runCatching {
                if (taskId == null) return@runCatching
                // always evicts the dead taskId so the cache can't go stale or grow unbounded
                val cached = taskCache.remove(taskId)
                val keys =
                    buildSet {
                        preRemovalKey?.let { add(it) }
                        cached?.let { add("${it.packageName}:${it.userId}") }
                    }
                val relockKeys = if (shouldRelockOnTaskRemoved()) keys else emptySet()
                discardTokensForTask(taskId, relockKeys)
                clearPendingPinForTask(taskId)
                clearAuthPostDedupe(taskId, relockKeys)
                if (!shouldRelockOnTaskRemoved()) return@runCatching
                if (keys.isEmpty()) return@runCatching
                removeFromUnlocked(keys)
                Logger.debug { "task removed relock keys=$keys taskId=$taskId" }
            }
            result
        }
        Logger.info("hooked ${method.name} args=${method.parameterCount}")
    }.onFailure {
        Logger.warn("hookTaskRemoved unavailable (cleanUpRemovedTask/mTaskId): ${it.message}")
    }.isSuccess

// returning to the task recents was opened from finishes an animation instead of launching, so
// neither launch hook sees it. the resume is the last place a still-locked app can be caught
private fun interceptResumedLocked(
    activityTaskManagerService: Any,
    record: Any,
    packageName: String,
    userId: Int,
) {
    if ("$packageName:$userId" !in lockedPackages) return
    if (isUnlocked(packageName, userId)) return
    val component =
        runCatching { reflection?.activityRecordComponentField?.get(record) }.getOrNull()
    val className = (component as? ComponentName)?.className
    if (isActivityExempt(packageName, userId, className, null)) return
    Logger.info("gating resumed pkg=$packageName user=$userId")
    // the app is already drawn on this path, so the prompt has to cover it rather than sit over
    // it see-through, and its window has to land without waiting for the prompt process
    postAuthLaunch(
        activityTaskManagerService,
        TaskEntry(packageName, userId, className),
        forceOpaque = true,
    )
}

private fun occludesParent(record: Any): Boolean =
    runCatching { reflection?.activityRecordOccludesParent?.invoke(record) as? Boolean }
        .getOrNull() ?: true

// foreground changes that never reach ActivityStarter, most visibly the home gesture
private fun XposedModule.hookTopResumedActivity(classLoader: ClassLoader): Boolean =
    runHookCatching {
        val method =
            classLoader.findMethod(
                "com.android.server.wm.ActivityTaskManagerService",
                "setLastResumedActivityUncheckLocked",
                2,
            )
        hook(method).intercept { chain ->
            val record = chain.args.getOrNull(0)
            val r = reflection
            if (record != null && r != null) {
                val pkg =
                    runCatching { r.activityRecordPackageNameField.get(record) }
                        .getOrNull() as? String
                val userId =
                    runCatching { r.activityRecordUserIdField.get(record) }
                        .getOrNull() as? Int ?: 0
                if (pkg != null) {
                    val occludes = occludesParent(record)
                    Logger.debug { "top resumed pkg=$pkg user=$userId occludes=$occludes" }
                    markForegrounded(pkg, userId)
                    if (occludes) relockOtherPackages(pkg, userId)
                    interceptResumedLocked(chain.thisObject, record, pkg, userId)
                }
            }
            chain.proceed()
        }
        Logger.info("hooked setLastResumedActivityUncheckLocked args=${method.parameterCount}")
    }.onFailure {
        Logger.warn("hookTopResumedActivity unavailable: ${it.message}")
    }.isSuccess

// screen off wipes unlock state and screen on relocks whatever's past its delay
private fun XposedModule.hookScreenAwake(classLoader: ClassLoader): Boolean =
    runHookCatching {
        val method =
            classLoader.findMethod(
                "com.android.server.wm.ActivityTaskManagerService",
                "onScreenAwakeChanged",
                1,
            )
        hook(method).intercept { chain ->
            val awake = chain.args[0] as? Boolean
            if (awake == false) {
                // wipes everything so locked apps ask again next time
                if (shouldRelockOnScreenOff() && unlockedPackages.isNotEmpty()) {
                    val cleared = unlockedPackages.size
                    clearUnlocked()
                    Logger.debug { "screen off relock cleared=$cleared" }
                }
                return@intercept chain.proceed()
            }
            if (awake == true) {
                if (unlockedPackages.isNotEmpty()) {
                    val relocked = relockElapsedUnlocks()
                    Logger.debug { "screen on relocked=$relocked" }
                }
                gateTopResumedIfLocked(chain.thisObject, "screen awake")
            }
            chain.proceed()
        }
        Logger.info("hooked onScreenAwakeChanged args=${method.parameterCount}")
    }.onFailure { Logger.error("hookScreenAwake failed: ${it.message}", it) }.isSuccess

// keyguard going away (e.g. user swipes up on lockscreen to unlock)
private fun XposedModule.hookKeyguardGoingAway(classLoader: ClassLoader): Boolean =
    runHookCatching {
        val method =
            classLoader.findMethod(
                "com.android.server.wm.ActivityTaskManagerService",
                "keyguardGoingAway",
                1,
            )
        hook(method).intercept { chain ->
            gateTopResumedIfLocked(chain.thisObject, "keyguard going away")
            chain.proceed()
        }
        Logger.info("hooked keyguardGoingAway args=${method.parameterCount}")
    }.onFailure { Logger.warn("hookKeyguardGoingAway unavailable: ${it.message}") }.isSuccess

private fun gateTopResumedIfLocked(
    activityTaskManagerService: Any,
    source: String,
) {
    val top =
        runCatching {
            reflection?.findTopResumedActivity(activityTaskManagerService)
        }.getOrNull() ?: return
    val key = "${top.packageName}:${top.userId}"
    if (key !in lockedPackages) return
    val pkg = top.packageName
    val userId = top.userId
    if (!isUnlocked(pkg, userId) && !isActivityExempt(pkg, userId, top.className, null)) {
        Logger.info("gating top resumed on $source pkg=$pkg user=$userId class=${top.className}")
        val cached = top.taskId?.let { taskCache[it] }?.takeIf { it.packageName == pkg }
        val entry =
            TaskEntry(
                packageName = pkg,
                userId = userId,
                topActivity = top.className ?: cached?.topActivity,
                intent = top.intent ?: cached?.intent,
                taskId = top.taskId ?: cached?.taskId,
            )
        postAuthLaunch(
            activityTaskManagerService,
            entry,
            forceOpaque = true,
            allowPinReplay = false,
        )
    }
}

// force-blocks screenshots in unlocked locked apps when BLOCK_SCREENSHOTS is on
private fun XposedModule.hookFlagSecure(classLoader: ClassLoader): Boolean =
    runHookCatching {
        val method =
            classLoader.findMethod(
                "com.android.server.wm.WindowState",
                "isSecureLocked",
                0,
            )
        val windowStateClass = classLoader.loadClass("com.android.server.wm.WindowState")
        val activityRecordField =
            windowStateClass.getDeclaredField("mActivityRecord").apply { isAccessible = true }
        val packageNameField =
            reflection?.activityRecordPackageNameField ?: error("reflection not ready")
        val userIdField = reflection?.activityRecordUserIdField ?: error("reflection not ready")
        hook(method).intercept { chain ->
            val ar = activityRecordField.get(chain.thisObject) ?: return@intercept chain.proceed()
            val pkg = packageNameField.get(ar) as? String ?: return@intercept chain.proceed()
            val userId = userIdField.get(ar) as? Int ?: 0
            if (shouldForceSecure(pkg, userId)) {
                Logger.debug { "flagsecure force-block pkg=$pkg user=$userId" }
                return@intercept true
            }
            chain.proceed()
        }
        Logger.info("hooked isSecureLocked args=${method.parameterCount}")
    }.onFailure { Logger.warn("hookFlagSecure not available: ${it.message}") }.isSuccess

private val VERSIONED_LIBRARY_PACKAGE = Regex(""".+_\d+""")

// every user uninstall (launcher, Settings, Play Store, adb) ends up here at deletePackageX
private fun XposedModule.hookUninstall(classLoader: ClassLoader): Boolean =
    runHookCatching {
        val method =
            classLoader.findMethod(
                "com.android.server.pm.DeletePackageHelper",
                "deletePackageX",
                5,
            )
        hook(method).intercept { chain ->
            // fails open: shifted args let the delete run instead of crashing system_server
            val packageName = runCatching { chain.args.getOrNull(0) as? String }.getOrNull()
            val removedBySystem =
                runCatching { chain.args.getOrNull(4) as? Boolean }.getOrDefault(false)

            val selfProtect =
                packageName == BiometricAuthActivity.MODULE_PACKAGE && removedBySystem == false &&
                    shouldPreventModuleUninstall()
            if (selfProtect) {
                Logger.info("blocked uninstall pkg=${BiometricAuthActivity.MODULE_PACKAGE}")
                postUninstallBlockedToast()
                // DELETE_FAILED_INTERNAL_ERROR aborts the deletion without running it
                return@intercept -1
            }

            // backstops silent deletes (pm, adb) and lets a fresh auth grant pass the retry
            val needsBiometric =
                removedBySystem == false && requireBiometricForUninstall() &&
                    !packageName.isNullOrEmpty() &&
                    packageName != BiometricAuthActivity.MODULE_PACKAGE &&
                    !VERSIONED_LIBRARY_PACKAGE.matches(packageName)
            if (needsBiometric) {
                if (hasFreshUninstallAuth() || hasFreshUninstallDialogAuth()) {
                    Logger.info("uninstall grant fresh pkg=$packageName")
                    return@intercept chain.proceed()
                }
                Logger.info("blocked uninstall pkg=$packageName awaiting biometric")
                runCatching {
                    launchUninstallAuth(packageName)
                }.onFailure { Logger.warn("uninstall auth launch failed: ${it.message}") }
                return@intercept -1
            }

            chain.proceed()
        }
        Logger.info("hooked deletePackageX args=${method.parameterCount}")
    }.onFailure { Logger.warn("hookUninstall not available: ${it.message}") }.isSuccess

private const val EXTRA_TEMPLATE = "android.template"
private const val EXTRA_REDACTED = "eu.hxreborn.biometricapplock.REDACTED"
private const val REDACTED_TITLE = "Content hidden"
private const val REDACTED_TEXT = "Unlock the app to view"
private const val UID_PER_USER_RANGE = 100_000

private val STYLE_EXTRAS =
    arrayOf(
        EXTRA_TEMPLATE,
        Notification.EXTRA_TITLE_BIG,
        Notification.EXTRA_BIG_TEXT,
        Notification.EXTRA_TEXT_LINES,
        Notification.EXTRA_SUB_TEXT,
        Notification.EXTRA_INFO_TEXT,
        Notification.EXTRA_SUMMARY_TEXT,
        Notification.EXTRA_MESSAGES,
        Notification.EXTRA_HISTORIC_MESSAGES,
        Notification.EXTRA_CONVERSATION_TITLE,
        Notification.EXTRA_PICTURE,
        Notification.EXTRA_PICTURE_ICON,
        Notification.EXTRA_LARGE_ICON,
        Notification.EXTRA_LARGE_ICON_BIG,
        Notification.EXTRA_PEOPLE_LIST,
    )

private fun XposedModule.hookNotificationEnqueue(classLoader: ClassLoader): Boolean =
    runHookCatching {
        val nms =
            classLoader.loadClass("com.android.server.notification.NotificationManagerService")
        val methods = nms.declaredMethods.filter { it.name == "enqueueNotificationInternal" }
        check(methods.isNotEmpty()) {
            val candidates =
                nms.declaredMethods.mapTo(sortedSetOf()) { it.name }.filter { "nqueue" in it }
            "enqueueNotificationInternal not found sdk=${Build.VERSION.SDK_INT} " +
                "candidates=$candidates"
        }
        var hooked = 0
        methods.forEach { method ->
            val notifIdx = method.firstArgIndexOfType("Notification")
            if (notifIdx < 0) return@forEach
            val userIdIdx =
                (notifIdx + 1).takeIf {
                    method.parameterTypes.getOrNull(it) == Int::class.javaPrimitiveType
                } ?: -1
            Logger.info(
                "enqueue indices notif=$notifIdx user=$userIdIdx args=${method.parameterCount}",
            )
            hook(method).intercept { chain ->
                val notification = chain.args[notifIdx] as? Notification
                val pkg = chain.args.getOrNull(0) as? String
                val userId =
                    chain.args.getOrNull(userIdIdx) as? Int
                        ?: (chain.args.getOrNull(2) as? Int)?.div(UID_PER_USER_RANGE)
                if (notification != null && pkg != null && userId != null) {
                    runCatching {
                        maybeRedactNotification(notification, pkg, userId)
                    }.onFailure {
                        Logger.warn("notification redaction failed pkg=$pkg: ${it.message}")
                    }
                }
                chain.proceed()
            }
            hooked++
        }
        check(hooked > 0) { "no enqueueNotificationInternal overload carries a Notification" }
        Logger.info("hooked enqueueNotificationInternal overloads=$hooked")
    }.onFailure { Logger.warn("hookNotificationEnqueue not available: ${it.message}") }.isSuccess

@Suppress("DEPRECATION")
private fun maybeRedactNotification(
    notification: Notification,
    pkg: String,
    userId: Int,
) {
    if (!shouldHideNotificationContent()) return
    if ("$pkg:$userId" !in lockedPackages) return
    if (isUnlocked(pkg, userId)) return
    val extras = notification.extras ?: return
    if (extras.getBoolean(EXTRA_REDACTED)) return
    extras.putBoolean(EXTRA_REDACTED, true)
    extras.putCharSequence(Notification.EXTRA_TITLE, REDACTED_TITLE)
    extras.putCharSequence(Notification.EXTRA_TEXT, REDACTED_TEXT)
    STYLE_EXTRAS.forEach { extras.remove(it) }
    notification.tickerText = null
    notification.actions = null
    notification.largeIcon = null
    notification.contentView = null
    notification.bigContentView = null
    notification.headsUpContentView = null
    notification.publicVersion = null
    Logger.info("redacted notification pkg=$pkg user=$userId")
}

private inline fun <T> runHookCatching(block: () -> T): Result<T> =
    try {
        Result.success(block())
    } catch (e: Exception) {
        Result.failure(e)
    } catch (e: LinkageError) {
        Result.failure(e)
    }
