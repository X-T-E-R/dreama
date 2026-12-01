package com.limelight.local.remote

import android.content.Context
import com.limelight.LimeLog
import com.limelight.local.media.WebDavPreset
import com.limelight.local.media.WebDavServerConfig
import com.limelight.local.media.WebDavStore
import com.limelight.local.plugin.ConfigFieldType
import com.limelight.local.plugin.PluginAuthMode
import com.limelight.local.plugin.PluginManifest
import com.limelight.local.plugin.PluginMediaSource
import com.limelight.local.smb.SmbPaths
import com.limelight.local.smb.SmbServerConfig
import com.limelight.local.smb.SmbStore
import com.limelight.local.stream.StringLookup
import com.limelight.local.wall.ConfigFormResult
import com.limelight.local.wall.PluginConfigFormCodec
import com.limelight.local.wall.PluginInstanceAuthenticator
import com.limelight.local.wall.SourceConfigCoordinator
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.longOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.net.URI
import java.util.Locale

/**
 * Media source listing, manifest-driven config projection/validation, and CRUD for `:9978`
 * covering installed plugins, built-in WebDAV, and built-in SMB shares.
 */
internal object PhoneRemoteSourcesBridge {

    fun listPluginsJson(context: Context): String {
        val app = context.applicationContext ?: context
        PhoneRemoteAuthManager.reapExpiredAuthOps()
        val privacy = PhoneRemoteCatalogBridge.currentPrivacySnapshot()
        val pluginsArr = JSONArray()
        val instancesArr = JSONArray()

        val manifestByPluginId = LinkedHashMap<String, PluginManifest>()
        // 1. Installed plugins & visible instances from PluginHost
        runCatching {
            runBlocking(Dispatchers.IO) {
                val host = PhoneRemoteSettingsBridge.resolvePluginHost(app)
                val pm = host.packageManager()
                val pendingIds = host.pendingInstanceIds.value
                val pkgs = host.store.listPackages()
                val insts = host.store.listInstances()
                for (pkg in pkgs) {
                    if (!pkg.enabled || pkg.needsPermissionReconfirm) continue
                    val m = host.localizeManifest(pkg)
                    manifestByPluginId[m.id] = m
                    val fieldsArr = JSONArray()
                    for (f in m.config) {
                        val fo = JSONObject().apply {
                            put("key", f.key)
                            put("type", f.type.name.lowercase(Locale.ROOT))
                            put("label", f.label)
                            put("required", f.required)
                            put("placeholder", f.placeholder ?: "")
                            put("default", projectDefaultValue(f.type, f.defaultValue))
                            val opts = JSONArray()
                            for (o in f.options) {
                                opts.put(JSONObject().put("value", o.value).put("label", o.label))
                            }
                            put("options", opts)
                        }
                        fieldsArr.put(fo)
                    }
                    pluginsArr.put(
                        JSONObject().apply {
                            put("id", m.id)
                            put("name", m.name)
                            put("version", m.version)
                            put("auth", m.auth.name.lowercase(Locale.ROOT))
                            put("multiInstance", m.multiInstance)
                            put("fields", fieldsArr)
                        },
                    )
                }
                if (privacy.loaded) {
                    for (inst in insts) {
                        if (!inst.enabled || inst.instanceId in pendingIds) continue
                        val sourceId = PluginMediaSource.sourceIdFor(inst.instanceId)
                        if (PhoneRemoteCatalogBridge.isSourceExcludedForRemote(sourceId)) continue
                        val manifest = manifestByPluginId[inst.pluginId] ?: continue
                        val cfg = runCatching { pm.getInstanceConfig(inst.instanceId) }.getOrDefault(emptyMap())
                        val cfgObj = projectVisiblePluginConfig(manifest, cfg)
                        val authUserName = extractSafeUserName(inst.authUserJson)
                        instancesArr.put(
                            JSONObject().apply {
                                put("instanceId", inst.instanceId)
                                put("sourceId", sourceId)
                                put("pluginId", inst.pluginId)
                                put("displayName", inst.displayName)
                                put("authState", inst.authState)
                                put("authMode", manifest.auth.name.lowercase(Locale.ROOT))
                                put("authUserName", authUserName)
                                put("config", cfgObj)
                            },
                        )
                    }
                }
            }
        }

        // 2. Virtual WebDAV plugin definition + visible saved WebDAV servers
        val webdavFields = JSONArray().apply {
            put(JSONObject().put("key", "base").put("type", "url").put("label", "WebDAV 地址").put("required", true).put("placeholder", "http://192.168.1.2:5244/dav").put("default", ""))
            put(JSONObject().put("key", "user").put("type", "text").put("label", "用户名").put("required", false).put("placeholder", "admin").put("default", ""))
            put(JSONObject().put("key", "pass").put("type", "password").put("label", "密码").put("required", false).put("placeholder", "留空保持原密码").put("default", ""))
            put(
                JSONObject().put("key", "preset").put("type", "select").put("label", "服务器类型").put("required", false).put("default", "GENERIC").put(
                    "options",
                    JSONArray().apply {
                        WebDavPreset.entries.forEach { p ->
                            put(JSONObject().put("value", p.name).put("label", p.label))
                        }
                    },
                ),
            )
            put(JSONObject().put("key", "allowBackgroundScan").put("type", "toggle").put("label", "允许后台媒体库扫描").put("required", false).put("default", false))
        }
        pluginsArr.put(
            JSONObject().apply {
                put("id", PhoneRemoteSettingsBridge.WEBDAV_VIRTUAL_PLUGIN_ID)
                put("name", "WebDAV 网盘 / NAS")
                put("version", "built-in")
                put("auth", "none")
                put("multiInstance", true)
                put("fields", webdavFields)
            },
        )
        if (privacy.loaded) {
            runCatching {
                for (srv in WebDavStore.of(app).all()) {
                    if (PhoneRemoteCatalogBridge.isSourceExcludedForRemote(srv.id)) continue
                    instancesArr.put(
                        JSONObject().apply {
                            put("instanceId", srv.id)
                            put("sourceId", srv.id)
                            put("pluginId", PhoneRemoteSettingsBridge.WEBDAV_VIRTUAL_PLUGIN_ID)
                            put("displayName", srv.name)
                            put("authState", "NONE")
                            put("authMode", "none")
                            put("authUserName", "")
                            put(
                                "config",
                                JSONObject()
                                    .put("base", srv.base)
                                    .put("user", srv.user)
                                    .put("pass", "")
                                    .put("preset", srv.preset.name)
                                    .put("allowBackgroundScan", srv.allowBackgroundScan),
                            )
                        },
                    )
                }
            }
        }

        // 3. Virtual SMB plugin definition + visible saved SMB shares
        val smbFields = JSONArray().apply {
            put(JSONObject().put("key", "host").put("type", "text").put("label", "服务器地址 / IP").put("required", true).put("placeholder", "192.168.1.10 或 nas.local").put("default", ""))
            put(JSONObject().put("key", "port").put("type", "number").put("label", "端口").put("required", false).put("placeholder", "445").put("default", SmbPaths.DEFAULT_PORT))
            put(JSONObject().put("key", "share").put("type", "text").put("label", "共享目录名").put("required", true).put("placeholder", "Movies").put("default", ""))
            put(JSONObject().put("key", "subfolder").put("type", "text").put("label", "子目录（可选）").put("required", false).put("placeholder", "/").put("default", "/"))
            put(JSONObject().put("key", "guest").put("type", "toggle").put("label", "访客匿名连接").put("required", false).put("default", false))
            put(JSONObject().put("key", "user").put("type", "text").put("label", "用户名").put("required", false).put("placeholder", "smbuser").put("default", ""))
            put(JSONObject().put("key", "password").put("type", "password").put("label", "密码").put("required", false).put("placeholder", "留空保持原密码").put("default", ""))
            put(JSONObject().put("key", "domain").put("type", "text").put("label", "工作组 / 域（可选）").put("required", false).put("placeholder", "").put("default", ""))
        }
        pluginsArr.put(
            JSONObject().apply {
                put("id", PhoneRemoteSettingsBridge.SMB_VIRTUAL_PLUGIN_ID)
                put("name", "SMB 局域网共享")
                put("version", "built-in")
                put("auth", "none")
                put("multiInstance", true)
                put("fields", smbFields)
            },
        )
        if (privacy.loaded) {
            runCatching {
                for (cfg in SmbStore.of(app).all()) {
                    if (PhoneRemoteCatalogBridge.isSourceExcludedForRemote(cfg.id)) continue
                    instancesArr.put(
                        JSONObject().apply {
                            put("instanceId", cfg.id)
                            put("sourceId", cfg.id)
                            put("pluginId", PhoneRemoteSettingsBridge.SMB_VIRTUAL_PLUGIN_ID)
                            put("displayName", cfg.name)
                            put("authState", "NONE")
                            put("authMode", "none")
                            put("authUserName", if (cfg.guest) "访客" else cfg.user)
                            put(
                                "config",
                                JSONObject()
                                    .put("host", cfg.host)
                                    .put("port", cfg.port)
                                    .put("share", cfg.share)
                                    .put("subfolder", cfg.rootPath)
                                    .put("guest", cfg.guest)
                                    .put("user", cfg.user)
                                    .put("password", "")
                                    .put("domain", cfg.domain),
                            )
                        },
                    )
                }
            }
        }

        return JSONObject()
            .put("ok", true)
            .put("plugins", pluginsArr)
            .put("instances", instancesArr)
            .toString()
    }

