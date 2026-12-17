package eu.hxreborn.biometricapplock.hook

import android.content.Intent
import android.os.SystemClock
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

private const val TOKEN_TTL_MS = 2 * 60 * 1000L

internal class PendingAuth(
    val issuedAt: Long,
    val packageName: String,
    val userId: Int,
    val callingUid: Int,
    val launch: Intent?,
    val existingTaskReplay: Boolean = false,
    val taskId: Int? = null,
    val allowPinReplay: Boolean = true,
)

private val pending = ConcurrentHashMap<String, PendingAuth>()

internal fun createToken(
    packageName: String,
    userId: Int = 0,
    callingUid: Int = -1,
    taskId: Int? = null,
    allowPinReplay: Boolean = true,
): String {
    removeExpiredTokens()
    val token = UUID.randomUUID().toString()
    pending[token] =
        PendingAuth(
            SystemClock.elapsedRealtime(),
            packageName,
            userId,
            callingUid,
            null,
            taskId = taskId,
            allowPinReplay = allowPinReplay,
        )
    return token
}

internal fun stashLaunch(
    token: String,
    intent: Intent?,
    existingTaskReplay: Boolean = false,
) {
    pending.computeIfPresent(token) { _, current ->
        PendingAuth(
            current.issuedAt,
            current.packageName,
            current.userId,
            current.callingUid,
            intent?.let { Intent(it) },
            existingTaskReplay,
            current.taskId,
            current.allowPinReplay,
        )
    }
}

internal fun updateTokenTaskId(
    token: String,
    taskId: Int?,
    enableTaskReplay: Boolean = false,
    enablePinReplay: Boolean = false,
) {
    pending.computeIfPresent(token) { _, current ->
        val resolvedTaskId = taskId ?: current.taskId
        val replay =
            current.existingTaskReplay ||
                (enableTaskReplay && resolvedTaskId != null && current.launch == null)
        PendingAuth(
            current.issuedAt,
            current.packageName,
            current.userId,
            current.callingUid,
            current.launch,
            replay,
            resolvedTaskId,
            current.allowPinReplay || enablePinReplay,
        )
    }
}

internal fun discardToken(token: String) {
    pending.remove(token)
}

internal fun discardTokensForTask(
    taskId: Int,
    removedKeys: Set<String> = emptySet(),
) {
    pending.entries.removeIf {
        val v = it.value
        val exactTask = v.taskId == taskId && (v.existingTaskReplay || !v.allowPinReplay)
        val unboundWake =
            !v.allowPinReplay &&
                v.taskId == null &&
                "${v.packageName}:${v.userId}" in removedKeys
        exactTask || unboundWake
    }
}

// removes the token and returns its entry when still valid, else null
internal fun consumeToken(token: String): PendingAuth? {
    val entry = pending.remove(token) ?: return null
    return entry.takeIf { SystemClock.elapsedRealtime() - it.issuedAt <= TOKEN_TTL_MS }
}

// reads without removing so a non-matching launch cannot burn the token
internal fun peekToken(token: String): PendingAuth? =
    pending[token]?.takeIf { SystemClock.elapsedRealtime() - it.issuedAt <= TOKEN_TTL_MS }

private fun removeExpiredTokens() {
    val cutoff = SystemClock.elapsedRealtime() - TOKEN_TTL_MS
    pending.entries.removeIf { it.value.issuedAt < cutoff }
}
