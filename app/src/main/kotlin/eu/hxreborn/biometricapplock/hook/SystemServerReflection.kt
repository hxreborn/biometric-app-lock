package eu.hxreborn.biometricapplock.hook

import android.content.ComponentName
import android.content.Intent
import android.os.Build
import eu.hxreborn.biometricapplock.util.Logger
import java.lang.reflect.Executable
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.util.function.Consumer

@Volatile
internal var reflection: SystemServerReflection? = null

// intercept arg count drifts by API: 8 on A13, 9 on A14, 10 on A15, 11 on A16
internal fun ClassLoader.findMethod(
    className: String,
    methodName: String,
    argCount: Int,
): Executable {
    val cls = loadClass(className)
    val named = cls.declaredMethods.filter { it.name == methodName }
    named.firstOrNull { it.parameterCount == argCount }?.let { return it }
    // take the widest overload when nothing matches the exact arg count
    named.maxByOrNull { it.parameterCount }?.let {
        Logger.warn(
            "$className.$methodName arg count drift expected=$argCount " +
                "actual=${it.parameterCount} sdk=${Build.VERSION.SDK_INT}",
        )
        return it
    }
    error(
        "$className.$methodName($argCount args) not found sdk=${Build.VERSION.SDK_INT} " +
            "candidates=${named.map { it.parameterCount }}",
    )
}

// match an arg by type so a position shift across API levels does not break the hook
internal fun Executable.firstArgIndexOfType(typeName: String): Int =
    parameterTypes.indexOfFirst { it.simpleName == typeName || it.name == typeName }

// try framework class names in order so a package move or rename still resolves
internal fun ClassLoader.anyClassFromNames(vararg names: String): Class<*> {
    for (name in names) {
        val cls = runCatching { loadClass(name) }.getOrNull()
        if (cls != null) return cls
    }
    error("no class from ${names.toList()} sdk=${Build.VERSION.SDK_INT}")
}

// these framework members are package-private in AOSP so getField and getMethod miss them
internal fun Class<*>.requiredField(name: String): Field =
    getDeclaredField(name).apply { isAccessible = true }

internal fun Class<*>.requiredMethod(
    name: String,
    vararg params: Class<*>?,
): Method = getDeclaredMethod(name, *params).apply { isAccessible = true }

internal fun Class<*>.optionalField(vararg names: String): Field? {
    for (name in names) {
        runCatching { getDeclaredField(name).apply { isAccessible = true } }
            .getOrNull()
            ?.let { return it }
    }
    Logger.warn("optional field absent $simpleName.${names.joinToString("/")}")
    return null
}

internal fun Class<*>.optionalMethod(
    name: String,
    argCount: Int? = null,
): Method? {
    declaredMethods
        .filter { it.name == name && (argCount == null || it.parameterCount == argCount) }
        .minByOrNull { it.parameterCount }
        ?.let { return it.apply { isAccessible = true } }
    Logger.warn("optional method absent $simpleName.$name")
    return null
}

internal fun Class<*>.findMethodInHierarchy(
    names: List<String>,
    filter: (Method) -> Boolean = { true },
): Method? {
    for (name in names) {
        var curr: Class<*>? = this
        while (curr != null && curr != Any::class.java) {
            val matches = curr.declaredMethods.filter { it.name == name && filter(it) }
            matches.minByOrNull { it.parameterCount }?.let {
                return it.apply { isAccessible = true }
            }
            curr = curr.superclass
        }
    }
    return null
}

internal fun Class<*>.optionalIntConst(name: String): Int? {
    runCatching { getDeclaredField(name).apply { isAccessible = true }.getInt(null) }
        .getOrNull()
        ?.let { return it }
    Logger.warn("optional const absent $simpleName.$name")
    return null
}