    fun savePluginInstanceHttp(context: Context, body: JsonObject): RemoteHttpJsonResult {
        val app = context.applicationContext ?: context
        val pluginId = body.str("pluginId")?.trim().orEmpty()
        val requestedInstanceId = body.str("instanceId")?.trim().orEmpty()
        val displayName = body.str("displayName")?.trim().orEmpty()
        val cfgObj = body["config"] as? JsonObject ?: JsonObject(emptyMap())
        if (pluginId.isEmpty()) {
            return PhoneRemoteSettingsBridge.badRequest("缺少 pluginId")
        }
        val privacy = PhoneRemoteCatalogBridge.currentPrivacySnapshot()
        if (!privacy.loaded) {
            return PhoneRemoteSettingsBridge.notFoundSource()
        }

        if (pluginId == PhoneRemoteSettingsBridge.WEBDAV_VIRTUAL_PLUGIN_ID) {
            return saveWebDavHttp(app, requestedInstanceId, displayName, cfgObj)
        }
        if (pluginId == PhoneRemoteSettingsBridge.SMB_VIRTUAL_PLUGIN_ID) {
            return saveSmbHttp(app, requestedInstanceId, displayName, cfgObj)
        }

        if (requestedInstanceId.isNotEmpty()) {
            val isDav = runCatching { WebDavStore.of(app).get(requestedInstanceId) != null }.getOrDefault(false)
            val isSmb = runCatching { SmbStore.of(app).get(requestedInstanceId) != null }.getOrDefault(false)
            if (isDav || isSmb) {
                return if (PhoneRemoteCatalogBridge.isSourceEditableForRemote(requestedInstanceId)) {
                    PhoneRemoteSettingsBridge.badRequest("实例与片源类型不匹配")
                } else {
                    PhoneRemoteSettingsBridge.notFoundSource()
                }
            }
        }

        return try {
            runBlocking(Dispatchers.IO) {
                val host = PhoneRemoteSettingsBridge.resolvePluginHost(app)
                val pm = host.packageManager()
                val pkg = host.store.getPackage(pluginId)
                    ?: return@runBlocking PhoneRemoteSettingsBridge.notFoundSource()
                if (!pkg.enabled || pkg.needsPermissionReconfirm) {
                    return@runBlocking PhoneRemoteSettingsBridge.notFoundSource()
                }
                val manifest = host.localizeManifest(pkg)

                val effectiveInstanceId: String? = if (requestedInstanceId.isNotEmpty()) {
                    if (requestedInstanceId in host.pendingInstanceIds.value) {
                        return@runBlocking PhoneRemoteSettingsBridge.notFoundSource()
                    }
                    val stored = host.store.getInstance(requestedInstanceId)
                        ?: return@runBlocking PhoneRemoteSettingsBridge.notFoundSource()
                    val sourceId = PluginMediaSource.sourceIdFor(stored.instanceId)
                    if (!PhoneRemoteCatalogBridge.isSourceEditableForRemote(sourceId)) {
                        return@runBlocking PhoneRemoteSettingsBridge.notFoundSource()
                    }
                    if (stored.pluginId != pluginId) {
                        return@runBlocking PhoneRemoteSettingsBridge.badRequest("实例与插件类型不匹配")
                    }
                    stored.instanceId
                } else if (!manifest.multiInstance) {
                    val existingList = host.store.listInstancesForPlugin(pluginId)
                    if (existingList.isNotEmpty()) {
                        val visibleEditable = existingList.firstOrNull { inst ->
                            inst.enabled &&
                                inst.instanceId !in host.pendingInstanceIds.value &&
                                PhoneRemoteCatalogBridge.isSourceEditableForRemote(PluginMediaSource.sourceIdFor(inst.instanceId))
                        } ?: return@runBlocking PhoneRemoteSettingsBridge.notFoundSource()
                        visibleEditable.instanceId
                    } else {
                        null
                    }
                } else {
                    null
                }

                // Unified lock key shared with deletePluginInstance, poll DONE, and logout
                val lockKey = PhoneRemoteAuthManager.pluginMutationLockKey(effectiveInstanceId, pluginId)
                SourceConfigCoordinator.lockForSource(lockKey).withLock {
                    if (effectiveInstanceId != null) {
                        val stored = host.store.getInstance(effectiveInstanceId)
                            ?: return@withLock PhoneRemoteSettingsBridge.notFoundSource()
                        val sourceId = PluginMediaSource.sourceIdFor(stored.instanceId)
                        if (stored.instanceId in host.pendingInstanceIds.value ||
                            !PhoneRemoteCatalogBridge.isSourceEditableForRemote(sourceId)
                        ) {
                            return@withLock PhoneRemoteSettingsBridge.notFoundSource()
                        }
                        val existingCfg = runCatching { pm.getInstanceConfig(effectiveInstanceId) }.getOrDefault(emptyMap())
                        val validated = validateManifestConfig(
                            manifest = manifest,
                            rawCfg = cfgObj,
                            displayName = displayName.ifEmpty { stored.displayName },
                            existingConfig = existingCfg,
                            isEditing = true,
                        )
                        if (validated is ConfigFormResult.Invalid) {
                            return@withLock PhoneRemoteSettingsBridge.badRequest(validated.message)
                        }
                        val valid = validated as ConfigFormResult.Valid

                        if (manifest.auth == PluginAuthMode.FORM || manifest.auth == PluginAuthMode.NONE) {
                            PhoneRemoteAuthManager.cancelAuthOpsForScope(effectiveInstanceId)
                            PluginInstanceAuthenticator.updateAndAuthenticateFormOrNone(
                                packageManager = pm,
                                manifest = manifest,
                                instanceId = effectiveInstanceId,
                                displayName = valid.displayName,
                                config = valid.config,
                                store = host.store,
                                prevDisplayName = stored.displayName,
                            )
                        } else {
                            pm.updateInstanceConfig(
                                instanceId = effectiveInstanceId,
                                displayName = valid.displayName,
                                config = valid.config,
                            )
                        }
                        val persisted = host.store.getInstance(effectiveInstanceId)
                        host.notifyChanged()
                        SourceConfigCoordinator.notifySourceChanged(sourceId)
                        val msg = if (requestedInstanceId.isEmpty() && !manifest.multiInstance) {
                            "该插件仅支持单实例，已更新现有配置：${persisted?.displayName ?: valid.displayName}"
                        } else {
                            "已更新并验证播放源：${persisted?.displayName ?: valid.displayName}"
                        }
                        PhoneRemoteSettingsBridge.okInstanceResult(
                            instanceId = effectiveInstanceId,
                            sourceId = sourceId,
                            displayName = persisted?.displayName ?: valid.displayName,
                            authState = persisted?.authState ?: stored.authState,
                            authUserName = extractSafeUserName(persisted?.authUserJson),
                            message = msg,
                        )
                    } else {
                        if (manifest.auth == PluginAuthMode.QR || manifest.auth == PluginAuthMode.DEVICE) {
                            val out = JSONObject()
                                .put("ok", false)
                                .put("requiresInteractiveAuth", true)
                                .put("authMode", manifest.auth.name.lowercase(Locale.ROOT))
                                .put("error", "该片源需要扫码或设备码授权登录，请点击「扫码 / 授权登录」")
                            return@withLock RemoteHttpJsonResult(400, out.toString())
                        }
                        val validated = validateManifestConfig(
                            manifest = manifest,
                            rawCfg = cfgObj,
                            displayName = displayName,
                            existingConfig = emptyMap(),
                            isEditing = false,
                        )
                        if (validated is ConfigFormResult.Invalid) {
                            return@withLock PhoneRemoteSettingsBridge.badRequest(validated.message)
                        }
                        val valid = validated as ConfigFormResult.Valid
                        val created = PluginInstanceAuthenticator.createAndAuthenticateFormOrNone(
                            packageManager = pm,
                            manifest = manifest,
                            displayName = valid.displayName,
                            config = valid.config,
                            onInstanceCreated = { id -> host.markInstancePending(id) },
                            onInstanceSettled = { id -> host.unmarkInstancePending(id) },
                        )
                        val persisted = host.store.getInstance(created.instanceId) ?: created
                        val sourceId = PluginMediaSource.sourceIdFor(persisted.instanceId)
                        host.notifyChanged()
                        SourceConfigCoordinator.notifySourceChanged(sourceId)
                        PhoneRemoteSettingsBridge.okInstanceResult(
                            instanceId = persisted.instanceId,
                            sourceId = sourceId,
                            displayName = persisted.displayName,
                            authState = persisted.authState,
                            authUserName = extractSafeUserName(persisted.authUserJson),
                            message = "已新增并验证播放源：${persisted.displayName}",
                        )
                    }
                }
            }
        } catch (t: Throwable) {
            LimeLog.warning("depth3d: remote savePluginInstance failed ($pluginId): ${t.javaClass.simpleName}")
            PhoneRemoteSettingsBridge.badRequest(t.message?.take(220) ?: "保存或连接验证失败")
        }
    }

