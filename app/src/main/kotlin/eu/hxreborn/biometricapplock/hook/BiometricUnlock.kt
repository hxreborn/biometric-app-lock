package eu.hxreborn.biometricapplock.hook

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.os.Handler
import android.os.SystemClock
import eu.hxreborn.biometricapplock.BiometricAuthActivity
import eu.hxreborn.biometricapplock.util.Logger

// system_server and the auth activity talk through a one-time token in the launch intent, no
// broadcasts or binder. the hook creates a token and redirects the launch to the auth activity, and a
// good auth sends the token back so the hook knows the unlock is real and replays the original.

/**
 * The returning launch carries that token. Consume it (one-shot, so a replayed intent can't unlock
 * again), mark the package unlocked, and hand back the stashed original to resume.
 */
internal fun resolveAuthToken(
    intent: Intent?,
    packageName: String?,
    userId: Int,
): PendingAuth? {
    val token = intent?.getStringExtra(BiometricAuthActivity.EXTRA_AUTH_TOKEN) ?: return null
    val pkg = packageName ?: return null
    val peeked = peekToken(token) ?: return null
    if (peeked.packageName != pkg) {
        val signalCarrier =
            pkg == BiometricAuthActivity.MODULE_PACKAGE &&
                intent.getBooleanExtra(BiometricAuthActivity.EXTRA_RESUME_SIGNAL, false)
        if (!signalCarrier) {
            // the auth activity launch itself carries the token through this intercept pass
            if (pkg != BiometricAuthActivity.MODULE_PACKAGE) {
                Logger.warn("token package mismatch: expected=${peeked.packageName} actual=$pkg")
            }
            return null
        }
    }
    val entry = consumeToken(token) ?: return null
    intent.removeExtra(BiometricAuthActivity.EXTRA_AUTH_TOKEN)
    val target = entry.packageName
    if (entry.existingTaskReplay) {
        val taskId = entry.taskId
        val atms = atmsRef
        if (taskId == null ||
            atms == null ||
            !isLiveTaskMatching(atms, taskId, target, entry.userId)
        ) {
            Logger.warn("aborted stale task unlock pkg=$target taskId=$taskId")
            return null
        }
    }
    // install/uninstall handlers get the action-keyed grant, not the per-pkg unlock map, so an
    // install auth can't silently authorize an uninstall
    if (isSystemHandler(target)) {
        grantSystemHandler(entry.launch?.action)
    } else {
        addUnlocked(target, entry.userId)
        if (entry.allowPinReplay) {
            replayPendingPin(target, entry.userId, entry.taskId)
        }
    }
    Logger.info("unlocked pkg=$target user=${entry.userId}")
    return entry
}

private fun isLiveTaskMatching(
    atms: Any,
    taskId: Int,
    expectedPackage: String,
    expectedUserId: Int,
): Boolean {
    val r = reflection ?: return false
    val lookup = r.taskLookup
    val anyTaskForId = lookup?.anyTaskForId
    val matchMode = lookup?.matchAttachedOrRecents
    if (lookup == null || anyTaskForId == null || matchMode == null) {
        return cachedTaskMatches(taskId, expectedPackage, expectedUserId)
    }
    val rwc =
        runCatching { r.rootWindowContainerField.get(atms) }.getOrNull()
            ?: return cachedTaskMatches(taskId, expectedPackage, expectedUserId)
    val lookupResult = runCatching { anyTaskForId.invoke(rwc, taskId, matchMode) }
    if (lookupResult.isFailure) {
        return cachedTaskMatches(taskId, expectedPackage, expectedUserId)
    }
    val task = lookupResult.getOrNull() ?: return false
    val activities = lookup.activitiesOf(task)
    if (activities != null &&
        activities.any { it.packageName == expectedPackage && it.userId == expectedUserId }
    ) {
        return true
    }
    val userId = runCatching { lookup.userIdField?.getInt(task) }.getOrNull() ?: 0
    if (userId != expectedUserId) return false
    val topPkg = lookup.topActivityOf(task)?.packageName
    val rootPkg = lookup.packageOf(task)
    return topPkg == expectedPackage || rootPkg == expectedPackage
}