internal class SystemServerReflection(
    cl: ClassLoader,
) {
    private val activityStartInterceptorClass =
        cl.loadClass("com.android.server.wm.ActivityStartInterceptor")
    private val activityTaskSupervisorClass =
        cl.anyClassFromNames(
            "com.android.server.wm.ActivityTaskSupervisor",
            "com.android.server.wm.ActivityStackSupervisor",
        )
    private val activityTaskManagerServiceClass =
        cl.loadClass("com.android.server.wm.ActivityTaskManagerService")
    private val activityRecordClass = cl.loadClass("com.android.server.wm.ActivityRecord")

    val activityRecordPackageNameField: Field = activityRecordClass.requiredField("packageName")
    val activityRecordUserIdField: Field = activityRecordClass.requiredField("mUserId")
    val activityRecordComponentField: Field? =
        activityRecordClass.optionalField("mActivityComponent")
    val activityRecordOccludesParent: Method? =
        activityRecordClass.optionalMethod("occludesParent", argCount = 0)

    private val taskInfoClass = cl.loadClass("android.app.TaskInfo")
    val taskInfoUserIdField: Field = taskInfoClass.requiredField("userId")

    val taskLookup: TaskLookup? =
        runCatching { TaskLookup(cl) }
            .onFailure { Logger.warn("task lookup init failed: ${it.message}") }
            .getOrNull()

    val intentField: Field = activityStartInterceptorClass.requiredField("mIntent")
    val resolvedInfoField: Field = activityStartInterceptorClass.requiredField("mRInfo")
    val activityInfoField: Field = activityStartInterceptorClass.requiredField("mAInfo")
    val callingPidField: Field = activityStartInterceptorClass.requiredField("mCallingPid")
    val callingUidField: Field = activityStartInterceptorClass.requiredField("mCallingUid")
    val realCallingPidField: Field = activityStartInterceptorClass.requiredField("mRealCallingPid")
    val realCallingUidField: Field = activityStartInterceptorClass.requiredField("mRealCallingUid")
    val resolvedTypeField: Field = activityStartInterceptorClass.requiredField("mResolvedType")
    val supervisorField: Field = activityStartInterceptorClass.requiredField("mSupervisor")
    val userIdField: Field = activityStartInterceptorClass.requiredField("mUserId")
    val startFlagsField: Field = activityStartInterceptorClass.requiredField("mStartFlags")

    // resolveIntent is 5 args on A13 and 6 on A14+ (added callingPid), match by name
    val resolveIntent: Method =
        activityTaskSupervisorClass.declaredMethods
            .filter { it.name == "resolveIntent" }
            .maxByOrNull { it.parameterCount }
            ?.apply { isAccessible = true }
            ?: error("ActivityTaskSupervisor.resolveIntent not found")

    val resolveActivity: Method =
        activityTaskSupervisorClass.requiredMethod(
            "resolveActivity",
            Intent::class.java,
            cl.loadClass("android.content.pm.ResolveInfo"),
            Int::class.javaPrimitiveType,
            cl.loadClass("android.app.ProfilerInfo"),
        )

    val activityTaskManagerServiceField: Field =
        activityTaskSupervisorClass.requiredField("mService")
    val contextField: Field = activityTaskManagerServiceClass.requiredField("mContext")
    val startActivityAsUser: Method by lazy {
        contextField.type.getMethod(
            "startActivityAsUser",
            Intent::class.java,
            android.os.UserHandle::class.java,
        )
    }
    val userHandleOf: Method by lazy {
        android.os.UserHandle::class.java.getMethod("of", Int::class.javaPrimitiveType)
    }

    private val uriGrantsManagerInternalClass =
        cl.loadClass("com.android.server.uri.UriGrantsManagerInternal")

    // system_server-internal singleton registry, the only path to UriGrantsManagerInternal
    val uriGrantsInternal: Any? by lazy {
        runCatching {
            cl
                .loadClass("com.android.server.LocalServices")
                .getMethod("getService", Class::class.java)
                .invoke(null, uriGrantsManagerInternalClass)
        }.getOrNull()
    }

    // skips uri regrant on ROMs that removed these methods
    val checkGrantUriPermissionFromIntent: Method? =
        uriGrantsManagerInternalClass.declaredMethods
            .filter { it.name == "checkGrantUriPermissionFromIntent" }
            .minByOrNull { it.parameterCount }
            ?.apply { isAccessible = true }

    val grantUriPermissionUncheckedFromIntent: Method? =
        uriGrantsManagerInternalClass.declaredMethods
            .filter { it.name == "grantUriPermissionUncheckedFromIntent" }
            .minByOrNull { it.parameterCount }
            ?.apply { isAccessible = true }
    val handlerField: Field =
        activityTaskManagerServiceClass.getDeclaredField("mH").apply { isAccessible = true }

    val startSystemLockTaskMode: Method? =
        activityTaskManagerServiceClass.optionalMethod("startSystemLockTaskMode", argCount = 1)
    val startActivityFromRecents: Method? =
        activityTaskManagerServiceClass.optionalMethod("startActivityFromRecents", argCount = 2)

    val rootWindowContainerField: Field =
        activityTaskManagerServiceClass.requiredField("mRootWindowContainer")
    private val getTopResumedActivity: Method by lazy {
        rootWindowContainerField.type.requiredMethod("getTopResumedActivity")
    }
    private val packageNameField: Field by lazy {
        getTopResumedActivity.returnType.requiredField("packageName")
    }
    private val userIdFieldTop: Field by lazy {
        getTopResumedActivity.returnType.requiredField("mUserId")
    }
    val refreshSecureSurfaceState: Method by lazy {
        rootWindowContainerField.type.requiredMethod("refreshSecureSurfaceState")
    }

    private val activityComponentField: Field? by lazy {
        getTopResumedActivity.returnType.optionalField("mActivityComponent")
    }
    private val activityIntentField: Field? by lazy {
        getTopResumedActivity.returnType.optionalField("intent")
    }
    private val activityGetTask: Method? by lazy {
        getTopResumedActivity.returnType.findMethodInHierarchy(listOf("getTask")) {
            it.parameterCount == 0
        }
    }

    data class TopActivityInfo(
        val packageName: String,
        val userId: Int,
        val className: String?,
        val intent: Intent? = null,
        val taskId: Int? = null,
    )

    fun findTopResumedActivity(activityTaskManagerService: Any): TopActivityInfo? {
        val rootWindowContainer =
            rootWindowContainerField.get(activityTaskManagerService) ?: return null
        val topResumedActivityRecord =
            getTopResumedActivity.invoke(rootWindowContainer) ?: return null
        val component = activityComponentField?.get(topResumedActivityRecord) as? ComponentName
        val pkg =
            component?.packageName
                ?: (packageNameField.get(topResumedActivityRecord) as? String)
                ?: return null
        val userId = userIdFieldTop.get(topResumedActivityRecord) as? Int ?: 0
        val className = component?.className
        val task = runCatching { activityGetTask?.invoke(topResumedActivityRecord) }.getOrNull()
        val taskId = task?.let { taskLookup?.taskIdOf(it) }
        val activityIntent =
            runCatching {
                activityIntentField?.get(topResumedActivityRecord) as? Intent
            }.getOrNull()?.takeIf { it.matchesPackage(pkg) }
        val taskIntent =
            task?.let { taskLookup?.intentOf(it) }?.takeIf { it.matchesPackage(pkg) }
        val intent =
            activityIntent
                ?: taskIntent
                ?: component?.let { Intent().apply { this.component = it } }
        return TopActivityInfo(pkg, userId, className, intent, taskId)
    }

    private fun Intent.matchesPackage(pkg: String): Boolean =
        (component?.packageName ?: `package`) == pkg

    fun findTopResumedPackageKey(activityTaskManagerService: Any): String? {
        val info = findTopResumedActivity(activityTaskManagerService) ?: return null
        return "${info.packageName}:${info.userId}"
    }
}