    fun deletePluginInstanceHttp(context: Context, body: JsonObject): RemoteHttpJsonResult {
        val app = context.applicationContext ?: context
        val instanceId = body.str("instanceId")?.trim().orEmpty()
        if (instanceId.isEmpty()) return PhoneRemoteSettingsBridge.badRequest("缺少 instanceId")
        val privacy = PhoneRemoteCatalogBridge.currentPrivacySnapshot()
        if (!privacy.loaded) return PhoneRemoteSettingsBridge.notFoundSource()

        val storedDav = runCatching { WebDavStore.of(app).get(instanceId) }.getOrNull()
        if (storedDav != null) {
            if (!PhoneRemoteCatalogBridge.isSourceEditableForRemote(storedDav.id)) {
                return PhoneRemoteSettingsBridge.notFoundSource()
            }
            return try {
                runBlocking(Dispatchers.IO) {
                    SourceConfigCoordinator.removeWebDav(app, storedDav.id)
                }
                RemoteHttpJsonResult(200, JSONObject().put("ok", true).put("message", "已删除 WebDAV 服务器").toString())
            } catch (t: Throwable) {
                PhoneRemoteSettingsBridge.badRequest(t.message ?: "删除失败")
            }
        }

        val storedSmb = runCatching { SmbStore.of(app).get(instanceId) }.getOrNull()
        if (storedSmb != null) {
            if (!PhoneRemoteCatalogBridge.isSourceEditableForRemote(storedSmb.id)) {
                return PhoneRemoteSettingsBridge.notFoundSource()
            }
            return try {
                runBlocking(Dispatchers.IO) {
                    SourceConfigCoordinator.removeSmb(app, storedSmb.id)
                }
                RemoteHttpJsonResult(200, JSONObject().put("ok", true).put("message", "已删除 SMB 共享").toString())
            } catch (t: Throwable) {
                PhoneRemoteSettingsBridge.badRequest(t.message ?: "删除失败")
            }
        }

        return try {
            runBlocking(Dispatchers.IO) {
                val host = PhoneRemoteSettingsBridge.resolvePluginHost(app)
                val sourceId = PluginMediaSource.sourceIdFor(instanceId)
                // Re-verify existence & privacy and cancel in-flight auth strictly inside per-source lock
                val deletedVersion = SourceConfigCoordinator.deletePluginInstance(
                    context = app,
                    instanceId = instanceId,
                    hostOverride = host,
                ) {
                    if (instanceId in host.pendingInstanceIds.value) return@deletePluginInstance false
                    val storedPlugin = host.store.getInstance(instanceId) ?: return@deletePluginInstance false
                    if (!PhoneRemoteCatalogBridge.isSourceEditableForRemote(PluginMediaSource.sourceIdFor(storedPlugin.instanceId))) {
                        return@deletePluginInstance false
                    }
                    PhoneRemoteAuthManager.cancelAuthOpsForScope(instanceId)
                    true
                }
                if (deletedVersion == null) {
                    return@runBlocking PhoneRemoteSettingsBridge.notFoundSource()
                }
                RemoteHttpJsonResult(200, JSONObject().put("ok", true).put("message", "已删除播放源实例").toString())
            }
        } catch (t: Throwable) {
            PhoneRemoteSettingsBridge.badRequest(t.message ?: "删除失败")
        }
    }