private fun cachedTaskMatches(
    taskId: Int,
    expectedPackage: String,
    expectedUserId: Int,
): Boolean {
    val cached = taskCache[taskId] ?: return false
    return cached.packageName == expectedPackage && cached.userId == expectedUserId
}

private fun replayPendingPin(
    pkg: String,
    userId: Int,
    approvedTaskId: Int? = null,
) {
    val taskId = consumePendingPin(pkg, userId, approvedTaskId) ?: return
    val reflection = reflection ?: return
    val atms = atmsRef ?: return
    val startSystemLockTaskMode = reflection.startSystemLockTaskMode ?: return
    val handler = reflection.handlerField.get(atms) as? Handler ?: return
    handler.post {
        if (!isLiveTaskMatching(atms, taskId, pkg, userId)) {
            Logger.warn("skipped stale pin replay pkg=$pkg user=$userId taskId=$taskId")
            return@post
        }
        runCatching { startSystemLockTaskMode.invoke(atms, taskId) }
            .onSuccess { Logger.info("replayed pin pkg=$pkg user=$userId taskId=$taskId") }
            .onFailure { Logger.warn("pin replay failed pkg=$pkg taskId=$taskId: ${it.message}") }
    }
}

/**
 * Launcher path. Rewrite the interceptor's in-flight launch to point at the auth activity so the
 * target never starts, and stash the exact original under the token so a good auth replays it
 * exactly (keeps deep links and non-exported notification targets working). resolveIntent and
 * resolveActivity still have to run or ActivityStarter has no resolved component and crashes.
 */
internal fun tryRedirect(
    interceptor: Any,
    packageName: String,
    className: String,
): Boolean {
    val reflection = reflection ?: return false
    val userId = runCatching { reflection.userIdField.getInt(interceptor) }.getOrDefault(0)
    val callingUid =
        runCatching { reflection.callingUidField.getInt(interceptor) }.getOrDefault(-1)
    val token = createToken(packageName, userId, callingUid)

    val redirected =
        runCatching {
            val originalIntent =
                runCatching { reflection.intentField.get(interceptor) as? Intent }.getOrNull()
            val userId = reflection.userIdField.getInt(interceptor)

            val authIntent =
                buildAuthIntent(
                    packageName,
                    userId,
                    token,
                    shouldUseOpaqueUnlockPrompt(),
                    className,
                )
            originalIntent?.let { stashLaunch(token, it) }
            rewriteLaunch(interceptor, authIntent)
        }.onFailure {
            discardToken(token)
            Logger.error("redirect failed: ${it.message}", it)
        }.isSuccess

    if (redirected) {
        Logger.info("redirected pkg=$packageName comp=$className")
        return true
    }
    return blockLaunch(interceptor, packageName, userId)
}

/**
 * Points the in-flight launch at [intent]. ActivityStarter carries on with whatever the interceptor
 * holds, so every field the resolved target implies has to move with it or the original still runs.
 */
internal fun rewriteLaunch(
    interceptor: Any,
    intent: Intent,
    resumeUserId: Int? = null,
    resumeCallingUid: Int? = null,
) {
    val reflection = reflection ?: error("reflection unavailable")
    val activityTaskSupervisor = reflection.supervisorField.get(interceptor)
    val realPid = reflection.realCallingPidField.getInt(interceptor)
    val realUid = reflection.realCallingUidField.getInt(interceptor)

    val originalUserId = reflection.userIdField.getInt(interceptor)
    val originalCallingUid = reflection.callingUidField.getInt(interceptor)

    val userId = resumeUserId ?: 0
    val startFlags = reflection.startFlagsField.getInt(interceptor)

    val resolveArgs =
        if (reflection.resolveIntent.parameterCount >= 6) {
            // A14+ (API 34+) takes a trailing callingPid arg
            arrayOf(intent, null, userId, 0, realUid, realPid)
        } else {
            // A13 (API 33) has no callingPid arg
            arrayOf(intent, null, userId, 0, realUid)
        }
    val resolvedInfo = reflection.resolveIntent.invoke(activityTaskSupervisor, *resolveArgs)
    val activityInfo =
        reflection.resolveActivity.invoke(
            activityTaskSupervisor,
            intent,
            resolvedInfo,
            startFlags,
            null,
        ) as? ActivityInfo
            ?: error(
                "unresolved ${intent.component ?: intent.action} rInfo=${resolvedInfo != null} user=$userId",
            )

    reflection.intentField.set(interceptor, intent)
    reflection.resolvedInfoField.set(interceptor, resolvedInfo)
    reflection.activityInfoField.set(interceptor, activityInfo)
    reflection.callingPidField.setInt(interceptor, realPid)
    reflection.callingUidField.setInt(interceptor, resumeCallingUid ?: originalCallingUid)
    reflection.userIdField.setInt(interceptor, resumeUserId ?: 0)
    reflection.resolvedTypeField.set(interceptor, null)
}

