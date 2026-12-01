package com.limelight.local.remote

import android.content.Context
import com.limelight.LimeLog
import com.limelight.local.plugin.LoginPollStatus
import com.limelight.local.plugin.PackageInstallException
import com.limelight.local.plugin.PluginAuthMode
import com.limelight.local.plugin.PluginInstanceEntity
import com.limelight.local.plugin.PluginMediaSource
import com.limelight.local.plugin.PluginPackageManager
import com.limelight.local.stream.QrCodeMatrix
import com.limelight.local.wall.ConfigFormResult
import com.limelight.local.wall.PluginHost
import com.limelight.local.wall.SourceConfigCoordinator
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import okio.ByteString.Companion.toByteString
import org.json.JSONObject
import java.net.URI
import java.security.SecureRandom
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Bounded interactive QR / DEVICE authentication state machine for `:9978`.
 *
 * Enforces:
 * - Isolated per-op QuickJS + staging `storage.enc` / `cookies.enc` via [PluginPackageManager.openIsolatedAuthSession]
 * - Per-scope single-flight serialization (preventing concurrent `start` leaks) + global cap (8 active ops)
 * - Unified instance mutation locking (`PluginMediaSource.sourceIdFor(instanceId)` or `"new:$pluginId"`)
 *   shared with [PhoneRemoteSourcesBridge] and [SourceConfigCoordinator.deletePluginInstance]
 * - Monotonic expiry reaper + uniform HTTP `404` on privacy relock / hidden single-instance / cancel races
 * - Offline inline `<svg>` QR generation via [QrCodeMatrix]
 */
internal object PhoneRemoteAuthManager {

    private const val MAX_ACTIVE_AUTH_OPS = 8
    private const val MIN_AUTH_EXPIRY_SEC = 15L
    private const val MAX_AUTH_EXPIRY_SEC = 900L
    private const val COMPLETED_OP_RETAIN_MS = 30_000L

    private val authRandom = SecureRandom()
    private val authGenCounter = AtomicLong(0L)
    private val authOpsById = ConcurrentHashMap<String, ActiveAuthOp>()
    private val authScopeActiveOp = ConcurrentHashMap<String, String>()
    private val scopeStartLocks = ConcurrentHashMap<String, Mutex>()
    private val authRegistryLock = Any()
    private val authReaperStarted = AtomicBoolean(false)