    private fun saveWebDavHttp(
        app: Context,
        instanceId: String,
        displayName: String,
        cfgObj: JsonObject,
    ): RemoteHttpJsonResult {
        val store = WebDavStore.of(app)
        val existing = if (instanceId.isNotEmpty()) {
            val found = store.get(instanceId) ?: return PhoneRemoteSettingsBridge.notFoundSource()
            if (!PhoneRemoteCatalogBridge.isSourceEditableForRemote(found.id)) {
                return PhoneRemoteSettingsBridge.notFoundSource()
            }
            found
        } else {
            null
        }
        val base = cfgObj.str("base")?.trim().orEmpty()
        if (base.isEmpty()) return PhoneRemoteSettingsBridge.badRequest("WebDAV 地址不能为空")
        val parsedUri = runCatching { URI(base) }.getOrNull()
        val scheme = parsedUri?.scheme?.lowercase(Locale.ROOT)
        if ((scheme != "http" && scheme != "https") || parsedUri?.host.isNullOrBlank()) {
            return PhoneRemoteSettingsBridge.badRequest("请输入有效的 http:// 或 https:// WebDAV 地址")
        }
        val passInput = cfgObj.str("pass") ?: ""
        val finalPass = if (passInput.isEmpty() && existing != null) existing.pass else passInput
        val preset = cfgObj.str("preset")?.let { PhoneRemoteSettingsBridge.enumOr(WebDavPreset.entries, it) }
            ?: existing?.preset
            ?: WebDavStore.detectPreset(base, displayName)
        val allowBgScan = cfgObj.bool("allowBackgroundScan")
            ?: existing?.allowBackgroundScan
            ?: preset.allowBackgroundSpider
        val id = existing?.id ?: WebDavStore.newId()
        val finalName = displayName.ifEmpty { existing?.name ?: base }
        val config = WebDavServerConfig(
            id = id,
            name = finalName,
            base = base.trimEnd('/'),
            user = cfgObj.str("user")?.trim() ?: "",
            pass = finalPass,
            preset = preset,
            allowBackgroundScan = allowBgScan,
        )
        return try {
            runBlocking(Dispatchers.IO) {
                SourceConfigCoordinator.saveWebDav(app, config)
            }
            PhoneRemoteSettingsBridge.okInstanceResult(
                instanceId = id,
                sourceId = id,
                displayName = finalName,
                authState = "NONE",
                authUserName = config.user,
                message = if (existing != null) "已更新 WebDAV：$finalName" else "已新增 WebDAV：$finalName",
            )
        } catch (t: Throwable) {
            PhoneRemoteSettingsBridge.badRequest("WebDAV 连接验证失败：${t.message?.take(180) ?: t.javaClass.simpleName}")
        }
    }