/**
 * Last resort when the prompt cannot be resolved, which happens in the seconds after boot before
 * PackageManager can see the module. Sending the launch home keeps the locked app shut, since
 * ActivityStarter has no way to cancel a start and letting it run would open the app unauthenticated.
 */
internal fun redirectToHome(
    interceptor: Any,
    userId: Int? = null,
): Boolean {
    val home =
        Intent(Intent.ACTION_MAIN).apply {
            addCategory(Intent.CATEGORY_HOME)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
    return runCatching { rewriteLaunch(interceptor, home, resumeUserId = userId) }.isSuccess
}

internal fun redirectToResumeSignal(
    interceptor: Any,
    userId: Int? = null,
): Boolean {
    val signal =
        Intent().apply {
            component =
                ComponentName(
                    BiometricAuthActivity.MODULE_PACKAGE,
                    BiometricAuthActivity.AUTH_ACTIVITY,
                )
            putExtra(BiometricAuthActivity.EXTRA_RESUME_SIGNAL, true)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION)
        }
    return runCatching { rewriteLaunch(interceptor, signal, resumeUserId = userId) }.isSuccess
}

internal fun blockLaunch(
    interceptor: Any,
    packageName: String,
    userId: Int? = null,
): Boolean {
    val blocked = redirectToHome(interceptor, userId)
    if (blocked) {
        Logger.warn("blocked pkg=$packageName, prompt unresolvable, sent home")
    } else {
        Logger.error("pkg=$packageName opens unauthenticated, neither prompt nor home resolvable")
    }
    return blocked
}

/**
 * The installer aborts a session dialog unless the caller owns the session.
 */
internal fun resumeInPlace(
    interceptor: Any,
    auth: PendingAuth,
): Boolean {
    val launch = auth.launch ?: return false
    if (auth.callingUid < 0) return false
    return runCatching { rewriteLaunch(interceptor, launch, auth.userId, auth.callingUid) }
        .onFailure { Logger.warn("in-place resume failed pkg=${auth.packageName}: ${it.message}") }
        .isSuccess
}

/**
 * Replay the stashed original from the system_server context (uid 1000). That is what makes resume
 * reliable: it holds START_ANY_ACTIVITY and skips background-launch limits, so the exact task comes
 * forward and deep links / non-exported targets land. Post off the lock, mGlobalLock is held upstream.
 */
