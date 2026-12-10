package dev.wawlink.driver

import dev.wawlink.protocol.*
import dev.wawlink.runtime.ContainerConfig
import dev.wawlink.runtime.ContainerInfo
import dev.wawlink.runtime.ContainerRuntime
import dev.wawlink.runtime.ProcessAdmissionIdentity
import dev.wawlink.runtime.prepareContainerFeatureSupport
import dev.wawlink.runtime.wasInterrupted
import dev.wawlink.runtime.containerHome
import dev.wawlink.runtime.withContainerFileOperation
import java.io.File
import java.io.RandomAccessFile
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.Base64
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import java.util.logging.Logger
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.*

internal fun isApprovalRequest(frame: JsonObject): Boolean {
    if (frame["method"]?.jsonPrimitive?.contentOrNull == "confirm") return true
    if (frame["method"]?.jsonPrimitive?.contentOrNull != "select" ||
        frame["title"]?.jsonPrimitive?.contentOrNull?.startsWith("Allow tool:") != true) return false
    val options = frame["options"]?.jsonArray.orEmpty()
    return options.any { it.jsonPrimitive.contentOrNull == "Deny" } &&
        options.any { it.jsonPrimitive.contentOrNull == "Approve" || it.jsonPrimitive.contentOrNull == "Approve Once" }
}

data class OmpRecoveredSession(val id: String, val containerId: String, val workspace: String, val title: String,
    val updatedAt: Long, val pending: Boolean, val deleted: Boolean)

data class OmpLegacyRecoveryResult(val sessions: List<OmpRecoveredSession>, val offline: Boolean, val failures: List<Throwable>)

private fun OmpAdmission.recovered() = OmpRecoveredSession(id, containerId, workspace, title, updatedAt,
    pending = stage == OmpAdmissionStage.PENDING, deleted = stage == OmpAdmissionStage.DELETED)

data class OmpRuntimeIssue(val id: Long, val containerId: String, val message: String, val stopGeneration: Long)

internal class OmpProcessStoppedException : IllegalStateException("OMP 进程已主动暂停，请重试")
internal const val OMP_REPAIR_BUSY = "OMP 正在安装或修复，请等待完成后重试"

/** Owns its RPC children; idle model previews share a native management bridge, not a chat process. */
class OmpProcessPool(val runtime: ContainerRuntime, val dataDir: File, private val resolvConf: StateFlow<String?>? = null) : AutoCloseable {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val diagnostics = Logger.getLogger("WawLink.OMP")
    @Volatile internal var rpcTiming = OmpRpcTiming()
    private val sessions = LinkedHashMap<String, OmpSession>()
    private val providerRepositories = LinkedHashMap<String, OmpProviderRepository>()
    private val settingsRepositories = LinkedHashMap<String, OmpSettingsRepository>()
    private val managementRepositories = LinkedHashMap<Triple<String, String?, String?>, OmpAgentManagementRepository>()
    private val resourceRepositories = LinkedHashMap<Triple<String, String?, String?>, OmpAgentManagementRepository>()
    private val guestFiles = LinkedHashMap<String, OmpGuestFiles>()
    private val repairs = java.util.concurrent.ConcurrentHashMap<String, Any>()
    private val admissions = OmpAdmissionStore(dataDir)

    /** Cold start reads only the small host admission records, never controllers or chat files. */
    fun recoveredSessionMetadata(): List<Result<OmpRecoveredSession>> = admissions.scan().map { result -> result.map { it.recovered() } }

    suspend fun recoverLegacySessions(knownIds: Set<String>): OmpLegacyRecoveryResult = withContext(Dispatchers.IO) {
        val directory = File(dataDir, "omp-sessions")
        if (!directory.exists()) return@withContext OmpLegacyRecoveryResult(emptyList(), false, emptyList())
        val metadata = checkNotNull(directory.listFiles { _, name -> name.endsWith(".json") }) { "无法枚举会话元数据" }
        val recovered = ArrayList<OmpRecoveredSession>()
        val failures = ArrayList<Throwable>()
        var offline = false
        val knownNames = knownIds.mapTo(hashSetOf()) { "${safeId(it)}.json" }
        for (file in metadata) {
            currentCoroutineContext().ensureActive()
            if (file.name in knownNames || !Files.isRegularFile(file.toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS)) continue
            try {
                val row = DriverJson.parseToJsonElement(file.readText()).jsonObject
                val id = row.string("id")
                require(id.isNotBlank() && file == metadataFile(id)) { "会话元数据身份不匹配" }
                if (admissions.read(id) != null) continue
                val containerId = row.string("containerId")
                val container = runtime.containers.value.firstOrNull { it.config.id == containerId } ?: continue
                val workspace = normalizeGuest(row.string("workspace"))
                val journal = journalFile(id)
                val proved = hasRecoveredUserMessage(journal, payloadFile(id)) || if (container.running) {
                    files(containerId).session(container.stopGeneration, runningOnly = true).hasNativeRecoveryEvidence(
                        guestSessionDirectory(containerId, id), row["sessionFile"]?.jsonPrimitive?.contentOrNull)
                } else { offline = true; false }
                if (!proved) continue
                val checkpoint = OmpAdmission(id, containerId, workspace, row.string("title", "新会话"),
                    maxOf(file.lastModified(), journal.lastModified()), OmpAdmissionStage.ACCEPTED)
                val committed = admissions.write(checkpoint)
                if (committed.stage == OmpAdmissionStage.ACCEPTED) recovered.add(committed.recovered())
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: OmpProcessStoppedException) { offline = true }
            catch (failure: Exception) {
                failures.add(IllegalStateException("无法验证本地会话 ${file.name}：${ompIoDiagnostic(failure)}"))
            }
        }
        OmpLegacyRecoveryResult(recovered, offline, failures)
    }

    @Synchronized
    private fun files(containerId: String): OmpGuestFiles {
        check(!closed) { "进程池已关闭" }
        guestAgentDirectory(containerId)
        return guestFiles.getOrPut(containerId) { OmpGuestFiles(runtime, containerId, ::checkFileWorkerStartup) }
    }
    private var closed = false
    private val issueSequence = AtomicLong()
    private val mutableRuntimeIssues = MutableStateFlow<Map<String, OmpRuntimeIssue>>(emptyMap())
    val runtimeIssues: StateFlow<Map<String, OmpRuntimeIssue>> = mutableRuntimeIssues.asStateFlow()

    fun dismissRuntimeIssue(containerId: String, issueId: Long) {
        mutableRuntimeIssues.update { issues ->
            if (issues[containerId]?.id == issueId) issues - containerId else issues
        }
    }

    private fun reportRuntimeIssue(containerId: String, stopGeneration: Long, message: String) {
        synchronized(this) {
            if (closed || repairs.containsKey(containerId) || runtime.wasInterrupted(containerId, stopGeneration)) return
            val previous = mutableRuntimeIssues.value[containerId]
            if (previous?.stopGeneration == stopGeneration) return
            val issue = OmpRuntimeIssue(issueSequence.incrementAndGet(), containerId, message, stopGeneration)
            mutableRuntimeIssues.update { issues -> issues + (containerId to issue) }
        }
    }

    private fun checkFileWorkerStartup(failed: ContainerInfo) {
        val containerId = failed.config.id
        fun current() = !repairs.containsKey(containerId) && runtime.containers.value.any {
            it.config.id == containerId && it.running && it.runGeneration == failed.runGeneration && it.stopGeneration == failed.stopGeneration
        }
        scope.launch {
            if (current() && OmpInstallation.needsRepair(runtime, containerId, failed.stopGeneration, failed.runGeneration) && current()) {
                reportRuntimeIssue(containerId, failed.stopGeneration, OMP_REPAIR_NEEDED)
            }
        }
    }

    /** Parks owned children and blocks new admission until the installer releases the permit. */
    suspend fun prepareOmpRepair(containerId: String): AutoCloseable {
        val token = Any()
        check(repairs.putIfAbsent(containerId, token) == null) { OMP_REPAIR_BUSY }
        try {
            coroutineScope {
                val (chat, management) = synchronized(this@OmpProcessPool) {
                    check(!closed) { "进程池已关闭" }
                    sessions.values.filter { it.containerId == containerId } to
                        (managementRepositories.filterKeys { it.first == containerId }.values + resourceRepositories.filterKeys { it.first == containerId }.values).toList()
                }
                (chat.map { async { it.parkForRepair() } } + management.map { async { it.park() } }).awaitAll()
            }
            return AutoCloseable { repairs.remove(containerId, token) }
        } catch (failure: Throwable) {
            repairs.remove(containerId, token)
            throw failure
        }
    }
    /** Re-resolves native metadata only; no prompt or model inference is started. */
    suspend fun refreshAfterOmpRepair(containerId: String) {
        val (chat, management) = synchronized(this) {
            check(!closed) { "进程池已关闭" }
            sessions.values.filter { it.containerId == containerId } to
                managementRepositories.filterKeys { it.first == containerId }.values.toList()
        }
        management.forEach { it.reload() }
        chat.forEach { it.refreshModelPreview() }
    }


    @Synchronized
    fun session(id: String, containerId: String, workspace: String, title: String = "新会话", autoApprove: Boolean = true): AgentSessionController {
        check(!closed) { "进程池已关闭" }
        require(id.isNotBlank()) { "会话 ID 不能为空" }
        val existing = sessions[id]
        if (existing != null) {
            require(existing.containerId == containerId && existing.workspace == normalizeGuest(workspace)) {
                "更改容器或工作区请使用 relocateSession"
            }
            existing.rename(title)
            return existing
        }
        return OmpSession(id, containerId, normalizeGuest(workspace), title, autoApprove).also { sessions[id] = it }
    }

    @Synchronized
    fun explorer(id: String): SessionExplorer {
        check(!closed) { "进程池已关闭" }
        return requireNotNull(sessions[id]) { "会话尚未打开：$id" }.explorer
    }

    suspend fun readArchivedRecord(sessionId: String, record: ArchivedRecordItem, relativeOffset: Long, maxBytes: Int): ByteArray =
        openedSession(sessionId).readArchivedRecord(record, relativeOffset, maxBytes)

    suspend fun exportArchivedRecord(sessionId: String, record: ArchivedRecordItem, write: suspend (ByteArray, Int) -> Unit) =
        openedSession(sessionId).exportArchivedRecord(record, write)

    @Synchronized
    private fun openedSession(id: String): OmpSession {
        check(!closed) { "进程池已关闭" }
        return checkNotNull(sessions[id]) { "会话尚未打开" }
    }

    /** Adopt a native independent fork into this application's owned session directory. */
    suspend fun adoptFork(sourceId: String, newId: String, guestSessionFile: String, title: String): AgentSessionController = withContext(Dispatchers.IO) {
        require(sourceId != newId) { "分支必须使用新的会话 ID" }
        val source = synchronized(this@OmpProcessPool) { sessions[sourceId] } ?: loadExisting(sourceId)
        require(!metadataFile(newId).exists()) { "分支会话已存在" }
        val files = files(source.containerId).session()
        val native = normalizeGuest(guestSessionFile)
        require(files.stat(native)?.regular == true && native.endsWith(".jsonl")) { "原生分支文件不存在" }
        val destination = guestSessionDirectory(source.containerId, newId)
        require(files.stat(destination) == null) { "分支目标目录已存在" }
        files.mkdirs(destination)
        try {
            val name = native.substringAfterLast('/')
            val target = "$destination/$name"
            files.copyFileTo(native, files, target)
            // Native fork writes sibling artifact directories beside its transcript.
            val stem = name.removeSuffix(".jsonl")
            files.list(native.substringBeforeLast('/')).filter { it.directory && it.name == stem }
                .forEach { copyOwnedTree(files, native.substringBeforeLast('/') + "/" + it.name, files, "$destination/${it.name}") }
            files.rewriteHistory(target, source.workspace, title)
            writeMetadata(newId, source.containerId, source.workspace, title, target)
            admissions.write(OmpAdmission(newId, source.containerId, source.workspace, title,
                System.currentTimeMillis(), OmpAdmissionStage.ACCEPTED))
            session(newId, source.containerId, source.workspace, title, source.state.value.autoApprove)
        } catch (failure: Throwable) {
            withContext(NonCancellable) { runCatching { files.delete(destination, recursive = true) } }
            throw failure
        }
    }

    suspend fun fork(sourceId: String, newId: String, containerId: String, workspace: String, title: String): AgentSessionController = withContext(Dispatchers.IO) {
        require(sourceId != newId) { "分支必须使用新的会话 ID" }
        val source = synchronized(this@OmpProcessPool) { sessions[sourceId] } ?: loadExisting(sourceId)
        require(!metadataFile(newId).exists()) { "分支会话已存在" }
        val sourceFiles = files(source.containerId).session()
        val destinationFiles = if (source.containerId == containerId) sourceFiles else files(containerId).session()
        source.exclusive {
            // An orderly EOF flushes the upstream writer before copying history/artifacts.
            source.park()
            val destinationWorkspace = normalizeGuest(workspace)
            val destination = guestSessionDirectory(containerId, newId)
            require(destinationFiles.stat(destination) == null) { "分支目标目录已存在" }
            val sourceDirectory = guestSessionDirectory(source.containerId, sourceId)
            if (sourceFiles.stat(sourceDirectory) != null) copyOwnedTree(sourceFiles, sourceDirectory, destinationFiles, destination)
            val history = newestHistory(destinationFiles, destination)
            if (history != null) destinationFiles.rewriteHistory(history, destinationWorkspace, title, UUID.randomUUID().toString(), source.sessionFile)
            source.copyJournalTo(newId)
            writeMetadata(newId, containerId, destinationWorkspace, title, history)
            journalFile(newId).takeIf(File::isFile)?.let { OmpSessionJournal(it, payloadFile(newId)).sync() }
            admissions.write(OmpAdmission(newId, containerId, destinationWorkspace, title,
                System.currentTimeMillis(), OmpAdmissionStage.ACCEPTED))
            session(newId, containerId, destinationWorkspace, title, autoApprove = source.state.value.autoApprove)
        }
    }

    /** Relocation retains the transcript, artifact tree and GUI feed; it never copies credentials. */
    suspend fun relocateSession(id: String, containerId: String, workspace: String, title: String): AgentSessionController = withContext(Dispatchers.IO) {
        val source = synchronized(this@OmpProcessPool) { sessions[id] } ?: loadExisting(id)
        val nextWorkspace = normalizeGuest(workspace)
        if (source.containerId == containerId && source.workspace == nextWorkspace) {
            source.rename(title)
            return@withContext source
        }
        val sourceFiles = files(source.containerId).session()
        val destinationFiles = if (source.containerId == containerId) sourceFiles else files(containerId).session()
        source.stopAccepting()
        source.park()
        val oldDirectory = guestSessionDirectory(source.containerId, id)
        val newDirectory = guestSessionDirectory(containerId, id)
        val differentContainer = source.containerId != containerId
        if (differentContainer && sourceFiles.stat(oldDirectory) != null) {
            require(destinationFiles.stat(newDirectory) == null) { "目标容器已有同名会话历史" }
            copyOwnedTree(sourceFiles, oldDirectory, destinationFiles, newDirectory)
        }
        val newPath = newestHistory(destinationFiles, newDirectory)
        newPath?.let { destinationFiles.rewriteHistory(it, nextWorkspace, title) }
        writeMetadata(id, containerId, nextWorkspace, title, newPath)
        admissions.read(id)?.let { admissions.write(it.copy(containerId = containerId, workspace = nextWorkspace, title = title)) }
        synchronized(this@OmpProcessPool) { sessions.remove(id) }
        source.dispose()
        if (differentContainer) sourceFiles.delete(oldDirectory, recursive = true)
        session(id, containerId, nextWorkspace, title, autoApprove = source.state.value.autoApprove)
    }

    suspend fun deleteSession(id: String, startContainerIfUntouched: Boolean = true) = withContext(Dispatchers.IO) {
        val checkpointWithoutMetadata = if (startContainerIfUntouched && !metadataFile(id).exists()) admissions.read(id) else null
        val source = synchronized(this@OmpProcessPool) { sessions.remove(id) }
            ?: if (metadataFile(id).exists()) loadExisting(id) else null
        if (source != null) {
            if (startContainerIfUntouched) {
                val files = files(source.containerId).session()
                source.stopAccepting()
                source.park()
                source.dispose()
                val admission = admissions.read(id)
                admissions.write(OmpAdmission(id, source.containerId, source.workspace, source.state.value.title,
                    System.currentTimeMillis(), OmpAdmissionStage.DELETED, admission?.promptId))
                synchronized(this@OmpProcessPool) { sessions.remove(id) }
                files.delete(guestSessionDirectory(source.containerId, id), recursive = true)
            } else {
                source.stopAccepting()
                source.park()
                val cleanupGuest = source.hasGuestDirectory()
                source.dispose()
                synchronized(this@OmpProcessPool) { sessions.remove(id) }
                // Never erase a dispatch checkpoint or its evidence during provisional cleanup.
                check(admissions.read(id) == null) { "不能自动丢弃已发送的会话" }
                if (cleanupGuest) files(source.containerId).session().delete(guestSessionDirectory(source.containerId, id), recursive = true)
            }
        }
        if (source == null && checkpointWithoutMetadata != null) {
            admissions.write(checkpointWithoutMetadata.copy(stage = OmpAdmissionStage.DELETED, promptId = null))
        }
        val ownedBridges = synchronized(this@OmpProcessPool) {
            val removed = managementRepositories.filterKeys { it.third == id }.values.toList() +
                resourceRepositories.filterKeys { it.third == id }.values.toList()
            managementRepositories.keys.removeAll { it.third == id }
            resourceRepositories.keys.removeAll { it.third == id }
            removed
        }
        ownedBridges.forEach { it.close() }
        for (file in listOf(journalFile(id), payloadFile(id), metadataFile(id))) check(!file.exists() || file.delete()) { "无法删除会话记录：${file.name}" }
    }