    private fun saveSmbHttp(
        app: Context,
        instanceId: String,
        displayName: String,
        cfgObj: JsonObject,
    ): RemoteHttpJsonResult {
        val store = SmbStore.of(app)
        val existing = if (instanceId.isNotEmpty()) {
            val found = store.get(instanceId) ?: return PhoneRemoteSettingsBridge.notFoundSource()
            if (!PhoneRemoteCatalogBridge.isSourceEditableForRemote(found.id)) {
                return PhoneRemoteSettingsBridge.notFoundSource()
            }
            found
        } else {
            null
        }
        val host = cfgObj.str("host")?.trim().orEmpty()
        val share = cfgObj.str("share")?.trim()?.trim('/', '\\').orEmpty()
        if (host.isEmpty()) return PhoneRemoteSettingsBridge.badRequest("SMB 服务器地址不能为空")
        if (share.isEmpty()) return PhoneRemoteSettingsBridge.badRequest("SMB 共享目录名不能为空")
        val port = (cfgObj.int("port") ?: existing?.port ?: SmbPaths.DEFAULT_PORT).coerceIn(1, 65535)
        val subfolder = SmbPaths.normalize(cfgObj.str("subfolder") ?: existing?.subfolder ?: "/")
        val guest = cfgObj.bool("guest") ?: existing?.guest ?: false
        val user = if (guest) "" else (cfgObj.str("user")?.trim() ?: existing?.user ?: "")
        val passInput = cfgObj.str("password") ?: ""
        val finalPass = when {
            guest -> ""
            passInput.isEmpty() && existing != null -> existing.password
            else -> passInput
        }
        val domain = if (guest) "" else (cfgObj.str("domain")?.trim() ?: existing?.domain ?: "")
        val id = existing?.id ?: SmbStore.newId()
        val finalName = displayName.ifEmpty { existing?.name ?: "$host/$share" }
        val cfg = SmbServerConfig(
            id = id,
            name = finalName,
            host = host,
            port = port,
            share = share,
            subfolder = subfolder,
            user = user,
            password = finalPass,
            domain = domain,
            guest = guest,
        )
        return try {
            runBlocking(Dispatchers.IO) {
                SourceConfigCoordinator.saveSmb(app, cfg)
            }
            PhoneRemoteSettingsBridge.okInstanceResult(
                instanceId = id,
                sourceId = id,
                displayName = finalName,
                authState = "NONE",
                authUserName = if (guest) "访客" else user,
                message = if (existing != null) "已更新 SMB 共享：$finalName" else "已新增 SMB 共享：$finalName",
            )
        } catch (t: Throwable) {
            PhoneRemoteSettingsBridge.badRequest("SMB 连接验证失败：${t.message?.take(180) ?: t.javaClass.simpleName}")
        }
    }