internal fun resumeOriginalLaunch(auth: PendingAuth) {
    val reflection = reflection ?: return
    val atms = atmsRef ?: return
    val handler = reflection.handlerField.get(atms) as? Handler ?: return
    val context = reflection.contextField.get(atms) as? Context ?: return
    val taskId = if (auth.existingTaskReplay) auth.taskId else null
    val startFromRecents = reflection.startActivityFromRecents
    val original = auth.launch
    if (taskId == null && original == null) return
    val launch =
        if (auth.existingTaskReplay) {
            null
        } else {
            original?.let {
                Intent(it).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    // the replay runs as the system uid, so without this hint the installer
                    // would stack an unknown-sources warning in front of its dialog
                    if (isSystemHandler(auth.packageName)) {
                        putExtra(Intent.EXTRA_NOT_UNKNOWN_SOURCE, true)
                    }
                }
            }
        }
    val userHandle = reflection.userHandleOf.invoke(null, auth.userId)
    handler.post {
        if (auth.existingTaskReplay) {
            if (taskId == null ||
                startFromRecents == null ||
                !isLiveTaskMatching(atms, taskId, auth.packageName, auth.userId)
            ) {
                Logger.warn("skipped stale task replay pkg=${auth.packageName} taskId=$taskId")
                return@post
            }
            runCatching {
                val rc = startFromRecents.invoke(atms, taskId, null) as? Int ?: -1
                if (rc < 0) Logger.warn("task resume returned rc=$rc taskId=$taskId")
            }.onFailure {
                Logger.warn("task resume failed taskId=$taskId: ${it.message}")
            }
            return@post
        }
        if (launch == null) return@post
        regrantUriPermissions(auth, launch)
        runCatching {
            reflection.startActivityAsUser.invoke(context, launch, userHandle)
        }.onFailure {
            Logger.error(
                "resume launch failed: ${it.message}",
                it,
            )
        }
    }
}

/**
 * The replay runs as the system uid, which AOSP refuses to mint content grants for, so the target
 * would launch without access to a content:// payload and crash reading it (e.g. the installer
 * staging a downloaded APK). Re-issue the original caller's grants before replaying.
 */
private fun regrantUriPermissions(
    auth: PendingAuth,
    launch: Intent,
) {
    if (auth.callingUid < 0) return
    val grantFlags =
        Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
    if (launch.flags and grantFlags == 0) return
    if (launch.data == null && launch.clipData == null) return
    val reflection = reflection ?: return
    val ugmi = reflection.uriGrantsInternal ?: return
    val check = reflection.checkGrantUriPermissionFromIntent
    val grant = reflection.grantUriPermissionUncheckedFromIntent
    if (check == null || grant == null) {
        Logger.warn("uri regrant unavailable pkg=${auth.packageName}")
        return
    }
    runCatching {
        val needed =
            check
                .invoke(ugmi, launch, auth.callingUid, auth.packageName, auth.userId)
                ?: return
        grant.invoke(ugmi, needed, null)
        Logger.debug {
            "regranted uris pkg=${auth.packageName} uid=${auth.callingUid} uri=${launch.data}"
        }
    }.onFailure {
        Logger.warn("uri regrant failed pkg=${auth.packageName}: ${it.message}")
    }
}

// a recents launch and the resume it triggers would post the same prompt twice
// short window so a dismissed prompt still re-posts on the next return to the app
private const val AUTH_POST_DEDUPE_MS = 250L

private val authPostLock = Any()

private var lastAuthPostKey: String? = null

private var lastAuthPostTaskId: Int? = null

private var lastAuthPostToken: String? = null

private var lastAuthPostAllowPinReplay = true

private var lastAuthPostAt = 0L

private class AuthPostClaim(
    val newToken: String? = null,
    val upgradedWakeToken: String? = null,
)

private fun claimAuthPost(
    key: String,
    entry: TaskEntry,
    allowPinReplay: Boolean,
    canReplayTask: Boolean,
    canUpgradeWake: Boolean,
): AuthPostClaim =
    synchronized(authPostLock) {
        val now = SystemClock.elapsedRealtime()
        if (key == lastAuthPostKey && now - lastAuthPostAt < AUTH_POST_DEDUPE_MS) {
            val activeToken = lastAuthPostToken
            val newTaskId = entry.taskId
            val taskChanged = newTaskId != null && newTaskId != lastAuthPostTaskId
            val upgradedWake = !lastAuthPostAllowPinReplay && canUpgradeWake
            val allowUpdate =
                activeToken != null &&
                    allowPinReplay &&
                    ((lastAuthPostAllowPinReplay && taskChanged) || upgradedWake)
            if (allowUpdate) {
                if (newTaskId != null) lastAuthPostTaskId = newTaskId
                lastAuthPostAllowPinReplay = true
                updateTokenTaskId(
                    activeToken,
                    newTaskId,
                    enableTaskReplay = canReplayTask,
                    enablePinReplay = true,
                )
                if (upgradedWake) {
                    return@synchronized AuthPostClaim(upgradedWakeToken = activeToken)
                }
            }
            return@synchronized AuthPostClaim()
        }
        val token =
            createToken(
                entry.packageName,
                entry.userId,
                taskId = entry.taskId,
                allowPinReplay = allowPinReplay,
            )
        lastAuthPostKey = key
        lastAuthPostTaskId = entry.taskId
        lastAuthPostToken = token
        lastAuthPostAllowPinReplay = allowPinReplay
        lastAuthPostAt = now
        AuthPostClaim(newToken = token)
    }