    /** Releases a child but intentionally preserves its durable session for later resume. */
    @Synchronized
    fun closeSession(id: String) {
        sessions[id]?.requestPark()
    }

    @Synchronized
    fun providers(containerId: String): ProviderConfigRepository {
        check(!closed)
        return providerRepositories.getOrPut(containerId) {
            OmpProviderRepository(files(containerId), { guestAgentDirectory(containerId) }, scope) { _, _ -> configurationChanged(containerId, null, null) }
        }
    }

    @Synchronized
    fun settings(containerId: String): AgentSettingsRepository {
        check(!closed)
        return settingsRepositories.getOrPut(containerId) {
            OmpSettingsRepository(files(containerId), { guestAgentDirectory(containerId) }, scope) { key, value -> configurationChanged(containerId, key, value) }
        }
    }

    @Synchronized
    fun management(containerId: String, workspace: String? = null, sessionId: String? = null, loadInitially: Boolean = true): AgentManagementRepository {
        check(!closed)
        val project = workspace?.let(::normalizeGuest)
        val configuration = config(containerId)
        val selected = sessionId?.let { id -> requireNotNull(sessions[id]) { "Active session is unavailable" }.also {
            require(it.containerId == containerId && (project == null || it.workspace == project)) { "Session belongs to another configuration context" }
        } }
        return managementRepositories.getOrPut(Triple(containerId, project, sessionId)) {
            OmpAgentManagementRepository(runtime, AgentConfigurationContext(containerId, configuration.name, projectPath = project, sessionId = sessionId),
                files(containerId), { guestAgentDirectory(containerId) }, scope,
                changed = { changedScope, keys ->
                    val roleOnly = keys.isNotEmpty() && keys.all { it.startsWith("modelRoles") || it.startsWith("modelPresets") || it in setOf("defaultThinkingLevel", "modelTags", "modelRoleStorage", "cycleOrder") }
                    val affected = synchronized(this) { sessions.values.filter { it.containerId == containerId && (changedScope == ConfigurationScope.GLOBAL || it.workspace == project) && (!roleOnly || it === selected) } }
                    affected.forEach { it.markConfigurationChanged() }
                },
                pin = { provider, account -> requireNotNull(selected) { "Runtime account pinning requires an active session" }.managementControl("pin", provider, account) },
                pins = { if (selected?.managementAvailable() == true) selected.managementControl("pins")["pins"]?.jsonObject?.mapValues { it.value.jsonPrimitive.content }.orEmpty() else emptyMap() },
                applyDefault = { role -> selected?.applyManagementDefault(role) },
                runtimeFailure = { generation, message -> reportRuntimeIssue(containerId, generation, message) },
                loadInitially = loadInitially,
                repairInProgress = { repairs.containsKey(containerId) },
            )
        }.also { if (loadInitially) it.ensureLoaded() }
    }

    /** Resource discovery owns a separate bridge so model/OAuth SDK work cannot block its first screen. */
    @Synchronized
    fun resources(containerId: String, workspace: String? = null, sessionId: String? = null): AgentResourceRepository {
        check(!closed)
        val project = workspace?.let(::normalizeGuest)
        val configuration = config(containerId)
        if (sessionId != null) require(sessions[sessionId]?.let { it.containerId == containerId && it.workspace == project } == true) { "会话不属于当前资源作用域" }
        return resourceRepositories.getOrPut(Triple(containerId, project, sessionId)) {
            OmpAgentManagementRepository(runtime, AgentConfigurationContext(containerId, configuration.name, projectPath = project, sessionId = sessionId),
                files(containerId), { guestAgentDirectory(containerId) }, scope,
                changed = { changedScope, _ ->
                    val affected = synchronized(this) { sessions.values.filter { it.containerId == containerId && (changedScope == ConfigurationScope.GLOBAL || it.workspace == project) } }
                    affected.forEach { it.markConfigurationChanged() }
                },
                pin = { _, _ -> error("资源管理不提供模型账户操作") }, pins = { emptyMap() }, applyDefault = {},
                runtimeFailure = { generation, message -> reportRuntimeIssue(containerId, generation, message) }, loadInitially = false,
                repairInProgress = { repairs.containsKey(containerId) },
            )
        }.resources
    }

    private suspend fun configurationChanged(containerId: String, key: String?, value: Any?) {
        val affected = synchronized(this) { sessions.values.filter { it.containerId == containerId } }
        affected.forEach { it.applyConfiguration(key, value) }
    }

    private fun loadExisting(id: String): OmpSession {
        val metadata = DriverJson.parseToJsonElement(metadataFile(id).readText()).jsonObject
        return session(id, metadata.string("containerId"), metadata.string("workspace"), metadata.string("title", "新会话")) as OmpSession
    }

    private fun config(id: String): ContainerConfig = runtime.containers.value.firstOrNull { it.config.id == id }?.config
        ?: error("找不到容器：$id")

    fun guestAgentDirectory(containerId: String): String = guestAgentDirectory(config(containerId))
    private fun guestAgentDirectory(configuration: ContainerConfig): String {
        val guest = normalizeGuest(containerHome(configuration).trimEnd('/') + "/.omp/agent")
        fun overlaps(target: String): Boolean {
            val normalized = normalizeGuest(target)
            return guest == normalized || guest.startsWith("$normalized/") || normalized.startsWith("$guest/")
        }
        require(listOf("/dev", "/proc", "/sys").none(::overlaps) && configuration.mounts.none { overlaps(it.target) }) {
            "OMP 配置和会话目录必须位于容器 Rootfs 内，不能被宿主挂载覆盖"
        }
        return guest
    }
    private fun guestSessionDirectory(containerId: String, id: String) = "${guestAgentDirectory(containerId)}/wawlink/sessions/${safeId(id)}"
    private fun metadataFile(id: String) = File(dataDir, "omp-sessions/${safeId(id)}.json")
    private fun journalFile(id: String) = File(dataDir, "omp-sessions/${safeId(id)}.jsonl")
    private fun payloadFile(id: String) = File(dataDir, "omp-sessions/${safeId(id)}.payload")

    private fun writeMetadata(id: String, containerId: String, workspace: String, title: String, sessionFile: String?) {
        atomicWrite(metadataFile(id), buildJsonObject {
            put("id", id); put("containerId", containerId); put("workspace", workspace); put("title", title)
            sessionFile?.let { put("sessionFile", it) }
        }.toString())
    }

    private fun workspacePath(containerId: String, path: String, write: Boolean = false): String {
        val guest = normalizeGuest(path)
        val mount = config(containerId).mounts.filter {
            val target = normalizeGuest(it.target).trimEnd('/')
            guest == target || guest.startsWith("$target/")
        }.maxByOrNull { it.target.length }
        require(!write || mount?.readWrite != false) { "工作区挂载为只读" }
        return guest
    }


    override fun close() {
        val active = synchronized(this) {
            if (closed) return
            closed = true
            sessions.values.toList().also { sessions.clear() }
        }
        runBlocking(Dispatchers.IO) { active.map { async { it.stopAccepting(); it.park(); it.dispose() } }.awaitAll() }
        synchronized(this) {
            providerRepositories.values.forEach { it.close() }
            settingsRepositories.values.forEach { it.close() }
            managementRepositories.values.forEach { it.close() }
            resourceRepositories.values.forEach { it.close() }
        }
        synchronized(this) { guestFiles.values.forEach { it.close() }; guestFiles.clear() }
        scope.cancel()
    }

    private data class OutgoingPrompt(
        val id: String,
        var text: String,
        val attachments: List<AttachmentFile>,
        val timestamp: Long,
        val generation: Long,
        val containerStopGeneration: Long,
        val queued: Boolean,
        val queue: PromptQueue,
        var position: UserMessagePosition,
        val awaitingHistory: Boolean,
        var preview: Boolean = true,
        var dispatching: Boolean = false,
    )

    private class ChatAttempt(val generation: Long, val containerStopGeneration: Long, val files: OmpFileSession) {
        val reported = AtomicBoolean()
        val managementInstance = UUID.randomUUID().toString()
        val ready = CompletableDeferred<JsonObject>()
        val pending = ConcurrentHashMap<String, CompletableDeferred<JsonObject>>()
        val liveness = OmpLiveness()
        @Volatile var processJob: Job? = null
        @Volatile var heartbeat: Job? = null
        @Volatile var managementFailure: String? = null
        @Volatile var intentional = false
        @Volatile var nativeReady = false
        @Volatile var terminalFailure: Throwable? = null
        @Volatile var identity: ProcessAdmissionIdentity? = null
        val stderrBytes = AtomicLong()
        @Volatile var phase = "等待 ready"
        @Volatile var lastEventMillis = System.currentTimeMillis()
        @Volatile var localWriteTimeout = false
    }