// Recents/task reflection, isolated from SystemServerReflection so an OEM-stripped symbol never
// fails the whole init. Every member is optional and self-reports when absent, the hooks degrade
// per capability: no package reader means cache-only entries, no anyTaskForId means no live
// taskId lookup. A new OEM group should follow this shape, optional members plus a capability().
internal class TaskLookup(
    cl: ClassLoader,
) {
    private val taskClass = cl.loadClass("com.android.server.wm.Task")
    private val rootWindowContainerClass: Class<*>? =
        runCatching { cl.loadClass("com.android.server.wm.RootWindowContainer") }.getOrNull()

    val userIdField: Field? = taskClass.optionalField("mUserId")
    private val taskIdField: Field? = taskClass.optionalField("mTaskId")
    private val getTaskIdMethod: Method? =
        if (taskIdField == null) {
            taskClass.findMethodInHierarchy(listOf("getTaskId")) { it.parameterCount == 0 }
        } else {
            null
        }

    // three independent ways to read the package off a Task, any one surviving is enough
    private val realActivityField: Field? = taskClass.optionalField("realActivity")
    private val intentField: Field? = taskClass.optionalField("intent")
    private val getBaseIntent: Method? = taskClass.optionalMethod("getBaseIntent")

    // resolves a taskId to its live Task, absent on OneUI so the recents resolver stays cache-only
    val anyTaskForId: Method? =
        rootWindowContainerClass?.optionalMethod(
            "anyTaskForId",
            argCount = 2,
        )
    val matchAttachedOrRecents: Int? =
        rootWindowContainerClass?.optionalIntConst("MATCH_ATTACHED_TASK_OR_RECENT_TASKS")

    fun packageOf(task: Any): String? {
        (realActivityField?.get(task) as? ComponentName)?.packageName?.let { return it }
        (intentField?.get(task) as? Intent)?.component?.packageName?.let { return it }
        (getBaseIntent?.invoke(task) as? Intent)?.component?.packageName?.let { return it }
        return null
    }

    fun realActivityOf(task: Any): ComponentName? = realActivityField?.get(task) as? ComponentName

    fun taskIdOf(task: Any): Int? {
        runCatching { taskIdField?.getInt(task) }.getOrNull()?.let { return it }
        return runCatching { getTaskIdMethod?.invoke(task) as? Int }.getOrNull()
    }

    private val getTopActivityMethod: Method? =
        taskClass.findMethodInHierarchy(
            listOf("getTopNonFinishingActivity", "getTopActivity", "topRunningActivity"),
        ) { method ->
            when (method.name) {
                "getTopNonFinishingActivity" -> {
                    method.parameterCount == 0 ||
                        (
                            method.parameterCount == 1 &&
                                method.parameterTypes[0] == Boolean::class.javaPrimitiveType
                        )
                }

                "getTopActivity" -> {
                    (
                        method.parameterCount == 2 &&
                            method.parameterTypes[0] == Boolean::class.javaPrimitiveType &&
                            method.parameterTypes[1] == Boolean::class.javaPrimitiveType
                    ) ||
                        (
                            method.parameterCount == 1 &&
                                method.parameterTypes[0] == Boolean::class.javaPrimitiveType
                        )
                }

                "topRunningActivity" -> {
                    method.parameterCount == 0
                }

                else -> {
                    false
                }
            }
        }

    data class TaskActivity(
        val packageName: String,
        val className: String,
        val userId: Int,
        val occludesParent: Boolean,
    )

    private val forAllActivitiesMethod: Method? =
        taskClass.findMethodInHierarchy(listOf("forAllActivities")) {
            it.parameterCount == 1 && it.parameterTypes[0] == Consumer::class.java
        }
    private val activityRecordClass: Class<*>? =
        runCatching { cl.loadClass("com.android.server.wm.ActivityRecord") }.getOrNull()
    private val activityRecordComponentField: Field? =
        activityRecordClass?.optionalField("mActivityComponent")
    private val activityRecordUserIdField: Field? =
        activityRecordClass?.optionalField("mUserId")
    private val activityRecordFinishingField: Field? =
        activityRecordClass?.optionalField("mFinishing")
            ?: activityRecordClass?.optionalField("finishing")
    private val activityRecordOccludesParent: Method? =
        activityRecordClass?.findMethodInHierarchy(listOf("occludesParent")) {
            it.parameterCount == 0
        }

    fun activitiesOf(
        task: Any,
        includeFinishing: Boolean = false,
    ): List<TaskActivity>? {
        val method = forAllActivitiesMethod ?: return null
        val taskUserId = runCatching { userIdField?.getInt(task) }.getOrNull() ?: 0
        val list = mutableListOf<TaskActivity>()
        val ok =
            runCatching {
                val consumer =
                    Consumer<Any> { record ->
                        if (!includeFinishing) {
                            val finishing =
                                runCatching { activityRecordFinishingField?.getBoolean(record) }
                                    .getOrNull() == true
                            if (finishing) return@Consumer
                        }
                        val comp =
                            activityRecordComponentField?.get(record) as? ComponentName
                                ?: return@Consumer
                        val uid =
                            runCatching { activityRecordUserIdField?.getInt(record) }.getOrNull()
                                ?: taskUserId
                        val occludes =
                            runCatching { activityRecordOccludesParent?.invoke(record) as? Boolean }
                                .getOrNull() ?: true
                        list.add(TaskActivity(comp.packageName, comp.className, uid, occludes))
                    }
                method.invoke(task, consumer)
            }.isSuccess
        return if (ok) list else null
    }

    fun topActivityOf(task: Any): ComponentName? {
        val record =
            runCatching {
                val m = getTopActivityMethod ?: return@runCatching null
                when {
                    m.parameterCount == 0 -> {
                        m.invoke(task)
                    }

                    m.name == "getTopNonFinishingActivity" && m.parameterCount == 1 -> {
                        m.invoke(task, true)
                    }

                    m.name == "getTopActivity" && m.parameterCount == 2 -> {
                        m.invoke(task, false, true)
                    }

                    m.name == "getTopActivity" && m.parameterCount == 1 -> {
                        m.invoke(task, false)
                    }

                    else -> {
                        null
                    }
                }
            }.getOrNull() ?: return null
        return activityRecordComponentField?.get(record) as? ComponentName
    }

    fun intentOf(task: Any): Intent? {
        (intentField?.get(task) as? Intent)?.let { return it }
        (getBaseIntent?.invoke(task) as? Intent)?.let { return it }
        (realActivityField?.get(task) as? ComponentName)?.let {
            return Intent().apply { component = it }
        }
        return null
    }

    // one line naming what this ROM can and can't do, read once at boot
    fun capability(): String {
        val canReadPkg = realActivityField != null || intentField != null || getBaseIntent != null
        val canLiveLookup = anyTaskForId != null && matchAttachedOrRecents != null
        return "taskLookup pkg=$canReadPkg user=${userIdField != null} liveLookup=$canLiveLookup"
    }
}