internal fun clearAuthPostDedupe(
    taskId: Int,
    removedKeys: Set<String> = emptySet(),
) {
    synchronized(authPostLock) {
        val unboundWakeMatch =
            !lastAuthPostAllowPinReplay &&
                lastAuthPostTaskId == null &&
                lastAuthPostKey in removedKeys
        if (lastAuthPostTaskId == taskId || unboundWakeMatch) {
            lastAuthPostKey = null
            lastAuthPostTaskId = null
            lastAuthPostToken = null
            lastAuthPostAllowPinReplay = true
            lastAuthPostAt = 0L
        }
    }
}

private fun clearAuthPostDedupeForToken(token: String) {
    synchronized(authPostLock) {
        if (lastAuthPostToken == token) {
            lastAuthPostKey = null
            lastAuthPostTaskId = null
            lastAuthPostToken = null
            lastAuthPostAllowPinReplay = true
            lastAuthPostAt = 0L
        }
    }
}

private fun resolveLauncherIntent(
    reflection: SystemServerReflection,
    context: Context,
    packageName: String,
    userId: Int,
): Intent? {
    val userHandle = reflection.userHandleOf.invoke(null, userId) as android.os.UserHandle
    val userContext =
        Context::class.java
            .getMethod(
                "createContextAsUser",
                android.os.UserHandle::class.java,
                Int::class.javaPrimitiveType,
            ).invoke(context, userHandle, 0) as Context
    return userContext.packageManager.getLaunchIntentForPackage(packageName)
}

/**
 * Recents and transition paths. No in-flight intent to rewrite, so just start the auth activity off
 * the lock. Nothing gets stashed, so after auth the tokened launcher intent re-enters and opens the
 * app fresh ([resolveAuthToken] hands back a null launch and the hook just proceeds it) instead of
 * restoring the exact task.
 */