    private inner class OmpSession(val id: String, val containerId: String, val workspace: String, title: String, initialAutoApprove: Boolean) : AgentSessionController {
        private val ownerJob = SupervisorJob(scope.coroutineContext[Job])
        private val sessionScope = CoroutineScope(scope.coroutineContext + ownerJob)
        private val stateMutex = Mutex()
        private val lifecycleMutex = Mutex()
        private val writeMutex = Mutex()
        private val actions = Channel<suspend () -> Unit>(Channel.UNLIMITED)
        private lateinit var actionJob: Job
        private val sequence = AtomicLong()
        private val stopGeneration = AtomicLong()
        private val requests = LinkedHashMap<String, JsonObject>()
        private val answeringApprovals = HashSet<String>()
        private val loadingSlashCommands = AtomicBoolean()
        private val journal = OmpSessionJournal(journalFile(id), payloadFile(id))
        // Read and update only on the actor or with stateMutex held.
        private var admission: OmpAdmission? = null
        private var latestSubmissionId: String? = null
        private var recoveredPromptQueue = PromptQueue.STEERING
        private var recoveredOriginalAttachments: List<AttachmentFile>? = null
        private val detailRecords = LinkedHashMap<String, ArchivedRecordItem>()
        @Volatile private var needsNativeRecovery = false
        private val reducer = OmpEventReducer(ChatSessionUiState(id = id, title = title, workspace = workspace, autoApprove = initialAutoApprove, modelLoading = true))
        private val presentationLock = Any()
        private val outgoingPrompts = LinkedHashMap<String, OutgoingPrompt>()
        @Volatile private var backendState = reducer.state
        private var backendUserPosition = reducer.currentUserPosition()
        private var historyReady = false
        private val mutableState: MutableStateFlow<ChatSessionUiState>
        override val state: StateFlow<ChatSessionUiState>
        private val ownedProcess = AtomicReference<Process?>()
        private val process: Process?
            get() = ownedProcess.get()?.takeIf { activeAttempt?.let { !it.intentional && it.terminalFailure == null } == true }
        @Volatile private var activeAttempt: ChatAttempt? = null
        @Volatile private var repairing = false
        @Volatile private var parkRequested = false
        @Volatile private var hasStartedRpc = false
        private var previewError: String? = null
        private var dismissedPreviewHash: String? = null
        private var dismissedRunError: String? = null
        private var startedResolvConf: String? = null
        @Volatile private var backendSettled = true
        @Volatile private var stopping: CompletableDeferred<Unit>? = null
        @Volatile private var disposed = false
        @Volatile private var restartRequired = false
        private var hasThinkingPreference = false
        private var hasModelPreference = false
        private var managementDefault: ManagedRole? = null
        private var hasExecutionPreference = false
        @Volatile private var deferredExplorerQueue: List<QueuedPrompt> = emptyList()
        @Volatile private var storageFailure: String? = null
        private var startedNanos = System.nanoTime()
        @Volatile private var guestDirectoryTouched = false
        @Volatile var sessionFile: String? = null
            private set

        fun hasGuestDirectory(): Boolean = guestDirectoryTouched || sessionFile != null

        val explorer: OmpSessionExplorer by lazy {
            OmpSessionExplorer(id, containerId, workspace, sessionScope,
                request = { op, parameters -> explorerRequest(op, parameters) },
                synchronize = { history -> synchronizeNativeHistory(history) },
                identities = { records -> stateMutex.withLock { reducer.nativeEntryFeedAliases(records) } },
                originalTexts = { records -> stateMutex.withLock { reducer.nativeUserText(records) } },
                messageForChatItem = { chatId -> stateMutex.withLock { reducer.nativeMessageForFeedItem(chatId) } },
                prepareAttachments = { text, attachments, childWorkspace -> prepareAttachments(text, attachments, childWorkspace) },
                files = { childWorkspace, path -> workspaceFiles(childWorkspace, path) },
                nativeEntryIdForChatItem = { item -> stateMutex.withLock { reducer.nativeEntryIdForFeedItem(item) } },
                chatItemIdForNativeEntry = { entry -> stateMutex.withLock { reducer.nativeFeedItemForEntry(entry) } },
                archiveHistoryDetail = { detail -> stateMutex.withLock {
                    checkNotNull(detailRecords[detail.string("artifact")]) { "历史详情记录已失效，请重新读取" }
                } },
                transferChildSnapshot = { parameters, consume -> explorerRequest("explorer_agent_snapshot", parameters, consume) })
        }

        private fun currentContainerStopGeneration(): Long = runtime.containers.value.firstOrNull { it.config.id == containerId }?.stopGeneration
            ?: throw OmpProcessStoppedException()

        private fun interrupted(attempt: ChatAttempt): Boolean = attempt.intentional || !attempt.files.isCurrent()
        private fun interruptionFailure(attempt: ChatAttempt): Throwable =
            if (activeAttempt === attempt && attempt.files.isCurrent()) attempt.terminalFailure ?: OmpProcessStoppedException()
            else OmpProcessStoppedException()

        init {
            mutableState = MutableStateFlow(reducer.state)
            state = mutableState.asStateFlow()
            val initialGeneration = runtime.containers.value.firstOrNull { it.config.id == containerId }?.stopGeneration
            sessionScope.launch(start = CoroutineStart.UNDISPATCHED) {
                var observed = initialGeneration
                runtime.containers.map { values -> values.firstOrNull { it.config.id == containerId }?.stopGeneration }
                    .distinctUntilChanged().collect { generation ->
                        if (generation != observed) {
                            observed = generation
                            val attempt = activeAttempt
                            synchronized(presentationLock) {
                                outgoingPrompts.values.removeAll { it.preview && !it.queued && runtime.wasInterrupted(containerId, it.containerStopGeneration) }
                                presentState()
                            }
                            if (attempt != null && runtime.wasInterrupted(containerId, attempt.containerStopGeneration)) {
                                attempt.intentional = true
                                attempt.ready.completeExceptionally(OmpProcessStoppedException())
                                attempt.pending.values.forEach { it.completeExceptionally(OmpProcessStoppedException()) }
                                park(attempt, force = true)
                            }
                            stateMutex.withLock {
                                if (activeAttempt === attempt && (attempt == null || interrupted(attempt))) {
                                    reducer.update { it.copy(modelLoading = false) }
                                    recordLocal(buildJsonObject { put("action", "stopped") })
                                }
                            }
                        }
                    }
            }
            actionJob = sessionScope.launch {
                try {
                    stateMutex.withLock {
                        admission = admissions.read(id)
                        val lastRecordedAt = replayJournal()
                        recoverAdmission()
                        needsNativeRecovery = needsNativeRecovery || reducer.hasUnsettledRun || reducer.state.isRunning || storageFailure != null
                        if (!hasExecutionPreference) recordLocal(buildJsonObject { put("action", "auto"); put("enabled", initialAutoApprove) })
                        // No child from a previous host lifetime is owned by this controller.
                        reducer.update { it.copy(id = id, title = title, workspace = workspace,
                            feed = stopFeed(it.feed, lastRecordedAt ?: System.currentTimeMillis(),
                                if (it.status == SessionStatus.ERROR) NodeStatus.ERROR else NodeStatus.STOPPED),
                            status = if (it.isRunning) SessionStatus.STOPPED else it.status, actionText = "准备就绪",
                            slashCommands = emptyList(), slashCommandsLoading = false, slashCommandsError = null) }
                        synchronized(presentationLock) {
                            historyReady = true
                            var position = reducer.currentUserPosition()
                            for (prompt in outgoingPrompts.values) if (prompt.awaitingHistory) {
                                prompt.position = position
                                position = position.copy(afterId = prompt.id)
                            }
                        }
                        publishState()
                    }
                    val metadata = metadataFile(id)
                    if (metadata.exists()) sessionFile = DriverJson.parseToJsonElement(metadata.readText()).jsonObject["sessionFile"]?.jsonPrimitive?.contentOrNull
                    saveMetadata()
                    sessionScope.launch { initializeModel(expectedStopGeneration = initialGeneration) }
                } catch (cancelled: CancellationException) { throw cancelled }
                catch (failure: Exception) { fail(failure) }
                for (action in actions) {
                    try { stopping?.await(); action() }
                    catch (cancelled: CancellationException) {
                        currentCoroutineContext().ensureActive()
                        if (activeAttempt?.let { runtime.wasInterrupted(containerId, it.containerStopGeneration) } != true) throw cancelled
                        local(buildJsonObject { put("action", "stopped") })
                    }
                    catch (failure: Exception) { fail(failure) }
                }
            }
        }

        suspend fun refreshModelPreview() {
            repairing = false
            if (!disposed && !hasModelPreference && !hasStartedRpc && sessionFile == null && process == null) initializeModel(refresh = true)
        }

        private suspend fun initializeModel(refresh: Boolean = false, expectedStopGeneration: Long? = runtime.containers.value.firstOrNull { it.config.id == containerId }?.stopGeneration) {
            try {
                if (expectedStopGeneration == null || runtime.wasInterrupted(containerId, expectedStopGeneration)) throw OmpProcessStoppedException()
                if (hasModelPreference || hasStartedRpc || sessionFile != null || process != null || (!refresh && state.value.modelId.isNotBlank())) {
                    mutate { it.copy(modelLoading = false) }
                    return
                }
                val snapshot = management(containerId, workspace).state.first { !it.modelsLoading }
                if (runtime.wasInterrupted(containerId, expectedStopGeneration)) throw OmpProcessStoppedException()
                check(snapshot.modelsError == null && snapshot.error == null) { snapshot.modelsError ?: snapshot.error.orEmpty() }
                val role = checkNotNull(snapshot.roles.firstOrNull { it.id == "default" }) { "原生默认模型响应缺失" }
                check(role.error == null) { role.error.orEmpty() }
                val provider = checkNotNull(role.providerId?.takeIf { it.isNotBlank() }) { "原生默认模型缺少服务标识" }
                val model = checkNotNull(role.modelId?.takeIf { it.isNotBlank() }) { "原生默认模型缺少模型标识" }
                stateMutex.withLock {
                    // A late preview must never replace an explicit selection, history or live RPC state.
                    if (!runtime.wasInterrupted(containerId, expectedStopGeneration) && !hasModelPreference && !hasStartedRpc && (refresh || reducer.state.modelId.isBlank()) && process == null && sessionFile == null) {
                        reducer.previewModel(provider, model, if (hasThinkingPreference) null else role.thinking)
                        reducer.update { it.copy(error = if (it.error == previewError) null else it.error) }
                        previewError = null
                        if (dismissedPreviewHash != null) recordLocal(buildJsonObject { put("action", "preview_recovered") })
                    } else if (reducer.state.modelLoading) reducer.update { it.copy(modelLoading = false) }
                    publishState()
                }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Exception) {
                if (failure is OmpProcessStoppedException || repairing || expectedStopGeneration == null || runtime.wasInterrupted(containerId, expectedStopGeneration)) {
                    mutate { it.copy(modelLoading = false) }
                    return
                }
                stateMutex.withLock {
                    val show = !hasModelPreference && !hasStartedRpc && !reducer.state.isRunning && sessionFile == null && process == null
                        && (reducer.state.error == null || reducer.state.error == previewError)
                    val message = failure.message ?: "无法读取默认模型"
                    val suppressed = show && dismissedPreviewHash?.let { it == safeId(message) } == true
                    if (show && !suppressed && dismissedPreviewHash != null) recordLocal(buildJsonObject { put("action", "preview_recovered") })
                    if (show) previewError = message.takeUnless { suppressed }
                    reducer.update { it.copy(modelLoading = false, error = if (show && !suppressed) message else it.error) }
                    publishState()
                }
            }
        }

        suspend fun <T> exclusive(block: suspend () -> T): T {
            check(!disposed) { "会话已关闭" }
            val result = CompletableDeferred<T>()
            actions.send {
                try { result.complete(block()) }
                catch (failure: Throwable) { result.completeExceptionally(failure) }
            }
            return result.await()
        }

        fun requestPark() {
            beginIntentionalStop()
            submit { park() }
        }

        suspend fun stopAccepting() {
            disposed = true
            actions.close()
            actionJob.cancelAndJoin()
        }

        private fun submit(action: suspend () -> Unit) {
            if (!disposed) actions.trySend(action)
        }

        override fun sendPrompt(text: String, attachments: List<AttachmentFile>) { admitPrompt(text, attachments, PromptQueue.STEERING) }

        override fun dismissError() {
            val displayedError = state.value.error ?: return
            sessionScope.launch {
                stateMutex.withLock {
                    val error = reducer.state.error
                    if (presentedError(error) != displayedError) return@withLock
                    val previewHash = previewError?.takeIf { it == error }?.let(::safeId)
                    recordLocal(buildJsonObject {
                        put("action", "clear_error")
                        previewHash?.let { put("previewHash", it) }
                    })
                }
            }
        }

        override fun enqueuePrompt(text: String, attachments: List<AttachmentFile>) { admitPrompt(text, attachments, PromptQueue.FOLLOW_UP) }

        override suspend fun takeFailedPrompt(id: String): RestoredSessionPrompt = stateMutex.withLock {
            val prompt = reducer.state.failedPrompts.firstOrNull { it.id == id }
                ?: error("发送内容已取回或已被接收")
            check(!reducer.hasConfirmedUser(id)) { "消息已被接收，不能重复发送" }
            recordLocal(buildJsonObject { put("action", "failed_prompt_removed"); put("promptId", id) })
            RestoredSessionPrompt(prompt.text, prompt.attachments)
        }

        override suspend fun retryFailedPrompt(id: String) = stateMutex.withLock {
            val prompt = reducer.state.failedPrompts.firstOrNull { it.id == id }
                ?: error("发送内容已取回或已被接收")
            check(!disposed) { "会话已关闭" }
            check(!reducer.hasConfirmedUser(id)) { "消息已被接收，不能重复发送" }
            check(prompt.retryable) { "发送结果尚未确认，请先核对会话历史，避免重复发送" }
            // Admit the replacement before removing the recovery entry. A failed retry gets its own stable ID.
            check(admitPrompt(prompt.text, prompt.attachments, prompt.queue)) { "会话已关闭，请重新进入后重试" }
            recordLocal(buildJsonObject { put("action", "failed_prompt_removed"); put("promptId", id) })
        }

        private fun admitPrompt(text: String, attachments: List<AttachmentFile>, queue: PromptQueue): Boolean {
            if (text.isBlank() && attachments.isEmpty()) return false
            synchronized(presentationLock) {
                if (disposed) return false
                val position = outgoingPrompts.values.lastOrNull {
                    it.preview && !it.queued && it.position.groupId == backendUserPosition.groupId
                }?.let { backendUserPosition.copy(afterId = it.id) } ?: backendUserPosition
                val prompt = OutgoingPrompt(UUID.randomUUID().toString(), text, attachments.toList(),
                    System.currentTimeMillis(), stopGeneration.get(), runtime.containers.value.firstOrNull { it.config.id == containerId }?.stopGeneration ?: -1,
                    mutableState.value.isRunning || !backendSettled, queue, position, !historyReady)
                outgoingPrompts[prompt.id] = prompt
                presentState()
                val duringRepair = repairs.containsKey(containerId)
                if (actions.trySend { if (duringRepair) rejectPrompt(prompt.id, OMP_REPAIR_BUSY) else deliverPrompt(prompt) }.isFailure) {
                    outgoingPrompts.remove(prompt.id)
                    presentState()
                    return false
                }
                return true
            }
        }


        private suspend fun deliverPrompt(prompt: OutgoingPrompt) {
            suspend fun cancelled(): Boolean {
                if (synchronized(presentationLock) { prompt.id !in outgoingPrompts }) return true
                if (prompt.generation == stopGeneration.get() && !runtime.wasInterrupted(containerId, prompt.containerStopGeneration)) return false
                // A stop preserves queued input for the next run, but never sends a cancelled first prompt.
                if (prompt.queued) local(buildJsonObject {
                    put("action", "queue_add"); put("queueId", prompt.id); put("text", prompt.text)
                    put("wireMessage", attachmentWireMessage(prompt.text, prompt.attachments))
                    put("queue", prompt.queue.wireName)
                    put("attachments", attachmentsJson(prompt.attachments))
                    put("position", positionJson(prompt.position))
                })
                completePrompt(prompt.id)
                return true
            }
            try {
                if (cancelled()) return
                check(!repairs.containsKey(containerId)) { OMP_REPAIR_BUSY }
                val operationFiles = files(containerId).session(prompt.containerStopGeneration)
                val originalText = synchronized(presentationLock) { prompt.text }
                val prepared = prepareAttachments(originalText, prompt.attachments, capturedFiles = operationFiles)
                if (cancelled()) return
                if (!backendState.isRunning && backendSettled &&
                    (restartRequired || (process != null && startedResolvConf != resolvConf?.value))) park()
                ensureStarted(expectedStopGeneration = prompt.containerStopGeneration, capturedFiles = operationFiles)
                restoreExplorerQueue()
                if (cancelled()) return
                val dispatchText = synchronized(presentationLock) {
                    if (prompt.id !in outgoingPrompts) return
                    prompt.text
                }
                val message = if (dispatchText == originalText) prepared.first else attachmentWireMessage(dispatchText, prepared.second)
                val running = backendState.isRunning || !backendSettled
                local(buildJsonObject { put("action", "raw_input"); put("promptId", prompt.id); put("text", dispatchText) })
                val nativeSlash = message.startsWith("/") && prompt.attachments.isEmpty()
                if (running && !nativeSlash) {
                    synchronized(presentationLock) { prompt.dispatching = true }
                    enqueue(dispatchText, prepared.second, prepared.third, prompt.id, prompt.position, prompt.queue, message)
                } else {
                    if (!running) startedNanos = System.nanoTime()
                    stateMutex.withLock { recordLocal(buildJsonObject {
                        put("action", "user"); put("localId", prompt.id); put("text", dispatchText); put("wireMessage", message)
                        put("timestamp", prompt.timestamp); put("attachments", attachmentsJson(prepared.second))
                        if (admission == null && prompt.attachments != prepared.second) put("originalAttachments", attachmentsJson(prompt.attachments))
                        put("queue", prompt.queue.wireName)
                        put("position", positionJson(prompt.position))
                        if (running) put("preserveRun", true)
                    }, initialPrompt = prompt) }
                    synchronized(presentationLock) { prompt.dispatching = true }
                    command("prompt", buildJsonObject {
                        put("message", message); if (prepared.third.isNotEmpty()) put("images", prepared.third)
                        put("streamingBehavior", if (prompt.queue == PromptQueue.STEERING) "steer" else "followUp")
                    }, timeoutMs = 180_000, requestId = prompt.id)
                }
            } catch (cancellation: CancellationException) {
                currentCoroutineContext().ensureActive()
                if (!runtime.wasInterrupted(containerId, prompt.containerStopGeneration) && prompt.generation == stopGeneration.get()) throw cancellation
                if (!cancelled()) completePrompt(prompt.id)
                if (!prompt.queued) recordStoppedSubmission(prompt)
                local(buildJsonObject { put("action", "stopped") })
            }
            catch (failure: Exception) {
                if (failure is OmpProcessStoppedException || prompt.generation != stopGeneration.get() || runtime.wasInterrupted(containerId, prompt.containerStopGeneration)) {
                    if (!cancelled()) completePrompt(prompt.id)
                    if (!prompt.queued) recordStoppedSubmission(prompt)
                } else rejectPrompt(prompt.id, failure.message ?: failure.javaClass.simpleName)
            }
        }

        private suspend fun enqueue(text: String, attachments: List<AttachmentFile>, images: JsonArray,
            queuedId: String = UUID.randomUUID().toString(), position: UserMessagePosition? = null,
            queue: PromptQueue = PromptQueue.FOLLOW_UP, wireMessage: String = attachmentWireMessage(text, attachments)) {
            ensureStarted()
            local(buildJsonObject {
                put("action", "queue_add"); put("queueId", queuedId); put("text", text); put("wireMessage", wireMessage)
                put("attachments", attachmentsJson(attachments))
                put("queue", queue.wireName)
                position?.let { put("position", positionJson(it)) }
            })
            try {
                command(if (queue == PromptQueue.STEERING) "steer" else "follow_up", buildJsonObject { put("message", wireMessage); if (images.isNotEmpty()) put("images", images) }, timeoutMs = 180_000, requestId = queuedId)
            } catch (failure: Exception) {
                if (failure !is OmpProcessStoppedException) local(buildJsonObject { put("action", "queue_remove"); put("queueId", queuedId) })
                throw failure
            }
        }

        override fun updateQueuedPrompt(id: String, newText: String) {
            synchronized(presentationLock) {
                val prompt = outgoingPrompts[id]
                if (prompt != null && prompt.queued && prompt.preview && !prompt.dispatching) {
                    if (newText.isBlank() && prompt.attachments.isEmpty()) return
                    prompt.text = newText
                    presentState()
                    return
                }
            }
            submit {
                val item = state.value.queuedPrompts.firstOrNull { it.id == id } ?: return@submit
                if (newText.isBlank() && item.attachments.isEmpty()) return@submit
                if (process == null || deferredExplorerQueue.any { it.id == id }) {
                    deferredExplorerQueue = deferredExplorerQueue.map { if (it.id == id) it.copy(text = newText) else it }
                    local(buildJsonObject { put("action", "raw_input"); put("promptId", id); put("text", newText) })
                    local(buildJsonObject {
                        put("action", "queue_edit"); put("queueId", id); put("text", newText)
                        put("wireMessage", attachmentWireMessage(newText, item.attachments))
                        put("attachments", attachmentsJson(item.attachments))
                    })
                    return@submit
                }
                val prepared = prepareAttachments(newText, item.attachments, capturedFiles = activeAttempt?.files ?: throw OmpProcessStoppedException())
                val removed = removeNativeQueued(item)
                check(removed) { "该消息已开始执行，无法编辑" }
                local(buildJsonObject { put("action", "queue_remove"); put("queueId", id) })
                local(buildJsonObject { put("action", "raw_input"); put("promptId", id); put("text", newText) })
                enqueue(newText, prepared.second, prepared.third, id, queue = item.queue, wireMessage = prepared.first)
            }
        }

        override fun removeQueuedPrompt(id: String) {
            synchronized(presentationLock) {
                val prompt = outgoingPrompts[id]
                if (prompt != null && prompt.queued && prompt.preview && !prompt.dispatching) {
                    outgoingPrompts.remove(id)
                    presentState()
                    return
                }
            }
            submit { takeAdmittedPrompt(id) }
        }

        override suspend fun takeQueuedPrompt(id: String): RestoredSessionPrompt {
            synchronized(presentationLock) {
                val prompt = outgoingPrompts[id]
                if (prompt != null && prompt.queued && prompt.preview && !prompt.dispatching) {
                    outgoingPrompts.remove(id)
                    presentState()
                    return RestoredSessionPrompt(prompt.text, prompt.attachments)
                }
            }
            return exclusive { takeAdmittedPrompt(id) }
        }

        private suspend fun takeAdmittedPrompt(id: String): RestoredSessionPrompt {
            val item = state.value.queuedPrompts.firstOrNull { it.id == id }
                ?: error("该消息已开始执行，无法撤回编辑")
            val restored = stateMutex.withLock {
                RestoredSessionPrompt(reducer.originalUserText(id) ?: item.text, item.attachments)
            }
            val deferred = deferredExplorerQueue.any { it.id == id }
            check(process == null || deferred || removeNativeQueued(item)) { "该消息已开始执行，无法撤回编辑" }
            if (deferred) deferredExplorerQueue = deferredExplorerQueue.filterNot { it.id == id }
            local(buildJsonObject { put("action", "queue_remove"); put("queueId", id) })
            completePrompt(id)
            return restored
        }

        private suspend fun removeNativeQueued(item: QueuedPrompt): Boolean {
            val wireMessage = stateMutex.withLock { reducer.wireUserText(item.id) } ?: attachmentWireMessage(item.text, item.attachments)
            val result = command("remove_queued_message", buildJsonObject {
                put("message", wireMessage); put("queue", item.queue.wireName)
            })
            return result["data"]?.jsonObject?.get("removed")?.jsonPrimitive?.booleanOrNull == true
        }

        override fun stopExecution() {
            val barrier = CompletableDeferred<Unit>()
            stopping = barrier
            val starting = activeAttempt?.nativeReady == false
            if (starting) beginIntentionalStop() else stopGeneration.incrementAndGet()
            synchronized(presentationLock) {
                outgoingPrompts.values.removeAll { it.preview && !it.queued }
                presentState()
            }
            sessionScope.launch {
                try {
                    if (process != null && !starting) command("abort_and_restore_queue", timeoutMs = 20_000)
                    val withdrawn = state.value.queuedPrompts.toList()
                    park()
                    for (queued in withdrawn) local(buildJsonObject {
                        put("action", "queue_add"); put("queueId", queued.id); put("text", queued.text)
                        put("wireMessage", attachmentWireMessage(queued.text, queued.attachments))
                        put("queue", queued.queue.wireName)
                        put("attachments", attachmentsJson(queued.attachments))
                    })
                    local(buildJsonObject { put("action", "stopped") })
                } catch (failure: Exception) {
                    if (failure !is CancellationException) { park(); fail(failure) }
                }
                finally {
                    barrier.complete(Unit)
                    if (stopping === barrier) stopping = null
                }
            }
        }

        override fun selectModel(providerId: String, modelId: String) {
            submit {
                if (process == null) {
                    // Selection is durable without spawning; the next prompt starts with this identity.
                    local(buildJsonObject { put("action", "model"); put("provider", providerId); put("model", modelId) })
                } else {
                    command("set_model", buildJsonObject { put("provider", providerId); put("modelId", modelId) })
                    local(buildJsonObject { put("action", "model"); put("provider", providerId); put("model", modelId) })
                    command("get_state")
                }
            }
        }

        override fun selectThinkingLevel(level: ThinkingLevel) {
            submit {
                if (process != null) command("set_thinking_level", buildJsonObject { put("level", thinkingWire(level)) })
                local(buildJsonObject { put("action", "thinking"); put("level", level.name) })
            }
        }

        override fun toggleExecutionMode(autoApprove: Boolean) {
            // UI responses cannot wait behind prompt admission: that admission may itself need approval.
            sessionScope.launch {
                try {
                    local(buildJsonObject { put("action", "auto"); put("enabled", autoApprove) })
                    restartRequired = true
                    if (autoApprove) {
                        val waiting = stateMutex.withLock { requests.mapNotNull { (nodeId, request) -> nodeId.takeIf { isApprovalRequest(request) } } }
                        for (nodeId in waiting) answerApproval(nodeId, ApprovalDecision.ALLOW_ONCE)
                    }
                    if (!state.value.isRunning && backendSettled) park()
                    else if (!autoApprove) mutate { it.copy(actionText = "审批模式将在本轮结束后生效") }
                } catch (failure: Exception) { if (failure !is CancellationException) fail(failure) }
            }
        }

        override fun respondApproval(nodeId: String, decision: ApprovalDecision) {
            sessionScope.launch {
                try { answerApproval(nodeId, decision) }
                catch (failure: Exception) { if (failure !is CancellationException) fail(failure) }
            }
        }

        private suspend fun answerApproval(nodeId: String, decision: ApprovalDecision) {
            val request = stateMutex.withLock {
                val request = requests[nodeId] ?: return
                if (!answeringApprovals.add(nodeId)) return
                request
            }
            try {
                val response = buildJsonObject {
                    put("type", "extension_ui_response"); put("id", nodeId)
                    when (request.string("method")) {
                        "confirm" -> put("confirmed", decision != ApprovalDecision.DENY)
                        "select" -> {
                            val options = request["options"]?.jsonArray.orEmpty().map { it.jsonPrimitive.content }
                            val value = when (decision) {
                                ApprovalDecision.DENY -> options.firstOrNull { it == "Deny" }
                                ApprovalDecision.ALLOW_ONCE -> options.firstOrNull { it == "Approve Once" } ?: options.firstOrNull { it == "Approve" }
                                ApprovalDecision.ALLOW_ALWAYS_IN_SESSION -> options.firstOrNull { it.startsWith("Approve ") && it.endsWith(" for this session") }
                            } ?: error(if (decision == ApprovalDecision.ALLOW_ALWAYS_IN_SESSION) "此安全审批不允许会话级授权，请选择仅允许一次" else "上游未提供对应审批选项")
                            put("value", value)
                        }
                        else -> error("不支持的审批方法")
                    }
                }
                writeFrame(response)
                stateMutex.withLock {
                    if (requests.remove(nodeId) != null) recordLocal(buildJsonObject {
                        put("action", "approval"); put("nodeId", nodeId); put("decision", decision.name)
                    })
                }
            } finally {
                stateMutex.withLock { answeringApprovals.remove(nodeId) }
            }
        }

        override fun respondAsk(nodeId: String, answers: List<AskAnswer>) {
            sessionScope.launch {
                try {
                    stateMutex.withLock {
                        val request = requests[nodeId] ?: error("提问请求已失效")
                        val card = findAskCard(reducer.state.feed, nodeId) ?: error("提问卡片已失效")
                        check(!card.isResolved) { "提问已回答或取消" }
                        val ordered = validateAskAnswers(card.questions, answers)
                        writeFrame(buildJsonObject {
                            put("type", "extension_ui_response"); put("id", nodeId)
                            if (request.string("method") == "ask") put("answers", askAnswersJson(ordered))
                            else {
                                val answer = ordered.single()
                                put("value", answer.customInput ?: answer.selectedOptions.single())
                            }
                        })
                        recordLocal(buildJsonObject { put("action", "ask"); put("nodeId", nodeId); put("answers", askAnswersJson(ordered)) })
                        requests.remove(nodeId)
                    }
                } catch (cancelled: CancellationException) { throw cancelled }
                catch (failure: Exception) { fail(failure) }
            }
        }

        override fun executeSlashCommand(command: String, args: String) {
            val name = command.trim().removePrefix("/")
            require(name.isNotBlank() && !name.contains('\n'))
            sendPrompt("/$name${if (args.isBlank()) "" else " $args"}")
        }

        override fun loadSlashCommands() {
            if (disposed || !loadingSlashCommands.compareAndSet(false, true)) return
            val containerGeneration = runtime.containers.value.firstOrNull { it.config.id == containerId }?.stopGeneration ?: run {
                loadingSlashCommands.set(false)
                return
            }
            submit {
                mutate { it.copy(slashCommandsLoading = true, slashCommandsError = null) }
                try {
                    if (runtime.wasInterrupted(containerId, containerGeneration)) throw OmpProcessStoppedException()
                    if (process?.isAlive == true) command("get_available_commands") else ensureStarted(expectedStopGeneration = containerGeneration)
                } catch (cancelled: CancellationException) { throw cancelled }
                catch (failure: Exception) {
                    if (failure !is OmpProcessStoppedException && !runtime.wasInterrupted(containerId, containerGeneration))
                        mutate { it.copy(slashCommandsError = failure.message ?: "无法加载 OMP 指令") }
                } finally {
                    loadingSlashCommands.set(false)
                    mutate { it.copy(slashCommandsLoading = false) }
                }
            }
        }

        override fun listWorkspaceFiles(relativePath: String): Flow<List<WorkspaceFileItem>> = workspaceFiles(workspace, relativePath)

        private fun workspaceFiles(project: String, relativePath: String): Flow<List<WorkspaceFileItem>> = flow {
            val files = files(containerId).session(currentContainerStopGeneration())
            val root = workspacePath(containerId, project)
            val directory = guestChild(root, relativePath)
            require(files.stat(directory)?.directory == true) { "目录不存在" }
            emit(files.list(directory).map { file ->
                WorkspaceFileItem(file.name, guestChild(directory, file.name).removePrefix(root.trimEnd('/') + "/"), file.directory, if (file.regular) file.size else 0)
            }.sortedWith(compareByDescending<WorkspaceFileItem> { it.isDirectory }.thenBy { it.name.lowercase() }))
        }.flowOn(Dispatchers.IO)

        fun rename(title: String) {
            if (title == state.value.title) return
            submit {
                local(buildJsonObject { put("action", "title"); put("title", title) })
                if (process != null) command("set_session_name", buildJsonObject { put("name", title) })
                saveMetadata()
            }
        }

        suspend fun applyConfiguration(key: String?, value: Any?) {
            submit {
                val live = when (key) {
                    "defaultThinkingLevel" -> if (value.toString() in setOf("inherit", "off", "minimal", "low", "medium", "high", "xhigh", "max"))
                        "set_thinking_level" to buildJsonObject { put("level", value.toString()) } else null
                    "steeringMode" -> "set_steering_mode" to buildJsonObject { put("mode", value.toString()) }
                    "followUpMode" -> "set_follow_up_mode" to buildJsonObject { put("mode", value.toString()) }
                    "interruptMode" -> "set_interrupt_mode" to buildJsonObject { put("mode", value.toString()) }
                    "compaction.enabled" -> "set_auto_compaction" to buildJsonObject { put("enabled", value as Boolean) }
                    "retry.enabled" -> "set_auto_retry" to buildJsonObject { put("enabled", value as Boolean) }
                    "providers.cacheWarming" -> "set_cache_warming" to buildJsonObject { put("mode", value.toString()) }
                    else -> null
                }
                if (process != null && live != null) command(live.first, live.second)
                else {
                    // Config's native watcher handles dynamic fields; a restart additionally covers
                    // setup-only model registry/tools without interrupting an in-flight run.
                    restartRequired = true
                    if (!state.value.isRunning && backendSettled) park()
                }
            }
        }

        fun markConfigurationChanged() { restartRequired = true }
        fun managementAvailable(): Boolean = process?.isAlive == true

        suspend fun applyManagementDefault(role: ManagedRole) = exclusive {
            require(role.error == null && role.providerId != null && role.modelId != null) { "Default role has no available model" }
            managementDefault = role
            if (state.value.isRunning || !backendSettled) { restartRequired = true; return@exclusive }
            val provider = requireNotNull(role.providerId)
            val modelId = requireNotNull(role.modelId)
            if (process != null) {
                command("set_model", buildJsonObject { put("provider", provider); put("modelId", modelId) })
                role.thinking?.let { command("set_thinking_level", buildJsonObject { put("level", it) }) }
                command("get_state")
            } else {
                reducer.update { it.copy(providerId = provider, modelId = modelId, modelLoading = false) }
                presentState()
            }
        }

        private suspend fun awaitManagementResponse(attempt: ChatAttempt, directory: String, requestId: String, timeoutMs: Long): JsonObject = coroutineScope {
            val response = async { attempt.files.awaitResponse(directory, requestId, attempt.managementInstance, timeoutMs) }
            try {
                while (!response.isCompleted) {
                    if (activeAttempt !== attempt || interrupted(attempt)) throw OmpProcessStoppedException()
                    check(process?.isAlive == true) { "OMP 会话已退出" }
                    attempt.managementFailure?.let { error(it) }
                    delay(25)
                }
                response.await()
            } finally { response.cancel() }
        }

        suspend fun managementControl(op: String, provider: String? = null, accountId: String? = null, expectedAttempt: ChatAttempt? = activeAttempt): JsonObject = exclusive {
            val attempt = expectedAttempt ?: error("OMP 进程未启动")
            if (activeAttempt !== attempt || interrupted(attempt)) throw OmpProcessStoppedException()
            check(process?.isAlive == true) { "Runtime account management requires a running session" }
            require(op == "pins" || (!state.value.isRunning && backendSettled)) { "Session is busy" }
            val requestId = UUID.randomUUID().toString()
            val files = attempt.files
            val directory = "${guestSessionDirectory(containerId, id)}/management"
            val requestFile = "$directory/request-$requestId.json"
            val responseFile = "$directory/response-$requestId.json"
            try {
                files.writeText(requestFile, buildJsonObject { put("id", requestId); put("instance", attempt.managementInstance); put("op", op); provider?.let { put("provider", it) }; put("accountId", accountId?.let(::JsonPrimitive) ?: JsonNull) }.toString(), createOnly = true)
                val response = awaitManagementResponse(attempt, directory, requestId, 15_000)
                if (activeAttempt !== attempt || interrupted(attempt)) throw OmpProcessStoppedException()
                check(response.string("instance") == attempt.managementInstance) { "OMP 会话管理响应实例不匹配" }
                check(response["success"]?.jsonPrimitive?.booleanOrNull == true) { "Session is busy or account capability is unavailable" }
                response
            } finally { cleanupManagementFiles(files, requestFile, responseFile) }
        }

        private suspend fun explorerRequest(op: String, parameters: JsonObject, childSnapshot: ((OmpChildSnapshot) -> Unit)? = null): JsonObject {
            val containerGeneration = currentContainerStopGeneration()
            val operationFiles = files(containerId).session(containerGeneration)
            // Startup alone is serialized with prompt admission; side-channel responses must not
            // wait behind a running prompt which may itself be waiting for an explorer UI answer.
            if (process?.isAlive != true) {
                val emptyHistory = exclusive {
                    if (runtime.wasInterrupted(containerId, containerGeneration)) throw OmpProcessStoppedException()
                    if (op == "explorer_history" && newestHistory(operationFiles, guestSessionDirectory(containerId, id)) == null && backendState.feed.isEmpty()) true
                    else { ensureStarted(restoreQueuedPrompts = false, expectedStopGeneration = containerGeneration, capturedFiles = operationFiles); false }
                }
                if (emptyHistory) return buildJsonObject {
                    put("success", true); put("sessionId", ""); put("nodes", JsonArray(emptyList())); put("leafId", JsonNull)
                    put("sessionFile", JsonNull); put("revision", ""); put("reset", true); put("removedIds", JsonArray(emptyList())); put("nextCursor", JsonNull)
                }
            }
            val attempt = activeAttempt ?: error("OMP 进程未启动")
            if (runtime.wasInterrupted(containerId, containerGeneration)) throw OmpProcessStoppedException()
            return requestExplorer(attempt, op, parameters, childSnapshot)
        }

        private fun checkCurrent(attempt: ChatAttempt) {
            if (activeAttempt !== attempt || interrupted(attempt) || disposed) throw OmpProcessStoppedException()
        }

        private suspend fun requestExplorer(attempt: ChatAttempt, op: String, parameters: JsonObject,
                                            childSnapshot: ((OmpChildSnapshot) -> Unit)? = null, preserveInterruption: Boolean = false): JsonObject {
            checkCurrent(attempt)
            parameters["instance"]?.let {
                if (it != JsonPrimitive(attempt.managementInstance)) throw OmpProcessStoppedException()
            }
            val requestId = UUID.randomUUID().toString()
            val files = attempt.files
            val directory = "${guestSessionDirectory(containerId, id)}/management"
            val requestFile = "$directory/request-$requestId.json"
            val responseFile = "$directory/response-$requestId.json"
            val kind = when (op) {
                "explorer_history_replay" -> OmpHistoryArtifactKind.BRANCH
                "explorer_history_compaction" -> OmpHistoryArtifactKind.COMPACTION
                "explorer_history_detail" -> OmpHistoryArtifactKind.DETAIL
                else -> null
            }
            val artifact = if (childSnapshot != null) "child-$requestId.json" else "history-$requestId.jsonl"
            try {
                files.writeText(requestFile, buildJsonObject {
                    parameters.forEach { (key, value) -> put(key, value) }
                    put("id", requestId); put("op", op)
                    put("instance", attempt.managementInstance)
                    put("sessionId", parameters["sessionId"] ?: (explorer.history.value.sessionId.takeIf { it.isNotBlank() }
                        ?: explorer.hub.value.mainSessionId.takeIf { it.isNotBlank() })?.let(::JsonPrimitive) ?: JsonNull)
                }.toString(), createOnly = true)
                val response = awaitManagementResponse(attempt, directory, requestId, if (op == "explorer_navigate") 600_000 else 180_000)
                checkCurrent(attempt)
                check(response.string("instance") == attempt.managementInstance) { "OMP 会话管理响应实例不匹配" }
                check(response["success"]?.jsonPrimitive?.booleanOrNull == true) { response.string("error", "原生会话操作失败") }
                if (childSnapshot != null) {
                    if (response["artifact"] == null) childSnapshot(OmpChildSnapshot(response))
                    else {
                        check(response.string("artifact") == artifact && response["instanceKey"] == parameters["instanceKey"]) {
                            "子代理快照请求不匹配"
                        }
                        withContext(Dispatchers.IO) {
                            val temporary = journal.temporary()
                            try {
                                temporary.outputStream().buffered().use { output ->
                                    check(files.copyTo("$directory/$artifact", output)) { "子代理快照缺失" }
                                }
                                val context = currentCoroutineContext()
                                val current = { context.ensureActive(); checkCurrent(attempt) }
                                val snapshot = OmpChildSnapshot.open(temporary, response, current) { span, title ->
                                    archiveItem(journal.archive(temporary, span), ArchivedRecordSource.PAYLOAD, title)
                                }
                                stateMutex.withLock { current(); childSnapshot(snapshot) }
                            } finally { temporary.delete() }
                        }
                    }
                }
                if (kind != null && (kind != OmpHistoryArtifactKind.DETAIL || response["artifact"] != null)) {
                    check(response.string("artifact") == artifact) { "原生历史快照请求不匹配" }
                    parameters["sessionId"]?.takeUnless { it == JsonNull }?.let { check(it == response["sessionId"]) }
                    parameters["leafId"]?.let { check(it == response["leafId"]) }
                    if (kind == OmpHistoryArtifactKind.DETAIL) {
                        check(parameters["entryId"] == response["entryId"] && parameters["version"] == response["version"])
                    }
                    importHistoryArtifact(attempt, "$directory/$artifact", response, kind, preserveInterruption)
                }
                return response
            } finally {
                cleanupManagementFiles(files, requestFile, responseFile)
                if (kind != null || childSnapshot != null) withContext(NonCancellable) { runCatching { files.delete("$directory/$artifact") } }
            }
        }

        private suspend fun synchronizeNativeHistory(history: JsonObject) {
            val attempt = activeAttempt ?: throw OmpProcessStoppedException()
            replayNativeBranch(attempt, buildJsonObject {
                for (key in listOf("instance", "sessionId", "leafId")) put(key, history.getValue(key))
            })
            command("get_session_stats", expectedAttempt = attempt)
        }

        private suspend fun replayNativeBranch(attempt: ChatAttempt, position: JsonObject, preserveInterruption: Boolean = false) {
            requestExplorer(attempt, "explorer_history_replay", position, preserveInterruption = preserveInterruption)
            command("get_state", expectedAttempt = attempt)
        }

        private suspend fun importHistoryArtifact(attempt: ChatAttempt, path: String, response: JsonObject, kind: OmpHistoryArtifactKind,
            preserveInterruption: Boolean) = withContext(Dispatchers.IO) {
            val temporary = journal.temporary()
            try {
                temporary.outputStream().buffered().use { output ->
                    check(attempt.files.copyTo(path, output)) { "原生历史快照缺失" }
                }
                val span = OmpByteRange(0, temporary.length())
                val context = currentCoroutineContext()
                val current = { context.ensureActive(); checkCurrent(attempt) }
                var detail: Pair<JsonObject, OmpByteRange>? = null
                readOmpHistoryArtifact(temporary, span, response, kind, current) { metadata, payload ->
                    if (kind == OmpHistoryArtifactKind.DETAIL) detail = metadata to checkNotNull(payload)
                }
                stateMutex.withLock {
                    current()
                    if (kind == OmpHistoryArtifactKind.DETAIL) {
                        val (metadata, payload) = checkNotNull(detail)
                        val archived = journal.archive(temporary, payload)
                        val key = response.string("artifact")
                        detailRecords[key] = archiveItem(archived, ArchivedRecordSource.PAYLOAD, metadata.string("title", "历史原始记录"), key)
                        while (detailRecords.size > 64) detailRecords.remove(detailRecords.keys.first())
                    } else {
                        val archived = journal.archive(temporary, span)
                        current()
                        recordLocal(buildJsonObject {
                            put("action", "native_artifact"); put("kind", kind.name)
                            put("descriptor", JsonObject(response.filterKeys { it in setOf("sessionId", "leafId", "instance", "entryCount") }))
                            put("offset", archived.offset); put("byteLength", archived.length)
                            if (preserveInterruption) {
                                put("preserveInterruption", true)
                                admission?.takeIf { it.stage == OmpAdmissionStage.PENDING }?.let {
                                    put("pendingPromptId", it.promptId); put("pendingSentAt", it.updatedAt)
                                }
                            }
                        })
                        if (kind == OmpHistoryArtifactKind.BRANCH) {
                            commitAdmission()
                            needsNativeRecovery = false
                            requests.clear()
                        }
                    }
                }
            } finally { temporary.delete() }
        }

        private fun restoreArtifact(frame: JsonObject) {
            val descriptor = frame.getValue("descriptor").jsonObject
            val kind = OmpHistoryArtifactKind.valueOf(frame.string("kind"))
            check(kind != OmpHistoryArtifactKind.DETAIL)
            val span = frame.archivedSpan()
            val leafId = descriptor["leafId"]?.jsonPrimitive?.contentOrNull
            val file = journal.payloads
            if (kind == OmpHistoryArtifactKind.COMPACTION) {
                val entries = ArrayList<JsonObject>()
                readOmpHistoryArtifact(file, span, descriptor, kind) { metadata, _ -> entries.add(metadata) }
                reducer.updateNativeCompaction(entries, leafId)
                return
            }
            // Validate the durable artifact before replacing the current branch.
            readOmpHistoryArtifact(file, span, descriptor, kind) { _, _ -> }
            val interruption = frame.string("localId").takeIf { frame["preserveInterruption"]?.jsonPrimitive?.booleanOrNull == true }
            val pending = frame["pendingPromptId"]?.jsonPrimitive?.contentOrNull?.let { promptId ->
                frame["pendingSentAt"]?.jsonPrimitive?.longOrNull?.let { sentAt -> promptId to sentAt }
            }
            reducer.beginNativeBranch(interruption, frame["_wawlinkAtMillis"]?.jsonPrimitive?.longOrNull ?: 0L, pending)
            readOmpHistoryArtifact(file, span, descriptor, kind, validatePayload = false) { metadata, payload ->
                appendNativeRecord(file, checkNotNull(payload), ArchivedRecordSource.PAYLOAD, metadata)
            }
            reducer.finishNativeBranch(leafId)
        }

        private fun receiveArchived(frame: JsonObject, raw: OmpIncomingFrame.OnDisk) {
            val span = OmpByteRange(0, raw.byteLength.toLong())
            val archived = try { journal.archive(raw.file, span) } catch (failure: Exception) {
                journalFailure(failure)
                needsNativeRecovery = true
                reduceNative(frame)
                return
            }
            val recorded = appendJournal(buildJsonObject {
                put("type", "wawlink_local"); put("action", "archived_frame")
                put("frame", frame); put("offset", archived.offset); put("byteLength", archived.length)
            })
            val projected = JsonObject(frame + ("_wawlinkAtMillis" to recorded.getValue("_wawlinkAtMillis")))
            try { applyArchivedFrame(projected, journal.payloads, archived, ArchivedRecordSource.PAYLOAD) }
            catch (_: IllegalArgumentException) { throw badFrame() }
        }

        private fun JsonObject.archivedSpan(): OmpByteRange = OmpByteRange(getValue("offset").jsonPrimitive.long, getValue("byteLength").jsonPrimitive.long)

        private fun archiveItem(span: OmpByteRange, source: ArchivedRecordSource, title: String, identity: String = "${span.offset}") =
            ArchivedRecordItem("archive:${source.name}:$identity", title, span.offset, span.length, source)

        private fun appendNativeRecord(file: File, span: OmpByteRange, source: ArchivedRecordSource, metadata: JsonObject) {
            val entry = file.ompValue(span) as? JsonObject
            if (entry != null) reducer.appendNativeBranchEntry(entry)
            else reducer.appendArchivedNativeEntry(file.projectNativeEntry(span, metadata),
                archiveItem(span, source, metadata.string("title", "历史原始记录")))
        }

        private fun applyArchivedFrame(frame: JsonObject, file: File, span: OmpByteRange, source: ArchivedRecordSource) {
            val type = frame.string("type")
            val command = frame.string("command")
            if ((type == "wawlink_local" && frame.string("action") == "native_branch") || (type == "response" && command == "get_entries")) {
                val restoreBranch = type == "wawlink_local"
                val data = if (restoreBranch) span else file.ompMembers(span, setOf("data"))["data"] ?: return
                val leafId = file.ompEnvelope(data, setOf("leafId"))["leafId"]?.jsonPrimitive?.contentOrNull
                val index = linkedMapOf<String, Pair<JsonObject, OmpByteRange>>()
                file.ompMembers(data, setOf("entries"))["entries"]?.let { records ->
                    file.ompElements(records) { entry ->
                        val metadata = file.ompNativeEntryMetadata(entry)
                        check(index.put(metadata.getValue("id").jsonPrimitive.content, metadata to entry) == null)
                    }
                }
                if (restoreBranch) {
                    val branch = ArrayList<Pair<JsonObject, OmpByteRange>>()
                    val visited = hashSetOf<String>()
                    var cursor = leafId
                    while (cursor != null) {
                        check(visited.add(cursor))
                        val record = index.getValue(cursor)
                        branch.add(record)
                        cursor = record.first["parentId"]?.jsonPrimitive?.contentOrNull
                    }
                    reducer.beginNativeBranch()
                    for ((metadata, entry) in branch.asReversed()) appendNativeRecord(file, entry, source, metadata)
                    reducer.finishNativeBranch(leafId)
                } else reducer.updateNativeCompaction(index.values.map { it.first }, leafId)
                return
            }
            val messageArray = when {
                type == "agent_end" -> file.ompMembers(span, setOf("messages"))["messages"]
                type == "response" && command in setOf("get_messages", "get_messages_page", "get_branch_messages") ->
                    file.ompMembers(span, setOf("data"))["data"]?.let { file.ompMembers(it, setOf("messages"))["messages"] }
                else -> null
            }
            if (messageArray != null) file.ompElements(messageArray) { message ->
                val entry = file.ompValue(message) as? JsonObject
                if (entry != null) reducer.restoreMessageFromSnapshot(entry, historical = type == "response")
                else reducer.restoreArchivedMessage(file.projectOmpMessage(message), archiveItem(message, source, "消息原始记录"),
                    historical = type == "response")
            }
            if (type == "wawlink_local") {
                reducer.showArchivedFrame(frame, archiveItem(span, source, "会话原始记录"))
                return
            }
            reduceNative(frame)
            if (messageArray == null && !(type == "response" && command in setOf("get_state", "get_session_stats"))) {
                val title = when {
                    type.startsWith("tool_") -> "工具原始记录"
                    type.startsWith("message_") -> "消息原始记录"
                    else -> "OMP 原始记录"
                }
                reducer.showArchivedFrame(frame, archiveItem(span, source, title))
            }
        }

        private suspend fun restoreExplorerQueue() {
            val queued = deferredExplorerQueue
            for ((index, item) in queued.withIndex()) {
                try {
                    val prepared = prepareAttachments(item.text, item.attachments, capturedFiles = activeAttempt?.files ?: throw OmpProcessStoppedException())
                    enqueue(item.text, prepared.second, prepared.third, item.id, queue = item.queue, wireMessage = prepared.first)
                    deferredExplorerQueue = queued.drop(index + 1)
                } catch (failure: Throwable) {
                    deferredExplorerQueue = queued.drop(index)
                    mutate { it }
                    throw failure
                }
            }
        }

        private suspend fun ensureStarted(restoreQueuedPrompts: Boolean = true, expectedStopGeneration: Long = currentContainerStopGeneration(),
            capturedFiles: OmpFileSession? = null) = lifecycleMutex.withLock {
            check(!disposed) { "会话已关闭" }
            check(!repairs.containsKey(containerId)) { OMP_REPAIR_BUSY }
            if (capturedFiles != null && !capturedFiles.isCurrent()) throw OmpProcessStoppedException()
            if (process?.isAlive == true && activeAttempt?.let { !interrupted(it) } == true) return@withLock
            val startupGeneration = stopGeneration.get()
            val containerGeneration = expectedStopGeneration
            if (runtime.wasInterrupted(containerId, containerGeneration)) throw OmpProcessStoppedException()
            repairing = false
            activeAttempt?.intentional = true
            ownedProcess.get()?.let { child -> reclaimChatProcess(child, activeAttempt)?.let { throw it } }
            activeAttempt?.processJob?.cancel()
            activeAttempt?.heartbeat?.cancel()
            activeAttempt?.pending?.values?.forEach { it.completeExceptionally(OmpProcessStoppedException()) }
            val files = capturedFiles ?: files(containerId).session(containerGeneration)
            val attempt = ChatAttempt(startupGeneration, containerGeneration, files)
            val startReady = attempt.ready
            activeAttempt = attempt
            if (parkRequested) { attempt.intentional = true; throw OmpProcessStoppedException() }
            val directory = guestSessionDirectory(containerId, id)
            guestDirectoryTouched = true
            files.mkdirs(directory)
            val workspaceDirectory = workspacePath(containerId, workspace)
            if (files.stat(workspaceDirectory) == null) files.mkdirs(workspacePath(containerId, workspace, write = true))
            files.mkdirs("$directory/management")
            prepareContainerFeatureSupport(runtime, containerId)
            val history = newestHistory(files, directory)
            val recoverHistory = stateMutex.withLock {
                needsNativeRecovery || reducer.hasUnsettledRun || admission?.stage == OmpAdmissionStage.PENDING
            }
            val preserveInterruption = recoverHistory && (sessionFile == null || sessionFile == history)
            sessionFile = history
            val args = mutableListOf("/usr/local/bin/omp", "--mode", "rpc-ui", "--cwd", workspace, "--session-dir", guestSessionDirectory(containerId, id), "--approval-mode", if (state.value.autoApprove) "yolo" else "always-ask")
            sessionFile?.let { args += listOf("--resume", it) }
            // Display-only defaults are resolved again by native startup; only pin explicit selections.
            if (hasModelPreference && state.value.providerId.isNotBlank() && state.value.modelId.isNotBlank()) args += listOf("--provider", state.value.providerId, "--model", state.value.modelId)
            prepareOmpConfiguration(files, guestAgentDirectory(containerId))
            args += listOf("--extension", ModelPayloadExtension.install(files, guestAgentDirectory(containerId)))
            files.mkdirs("${guestAgentDirectory(containerId)}/wawlink/management")
            for (module in listOf("session.mjs", "diagnostics.mjs", "explorer.mjs", "explorer-runtime.mjs", "explorer-history.mjs", "history-search.mjs", "attachment-prompts.mjs")) {
                val destination = "${guestAgentDirectory(containerId)}/wawlink/management/$module"
                val source = requireNotNull(javaClass.getResourceAsStream("/omp-management/$module")).bufferedReader().use { it.readText() }
                if (files.readText(destination) != source) files.writeText(destination, source)
            }
            args += listOf("--extension", "${guestAgentDirectory(containerId)}/wawlink/management/session.mjs")
            managementDefault?.let { role ->
                val provider = requireNotNull(role.providerId)
                val modelId = requireNotNull(role.modelId)
                val providerIndex = args.indexOf("--provider")
                if (providerIndex >= 0) { args[providerIndex + 1] = provider; args[args.indexOf("--model") + 1] = modelId }
                else args += listOf("--provider", provider, "--model", modelId)
            }
            if (managementDefault?.thinking != null) args += listOf("--thinking", requireNotNull(managementDefault?.thinking))
            else if (hasThinkingPreference) args += listOf("--thinking", thinkingWire(state.value.thinkingLevel))
            val restoredQueue = if (restoreQueuedPrompts) backendState.queuedPrompts.toList() else emptyList()
            if (!restoreQueuedPrompts) deferredExplorerQueue = backendState.queuedPrompts.toList()
            else deferredExplorerQueue = emptyList()
            if (interrupted(attempt) || startupGeneration != stopGeneration.get()) throw OmpProcessStoppedException()
            // Bun snapshots DNS servers; resume a fresh process on the next idle send after a network change.
            startedResolvConf = resolvConf?.value
            val caller = currentCoroutineContext()
            val child = try {
                withContext(NonCancellable) {
                    caller.ensureActive()
                    val admitted = withContainerFileOperation(runtime, containerId, files.stopGeneration, runningOnly = true, expectedRunGeneration = files.runGeneration) {
                        runtime.openRunningProcessWithIdentity(containerId, args, workspace, mapOf("PI_NO_PTY" to "1", "PI_NO_TITLE" to "1",
                            "WAWLINK_MANAGEMENT_DIRECTORY" to "$directory/management",
                            "WAWLINK_MANAGEMENT_INSTANCE" to attempt.managementInstance))
                    }
                    attempt.identity = admitted.identity
                    // Retain the handle inside admission, including cancellation on return.
                    ownedProcess.set(admitted.process)
                    admitted.process
                }
            } catch (cancelled: CancellationException) {
                attempt.intentional = true
                ownedProcess.get()?.let { reclaimChatProcess(it, attempt)?.let(cancelled::addSuppressed) }
                throw cancelled
            }
            catch (failure: Exception) {
                if (interrupted(attempt) || startupGeneration != stopGeneration.get()) throw OmpProcessStoppedException()
                reportChatFailure(attempt, inspectInstallation = true)
                throw failure
            }
            if (!caller.isActive || interrupted(attempt) || startupGeneration != stopGeneration.get()) {
                attempt.intentional = true
                val failure = OmpProcessStoppedException()
                reclaimChatProcess(child, attempt)?.let(failure::addSuppressed)
                caller.ensureActive()
                throw failure
            }
            restartRequired = false
            val childJob = SupervisorJob(ownerJob)
            attempt.processJob = childJob
            val childScope = CoroutineScope(sessionScope.coroutineContext + childJob)
            childScope.launch { drainStderr(child, attempt) }
            childScope.launch { readOutput(child, attempt) }
            try {
                val greeting = withTimeoutOrNull(180_000) { startReady.await() } ?: run {
                    reportChatFailure(attempt)
                    throw IllegalStateException("OMP 启动通信超时，请重试")
                }
                attempt.heartbeat = childScope.launch {
                    try {
                        while (isActive && child.isAlive) {
                            delay(rpcTiming.pollMs)
                            if (state.value.isRunning) mutate { it.copy(elapsedSec = ((System.nanoTime() - startedNanos) / 1_000_000_000).toInt()) }
                            if (System.nanoTime() - attempt.liveness.lastFrameNanos < rpcTiming.idleMs * 1_000_000) continue
                            val observed = attempt.liveness.probeStarted()
                            try {
                                command("get_state", timeoutMs = rpcTiming.probeMs, heartbeat = true, expectedAttempt = attempt)
                                attempt.liveness.answered()
                            } catch (timeout: OmpRpcTimeoutException) {
                                if (attempt.liveness.timedOut(observed)) throw OmpPipeException("OMP 通信失联：连续 3 次有界探测无有效响应（每次 ${rpcTiming.probeMs}ms），请重新连接")
                            } catch (failure: Exception) {
                                if (failure is CancellationException || failure is OmpPipeException || failure is OmpProcessStoppedException) throw failure
                                fail(failure, attempt)
                            }
                        }
                    } catch (cancelled: CancellationException) { throw cancelled }
                    catch (failure: Exception) {
                        sessionScope.launch {
                            if (activeAttempt !== attempt) return@launch
                            val stopped = interrupted(attempt) || failure is OmpProcessStoppedException
                            park(attempt, failure.takeUnless { stopped })
                            if (!stopped) fail(failure, attempt)
                        }
                    }
                }
                if (greeting["supportedProtocolVersions"]?.jsonArray?.any { it.jsonPrimitive.intOrNull == 2 } == true) command("negotiate_protocol", buildJsonObject { put("protocolVersion", 2) })
                command("set_event_filter", buildJsonObject { put("events", JsonNull); put("messageUpdates", "delta") })
                command("set_ask_dialog", buildJsonObject { put("enabled", true) })
                if (restoreQueuedPrompts) command("set_session_name", buildJsonObject { put("name", state.value.title) })
                command("get_state")
                command("get_available_commands")
                command("get_session_stats")
                if (history != null && (backendState.feed.isEmpty() || recoverHistory)) {
                    // The saved native branch can contain entries admitted just before a host crash.
                    replayNativeBranch(attempt, buildJsonObject { put("sessionId", JsonNull) }, preserveInterruption)
                }
                for ((index, queued) in restoredQueue.withIndex()) {
                    if (interrupted(attempt) || startupGeneration != stopGeneration.get()) {
                        for (unsubmitted in restoredQueue.drop(index)) local(buildJsonObject {
                            put("action", "queue_add"); put("queueId", unsubmitted.id); put("text", unsubmitted.text)
                            put("wireMessage", attachmentWireMessage(unsubmitted.text, unsubmitted.attachments))
                            put("queue", unsubmitted.queue.wireName)
                            put("attachments", attachmentsJson(unsubmitted.attachments))
                        })
                        break
                    }
                    val prepared = prepareAttachments(queued.text, queued.attachments, capturedFiles = attempt.files)
                    local(buildJsonObject {
                        put("action", "queue_add"); put("queueId", queued.id); put("text", queued.text); put("wireMessage", prepared.first)
                        put("queue", queued.queue.wireName)
                        put("attachments", attachmentsJson(prepared.second))
                    })
                    command(if (queued.queue == PromptQueue.STEERING) "steer" else "follow_up", buildJsonObject { put("message", prepared.first); if (prepared.third.isNotEmpty()) put("images", prepared.third) }, timeoutMs = 180_000)
                }
                saveMetadata()
            } catch (failure: Exception) {
                val stopped = interrupted(attempt) || repairing || startupGeneration != stopGeneration.get()
                if (stopped) for (queued in restoredQueue) {
                    if (stateMutex.withLock { !reducer.hasConfirmedUser(queued.id) } && backendState.queuedPrompts.none { it.id == queued.id }) local(buildJsonObject {
                        put("action", "queue_add"); put("queueId", queued.id); put("text", queued.text)
                        put("wireMessage", attachmentWireMessage(queued.text, queued.attachments))
                        put("queue", queued.queue.wireName); put("attachments", attachmentsJson(queued.attachments))
                    })
                }
                if (failure !is OmpRpcTimeoutException) {
                    if (ownedProcess.get() === child && attempt.terminalFailure == null) {
                        attempt.intentional = true
                        childJob.cancel()
                        reclaimChatProcess(child, attempt)?.let(failure::addSuppressed)
                    }
                }
                if (failure is CancellationException) throw failure
                if (stopped) throw OmpProcessStoppedException()
                throw IllegalStateException("OMP 启动失败：${failure.message}", failure)
            }
        }

        private suspend fun command(type: String, parameters: JsonObject = JsonObject(emptyMap()), timeoutMs: Long = rpcTiming.requestMs, heartbeat: Boolean = false,
            requestId: String = if (heartbeat) "hb-${sequence.incrementAndGet()}" else "req-${sequence.incrementAndGet()}",
            expectedAttempt: ChatAttempt? = activeAttempt): JsonObject {
            val attempt = expectedAttempt ?: error("OMP 进程未启动")
            if (activeAttempt !== attempt || interrupted(attempt)) throw interruptionFailure(attempt)
            val completion = CompletableDeferred<JsonObject>()
            attempt.pending[requestId] = completion
            try {
                writeFrame(buildJsonObject { put("id", requestId); put("type", type); parameters.forEach { (key, value) -> put(key, value) } }, attempt)
                val response = withTimeoutOrNull(timeoutMs) { completion.await() }
                    ?: throw OmpRpcTimeoutException(type, timeoutMs)
                if (activeAttempt !== attempt || interrupted(attempt)) throw interruptionFailure(attempt)
                check(response["success"]?.jsonPrimitive?.booleanOrNull != false) { response.string("error", "OMP 请求失败：$type") }
                return response
            } catch (failure: Exception) {
                if (failure !is CancellationException && (activeAttempt !== attempt || interrupted(attempt))) throw interruptionFailure(attempt)
                throw failure
            } finally { attempt.pending.remove(requestId) }
        }

        private suspend fun writeFrame(frame: JsonObject, expectedAttempt: ChatAttempt? = activeAttempt) {
            val attempt = expectedAttempt ?: error("OMP 进程未启动")
            val child = process ?: throw interruptionFailure(attempt)
            try {
                writeOmpFrame(sessionScope, writeMutex, child, rpcTiming.writeMs, onTimeout = {
                    attempt.localWriteTimeout = true
                    sessionScope.launch {
                        if (activeAttempt !== attempt || interrupted(attempt)) return@launch
                        val problem = OmpPipeException("OMP 管道写入超时（${rpcTiming.writeMs}ms），已请求关闭旧进程\n${exitContext(attempt)}", writeTimedOut = true)
                        diagnostics.warning(problem.message)
                        park(attempt, problem, force = true)
                        fail(problem, attempt)
                    }
                }, checkCurrent = {
                    if (activeAttempt !== attempt || interrupted(attempt)) throw interruptionFailure(attempt)
                }) { writeOmpJournalRecord(it, frame) }
            } catch (failure: Exception) {
                if (activeAttempt !== attempt || interrupted(attempt)) throw interruptionFailure(attempt)
                if (failure !is CancellationException) reportChatFailure(attempt, inspectInstallation = !attempt.nativeReady)
                throw failure
            }
        }

        private suspend fun readOutput(child: Process, attempt: ChatAttempt) {
            var failure: Throwable? = null
            var partial = false
            try {
                OmpFrameDecoder(journal::temporary).use { decoder ->
                    child.inputStream.use { input ->
                        val reader = OmpRecordReader(input, OMP_WIRE_LINE_BYTES, OMP_WIRE_LINE_BYTES.toLong())
                        while (currentCoroutineContext().isActive && activeAttempt === attempt && !interrupted(attempt)) {
                            val line = try { reader.next() } catch (_: IllegalArgumentException) { throw badFrame() } ?: break
                            if (!line.terminated) { partial = true; break }
                            if (line.isBlank()) continue
                            val incoming = try { decoder.push(line.parse(), line.byteLength.toInt()) }
                            catch (_: Exception) { throw badFrame() }
                            attempt.liveness.received()
                            when (incoming) {
                                is OmpIncomingFrame.Inline -> {
                                    checkFrameType(incoming.value)
                                    receive(incoming.value, attempt)
                                }
                                is OmpIncomingFrame.OnDisk -> incoming.use { raw ->
                                    val span = OmpByteRange(0, raw.byteLength.toLong())
                                    val frame = try { raw.file.projectOmpFrame(span) } catch (_: Exception) { throw badFrame() }
                                    checkFrameType(frame)
                                    receive(frame, attempt, raw)
                                }
                                null -> Unit
                            }
                        }
                        partial = partial || decoder.hasPending
                    }
                }
                if (process === child && !interrupted(attempt)) failure = stdoutClosed(child, attempt, partial)
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (error: Exception) {
                failure = when {
                    error is OmpProtocolException -> error
                    !child.isAlive -> stdoutClosed(child, attempt, partial)
                    error is java.io.IOException -> OmpPipeException("OMP 管道读取失败：${ompIoDiagnostic(error)}，请重新连接")
                    else -> IllegalStateException("OMP 事件处理失败（${error.javaClass.simpleName}），请重新连接")
                }
            } finally {
                val problem = failure
                if (problem != null && activeAttempt === attempt && !attempt.intentional && ownedProcess.get() === child) {
                    val stopped = interrupted(attempt)
                    if (!stopped) {
                        needsNativeRecovery = true
                        reportChatFailure(attempt, inspectInstallation = !attempt.nativeReady && problem !is OmpProtocolException)
                    }
                    backendSettled = true
                    val reason = if (stopped) OmpProcessStoppedException() else problem
                    attempt.terminalFailure = reason
                    attempt.ready.completeExceptionally(reason)
                    attempt.pending.values.forEach { it.completeExceptionally(reason) }
                    attempt.heartbeat?.cancel()
                    try {
                        if (!stopped) fail(reason, attempt)
                    } finally {
                        reclaimChatProcess(child, attempt)?.let { if (it !== reason) reason.addSuppressed(it) }
                        attempt.processJob?.cancel()
                    }
                }
            }
        }

        private fun badFrame() = OmpProtocolException("OMP 通信协议响应损坏，请重新连接")

        private fun checkFrameType(frame: JsonObject) {
            if ((frame["type"] as? JsonPrimitive)?.let { it.isString && it.content.isNotBlank() } != true) throw badFrame()
        }

        private fun exitContext(attempt: ChatAttempt): String = with(attempt) {
            "时间=${java.time.Instant.now()}，引擎=${identity?.engine ?: "未知"}，启动器 PID=${identity?.launcherPid ?: "未知"}，" +
                "已核验客体 PID=${identity?.verifiedGuestPid ?: "未知"}，容器运行代次=${files.runGeneration}，停止代次=$containerStopGeneration，" +
                "阶段=$phase，最近事件=${java.time.Instant.ofEpochMilli(lastEventMillis)}，stderr ${stderrBytes.get()} B"
        }

        private fun stdoutClosed(child: Process, attempt: ChatAttempt, partial: Boolean): IllegalStateException {
            val code = if (child.waitFor(250, TimeUnit.MILLISECONDS)) child.exitValue() else null
            val status = code?.let { "，退出码 $it" } ?: "，未观察到启动器退出"
            val detail = when {
                attempt.localWriteTimeout -> "\n此连接发生过宿主管道写入超时。"
                code == 137 -> "\n137 不能区分 SIGKILL（如系统回收或外部终止）与程序主动返回 137。"
                else -> ""
            }
            val problem = IllegalStateException("OMP 输出流已关闭$status${if (partial) "，末尾帧未完整接收" else ""}\n${exitContext(attempt)}$detail")
            if (activeAttempt === attempt && !interrupted(attempt)) diagnostics.warning(problem.message)
            return problem
        }

        private suspend fun receive(frame: JsonObject, attempt: ChatAttempt, raw: OmpIncomingFrame.OnDisk? = null) {
            if (activeAttempt !== attempt || interrupted(attempt)) return
            val type = frame.string("type")
            attempt.lastEventMillis = System.currentTimeMillis()
            when (type) {
                "ready" -> attempt.phase = "已就绪"
                "agent_start" -> attempt.phase = "模型运行"
                "tool_execution_start" -> attempt.phase = "工具执行"
                "tool_execution_end" -> attempt.phase = "工具已返回"
                "session_settled", "agent_end" -> attempt.phase = "收到运行结束事件"
            }
            if (type == "extension_error" && frame.string("extensionPath") == "${guestAgentDirectory(containerId)}/wawlink/management/session.mjs") {
                attempt.managementFailure = "OMP 会话管理扩展加载或初始化失败，历史树与 Agent Hub 暂不可用"
            }
            if (type == "agent_start") { startedNanos = System.nanoTime(); backendSettled = false }
            if (type == "session_settled") backendSettled = true
            if (type == "prompt_result") frame["sessionSettled"]?.jsonPrimitive?.booleanOrNull?.let { backendSettled = it }
            if (type == "response" && frame.string("command") == "get_state") {
                frame["data"]?.jsonObject?.get("isSettled")?.jsonPrimitive?.booleanOrNull?.let { backendSettled = it }
                frame["data"]?.jsonObject?.get("sessionFile")?.jsonPrimitive?.contentOrNull?.let { path ->
                    require(path.startsWith(guestSessionDirectory(containerId, id) + "/")) { "OMP 会话离开受管目录，拒绝覆盖其他会话" }
                    if (sessionFile != path) { sessionFile = path; saveMetadata() }
                }
            }
            val autoApproval = stateMutex.withLock {
                if (activeAttempt !== attempt || interrupted(attempt)) return
                if (type == "extension_ui_request") {
                    when (frame.string("method")) {
                        "select", "confirm", "ask", "input", "editor" -> requests[frame.string("id")] = frame
                        "cancel" -> requests.remove(frame.string("targetId"))
                    }
                }
                // Command metadata is process-local; it must not replay stale plugins after restart.
                val durable = type != "available_commands_update" && !(type == "response" &&
                    (frame.string("id").startsWith("hb-") || frame.string("command") == "get_available_commands"))
                if (raw == null || !durable) reduceNative(if (durable) appendJournal(frame) else frame)
                else receiveArchived(frame, raw)
                if (type in admissionEvents) commitAdmission()
                val automatic = type == "extension_ui_request" && reducer.state.autoApprove && isApprovalRequest(frame)
                if (!automatic) publishState()
                automatic
            }
            if (autoApproval) answerApproval(frame.string("id"), ApprovalDecision.ALLOW_ONCE)
            if (type == "agent_end" || type == "session_settled") local(buildJsonObject {
                put("action", "elapsed"); put("seconds", ((System.nanoTime() - startedNanos) / 1_000_000_000).toInt())
            })
            if (type == "response") {
                if (frame["success"]?.jsonPrimitive?.booleanOrNull == false) rejectPrompt(frame.string("id"), frame.string("error", "OMP 请求失败"), confirmedRejection = true)
                else if (frame.string("command") == "follow_up" || frame.string("command") == "steer") completePrompt(frame.string("id"))
                else if (frame.string("command") == "prompt" && frame["data"]?.jsonObject?.get("agentInvoked")?.jsonPrimitive?.booleanOrNull == false) {
                    stateMutex.withLock { clearAdmission(frame.string("id")) }
                    completePrompt(frame.string("id"))
                    sessionScope.launch {
                        runCatching { command("get_state", expectedAttempt = attempt) }.onFailure { if (it !is CancellationException && activeAttempt === attempt && !interrupted(attempt) && process != null) fail(it) }
                    }
                }
            }
            if (type == "prompt_result") {
                if (frame["agentInvoked"]?.jsonPrimitive?.booleanOrNull == false && frame.string("status") == "error") {
                    rejectPrompt(frame.string("id"), frame["error"]?.jsonObject?.string("message", "消息发送失败") ?: "消息发送失败", confirmedRejection = true)
                } else {
                    if (frame["agentInvoked"]?.jsonPrimitive?.booleanOrNull == false) stateMutex.withLock { clearAdmission(frame.string("id")) }
                    completePrompt(frame.string("id"))
                }
            }
            if (type == "ready") { hasStartedRpc = true; attempt.nativeReady = true; attempt.ready.complete(frame) }
            if (type == "response") attempt.pending[frame.string("id")]?.complete(frame)
            if (type == "session_info_update") saveMetadata()
            if (type == "model_changed" || type == "config_update") sessionScope.launch {
                runCatching { command("get_state", expectedAttempt = attempt) }.onFailure { if (it !is CancellationException && activeAttempt === attempt && !interrupted(attempt) && process != null) fail(it) }
            }
            if (type == "auto_compaction_end" || (type == "response" && frame.string("command") == "compact" && frame["success"]?.jsonPrimitive?.booleanOrNull != false)) {
                sessionScope.launch {
                    runCatching { requestExplorer(attempt, "explorer_history_compaction", buildJsonObject { put("sessionId", JsonNull) }) }
                        .onFailure { if (it !is CancellationException && it !is OmpProcessStoppedException && activeAttempt === attempt && !interrupted(attempt) && process != null) fail(it, attempt) }
                }
            }
            if (type == "session_settled" || (type == "agent_end" && frame["isTerminal"]?.jsonPrimitive?.booleanOrNull != false)) {
                sessionScope.launch {
                    runCatching { command("get_session_stats", expectedAttempt = attempt) }.onFailure { if (it !is CancellationException && activeAttempt === attempt && !interrupted(attempt) && process != null) fail(it) }
                }
            }
        }

        private suspend fun drainStderr(child: Process, attempt: ChatAttempt) {
            // Native provider errors can contain credentials; never retain or forward stderr.
            try {
                child.errorStream.use { stream ->
                    val buffer = ByteArray(4096)
                    while (currentCoroutineContext().isActive) {
                        val count = stream.read(buffer)
                        if (count < 0) break
                        attempt.stderrBytes.addAndGet(count.toLong())
                    }
                }
            } catch (_: java.io.IOException) { }
        }


        private fun reportChatFailure(attempt: ChatAttempt, inspectInstallation: Boolean = false) {
            if (activeAttempt !== attempt || interrupted(attempt) || repairing || disposed || attempt.generation != stopGeneration.get() || !attempt.reported.compareAndSet(false, true)) return
            sessionScope.launch {
                if (activeAttempt !== attempt || repairing || disposed || attempt.generation != stopGeneration.get() || !attempt.files.isCurrent()) return@launch
                if (!inspectInstallation) return@launch
                if (!OmpInstallation.needsRepair(runtime, containerId, attempt.containerStopGeneration, attempt.files.runGeneration)) return@launch
                lifecycleMutex.withLock {
                    if (activeAttempt === attempt && !repairing && !disposed && attempt.generation == stopGeneration.get() && attempt.files.isCurrent()) {
                        reportRuntimeIssue(containerId, attempt.containerStopGeneration, OMP_REPAIR_NEEDED)
                    }
                }
            }
        }

        private fun beginIntentionalStop() {
            stopGeneration.incrementAndGet()
            parkRequested = true
            activeAttempt?.terminalFailure = null
            activeAttempt?.intentional = true
            activeAttempt?.ready?.completeExceptionally(OmpProcessStoppedException())
            activeAttempt?.pending?.values?.forEach { it.completeExceptionally(OmpProcessStoppedException()) }
        }

        suspend fun parkForRepair() {
            repairing = true
            beginIntentionalStop()
            park(force = true)
            mutate { it.copy(modelLoading = false) }
        }

        suspend fun park(expectedAttempt: ChatAttempt? = activeAttempt, failure: Throwable? = null, force: Boolean = false) = lifecycleMutex.withLock {
            if (activeAttempt !== expectedAttempt) return@withLock
            expectedAttempt?.terminalFailure = failure
            activeAttempt?.intentional = true
            val child = ownedProcess.get()
            backendSettled = true
            expectedAttempt?.heartbeat?.cancel(); expectedAttempt?.heartbeat = null
            val cleanupFailure = if (child != null) {
                // stdin EOF is the actual RPC shutdown protocol; clean up through the runtime if it doesn't exit.
                if (!force && writeMutex.tryLock()) {
                    try { runCatching { child.outputStream.close() } } finally { writeMutex.unlock() }
                    child.waitFor(8, TimeUnit.SECONDS)
                }
                reclaimChatProcess(child, expectedAttempt)
            } else null
            expectedAttempt?.processJob?.cancel(); expectedAttempt?.processJob = null
            val closedFailure = failure ?: OmpProcessStoppedException()
            expectedAttempt?.pending?.values?.forEach { it.completeExceptionally(closedFailure) }
            expectedAttempt?.pending?.clear()
            stateMutex.withLock { requests.clear() }
            if (backendState.isRunning) local(buildJsonObject { put("action", "stopped") })
            saveMetadata()
            parkRequested = false
            if (cleanupFailure != null && failure == null && !disposed && expectedAttempt?.files?.isCurrent() != false) throw cleanupFailure
        }

        private suspend fun reclaimChatProcess(child: Process, attempt: ChatAttempt?): Exception? = withContext(NonCancellable + Dispatchers.IO) {
            try {
                runtime.closeProcess(containerId, child)
                ownedProcess.compareAndSet(child, null)
                runCatching { child.inputStream.close() }
                runCatching { child.errorStream.close() }
                runCatching { child.outputStream.close() }
                null
            } catch (failure: Exception) {
                diagnostics.warning("OMP 进程回收失败（${failure.javaClass.simpleName}）${attempt?.let { "：${exitContext(it)}" }.orEmpty()}")
                failure
            }
        }

        fun dispose() {
            disposed = true
            actions.close()
            ownerJob.cancel()
        }

        private suspend fun fail(problem: Throwable, expectedAttempt: ChatAttempt? = null) = stateMutex.withLock {
            if (problem is OmpProcessStoppedException || repairing || (expectedAttempt != null && activeAttempt !== expectedAttempt)) return@withLock
            recordLocal(buildJsonObject {
                put("action", if (process?.isAlive == true) "operation_error" else "error")
                put("message", problem.message ?: problem.javaClass.simpleName)
            })
        }

        private fun publishState() = synchronized(presentationLock) {
            if (deferredExplorerQueue.isNotEmpty()) reducer.update {
                it.copy(queuedPrompts = (it.queuedPrompts + deferredExplorerQueue).distinctBy { queued -> queued.id })
            }
            backendState = reducer.state
            backendUserPosition = reducer.currentUserPosition()
            presentState()
        }

        private fun presentedError(error: String?): String? {
            val warning = storageFailure ?: return error
            return if (error == null) warning else "$error\n$warning"
        }

        /** Called only under presentationLock; never waits for disk, attachments, or the RPC actor. */
        private fun presentState() {
            var feed: List<FeedItem>? = null
            var queue: MutableList<QueuedPrompt>? = null
            for (prompt in outgoingPrompts.values) {
                if (!prompt.preview) continue
                if (prompt.queued) {
                    if (queue == null) queue = backendState.queuedPrompts.toMutableList()
                    queue.add(QueuedPrompt(prompt.id, prompt.text, prompt.attachments, prompt.queue))
                } else {
                    feed = placeUserMessage(feed ?: backendState.feed,
                        UserMessageItem(prompt.id, prompt.text, prompt.attachments, prompt.timestamp, accepted = false), prompt.position)
                }
            }
            val error = presentedError(if (feed != null) null else backendState.error)
            mutableState.value = if (feed == null && queue == null && error == backendState.error) backendState else backendState.copy(
                feed = feed ?: backendState.feed, queuedPrompts = queue ?: backendState.queuedPrompts,
                status = if (feed != null) SessionStatus.RUNNING else backendState.status,
                actionText = if (feed != null) "正在发送" else backendState.actionText,
                error = error,
                elapsedSec = if (feed != null) 0 else backendState.elapsedSec)
        }

        private fun completePrompt(id: String) = synchronized(presentationLock) {
            if (outgoingPrompts.remove(id) != null) presentState()
        }

        private suspend fun rejectPrompt(id: String, message: String, confirmedRejection: Boolean = false) = stateMutex.withLock {
            val prompt = synchronized(presentationLock) { outgoingPrompts.remove(id) } ?: return@withLock
            if (!prompt.dispatching || confirmedRejection) clearAdmission(id)
            recordLocal(buildJsonObject {
                put("action", if (reducer.hasConfirmedUser(id)) "operation_error" else "prompt_failed")
                put("promptId", id); put("message", message); put("settled", backendSettled)
                put("text", prompt.text); put("attachments", attachmentsJson(prompt.attachments)); put("queue", prompt.queue.wireName)
                put("retryable", !prompt.dispatching || confirmedRejection)
            })
        }

        private suspend fun mutate(transform: (ChatSessionUiState) -> ChatSessionUiState) = stateMutex.withLock {
            reducer.update(transform)
            publishState()
        }

        private suspend fun local(payload: JsonObject) = stateMutex.withLock { recordLocal(payload) }

        private fun commitAdmission() {
            val pending = admission?.takeIf { it.stage == OmpAdmissionStage.PENDING } ?: return
            if (pending.promptId?.let(reducer::hasConfirmedUser) != true && latestSubmissionId?.let(reducer::hasConfirmedUser) != true) return
            try {
                journal.sync()
                admission = admissions.write(pending.copy(stage = OmpAdmissionStage.ACCEPTED, promptId = null))
            } catch (failure: Exception) { journalFailure(failure) }
        }

        private fun clearAdmission(promptId: String) {
            if (admission?.stage != OmpAdmissionStage.PENDING || admission?.promptId != promptId || reducer.hasConfirmedUser(promptId)) return
            try { if (admissions.clearPending(id, promptId)) admission = null }
            catch (failure: Exception) { journalFailure(failure) }
        }

        private fun recoverAdmission() {
            val pending = admission?.takeIf { it.stage == OmpAdmissionStage.PENDING } ?: return
            val promptId = checkNotNull(pending.promptId)
            if (reducer.hasConfirmedUser(promptId) || latestSubmissionId?.let(reducer::hasConfirmedUser) == true) { commitAdmission(); return }
            val failed = reducer.state.failedPrompts.firstOrNull { it.id == promptId }
            if (failed?.retryable == true) { clearAdmission(promptId); return }
            if (failed != null) return
            val prompt = findUserMessage(reducer.state.feed, promptId)
            if (prompt != null) markUnconfirmed(promptId, prompt.text, recoveredOriginalAttachments ?: prompt.attachments, recoveredPromptQueue)
            else reducer.update { it.copy(error = "首条消息发送结果未确认，本地未保留发送内容，请先核对历史") }
        }

        private suspend fun recordStoppedSubmission(prompt: OutgoingPrompt) = stateMutex.withLock {
            if (prompt.dispatching && admission?.stage == OmpAdmissionStage.PENDING && admission?.promptId == prompt.id &&
                !reducer.hasConfirmedUser(prompt.id)) markUnconfirmed(prompt.id, prompt.text, prompt.attachments, prompt.queue)
            else {
                if (!prompt.dispatching) clearAdmission(prompt.id)
                recordLocal(buildJsonObject { put("action", "prompt_cancelled"); put("promptId", prompt.id) })
            }
        }

        private fun markUnconfirmed(promptId: String, text: String, attachments: List<AttachmentFile>, queue: PromptQueue) = recordLocal(buildJsonObject {
            put("action", "prompt_failed"); put("promptId", promptId)
            put("text", text); put("attachments", attachmentsJson(attachments)); put("queue", queue.wireName)
            put("retryable", false)
        })

        private fun recordLocal(payload: JsonObject, initialPrompt: OutgoingPrompt? = null) {
            val preparing = initialPrompt != null && admission == null
            val frame = appendJournal(buildJsonObject {
                put("type", "wawlink_local"); put("localId", UUID.randomUUID().toString()); payload.forEach { (key, value) -> put(key, value) }
            }, required = preparing)
            if (initialPrompt != null) {
                check(admission?.stage != OmpAdmissionStage.DELETED) { "会话已删除" }
                if (preparing) {
                    journal.sync()
                    admission = admissions.write(OmpAdmission(id, containerId, workspace, reducer.state.title,
                        frame.getValue("_wawlinkAtMillis").jsonPrimitive.long, OmpAdmissionStage.PENDING, initialPrompt.id))
                    check(admission?.stage != OmpAdmissionStage.DELETED) { "会话已删除" }
                }
            }
            applyLocal(frame)
            synchronized(presentationLock) {
                val promptId = when (frame.string("action")) {
                    "user" -> frame.string("localId")
                    "queue_add" -> frame.string("queueId")
                    else -> null
                }
                outgoingPrompts[promptId]?.preview = false
                backendState = reducer.state
                backendUserPosition = reducer.currentUserPosition()
                presentState()
            }
        }

        private fun reduceNative(frame: JsonObject) {
            val type = frame.string("type")
            if (type == "agent_start") dismissedRunError = null
            reducer.reduce(frame)
            if (reducer.state.failedPrompts.isNotEmpty()) reducer.update { current ->
                current.copy(failedPrompts = current.failedPrompts.filterNot { reducer.hasConfirmedUser(it.id) })
            }
            // A run's terminal frames can repeat the error already dismissed mid-run.
            val repeatsRunError = type == "agent_end" || type == "session_settled" ||
                (type == "prompt_result" && frame["agentInvoked"]?.jsonPrimitive?.booleanOrNull != false)
            if (repeatsRunError && dismissedRunError != null && reducer.state.error == dismissedRunError) {
                reducer.update { it.copy(error = null) }
            } else if (reducer.state.error != null) dismissedRunError = null
        }

        private fun applyLocal(frame: JsonObject) {
            val action = frame.string("action")
            if (action == "error" || action == "operation_error" || (action == "prompt_failed" && "message" in frame)) dismissedRunError = null
            when (action) {
                "raw_input" -> reducer.rememberUserText(frame.string("promptId"), frame.string("text"))
                "native_branch" -> reducer.restoreNativeBranch((frame["entries"] as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }, frame["leafId"]?.jsonPrimitive?.contentOrNull)
                "native_artifact" -> restoreArtifact(frame)
                "archived_frame" -> {
                    val projected = frame.getValue("frame").jsonObject
                    val recorded = JsonObject(projected + ("_wawlinkAtMillis" to frame.getValue("_wawlinkAtMillis")))
                    applyArchivedFrame(recorded, journal.payloads, frame.archivedSpan(), ArchivedRecordSource.PAYLOAD)
                }
                "user" -> {
                    latestSubmissionId = frame.string("localId")
                    if (admission?.promptId == latestSubmissionId) {
                        recoveredPromptQueue = PromptQueue.entries.firstOrNull { it.wireName == frame.string("queue") } ?: PromptQueue.STEERING
                        recoveredOriginalAttachments = frame["originalAttachments"]?.let(::parseAttachments)
                    }
                    val newRun = frame["preserveRun"]?.jsonPrimitive?.booleanOrNull != true
                    if (newRun) reducer.beginRun()
                    val position = frame["position"] as? JsonObject
                    val prompt = localAttachmentPrompt(frame, frame.string("localId"))
                    reducer.addUserMessage(UserMessageItem(frame.string("localId"), prompt.text, prompt.attachments,
                        frame["timestamp"]?.jsonPrimitive?.longOrNull ?: 0, accepted = false), position?.let(::parsePosition) ?: reducer.currentUserPosition())
                    if (newRun)
                        reducer.update { it.copy(status = SessionStatus.RUNNING, error = null, actionText = "正在处理", elapsedSec = 0) }
                }
                "prompt_cancelled" -> if (!reducer.hasConfirmedUser(frame.string("promptId"))) reducer.update {
                    it.copy(feed = removeFeedItem(it.feed, frame.string("promptId")))
                }
                "prompt_failed" -> reducer.update { it.copy(
                    feed = removeFeedItem(it.feed, frame.string("promptId")),
                    queuedPrompts = it.queuedPrompts.filterNot { queued -> queued.id == frame.string("promptId") },
                    status = if (frame["settled"]?.jsonPrimitive?.booleanOrNull == true) SessionStatus.ERROR else it.status,
                    actionText = if (frame["settled"]?.jsonPrimitive?.booleanOrNull == true) "发送失败" else it.actionText,
                    error = frame["message"]?.jsonPrimitive?.contentOrNull ?: it.error,
                    failedPrompts = if (frame["text"] == null || reducer.hasConfirmedUser(frame.string("promptId"))) it.failedPrompts else
                        it.failedPrompts.filterNot { failed -> failed.id == frame.string("promptId") } +
                            FailedPrompt(frame.string("promptId"), frame.string("text"), parseAttachments(frame["attachments"]),
                                PromptQueue.entries.firstOrNull { queue -> queue.wireName == frame.string("queue") } ?: PromptQueue.STEERING,
                                retryable = frame["retryable"]?.jsonPrimitive?.booleanOrNull != false)) }
                "failed_prompt_removed" -> reducer.update { it.copy(failedPrompts = it.failedPrompts.filterNot { prompt -> prompt.id == frame.string("promptId") }) }
                "queue_add" -> {
                    val position = frame["position"] as? JsonObject
                    val prompt = localAttachmentPrompt(frame, frame.string("queueId"))
                    reducer.reserveUserPosition(frame.string("queueId"), position?.let(::parsePosition) ?: reducer.currentUserPosition())
                    reducer.update { current -> current.copy(queuedPrompts =
                        current.queuedPrompts.filterNot { it.id == frame.string("queueId") } +
                            QueuedPrompt(frame.string("queueId"), prompt.text, prompt.attachments,
                                PromptQueue.entries.firstOrNull { it.wireName == frame.string("queue") } ?: PromptQueue.FOLLOW_UP)) }
                }
                "queue_edit" -> {
                    val prompt = localAttachmentPrompt(frame, frame.string("queueId"))
                    reducer.update { current -> current.copy(queuedPrompts = current.queuedPrompts.map { queued ->
                        if (queued.id == frame.string("queueId")) queued.copy(text = prompt.text, attachments = prompt.attachments) else queued
                    }) }
                }
                "queue_remove" -> reducer.discardQueuedPrompt(frame.string("queueId"))
                "title" -> reducer.update { it.copy(title = frame.string("title")) }
                "model" -> {
                    hasModelPreference = true
                    reducer.update { it.copy(providerId = frame.string("provider"), modelId = frame.string("model")) }
                }
                "thinking" -> {
                    hasThinkingPreference = true
                    reducer.update { it.copy(thinkingLevel = ThinkingLevel.valueOf(frame.string("level"))) }
                }
                "auto" -> {
                    hasExecutionPreference = true
                    reducer.update { it.copy(autoApprove = frame["enabled"]!!.jsonPrimitive.boolean) }
                }
                "stopped" -> reducer.update { it.copy(status = SessionStatus.STOPPED, actionText = "已停止",
                    feed = stopFeed(it.feed, frame["_wawlinkAtMillis"]?.jsonPrimitive?.longOrNull ?: System.currentTimeMillis())) }
                "error" -> reducer.update { it.copy(status = SessionStatus.ERROR, error = frame.string("message"), actionText = "执行失败",
                    feed = stopFeed(it.feed, frame["_wawlinkAtMillis"]?.jsonPrimitive?.longOrNull ?: System.currentTimeMillis(), NodeStatus.ERROR)) }
                "operation_error" -> reducer.update { it.copy(error = frame.string("message")) }
                "clear_error" -> {
                    storageFailure = null
                    dismissedRunError = reducer.state.error.takeUnless { it == previewError }
                    dismissedPreviewHash = frame["previewHash"]?.jsonPrimitive?.contentOrNull
                    previewError = null
                    reducer.update { it.copy(error = null) }
                }
                "preview_recovered" -> dismissedPreviewHash = null
                "elapsed" -> reducer.update { it.copy(elapsedSec = frame["seconds"]!!.jsonPrimitive.int) }
                "approval" -> reducer.update { current ->
                    val feed = mapFeed(current.feed) { node -> if (node is ApprovalCardItem && node.id == frame.string("nodeId")) node.copy(resolution = ApprovalDecision.valueOf(frame.string("decision"))) else node }
                    current.copy(feed = feed, status = if (hasUnresolvedDialog(feed)) SessionStatus.WAITING else SessionStatus.RUNNING, error = null, actionText = "继续执行")
                }
                "ask" -> reducer.update { current ->
                    val answers = parseAskAnswers(frame["answers"])
                    val feed = mapFeed(current.feed) { node ->
                        if (node is AskCardItem && node.id == frame.string("nodeId")) node.copy(answers = answers, cancelled = false) else node
                    }
                    current.copy(feed = feed, status = if (hasUnresolvedDialog(feed)) SessionStatus.WAITING else SessionStatus.RUNNING, error = null)
                }
            }
        }

        private fun localAttachmentPrompt(frame: JsonObject, id: String): AttachmentPrompt {
            val text = frame.string("text")
            val attachments = parseAttachments(frame["attachments"])
            val wireMessage = frame["wireMessage"]?.jsonPrimitive?.contentOrNull
            val original = reducer.originalUserText(id)
            val prompt = when {
                wireMessage != null -> AttachmentPrompt(text, attachments)
                original != null -> AttachmentPrompt(original, attachments)
                else -> parseAttachmentPrompt(text, attachments)
            }
            reducer.rememberAttachmentPrompt(id, prompt.text, prompt.attachments, wireMessage ?: text)
            return prompt
        }

        private fun positionJson(position: UserMessagePosition) = buildJsonObject {
            put("groupId", position.groupId); put("afterId", position.afterId)
        }

        private fun parsePosition(value: JsonObject) = UserMessagePosition(
            value["groupId"]?.jsonPrimitive?.contentOrNull, value["afterId"]?.jsonPrimitive?.contentOrNull)

        private fun removeFeedItem(feed: List<FeedItem>, id: String): List<FeedItem> = feed.mapNotNull { item ->
            when {
                item.id == id -> null
                item is StepGroupNodeItem -> item.copy(children = removeFeedItem(item.children, id))
                else -> item
            }
        }

        private suspend fun replayJournal(): Long? {
            val file = journal.events
            if (!file.exists()) return null
            val context = currentCoroutineContext()
            var lastRecordedAt: Long? = null
            var damaged = false
            file.inputStream().use { input ->
                val reader = OmpRecordReader(input)
                while (true) {
                    context.ensureActive()
                    val record = reader.next() ?: break
                    if (record.isBlank()) continue
                    try {
                        if (record.bytes == null) {
                            val span = OmpByteRange(record.offset, record.byteLength)
                            val frame = file.projectOmpFrame(span)
                            frame["_wawlinkAtMillis"]?.jsonPrimitive?.longOrNull?.let { lastRecordedAt = it }
                            applyArchivedFrame(frame, file, span, ArchivedRecordSource.JOURNAL)
                        } else {
                            val frame = record.parse()
                            frame["_wawlinkAtMillis"]?.jsonPrimitive?.longOrNull?.let { lastRecordedAt = it }
                            if (frame.string("type") != "wawlink_local") reduceNative(frame)
                            else if (frame.string("action") == "ask" && frame["answers"] == null) restoreOldAsk(frame)
                            else applyLocal(frame)
                        }
                    } catch (cancelled: CancellationException) { throw cancelled }
                    catch (_: Exception) { damaged = true }
                }
            }
            // Parser excerpts may contain credentials. Leave the readable prefix and suffix intact.
            if (damaged) storageFailure = "历史记录包含无法读取的条目，其他条目已保留"
            return lastRecordedAt
        }

        private fun restoreOldAsk(frame: JsonObject) {
            val oldId = frame.string("nodeId")
            val requestId = oldId.substringBeforeLast(":q:", oldId)
            val card = findAskCard(reducer.state.feed, requestId) ?: return
            val index = oldId.substringAfterLast(":q:", "0").toIntOrNull() ?: 0
            val question = card.questions.getOrNull(index) ?: return
            val value = frame.string("answer")
            val answer = if (question.options.any { it.label == value }) AskAnswer(question.id, listOf(value))
                else AskAnswer(question.id, customInput = value)
            val restored = card.answers.orEmpty().filterNot { it.questionId == question.id } + answer
            reducer.update { state -> state.copy(feed = mapFeed(state.feed) { node ->
                if (node is AskCardItem && node.id == requestId) node.copy(answers = restored) else node
            }) }
        }

        private fun appendJournal(frame: JsonObject, required: Boolean = false): JsonObject {
            val recorded = JsonObject(frame + ("_wawlinkAtMillis" to JsonPrimitive(System.currentTimeMillis())))
            try { journal.append(recorded) }
            catch (failure: Exception) { if (required) throw failure; journalFailure(failure) }
            return recorded
        }

        private fun journalFailure(failure: Exception) {
            storageFailure = "OMP 本地日志保存失败：${ompIoDiagnostic(failure)}；原生历史未删除，本地状态可能仅保留于内存"
        }

        suspend fun copyJournalTo(newId: String) = stateMutex.withLock {
            for ((from, to) in listOf(journal.events to journalFile(newId), journal.payloads to payloadFile(newId))) {
                if (from.exists()) from.copyTo(to, overwrite = false)
            }
        }

        private suspend fun archiveFile(record: ArchivedRecordItem): File = stateMutex.withLock {
            check(!disposed && (detailRecords.values.any { it == record } || feedContainsRecord(reducer.state.feed, record) ||
                explorer.ownsArchivedRecord(record))) {
                "原始记录不属于当前会话或已失效"
            }
            when (record.source) {
                ArchivedRecordSource.JOURNAL -> journal.events
                ArchivedRecordSource.PAYLOAD -> journal.payloads
            }
        }

        private fun feedContainsRecord(feed: List<FeedItem>, record: ArchivedRecordItem): Boolean = feed.any {
            it == record || (it is ToolNodeItem && it.archivedResult == record) ||
                (it is StepGroupNodeItem && feedContainsRecord(it.children, record))
        }

        suspend fun readArchivedRecord(record: ArchivedRecordItem, relativeOffset: Long, maxBytes: Int): ByteArray = withContext(Dispatchers.IO) {
            require(relativeOffset in 0..record.byteLength && maxBytes in 1..OMP_FILE_BUFFER_BYTES)
            val length = minOf(record.byteLength - relativeOffset, maxBytes.toLong()).toInt()
            RandomAccessFile(archiveFile(record), "r").use { file ->
                file.span(record.offset, record.byteLength)
                file.seek(record.offset + relativeOffset)
                ByteArray(length).also(file::readFully)
            }
        }

        suspend fun exportArchivedRecord(record: ArchivedRecordItem, write: suspend (ByteArray, Int) -> Unit) = withContext(Dispatchers.IO) {
            RandomAccessFile(archiveFile(record), "r").use { file ->
                val input = file.span(record.offset, record.byteLength)
                val buffer = ByteArray(OMP_FILE_BUFFER_BYTES)
                while (true) {
                    ensureActive()
                    check(!disposed) { "会话已关闭" }
                    val count = input.read(buffer)
                    if (count < 0) break
                    write(buffer, count)
                }
            }
        }

        private fun saveMetadata() {
            try { writeMetadata(id, containerId, workspace, reducer.state.title, sessionFile) }
            catch (failure: Exception) {
                storageFailure = "OMP 本地会话元数据保存失败：${ompIoDiagnostic(failure)}"
                publishState()
            }
        }

        private suspend fun prepareAttachments(text: String, attachments: List<AttachmentFile>, workspace: String = this.workspace,
            expectedStopGeneration: Long = currentContainerStopGeneration(), capturedFiles: OmpFileSession? = null): Triple<String, List<AttachmentFile>, JsonArray> {
            if (attachments.isEmpty()) return Triple(text, emptyList(), JsonArray(emptyList()))
            val files = capturedFiles ?: files(containerId).session(expectedStopGeneration)
            val root = workspacePath(containerId, workspace)
            val transferred = ArrayList<AttachmentFile>(attachments.size)
            val images = ArrayList<JsonElement>()
            for (attachment in attachments) {
                val mimeType = attachment.mimeType.takeUnless { it == "application/octet-stream" || it.isBlank() } ?: attachmentMimeType(attachment.name)
                val image = when (mimeType) { "image/png", "image/jpeg", "image/webp", "image/gif" -> true; else -> false }
                val guestPath: String
                val sizeBytes: Long
                val imageBytes: ByteArray?
                val source: AttachmentSource
                if (attachment.source == AttachmentSource.CONTAINER) {
                    guestPath = workspacePath(containerId, attachment.path)
                    source = AttachmentSource.CONTAINER
                } else if (attachment.source == AttachmentSource.WORKSPACE) {
                    val relative = attachment.path.removePrefix(root.trimEnd('/') + "/")
                    guestPath = guestChild(root, relative)
                    source = AttachmentSource.WORKSPACE
                } else {
                    val local = File(attachment.path)
                    require(local.isFile && local.canRead()) { "无法读取附件：${attachment.name}" }
                    val safeName = attachment.name.substringAfterLast('/').substringAfterLast('\\').replace(Regex("[^\\p{L}\\p{N}._ -]"), "_").ifBlank { "attachment" }
                    guestPath = workspacePath(containerId, guestChild(root, ".wawlink/attachments/${safeId(attachment.id)}/$safeName"), write = true)
                    files.mkdirs(guestPath.substringBeforeLast('/'))
                    local.inputStream().use { files.importFile(guestPath, it, createOnly = false) }
                    source = AttachmentSource.WORKSPACE
                }
                val file = files.stat(guestPath)
                require(file?.regular == true) { "无法读取附件：${attachment.name}" }
                sizeBytes = file.size
                imageBytes = if (image) requireNotNull(files.readBytes(guestPath)) { "附件已不存在" } else null
                transferred += attachment.copy(path = guestPath, mimeType = mimeType, sizeBytes = sizeBytes, source = source)
                if (imageBytes != null) images += buildJsonObject {
                    put("type", "image"); put("mimeType", mimeType); put("data", Base64.getEncoder().encodeToString(imageBytes))
                }
            }
            return Triple(attachmentWireMessage(text, transferred), transferred, JsonArray(images))
        }

    }
}

internal val DriverJson = Json { ignoreUnknownKeys = true }
internal fun JsonObject.string(key: String, fallback: String = "") = (get(key) as? JsonPrimitive)?.contentOrNull ?: fallback
internal fun thinkingWire(level: ThinkingLevel): String = when (level) {
    ThinkingLevel.NONE -> "off"
    ThinkingLevel.LOW -> "low"
    ThinkingLevel.MEDIUM -> "medium"
    ThinkingLevel.HIGH -> "high"
    ThinkingLevel.XHIGH -> "xhigh"
    ThinkingLevel.MAX -> "max"
}

internal fun safeId(value: String): String = MessageDigest.getInstance("SHA-256").digest(value.toByteArray()).joinToString("") { "%02x".format(it) }

private val admissionEvents = setOf("message_start", "message_end", "agent_end", "session_settled", "prompt_result", "response")

private fun findUserMessage(feed: List<FeedItem>, id: String): UserMessageItem? {
    for (node in feed) when (node) {
        is UserMessageItem -> if (node.id == id) return node
        is StepGroupNodeItem -> findUserMessage(node.children, id)?.let { return it }
        else -> Unit
    }
    return null
}
private fun normalizeGuest(value: String): String {
    require(value.startsWith('/') && !value.contains('\u0000')) { "工作区必须是容器内绝对路径" }
    val parts = value.split('/').filter { it.isNotEmpty() && it != "." }
    require(parts.none { it == ".." }) { "路径不能包含上级目录" }
    return "/" + parts.joinToString("/")
}
private fun guestChild(root: String, relative: String): String {
    require(!relative.startsWith('/') && relative.split('/', '\\').none { it == ".." } && '\u0000' !in relative) { "路径不能越界" }
    return normalizeGuest(root.trimEnd('/') + "/" + relative)
}
private suspend fun newestHistory(files: OmpFileSession, directory: String): String? {
    if (files.stat(directory) == null) return null
    return files.list(directory).filter { it.regular && it.name.endsWith(".jsonl") }.maxByOrNull { it.modified }?.let { "$directory/${it.name}" }
}
internal fun atomicWrite(file: File, contents: String) {
    file.parentFile.mkdirs()
    val temporary = Files.createTempFile(file.parentFile.toPath(), ".${file.name}.", ".tmp").toFile()
    try {
        temporary.outputStream().use { output -> output.write(contents.toByteArray(Charsets.UTF_8)); output.fd.sync() }
        try { Files.move(temporary.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING) }
        catch (_: AtomicMoveNotSupportedException) { Files.move(temporary.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING) }
    } finally { temporary.delete() }
}
private suspend fun copyOwnedTree(sourceFiles: OmpFileSession, source: String, destinationFiles: OmpFileSession, destination: String) {
    require(sourceFiles.stat(source)?.directory == true) { "会话目录不存在" }
    destinationFiles.mkdirs(destination)
    for (entry in sourceFiles.list(source)) {
        val from = guestChild(source, entry.name)
        val to = guestChild(destination, entry.name)
        if (entry.directory) copyOwnedTree(sourceFiles, from, destinationFiles, to)
        else {
            require(entry.regular) { "会话目录包含非普通文件" }
            sourceFiles.copyFileTo(from, destinationFiles, to)
        }
    }
}

private suspend fun cleanupManagementFiles(files: OmpFileSession, request: String, response: String) = withContext(NonCancellable) {
    // Cleanup must stay on the captured run; a stopped run cannot reconnect to its replacement.
    runCatching { files.delete(request) }
    runCatching { files.delete(response) }
}
private fun attachmentsJson(files: List<AttachmentFile>): JsonArray = JsonArray(files.map { file -> buildJsonObject {
    put("id", file.id); put("name", file.name); put("path", file.path); put("mimeType", file.mimeType); put("sizeBytes", file.sizeBytes); put("source", file.source.name)
} })
private fun parseAttachments(element: JsonElement?): List<AttachmentFile> = (element as? JsonArray).orEmpty().map { value ->
    val file = value.jsonObject
    val source = file["source"]?.jsonPrimitive?.contentOrNull?.let(AttachmentSource::valueOf)
        ?: if (file["isWorkspaceFile"]?.jsonPrimitive?.booleanOrNull == true) AttachmentSource.WORKSPACE else AttachmentSource.LOCAL
    AttachmentFile(file.string("id"), file.string("name"), file.string("path"), file.string("mimeType", "application/octet-stream"), file["sizeBytes"]?.jsonPrimitive?.longOrNull ?: 0, source)
}
private fun mapFeed(items: List<FeedItem>, transform: (FeedItem) -> FeedItem): List<FeedItem> = items.map { item -> transform(if (item is StepGroupNodeItem) item.copy(children = mapFeed(item.children, transform)) else item) }
private fun hasUnresolvedDialog(items: List<FeedItem>): Boolean = items.any { item -> when (item) {
    is ApprovalCardItem -> item.resolution == null
    is AskCardItem -> !item.isResolved
    is StepGroupNodeItem -> hasUnresolvedDialog(item.children)
    else -> false
} }
internal fun stopFeed(items: List<FeedItem>, atMillis: Long = System.currentTimeMillis(), status: NodeStatus = NodeStatus.STOPPED): List<FeedItem> {
    fun elapsed(start: Long?, previous: Int): Int = start?.let {
        ((atMillis - it).coerceAtLeast(0) / 1000).coerceAtMost(Int.MAX_VALUE.toLong()).toInt().coerceAtLeast(previous)
    } ?: previous
    return mapFeed(items) { item -> when (item) {
        is ToolNodeItem -> if (item.state == NodeStatus.RUNNING) item.copy(state = status,
            elapsedSec = elapsed(item.startedAtMillis, item.elapsedSec)) else item
        is StepGroupNodeItem -> if (item.state == NodeStatus.RUNNING) item.copy(state = status,
            elapsedSec = elapsed(item.startedAtMillis, item.elapsedSec), isExpanded = false) else item
        is ThinkingNodeItem -> if (item.isStreaming) item.copy(isStreaming = false,
            elapsedSec = elapsed(item.startedAtMillis, item.elapsedSec)) else item
        is AssistantMessageItem -> item.copy(isStreaming = false)
        is ApprovalCardItem -> if (item.resolution == null) item.copy(resolution = ApprovalDecision.DENY) else item
        is AskCardItem -> if (!item.isResolved) item.copy(cancelled = true) else item
        else -> item
    } }
}

private fun findAskCard(items: List<FeedItem>, id: String): AskCardItem? {
    for (item in items) {
        if (item is AskCardItem && item.id == id) return item
        if (item is StepGroupNodeItem) findAskCard(item.children, id)?.let { return it }
    }
    return null
}

internal fun validateAskAnswers(questions: List<AskQuestion>, answers: List<AskAnswer>): List<AskAnswer> {
    require(answers.size == questions.size && answers.map { it.questionId }.toSet().size == answers.size) { "请完整回答所有问题" }
    return questions.map { question ->
        val answer = answers.firstOrNull { it.questionId == question.id } ?: error("缺少问题的回答：${question.id}")
        require(answer.selectedOptions.distinct().size == answer.selectedOptions.size &&
            answer.selectedOptions.all { label -> question.options.any { it.label == label } }) { "回答包含无效选项" }
        val custom = answer.customInput?.takeIf { it.isNotBlank() }
        require(question.multi || (answer.selectedOptions.size <= 1 && (custom == null || answer.selectedOptions.isEmpty()))) { "此问题只能选择一个回答" }
        require(question.multi || answer.selectedOptions.isNotEmpty() || custom != null) { "请先选择选项或填写回答" }
        answer.copy(customInput = custom)
    }
}

private fun askAnswersJson(answers: List<AskAnswer>): JsonArray = buildJsonArray {
    for (answer in answers) add(buildJsonObject {
        put("id", answer.questionId)
        put("selectedOptions", JsonArray(answer.selectedOptions.map(::JsonPrimitive)))
        answer.customInput?.let { put("customInput", it) }
    })
}

private fun parseAskAnswers(value: JsonElement?): List<AskAnswer> = (value as? JsonArray).orEmpty().map { element ->
    val answer = element.jsonObject
    AskAnswer(answer.string("id"), answer["selectedOptions"]?.jsonArray.orEmpty().map { it.jsonPrimitive.content },
        answer["customInput"]?.jsonPrimitive?.contentOrNull)
}