    private val authReaper = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "dreama-remote-auth-reaper").apply { isDaemon = true }
    }

    private data class CompletedAuthSummary(
        val instanceId: String,
        val sourceId: String,
        val displayName: String,
        val authState: String,
        val authUserName: String,
        val completedAtMonoMs: Long,
    )

    private class ActiveAuthOp(
        val opId: String,
        val scopeKey: String,
        val generation: Long,
        val pluginId: String,
        val targetInstanceId: String?,
        val displayName: String,
        val config: Map<String, JsonElement>,
        val authMode: PluginAuthMode,
        val pluginState: String,
        val expiresAtMonoMs: Long,
        val session: PluginPackageManager.IsolatedPluginAuthSession,
        val packageManager: PluginPackageManager,
        val host: PluginHost,
        val privacyLockGeneration: Int,
        val pollMutex: Mutex = Mutex(),
        @Volatile var cancelled: Boolean = false,
        @Volatile var completed: CompletedAuthSummary? = null,
    )

    private fun scopeStartLockFor(scopeKey: String): Mutex =
        scopeStartLocks.computeIfAbsent(scopeKey) { Mutex() }

    private fun nowMonoMs(): Long = PhoneRemoteSettingsBridge.monotonicClockMs()

    private fun ensureAuthReaperStarted() {
        if (authReaperStarted.compareAndSet(false, true)) {
            authReaper.scheduleWithFixedDelay(
                { runCatching { reapExpiredAuthOps() } },
                15L,
                15L,
                TimeUnit.SECONDS,
            )
        }
    }

    fun startPluginAuthHttp(context: Context, body: JsonObject): RemoteHttpJsonResult {
        val app = context.applicationContext ?: context
        ensureAuthReaperStarted()
        reapExpiredAuthOps()
        val privacy = PhoneRemoteCatalogBridge.currentPrivacySnapshot()
        if (!privacy.loaded) return PhoneRemoteSettingsBridge.notFoundSource()

        val pluginId = body.str("pluginId")?.trim().orEmpty()
        val requestedInstanceId = body.str("instanceId")?.trim().orEmpty()
        val displayName = body.str("displayName")?.trim().orEmpty()
        val cfgObj = body["config"] as? JsonObject ?: JsonObject(emptyMap())
        if (pluginId.isEmpty() && requestedInstanceId.isEmpty()) {
            return PhoneRemoteSettingsBridge.badRequest("缺少 pluginId 或 instanceId")
        }

        return try {
            runBlocking(Dispatchers.IO) {
                val host = PhoneRemoteSettingsBridge.resolvePluginHost(app)
                val pm = host.packageManager()

                val existingInst: PluginInstanceEntity?
                val resolvedPluginId: String
                if (requestedInstanceId.isNotEmpty()) {
                    if (requestedInstanceId in host.pendingInstanceIds.value) {
                        return@runBlocking PhoneRemoteSettingsBridge.notFoundSource()
                    }
                    val found = host.store.getInstance(requestedInstanceId)
                        ?: return@runBlocking PhoneRemoteSettingsBridge.notFoundSource()
                    val sourceId = PluginMediaSource.sourceIdFor(found.instanceId)
                    if (!PhoneRemoteCatalogBridge.isSourceEditableForRemote(sourceId)) {
                        return@runBlocking PhoneRemoteSettingsBridge.notFoundSource()
                    }
                    if (pluginId.isNotEmpty() && found.pluginId != pluginId) {
                        return@runBlocking PhoneRemoteSettingsBridge.badRequest("实例与插件类型不匹配")
                    }
                    existingInst = found
                    resolvedPluginId = found.pluginId
                } else {
                    val pkg = host.store.getPackage(pluginId)
                        ?: return@runBlocking PhoneRemoteSettingsBridge.notFoundSource()
                    if (!pkg.enabled || pkg.needsPermissionReconfirm) {
                        return@runBlocking PhoneRemoteSettingsBridge.notFoundSource()
                    }
                    val m = host.localizeManifest(pkg)
                    if (!m.multiInstance) {
                        val allExisting = host.store.listInstancesForPlugin(pluginId)
                        if (allExisting.isNotEmpty()) {
                            val visibleEditable = allExisting.firstOrNull { inst ->
                                inst.enabled &&
                                    inst.instanceId !in host.pendingInstanceIds.value &&
                                    PhoneRemoteCatalogBridge.isSourceEditableForRemote(PluginMediaSource.sourceIdFor(inst.instanceId))
                            } ?: return@runBlocking PhoneRemoteSettingsBridge.notFoundSource()
                            existingInst = visibleEditable
                        } else {
                            existingInst = null
                        }
                    } else {
                        existingInst = null
                    }
                    resolvedPluginId = pluginId
                }

                val pkg = host.store.getPackage(resolvedPluginId)
                    ?: return@runBlocking PhoneRemoteSettingsBridge.notFoundSource()
                if (!pkg.enabled || pkg.needsPermissionReconfirm) {
                    return@runBlocking PhoneRemoteSettingsBridge.notFoundSource()
                }
                val manifest = host.localizeManifest(pkg)
                if (manifest.auth != PluginAuthMode.QR && manifest.auth != PluginAuthMode.DEVICE) {
                    return@runBlocking PhoneRemoteSettingsBridge.badRequest("该插件不支持扫码或设备码登录")
                }

                val existingCfg = if (existingInst != null) {
                    runCatching { pm.getInstanceConfig(existingInst.instanceId) }.getOrDefault(emptyMap())
                } else {
                    emptyMap()
                }
                val validated = PhoneRemoteSourcesBridge.validateManifestConfig(
                    manifest = manifest,
                    rawCfg = cfgObj,
                    displayName = displayName.ifEmpty { existingInst?.displayName.orEmpty() },
                    existingConfig = existingCfg,
                    isEditing = existingInst != null,
                )
                if (validated is ConfigFormResult.Invalid) {
                    return@runBlocking PhoneRemoteSettingsBridge.badRequest(validated.message)
                }
                val valid = validated as ConfigFormResult.Valid

                val scopeKey = existingInst?.instanceId ?: "new:$resolvedPluginId"
                // Per-scope serialization prevents concurrent start/refresh from leaking staging sessions
                scopeStartLockFor(scopeKey).withLock {
                    cancelAuthOpsForScope(scopeKey)
                    reapExpiredAuthOps()
                    val overCapBeforeOpen = synchronized(authRegistryLock) {
                        authOpsById.values.count { !it.cancelled && it.completed == null } >= MAX_ACTIVE_AUTH_OPS
                    }
                    if (overCapBeforeOpen) {
                        return@withLock RemoteHttpJsonResult(
                            429,
                            """{"ok":false,"error":"同时进行的授权登录任务过多，请稍候重试"}""",
                        )
                    }

                    val session = pm.openIsolatedAuthSession(
                        pluginId = resolvedPluginId,
                        displayName = valid.displayName,
                        config = valid.config,
                        seedFromInstanceId = existingInst?.instanceId,
                    )
                    try {
                        val nowMono = nowMonoMs()
                        val opId = generateAuthOpId()
                        val gen = authGenCounter.incrementAndGet()
                        val privacyFingerprint = privacyLockFingerprint()

                        val (op, responseJson) = if (manifest.auth == PluginAuthMode.QR) {
                            val qrStart = session.source.loginQrStart()
                            val expiresSec = qrStart.expiresInSec.toLong().coerceIn(MIN_AUTH_EXPIRY_SEC, MAX_AUTH_EXPIRY_SEC)
                            val qrSvg = renderQrSvg(qrStart.qr)
                            val safeAuthUrl = sanitizeHttpUrl(qrStart.qr)
                            val createdOp = ActiveAuthOp(
                                opId = opId,
                                scopeKey = scopeKey,
                                generation = gen,
                                pluginId = resolvedPluginId,
                                targetInstanceId = existingInst?.instanceId,
                                displayName = valid.displayName,
                                config = valid.config,
                                authMode = PluginAuthMode.QR,
                                pluginState = qrStart.state,
                                expiresAtMonoMs = nowMono + expiresSec * 1000L,
                                session = session,
                                packageManager = pm,
                                host = host,
                                privacyLockGeneration = privacyFingerprint,
                            )
                            val out = JSONObject().apply {
                                put("ok", true)
                                put("authOpId", opId)
                                put("authMode", "qr")
                                put("pluginId", resolvedPluginId)
                                put("pluginName", manifest.name)
                                put("instanceId", existingInst?.instanceId ?: "")
                                put("isReauth", existingInst != null)
                                put("qrSvg", qrSvg ?: "")
                                put("authUrl", safeAuthUrl ?: JSONObject.NULL)
                                put("hint", qrStart.hint)
                                put("expiresInSec", expiresSec)
                                put("status", "pending")
                            }
                            createdOp to out.toString()
                        } else {
                            val devStart = session.source.loginDeviceStart()
                            val expiresSec = devStart.expiresInSec.toLong().coerceIn(MIN_AUTH_EXPIRY_SEC, MAX_AUTH_EXPIRY_SEC)
                            val safeVerifyUrl = sanitizeHttpUrl(devStart.url)
                            val qrSvg = safeVerifyUrl?.let { renderQrSvg(it) }
                            val createdOp = ActiveAuthOp(
                                opId = opId,
                                scopeKey = scopeKey,
                                generation = gen,
                                pluginId = resolvedPluginId,
                                targetInstanceId = existingInst?.instanceId,
                                displayName = valid.displayName,
                                config = valid.config,
                                authMode = PluginAuthMode.DEVICE,
                                pluginState = devStart.state,
                                expiresAtMonoMs = nowMono + expiresSec * 1000L,
                                session = session,
                                packageManager = pm,
                                host = host,
                                privacyLockGeneration = privacyFingerprint,
                            )
                            val out = JSONObject().apply {
                                put("ok", true)
                                put("authOpId", opId)
                                put("authMode", "device")
                                put("pluginId", resolvedPluginId)
                                put("pluginName", manifest.name)
                                put("instanceId", existingInst?.instanceId ?: "")
                                put("isReauth", existingInst != null)
                                put("userCode", devStart.code)
                                put("authUrl", safeVerifyUrl ?: JSONObject.NULL)
                                put("qrSvg", qrSvg ?: "")
                                put("hint", "请打开授权链接并输入上方配对码")
                                put("expiresInSec", expiresSec)
                                put("status", "pending")
                            }
                            createdOp to out.toString()
                        }

                        // Atomic capacity + single-flight registration (discard superseded/overflow immediately)
                        var replacedOp: ActiveAuthOp? = null
                        val registered = synchronized(authRegistryLock) {
                            val prevId = authScopeActiveOp[scopeKey]
                            if (prevId != null) {
                                replacedOp = authOpsById.remove(prevId)
                                authScopeActiveOp.remove(scopeKey, prevId)
                            }
                            val activeCount = authOpsById.values.count { !it.cancelled && it.completed == null }
                            if (activeCount >= MAX_ACTIVE_AUTH_OPS) {
                                false
                            } else {
                                authOpsById[opId] = op
                                authScopeActiveOp[scopeKey] = opId
                                true
                            }
                        }
                        replacedOp?.let { invalidateAndDiscardOp(it) }
                        if (!registered) {
                            pm.discardIsolatedAuthSession(session)
                            return@withLock RemoteHttpJsonResult(
                                429,
                                """{"ok":false,"error":"同时进行的授权登录任务过多，请稍候重试"}""",
                            )
                        }
                        RemoteHttpJsonResult(200, responseJson)
                    } catch (t: Throwable) {
                        pm.discardIsolatedAuthSession(session)
                        throw t
                    }
                }
            }
        } catch (t: Throwable) {
            LimeLog.warning("depth3d: remote auth/start failed: ${t.javaClass.simpleName}")
            PhoneRemoteSettingsBridge.badRequest(t.message?.take(220) ?: "启动授权登录失败")
        }
    }

    fun pollPluginAuthHttp(context: Context, body: JsonObject): RemoteHttpJsonResult {
        val opId = body.str("authOpId")?.trim().orEmpty()
        if (opId.isEmpty()) {
            reapExpiredAuthOps()
            return PhoneRemoteSettingsBridge.notFoundSource()
        }
        // Reap unrelated expired ops first, but keep [opId] intact so this poll can report
        // 200 status="expired" cleanly inside [pollMutex] before discarding its staging dir.
        reapExpiredAuthOps(excludeOpId = opId)
        val op = authOpsById[opId] ?: return PhoneRemoteSettingsBridge.notFoundSource()

        if (!isAuthOpAuthorizedByPrivacy(op)) {
            runBlocking(Dispatchers.IO) { invalidateAndDiscardOp(op) }
            return PhoneRemoteSettingsBridge.notFoundSource()
        }

        op.completed?.let { done ->
            return okAuthDoneJson(done)
        }

        return runBlocking(Dispatchers.IO) {
            op.pollMutex.withLock {
                op.completed?.let { done ->
                    return@withLock okAuthDoneJson(done)
                }
                if (op.cancelled || authScopeActiveOp[op.scopeKey] != op.opId) {
                    invalidateAndDiscardOp(op)
                    return@withLock PhoneRemoteSettingsBridge.notFoundSource()
                }
                if (!isAuthOpAuthorizedByPrivacy(op)) {
                    invalidateAndDiscardOp(op)
                    return@withLock PhoneRemoteSettingsBridge.notFoundSource()
                }
                val nowBefore = nowMonoMs()
                if (nowBefore >= op.expiresAtMonoMs) {
                    invalidateAndDiscardOp(op)
                    return@withLock RemoteHttpJsonResult(
                        200,
                        JSONObject().put("ok", true).put("status", "expired").put("remainingSec", 0).toString(),
                    )
                }
                if (op.targetInstanceId != null && op.host.store.getInstance(op.targetInstanceId) == null) {
                    invalidateAndDiscardOp(op)
                    return@withLock PhoneRemoteSettingsBridge.notFoundSource()
                }

                val pollRes = try {
                    op.session.source.loginPoll(op.pluginState)
                } catch (t: Throwable) {
                    // Concurrent cancel/supersede/relock closes the session while loginPoll is in flight -> uniform 404
                    if (op.cancelled || authScopeActiveOp[op.scopeKey] != op.opId || !isAuthOpAuthorizedByPrivacy(op)) {
                        invalidateAndDiscardOp(op)
                        return@withLock PhoneRemoteSettingsBridge.notFoundSource()
                    }
                    return@withLock PhoneRemoteSettingsBridge.badRequest(t.message?.take(200) ?: "授权状态查询失败")
                }

                val nowAfter = nowMonoMs()
                val remainingSec = ((op.expiresAtMonoMs - nowAfter).coerceAtLeast(0L) + 999L) / 1000L

                when (pollRes.status) {
                    LoginPollStatus.PENDING -> RemoteHttpJsonResult(
                        200,
                        JSONObject()
                            .put("ok", true)
                            .put("status", "pending")
                            .put("remainingSec", remainingSec)
                            .toString(),
                    )
                    LoginPollStatus.SCANNED -> RemoteHttpJsonResult(
                        200,
                        JSONObject()
                            .put("ok", true)
                            .put("status", "scanned")
                            .put("remainingSec", remainingSec)
                            .toString(),
                    )
                    LoginPollStatus.EXPIRED -> {
                        invalidateAndDiscardOp(op)
                        RemoteHttpJsonResult(
                            200,
                            JSONObject().put("ok", true).put("status", "expired").put("remainingSec", 0).toString(),
                        )
                    }
                    LoginPollStatus.DONE -> {
                        if (op.cancelled || authScopeActiveOp[op.scopeKey] != op.opId) {
                            invalidateAndDiscardOp(op)
                            return@withLock PhoneRemoteSettingsBridge.notFoundSource()
                        }
                        if (!isAuthOpAuthorizedByPrivacy(op)) {
                            invalidateAndDiscardOp(op)
                            return@withLock PhoneRemoteSettingsBridge.notFoundSource()
                        }
                        if (nowAfter >= op.expiresAtMonoMs) {
                            invalidateAndDiscardOp(op)
                            return@withLock RemoteHttpJsonResult(
                                200,
                                JSONObject().put("ok", true).put("status", "expired").put("remainingSec", 0).toString(),
                            )
                        }
                        val lockKey = pluginMutationLockKey(op.targetInstanceId, op.pluginId)
                        SourceConfigCoordinator.lockForSource(lockKey).withLock {
                            if (op.cancelled || authScopeActiveOp[op.scopeKey] != op.opId || !isAuthOpAuthorizedByPrivacy(op)) {
                                invalidateAndDiscardOp(op)
                                return@withLock PhoneRemoteSettingsBridge.notFoundSource()
                            }
                            if (op.targetInstanceId != null && op.host.store.getInstance(op.targetInstanceId) == null) {
                                invalidateAndDiscardOp(op)
                                return@withLock PhoneRemoteSettingsBridge.notFoundSource()
                            }
                            val committed = try {
                                op.packageManager.commitIsolatedAuthSession(
                                    session = op.session,
                                    targetInstanceId = op.targetInstanceId,
                                    displayName = op.displayName,
                                    config = op.config,
                                    user = pollRes.user,
                                )
                            } catch (e: PackageInstallException) {
                                // Deleted target or hidden single-instance conflict -> discard staging & return uniform 404
                                invalidateAndDiscardOp(op)
                                LimeLog.warning("depth3d: remote auth commit rejected: ${e.javaClass.simpleName}")
                                return@withLock PhoneRemoteSettingsBridge.notFoundSource()
                            } catch (t: Throwable) {
                                invalidateAndDiscardOp(op)
                                LimeLog.warning("depth3d: remote auth commit failed: ${t.javaClass.simpleName}")
                                return@withLock PhoneRemoteSettingsBridge.badRequest(t.message?.take(200) ?: "保存登录状态失败")
                            }
                            val sourceId = PluginMediaSource.sourceIdFor(committed.instanceId)
                            val done = CompletedAuthSummary(
                                instanceId = committed.instanceId,
                                sourceId = sourceId,
                                displayName = committed.displayName,
                                authState = committed.authState,
                                authUserName = PhoneRemoteSourcesBridge.extractSafeUserName(committed.authUserJson),
                                completedAtMonoMs = nowMonoMs(),
                            )
                            op.completed = done
                            authScopeActiveOp.remove(op.scopeKey, op.opId)
                            op.host.notifyChanged()
                            SourceConfigCoordinator.notifySourceChanged(sourceId)
                            okAuthDoneJson(done)
                        }
                    }
                }
            }
        }
    }

    fun cancelPluginAuthHttp(body: JsonObject): RemoteHttpJsonResult {
        val opId = body.str("authOpId")?.trim().orEmpty()
        if (opId.isEmpty()) return PhoneRemoteSettingsBridge.notFoundSource()
        val op = authOpsById[opId] ?: return PhoneRemoteSettingsBridge.notFoundSource()
        if (!isAuthOpAuthorizedByPrivacy(op)) {
            runBlocking(Dispatchers.IO) { invalidateAndDiscardOp(op) }
            return PhoneRemoteSettingsBridge.notFoundSource()
        }
        runBlocking(Dispatchers.IO) { invalidateAndDiscardOp(op) }
        return RemoteHttpJsonResult(200, JSONObject().put("ok", true).put("message", "已取消授权登录").toString())
    }

    fun logoutPluginInstanceHttp(context: Context, body: JsonObject): RemoteHttpJsonResult {
        val app = context.applicationContext ?: context
        val instanceId = body.str("instanceId")?.trim().orEmpty()
        if (instanceId.isEmpty()) return PhoneRemoteSettingsBridge.badRequest("缺少 instanceId")
        val privacy = PhoneRemoteCatalogBridge.currentPrivacySnapshot()
        if (!privacy.loaded) return PhoneRemoteSettingsBridge.notFoundSource()

        return try {
            runBlocking(Dispatchers.IO) {
                val host = PhoneRemoteSettingsBridge.resolvePluginHost(app)
                if (instanceId in host.pendingInstanceIds.value) return@runBlocking PhoneRemoteSettingsBridge.notFoundSource()
                val stored = host.store.getInstance(instanceId) ?: return@runBlocking PhoneRemoteSettingsBridge.notFoundSource()
                val sourceId = PluginMediaSource.sourceIdFor(stored.instanceId)
                if (!PhoneRemoteCatalogBridge.isSourceEditableForRemote(sourceId)) {
                    return@runBlocking PhoneRemoteSettingsBridge.notFoundSource()
                }
                SourceConfigCoordinator.lockForSource(sourceId).withLock {
                    cancelAuthOpsForScope(instanceId)
                    val latest = host.store.getInstance(instanceId) ?: return@withLock PhoneRemoteSettingsBridge.notFoundSource()
                    if (!PhoneRemoteCatalogBridge.isSourceEditableForRemote(sourceId)) {
                        return@withLock PhoneRemoteSettingsBridge.notFoundSource()
                    }
                    val src = host.packageManager().openSource(latest.instanceId)
                    src.logout()
                    host.notifyChanged()
                    SourceConfigCoordinator.notifySourceChanged(sourceId)
                    val refreshed = host.store.getInstance(instanceId)
                    PhoneRemoteSettingsBridge.okInstanceResult(
                        instanceId = instanceId,
                        sourceId = sourceId,
                        displayName = refreshed?.displayName ?: latest.displayName,
                        authState = refreshed?.authState ?: "NEEDS_AUTH",
                        authUserName = "",
                        message = "已退出登录：${latest.displayName}",
                    )
                }
            }
        } catch (t: Throwable) {
            PhoneRemoteSettingsBridge.badRequest(t.message?.take(200) ?: "退出登录失败")
        }
    }

    fun cancelAllAuthOps() {
        val ops = synchronized(authRegistryLock) {
            val snapshot = authOpsById.values.toList()
            authOpsById.clear()
            authScopeActiveOp.clear()
            snapshot
        }
        if (ops.isEmpty()) return
        runCatching {
            runBlocking(Dispatchers.IO) {
                for (op in ops) {
                    op.cancelled = true
                    if (op.completed == null) {
                        op.packageManager.discardIsolatedAuthSession(op.session)
                    }
                }
            }
        }
    }

    fun cancelAuthOpsForScope(scopeKey: String) {
        val removed = synchronized(authRegistryLock) {
            val prevId = authScopeActiveOp.remove(scopeKey)
            if (prevId != null) authOpsById.remove(prevId) else null
        }
        if (removed != null) {
            runCatching { runBlocking(Dispatchers.IO) { invalidateAndDiscardOp(removed) } }
        }
    }

    fun reapExpiredAuthOps(excludeOpId: String? = null) {
        val now = nowMonoMs()
        val toDrop = ArrayList<ActiveAuthOp>()
        synchronized(authRegistryLock) {
            for (op in authOpsById.values.toList()) {
                if (excludeOpId != null && op.opId == excludeOpId) continue
                val done = op.completed
                if (done != null) {
                    if (now - done.completedAtMonoMs >= COMPLETED_OP_RETAIN_MS) {
                        authOpsById.remove(op.opId, op)
                    }
                } else if (op.cancelled || now >= op.expiresAtMonoMs || !isAuthOpAuthorizedByPrivacy(op)) {
                    toDrop += op
                }
            }
        }
        if (toDrop.isNotEmpty()) {
            runCatching {
                runBlocking(Dispatchers.IO) {
                    for (op in toDrop) invalidateAndDiscardOp(op)
                }
            }
        }
    }

    fun pluginMutationLockKey(instanceId: String?, pluginId: String): String =
        if (!instanceId.isNullOrBlank()) PluginMediaSource.sourceIdFor(instanceId) else "new:$pluginId"

    private suspend fun invalidateAndDiscardOp(op: ActiveAuthOp) {
        op.cancelled = true
        synchronized(authRegistryLock) {
            authScopeActiveOp.remove(op.scopeKey, op.opId)
            authOpsById.remove(op.opId, op)
        }
        if (op.completed == null) {
            op.packageManager.discardIsolatedAuthSession(op.session)
        }
    }

    private fun privacyLockFingerprint(): Int {
        val p = PhoneRemoteCatalogBridge.currentPrivacySnapshot()
        var h = if (p.loaded) 1 else 0
        h = 31 * h + if (p.unlocked) 1 else 0
        h = 31 * h + p.excludedSourceIds.hashCode()
        return h
    }

    private fun isAuthOpAuthorizedByPrivacy(op: ActiveAuthOp): Boolean {
        val p = PhoneRemoteCatalogBridge.currentPrivacySnapshot()
        if (!p.loaded) return false
        if (op.targetInstanceId != null) {
            val sourceId = PluginMediaSource.sourceIdFor(op.targetInstanceId)
            if (!PhoneRemoteCatalogBridge.isSourceEditableForRemote(sourceId)) return false
        }
        if (p.pinSet && !p.unlocked && op.privacyLockGeneration != privacyLockFingerprint()) {
            return false
        }
        return true
    }

    fun renderQrSvg(payload: String, quietZoneModules: Int = 4): String? {
        val matrix = QrCodeMatrix.encodeOrNull(payload) ?: return null
        val n = matrix.size
        val qz = quietZoneModules.coerceIn(2, 8)
        val total = n + qz * 2
        val pathData = StringBuilder(n * n * 4)
        for (y in 0 until n) {
            var x = 0
            while (x < n) {
                if (matrix[x, y]) {
                    val startX = x
                    while (x < n && matrix[x, y]) x++
                    val run = x - startX
                    pathData.append('M').append(startX + qz).append(' ').append(y + qz)
                        .append('h').append(run).append("v1h-").append(run).append('z')
                } else {
                    x++
                }
            }
        }
        return """<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 $total $total" shape-rendering="crispEdges" role="img" aria-label="授权二维码"><rect width="$total" height="$total" fill="#FFFFFF"/><path d="$pathData" fill="#111111"/></svg>"""
    }

    fun sanitizeHttpUrl(raw: String?): String? {
        val trimmed = raw?.trim().orEmpty()
        if (trimmed.isEmpty()) return null
        val uri = runCatching { URI(trimmed) }.getOrNull() ?: return null
        val scheme = uri.scheme?.lowercase(Locale.ROOT) ?: return null
        if (scheme != "http" && scheme != "https") return null
        if (uri.host.isNullOrBlank()) return null
        return trimmed
    }

    private fun generateAuthOpId(): String {
        val raw = ByteArray(18)
        authRandom.nextBytes(raw)
        return raw.toByteString().base64Url().trimEnd('=')
    }

    private fun okAuthDoneJson(done: CompletedAuthSummary): RemoteHttpJsonResult = RemoteHttpJsonResult(
        200,
        JSONObject()
            .put("ok", true)
            .put("status", "done")
            .put("instanceId", done.instanceId)
            .put("sourceId", done.sourceId)
            .put("displayName", done.displayName)
            .put("authState", done.authState)
            .put("authUserName", done.authUserName)
            .put("message", "登录成功：${done.displayName}")
            .toString(),
    )
}