    private fun projectDefaultValue(type: ConfigFieldType, defaultValue: JsonElement?): Any {
        val prim = defaultValue as? JsonPrimitive
        return when (type) {
            ConfigFieldType.TOGGLE -> prim?.booleanOrNull ?: false
            ConfigFieldType.NUMBER -> prim?.longOrNull ?: prim?.doubleOrNull ?: ""
            ConfigFieldType.PASSWORD -> ""
            else -> prim?.contentOrNull ?: ""
        }
    }

    private fun projectVisiblePluginConfig(
        manifest: PluginManifest,
        storedConfig: Map<String, JsonElement>,
    ): JSONObject {
        val obj = JSONObject()
        for (field in manifest.config) {
            if (field.type == ConfigFieldType.PASSWORD) {
                obj.put(field.key, "")
                continue
            }
            val stored = storedConfig[field.key] as? JsonPrimitive
            val def = field.defaultValue as? JsonPrimitive
            when (field.type) {
                ConfigFieldType.TOGGLE -> {
                    val b = stored?.booleanOrNull
                        ?: stored?.contentOrNull?.equals("true", ignoreCase = true)
                        ?: def?.booleanOrNull
                        ?: false
                    obj.put(field.key, b)
                }
                ConfigFieldType.NUMBER -> {
                    val num: Any = stored?.longOrNull
                        ?: stored?.doubleOrNull
                        ?: def?.longOrNull
                        ?: def?.doubleOrNull
                        ?: ""
                    obj.put(field.key, num)
                }
                ConfigFieldType.SELECT -> {
                    val s = stored?.contentOrNull
                        ?: def?.contentOrNull
                        ?: field.options.firstOrNull()?.value.orEmpty()
                    obj.put(field.key, s)
                }
                ConfigFieldType.URL, ConfigFieldType.TEXT -> {
                    val s = stored?.contentOrNull ?: def?.contentOrNull.orEmpty()
                    obj.put(field.key, s)
                }
                ConfigFieldType.PASSWORD -> obj.put(field.key, "")
            }
        }
        return obj
    }