internal fun postAuthLaunch(
    activityTaskManagerService: Any,
    entry: TaskEntry,
    forceOpaque: Boolean = false,
    allowPinReplay: Boolean = true,
    canUpgradeWake: Boolean = false,
) {
    val reflection = reflection ?: return
    val handler = reflection.handlerField.get(activityTaskManagerService) as Handler
    val context = reflection.contextField.get(activityTaskManagerService) as Context
    val claim =
        claimAuthPost(
            "${entry.packageName}:${entry.userId}",
            entry,
            allowPinReplay,
            canReplayTask = reflection.startActivityFromRecents != null,
            canUpgradeWake = canUpgradeWake,
        )
    claim.upgradedWakeToken?.let { upgradedToken ->
        handler.post {
            runCatching {
                resolveLauncherIntent(reflection, context, entry.packageName, entry.userId)?.let {
                    stashLaunch(upgradedToken, it, existingTaskReplay = false)
                }
            }.onFailure {
                Logger.warn("failed to upgrade wake launcher intent: ${it.message}")
            }
        }
        return
    }
    val token = claim.newToken ?: return
    val intent =
        buildAuthIntent(
            entry.packageName,
            entry.userId,
            token,
            forceOpaque || shouldUseOpaqueUnlockPrompt(),
            className = entry.topActivity,
        )

    handler.post {
        runCatching {
            val pinReplayAllowed = peekToken(token)?.allowPinReplay ?: allowPinReplay
            if (!pinReplayAllowed) {
                if (entry.taskId != null && reflection.startActivityFromRecents != null) {
                    stashLaunch(token, null, existingTaskReplay = true)
                }
            } else {
                val launcherIntent =
                    resolveLauncherIntent(reflection, context, entry.packageName, entry.userId)
                if (launcherIntent != null) {
                    stashLaunch(token, launcherIntent, existingTaskReplay = false)
                } else if (entry.taskId != null && reflection.startActivityFromRecents != null) {
                    stashLaunch(token, null, existingTaskReplay = true)
                }
            }
        }.onFailure {
            Logger.warn("failed to stash launcher intent: ${it.message}")
        }

        val currentToken = peekToken(token) ?: return@post
        if (!currentToken.allowPinReplay) {
            val top =
                runCatching {
                    reflection.findTopResumedActivity(activityTaskManagerService)
                }.getOrNull()
            val stillForeground =
                top != null &&
                    top.packageName == entry.packageName &&
                    top.userId == entry.userId &&
                    (entry.taskId == null || top.taskId == null || top.taskId == entry.taskId)
            if (!stillForeground || isUnlocked(entry.packageName, entry.userId)) {
                val cancelled =
                    synchronized(authPostLock) {
                        val latest = peekToken(token)
                        if (latest == null || latest.allowPinReplay) {
                            false
                        } else {
                            discardToken(token)
                            if (lastAuthPostToken == token) {
                                lastAuthPostKey = null
                                lastAuthPostTaskId = null
                                lastAuthPostToken = null
                                lastAuthPostAllowPinReplay = true
                                lastAuthPostAt = 0L
                            }
                            true
                        }
                    }
                if (cancelled) return@post
            }
        }
        runCatching {
            context.startActivity(intent)
        }.onFailure {
            discardToken(token)
            clearAuthPostDedupeForToken(token)
            Logger.error("posted auth launch failed: ${it.message}", it)
        }
    }
}

/**
 * Uninstall backstop prompt, fired from the deletePackageX hook. No token round-trip and no
 * resume: the prompt writes a grant timestamp to remote prefs and the hook reads it when the
 * caller retries. Always opaque, there is no foreground task behind it to surface.
 */
internal fun launchUninstallAuth(targetPackage: String?) {
    val reflection = reflection ?: return
    val atms = atmsRef ?: return
    val handler = reflection.handlerField.get(atms) as? Handler ?: return
    val context = reflection.contextField.get(atms) as? Context ?: return
    val intent =
        Intent().apply {
            component =
                ComponentName(
                    BiometricAuthActivity.MODULE_PACKAGE,
                    BiometricAuthActivity.OPAQUE_AUTH_ACTIVITY,
                )
            putExtra(BiometricAuthActivity.EXTRA_UNINSTALL_AUTH, true)
            if (!targetPackage.isNullOrEmpty()) {
                putExtra(BiometricAuthActivity.EXTRA_TARGET_PKG, targetPackage)
            }
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
    val userHandle = reflection.userHandleOf.invoke(null, -2) // -2 = UserHandle.USER_CURRENT
    handler.post {
        runCatching {
            reflection.startActivityAsUser.invoke(context, intent, userHandle)
        }.onFailure {
            Logger.error("uninstall auth launch failed: ${it.message}", it)
        }
    }
}

// translucent by default, opaque is the compat fallback for OEMs that cancel the see-through prompt
private fun buildAuthIntent(
    targetPackageName: String,
    targetUserId: Int,
    token: String,
    opaque: Boolean,
    className: String? = null,
) = Intent().apply {
    val authActivity =
        if (opaque) {
            BiometricAuthActivity.OPAQUE_AUTH_ACTIVITY
        } else {
            BiometricAuthActivity.AUTH_ACTIVITY
        }
    component = ComponentName(BiometricAuthActivity.MODULE_PACKAGE, authActivity)
    putExtra(BiometricAuthActivity.EXTRA_TARGET_PKG, targetPackageName)
    putExtra(BiometricAuthActivity.EXTRA_TARGET_USER_ID, targetUserId)
    putExtra(BiometricAuthActivity.EXTRA_AUTH_TOKEN, token)
    if (!className.isNullOrEmpty()) {
        putExtra(BiometricAuthActivity.EXTRA_TARGET_ACTIVITY, className)
    }
    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
}