    fun validateManifestConfig(
        manifest: PluginManifest,
        rawCfg: JsonObject,
        displayName: String,
        existingConfig: Map<String, JsonElement>,
        isEditing: Boolean,
    ): ConfigFormResult {
        val values = LinkedHashMap<String, String>()
        values[PluginConfigFormCodec.DISPLAY_NAME_KEY] = displayName
        for (field in manifest.config) {
            val elem = rawCfg[field.key] as? JsonPrimitive
            if (elem == null) {
                val prev = existingConfig[field.key] as? JsonPrimitive
                if (field.type == ConfigFieldType.PASSWORD) {
                    values[field.key] = ""
                } else if (prev != null) {
                    values[field.key] = prev.contentOrNull.orEmpty()
                } else if (field.type == ConfigFieldType.TOGGLE) {
                    val defBool = (field.defaultValue as? JsonPrimitive)?.booleanOrNull ?: false
                    values[field.key] = defBool.toString()
                } else {
                    values[field.key] = (field.defaultValue as? JsonPrimitive)?.contentOrNull.orEmpty()
                }
            } else {
                values[field.key] = when (field.type) {
                    ConfigFieldType.TOGGLE -> (elem.booleanOrNull ?: elem.contentOrNull.equals("true", ignoreCase = true)).toString()
                    ConfigFieldType.PASSWORD -> elem.contentOrNull.orEmpty()
                    else -> elem.contentOrNull.orEmpty()
                }
            }
        }
        val strings = object : StringLookup {
            override fun get(resId: Int): String = resolveValidationString(resId)
            override fun get(resId: Int, vararg args: Any): String = resolveValidationString(resId)
            private fun resolveValidationString(resId: Int): String = when (resId) {
                com.limelight.R.string.phone_form_err_required -> "请填写必填项"
                com.limelight.R.string.phone_form_err_invalid_url -> "请输入有效的 http:// 或 https:// 地址"
                com.limelight.R.string.phone_form_err_invalid_number -> "请输入有效数字"
                else -> "配置校验失败"
            }
        }
        return PluginConfigFormCodec.validateAndSerialize(
            manifest = manifest,
            values = values,
            strings = strings,
            existingConfig = existingConfig,
            isEditingExisting = isEditing,
        )
    }

    fun extractSafeUserName(authUserJson: String?): String {
        if (authUserJson.isNullOrBlank()) return ""
        return runCatching {
            JSONObject(authUserJson).optString("name", "").trim()
        }.getOrDefault("")
    }
}
