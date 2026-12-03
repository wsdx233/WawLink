package dev.wawlink.runtime

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

internal fun shellQuote(value: String): String = "'" + value.replace("'", "'\\''") + "'"
internal const val OWNERSHIP_SCAN_MARKER = "# WAWLINK_OWNERSHIP_SCAN"
internal const val ROOTFS_OWNERSHIP_MIGRATION_MARKER = "# WAWLINK_OWNERSHIP_MIGRATION"
internal const val ROOT_PERMISSION_CHECK_MARKER = "# WAWLINK_ROOT_PERMISSION_CHECK"
private const val ANDROID_CHROOT_HELPER = "libwawlink_chroot.so"

internal object HostCommands {
    fun run(arguments: List<String>, timeout: Long = 45, maxOutputBytes: Int = 4 * 1024 * 1024): String = run(ProcessBuilder(arguments), timeout, maxOutputBytes)
    fun run(builder: ProcessBuilder, timeout: Long = 45, maxOutputBytes: Int = 4 * 1024 * 1024): String {
        val command = builder.command().firstOrNull().orEmpty()
        val process = try { builder.redirectErrorStream(true).start() }
        catch (failure: IOException) { throw IllegalStateException("无法启动系统命令 $command：${failure.message}", failure) }
        return collect(process, command, timeout, maxOutputBytes)
    }

    internal fun collect(process: Process, command: String, timeout: Long, maxOutputBytes: Int = 4 * 1024 * 1024): String {
        val output = ByteArrayOutputStream()
        val stopping = AtomicBoolean()
        val readFailure = AtomicReference<Throwable?>()
        val reader = Thread({
            try {
                process.inputStream.use { input ->
                    val buffer = ByteArray(4096)
                    while (!stopping.get()) {
                        // Do not block on a pipe inherited by a descendant after its parent exits.
                        val available = input.available()
                        if (available > 0) {
                            val count = input.read(buffer, 0, minOf(buffer.size, available))
                            if (count < 0) break
                            if (output.size() + count > maxOutputBytes) {
                                readFailure.set(IllegalStateException("系统命令输出超过上限：$command")); stopping.set(true); process.destroyForcibly(); break
                            }
                            output.write(buffer, 0, count)
                        } else if (!process.isAlive) break
                        else Thread.sleep(5)
                    }
                }
            } catch (failure: Throwable) {
                // A live-pipe failure is primary; do not let the cleanup SIGKILL (137) hide it.
                if (!stopping.get()) {
                    readFailure.compareAndSet(null, failure)
                    runCatching { process.destroyForcibly() }
                }
            }
        }, "wawlink-host-command-reader").apply { isDaemon = true }
        try {
            reader.start()
            process.outputStream.close()
            val exited = process.waitFor(timeout, TimeUnit.SECONDS)
            if (!exited) {
                stopping.set(true)
                process.destroyForcibly()
                error("系统命令超时：$command")
            }
            reader.join(2000)
            check(!reader.isAlive) { "系统命令输出读取未结束：$command" }
            readFailure.get()?.let { throw IllegalStateException("系统命令输出读取失败：$command：${it.message}", it) }
            val text = output.toString(Charsets.UTF_8.name())
            check(process.exitValue() == 0) { "系统命令失败（${process.exitValue()}）：${text.trim()}" }
            return text
        } catch (interrupted: InterruptedException) {
            Thread.currentThread().interrupt()
            throw IllegalStateException("系统命令已中断：$command", interrupted)
        } finally {
            stopping.set(true)
            runCatching { if (process.isAlive) process.destroyForcibly() }
            reader.interrupt()
            try {
                // destroyForcibly sends a signal; wait for the actual exit before returning.
                if (process.isAlive) process.waitFor(2, TimeUnit.SECONDS)
                reader.join(2000)
            } catch (_: InterruptedException) { Thread.currentThread().interrupt() }
            runCatching { process.outputStream.close() }
            runCatching { process.inputStream.close() }
            runCatching { process.errorStream.close() }
        }
    }
}

private data class LoginIdentity(val uid: String, val gid: String, val name: String, val home: String)

private fun passwdText(config: ContainerConfig, rootCommand: ((String) -> String)?): String {
    val lexicalRoot = File(config.rootfsPath).absoluteFile.normalize()
    val passwd = File(lexicalRoot, "etc/passwd").toPath().normalize()
    require(passwd.startsWith(lexicalRoot.toPath()) && passwd != lexicalRoot.toPath()) { "用户数据库路径越界" }
    if (rootCommand == null) {
        val attributes = Files.readAttributes(passwd, java.nio.file.attribute.BasicFileAttributes::class.java, NOFOLLOW_LINKS)
        require(!attributes.isSymbolicLink && attributes.isRegularFile) { "用户数据库不是普通文件" }
        return passwd.toFile().readText()
    }
    return RootfsHostFiles(config.copy(engine = ContainerEngineType.CHROOT), rootCommand).read(passwd.toFile(), 1024 * 1024)?.toString(Charsets.UTF_8)
        ?: error("Rootfs 缺少 /etc/passwd")
}

private fun loginIdentity(config: ContainerConfig, rootCommand: ((String) -> String)? = null): LoginIdentity {
    if (config.user == "root" || config.user == "0") return LoginIdentity("0", "0", "root", "/root")
    val text = passwdText(config, rootCommand)
    val parts = text.lineSequence().map { it.split(':') }.firstOrNull {
        it.size >= 7 && (it[0] == config.user || it[2] == config.user)
    } ?: error("容器用户“${config.user}”不存在，请先在容器内创建该用户")
    require(parts[2].matches(Regex("[0-9]+")) && parts[3].matches(Regex("[0-9]+"))) { "容器用户 UID/GID 无效" }
    require(parts[5].startsWith('/')) { "容器用户主目录无效" }
    return LoginIdentity(parts[2], parts[3], parts[0], parts[5])
}

private fun loginHome(config: ContainerConfig, user: LoginIdentity): String = (config.environment["HOME"] ?: user.home).also {
    require(it.startsWith('/') && !it.startsWith("//") && '\u0000' !in it && it.split('/').none { part -> part == "." || part == ".." }) { "容器 HOME 必须是有效的绝对路径" }
}

/** Resolves the configured account and HOME override; Root callers may read a private passwd safely. */
fun containerHome(config: ContainerConfig, rootCommand: ((String) -> String)?): String = try {
    loginHome(config, loginIdentity(config, rootCommand))
} catch (failure: java.nio.file.AccessDeniedException) {
    if (rootCommand != null) throw failure
    loginHome(config, loginIdentity(config, ::runHostRootCommand))
}
fun containerHome(config: ContainerConfig): String = containerHome(config, null)

internal class RuntimeEngines(
    private val paths: RuntimePaths,
    private val runRootCommand: ((String) -> String)? = null,
) {
    private data class OwnedMount(val target: File, val recursive: Boolean = false)
    private data class MountOwnership(val namespace: String, val mounts: MutableList<OwnedMount> = mutableListOf())
    private val ownedMounts = mutableMapOf<String, MountOwnership>()
    private val prootCapabilities = mutableMapOf<String, String>()
    private val prootLibraryPath: String by lazy {
        val native = paths.nativeLibraryDir ?: error("缺少 Android 原生库目录")
        val directory = File(paths.dataDir, "proot-libs")
        require(!Files.isSymbolicLink(directory.toPath())) { "原生依赖目录不能是符号链接" }
        Files.createDirectories(directory.toPath())
        // APK extraction only accepts lib*.so names, but PRoot needs this versioned SONAME.
        // Resolve the installed library without preloading Android code into the first glibc guest.
        val library = File(nativeBinary("libtalloc.so")).toPath()
        val alias = File(directory, "libtalloc.so.2").toPath()
        if (Files.exists(alias, NOFOLLOW_LINKS)) {
            require(Files.isSymbolicLink(alias)) { "原生依赖别名已被其他文件占用" }
            if (Files.readSymbolicLink(alias) != library) Files.delete(alias)
        }
        if (!Files.exists(alias, NOFOLLOW_LINKS)) Files.createSymbolicLink(alias, library)
        "${directory.path}:${native.path}"
    }

    fun validateRoot(config: ContainerConfig): File {
        val root = RootfsAccess.validateRoot(config, ::rootCommand)
        require(!paths.dataDir.canonicalFile.toPath().startsWith(root.toPath())) { "rootfs 不能包含应用数据目录" }
        return root
    }

    /** Same HOME as builder(), without probing engines or launching a guest process. */
    fun home(config: ContainerConfig): String = containerHome(config, filesystemRootRunner(config))

    fun validate(config: ContainerConfig): File {
        val rootRunner = filesystemRootRunner(config)
        rootRunner?.let { RootfsOwnership.preflight(it) }
        val root = validateRoot(config)
        require(config.id.matches(Regex("[A-Za-z0-9][A-Za-z0-9_-]{0,127}"))) { "容器 ID 只能包含字母、数字、下划线和短横线" }
        require(config.name.isNotBlank()) { "容器名称不能为空" }
        require(config.shell.startsWith('/') && '\u0000' !in config.shell) { "Shell 必须使用容器内绝对路径" }
        if (rootRunner == null) {
            val selectedShell = File(root, config.shell.trimStart('/')).canonicalFile
            require(selectedShell.toPath().startsWith(root.toPath()) && selectedShell.isFile && selectedShell.canExecute()) { "选定 Shell 不存在或不可执行：${config.shell}；请先安装它或改用 /bin/sh" }
        } else {
            val candidate = "./" + config.shell.trimStart('/')
            rootRunner("set -eu\ncd ${shellQuote(root.path)}\nfile=${shellQuote(candidate)}\n[ -f \"${'$'}file\" ] && [ -x \"${'$'}file\" ]\nresolved=\$(readlink -f -- \"${'$'}file\")\ncase \"${'$'}resolved\" in ${shellQuote(root.path)}/*) ;; *) echo '选定 Shell 越出 Rootfs' >&2; exit 1;; esac")
        }
        containerHome(config, rootRunner)
        config.environment.forEach { (key, value) ->
            require(key.matches(Regex("[A-Za-z_][A-Za-z0-9_]*")) && '\u0000' !in value) { "环境变量格式无效：$key" }
        }
        require(config.mounts.map { it.target.trimEnd('/') }.distinct().size == config.mounts.size) { "不能重复挂载同一目标" }
        if (config.engine == ContainerEngineType.CHROOT && config.hostRootAccess) {
            require(config.mounts.none { it.target.trimEnd('/') == "/sdcard" || it.target.startsWith("/sdcard/") }) {
                "宿主机 Root 访问已管理 /sdcard，不能再添加重叠的自定义挂载"
            }
        }
        config.mounts.forEach { mount ->
            val source = File(mount.source)
            require(source.isAbsolute && source.exists()) { "挂载源不存在：${mount.source}" }
            require(!source.canonicalFile.toPath().startsWith(root.toPath())) { "挂载源不能来自同一个 rootfs" }
            require(mount.target.startsWith('/') && !mount.target.startsWith("//") && mount.target != "/" && mount.target.split('/').none { it == ".." || it == "." } && '\u0000' !in mount.target && ':' !in mount.target && ':' !in mount.source) { "挂载路径无效：${mount.target}" }
            require(mount.target.trimEnd('/') !in setOf("/dev", "/proc", "/sys") && !listOf("/dev/", "/proc/", "/sys/").any(mount.target::startsWith)) { "自定义挂载不能覆盖系统挂载点" }
            if (!mount.readWrite && config.engine != ContainerEngineType.CHROOT) error("PRoot/proroot 无法保证只读挂载；请改用已获 Root 权限的 chroot，或移除此挂载")
            guestTarget(root, mount.target, source.isDirectory, rootRunner)
        }
        when (config.engine) {
            ContainerEngineType.PROROOT -> {
                require(paths.isAndroid && hostArch() == "arm64") { "proroot 仅支持 Android arm64；本机请切换到 PRoot" }
                require(guestArch(config.arch) == "arm64") { "proroot 仅能运行 arm64 rootfs，请切换到 PRoot + QEMU" }
                require(config.distro != "alpine" && !File(root, "lib/ld-musl-aarch64.so.1").exists()) { "proroot 需要 glibc，不能运行 Alpine/musl；请切换到 PRoot" }
                require(!config.sysvipc && !config.fakeKernel) { "当前 proroot 不支持 sysvipc/伪装内核开关，请关闭开关或切换引擎" }
                listOf("libproroot.so", "libproroot-runtime.so", "libproroot-linker.so", "libproroot-bridge.so", "libproroot-stub-loader.so").forEach { nativeBinary(it) }
            }
            ContainerEngineType.PROOT -> {
                val executable = proot()
                val help = prootCapabilities.getOrPut(executable) {
                    val builder = ProcessBuilder(executable, "--help").redirectErrorStream(true)
                    hostEnvironment(builder, config.engine)
                    HostCommands.run(builder, 15)
                }
                require(paths.isAndroid || !config.link2symlink) { "桌面 PRoot 的 link2symlink 会生成不可迁移的宿主绝对链接；请关闭此开关并使用真实硬链接" }
                require(!config.link2symlink || help.contains("--link2symlink")) { "当前 PRoot 不支持 --link2symlink；桌面原生硬链接无需此开关，请关闭它" }
                require(!config.sysvipc || help.contains("--sysvipc")) { "当前 PRoot 不支持 --sysvipc（仅部分 Termux 构建提供）" }
                require(!config.fakeKernel || help.contains("kernel-release") || help.contains("-k")) { "当前 PRoot 不支持伪装内核版本" }
                if (guestArch(config.arch) != hostArch()) require(!paths.qemuExecutable.isNullOrBlank()) { "异构 rootfs 需要 qemu-aarch64-static，请先配置 QEMU 路径" }
            }
            ContainerEngineType.CHROOT -> {
                require(!config.sysvipc && !config.fakeKernel) { "chroot 使用真实系统 IPC/内核，不能启用伪装选项" }
                require(guestArch(config.arch) == hostArch()) { "chroot 不能直接运行异构架构；请改用 PRoot + QEMU" }
                rootCommand("command -v mountpoint >/dev/null && command -v mount >/dev/null && command -v umount >/dev/null && command -v chroot >/dev/null || { echo 'Root 环境缺少 mountpoint/mount/umount/chroot 命令' >&2; exit 127; }")
            }
        }
        return root
    }

    private fun hostArch(): String = guestArch(System.getProperty("os.arch", ""))
    fun guestArch(value: String): String = when (value.lowercase()) {
        "aarch64", "arm64", "arm64-v8a" -> "arm64"
        "amd64", "x86_64" -> "amd64"
        "arm", "armv7l", "armeabi-v7a" -> "arm"
        else -> value.lowercase()
    }

    private fun nativeBinary(name: String): String {
        val file = paths.nativeLibraryDir?.resolve(name) ?: error("未配置 Android 原生库目录")
        require(file.isFile && file.canExecute()) { "缺少可执行原生库：$name，请重新安装完整 APK" }
        return file.absolutePath
    }
    private fun proot(): String = if (paths.isAndroid) nativeBinary("libproot.so") else paths.hostProot

    private fun guestTarget(root: File, target: String, directory: Boolean, rootCommand: ((String) -> String)? = null): File {
        val relative = target.trimStart('/')
        val file = File(root, relative)
        val normalized = file.toPath().toAbsolutePath().normalize()
        require(normalized.startsWith(root.toPath()) && normalized != root.toPath()) { "挂载目标越界：$target" }
        if (rootCommand == null) {
            require(file.canonicalFile.toPath().startsWith(root.toPath())) { "挂载目标通过符号链接逃逸：$target" }
            val actual = file.canonicalFile
            if (directory) { require(actual.isDirectory || actual.mkdirs()) { "无法创建挂载目录：$target" } }
            else { actual.parentFile.mkdirs(); if (!actual.exists()) actual.createNewFile(); require(actual.isFile) { "文件挂载目标不是文件：$target" } }
            return actual
        }
        val components = relative.split('/').filter(String::isNotEmpty)
        val script = buildString {
            append("set -eu\ncd ").append(shellQuote(root.path)).append("\ncurrent=.\n")
            components.forEach { component ->
                append("next=\"${'$'}current\"/").append(shellQuote(component)).append("\n")
                append("if [ -e \"${'$'}next\" ] || [ -L \"${'$'}next\" ]; then [ ! -L \"${'$'}next\" ] && [ -d \"${'$'}next\" ] || exit 1; else mkdir \"${'$'}next\"; fi\n")
                append("current=\"${'$'}next\"\n")
            }
            if (directory) append("[ -d \"${'$'}current\" ] && [ ! -L \"${'$'}current\" ]\n")
            else append("[ -f \"${'$'}current\" ] && [ ! -L \"${'$'}current\" ]\n")
        }
        rootCommand(script)
        return file
    }

    fun prepare(config: ContainerConfig, onProgress: (String, Float?) -> Unit = { _, _ -> }) {
        onProgress("检查容器引擎与运行身份", null)
        var root = validate(config)
        RootfsOwnership.requireStable(config)
        val ownership = RootfsOwnership.status(File(config.rootfsPath))
        val expected = RootfsOwnership.mapped(config.engine)
        if (!config.ownershipMigrationDeferred && ((config.engine == ContainerEngineType.CHROOT && ownership == null) ||
            (ownership != null && ownership.physical != expected))) {
            RootfsOwnership.migrate(config, config, ::rootCommand, onProgress)
            root = validateRoot(config)
        }
        onProgress("准备容器管理目录", null)
        if (config.engine != ContainerEngineType.CHROOT) {
            prepareMappedOwnership(config, root, home(config))
            return
        }
        val mountOwnership = ownedMounts.getOrPut(config.id) {
            val namespace = rootCommand("readlink /proc/self/ns/mnt").trim()
            require(Regex("mnt:\\[[0-9]+\\]").matches(namespace)) { "无法识别 su 挂载命名空间" }
            MountOwnership(namespace)
        }
        val owned = mountOwnership.mounts
        fun mountCommand(command: String): String = rootCommand(namespaceCheck(mountOwnership.namespace) + command)
        fun mount(target: File, command: String, readOnlySource: File? = null, recursive: Boolean = false) {
            onProgress("挂载 ${root.toPath().relativize(target.toPath())}", null)
            val quoted = shellQuote(target.path)
            val existing = owned.firstOrNull { it.target == target }
            if (existing != null) {
                if (mountCommand("if mountpoint -q $quoted; then echo mounted; fi").trim() == "mounted") return
                owned.remove(existing)
            }
            mountCommand("if mountpoint -q $quoted; then echo '挂载点已被其他程序占用' >&2; exit 1; fi")
            // Record before mount: a failed recursive bind may already have attached part of its tree.
            owned += OwnedMount(target, recursive)
            if (recursive) {
                mountCommand("$command || exit ${'$'}?\n" + recursivePrivateCommand(target))
            } else {
                // Old Android tools may lack propagation flags; never suppress the actual bind/remount.
                mountCommand(command)
                mountCommand("mount --make-private $quoted" + if (paths.isAndroid) " || true" else "")
            }
            if (readOnlySource != null) {
                mountCommand("mount -o remount,bind,ro ${shellQuote(readOnlySource.path)} $quoted")
                val mountpoint = mountInfoPath(target.canonicalPath)
                val info = mountCommand("cat /proc/self/mountinfo")
                require(info.lineSequence().any { line -> val fields = line.split(' '); fields.size > 5 && fields[4] == mountpoint && "ro" in fields[5].split(',') }) { "内核未确认只读绑定挂载：$target" }
            }
        }
        try {
            onProgress(if (config.hostRootAccess) "准备宿主机 Root 工具" else "检查宿主机 Root 工具", null)
            synchronizeHostExec(config, root, config.hostRootAccess, ::rootCommand)
            val proc = guestTarget(root, "/proc", true, ::mountCommand)
            mount(proc, "mount -t proc proc ${shellQuote(proc.path)}")
            val sys = guestTarget(root, "/sys", true, ::mountCommand)
            mount(sys, "mount -t sysfs sysfs ${shellQuote(sys.path)}")
            val dev = guestTarget(root, "/dev", true, ::mountCommand)
            // /dev must be private before attaching devpts: Android may share the source tree.
            mount(dev, "mount -o bind /dev ${shellQuote(dev.path)}", recursive = true)
            mountCommand("[ -d /dev/pts ]")
            val ptsTarget = guestTarget(root, "/dev/pts", true, ::mountCommand)
            mount(ptsTarget, "mount -t devpts devpts ${shellQuote(ptsTarget.path)}")
            if (config.hostRootAccess) {
                val source = sharedStorage(root)
                val target = guestTarget(root, "/sdcard", true, ::mountCommand)
                mount(target, "mount -o rbind ${shellQuote(source.path)} ${shellQuote(target.path)}", recursive = true)
            }
            config.mounts.forEach { binding ->
                val source = File(binding.source).canonicalFile
                val target = guestTarget(root, binding.target, source.isDirectory, ::mountCommand)
                mount(target, "mount -o bind ${shellQuote(source.path)} ${shellQuote(target.path)}", source.takeUnless { binding.readWrite })
            }
            mountCommand(owned.joinToString(" && ") { "mountpoint -q ${shellQuote(it.target.path)}" } + " || { echo 'su 挂载命名空间不共享，无法安全运行 chroot' >&2; exit 1; }")
            onProgress("准备容器登录权限", null)
            val user = loginIdentity(config, this::rootCommand)
            if (config.ownershipMigrationDeferred && ownership?.physical == ContainerEngineType.PROOT) {
                prepareMappedOwnership(config, root, loginHome(config, user))
            } else prepareChrootOwnership(config, root, user.uid, user.gid, loginHome(config, user), ::mountCommand)
        } catch (failure: Throwable) {
            try { unmount(config.id) } catch (cleanup: Throwable) { failure.addSuppressed(cleanup) }
            throw failure
        }
    }

    fun unmount(id: String) {
        val ownership = ownedMounts[id] ?: return
        val owned = ownership.mounts
        if (owned.isEmpty()) { ownedMounts.remove(id); return }
        // One plan per disjoint owned tree, including mounts added after prepare (not just pts).
        val roots = owned.asReversed().filter { candidate ->
            owned.none { other -> other != candidate && candidate.target.toPath().startsWith(other.target.toPath()) }
        }
        try {
            val mounted = currentMounts(ownership.namespace)
            val script = buildString {
                append("status=0\n")
                roots.forEach { mount ->
                    val target = mount.target.toPath()
                    val tree = mounted.filter { it.toPath().startsWith(target) }
                        .asReversed().sortedByDescending { it.toPath().nameCount }
                    if (tree.isEmpty()) return@forEach
                    append("(\n")
                    if (mount.recursive || tree.size > 1) {
                        // A partial bind can leave children without the requested parent mount.
                        tree.distinct().filter { entry -> tree.none { other ->
                            other != entry && entry.toPath().startsWith(other.toPath())
                        } }.forEach { entry -> append(recursivePrivateCommand(entry)).append(" || exit ${'$'}?\n") }
                    }
                    // Explicit exits also work inside an OR-list, where shell errexit is disabled.
                    tree.forEach { entry -> append("umount ").append(shellQuote(entry.path)).append(" || exit ${'$'}?\n") }
                    append(") || status=${'$'}?\n")
                }
                append("exit \"${'$'}status\"\n")
            }
            if (mounted.any { entry -> roots.any { entry.toPath().startsWith(it.target.toPath()) } }) {
                rootCommand(namespaceCheck(ownership.namespace) + script)
                val remaining = currentMounts(ownership.namespace).filter { entry -> roots.any { entry.toPath().startsWith(it.target.toPath()) } }
                check(remaining.isEmpty()) { "挂载仍未卸载：${remaining.joinToString { it.path }}" }
            }
            ownedMounts.remove(id)
        } catch (failure: Throwable) {
            // Keep all records after partial failure; the next snapshot skips mounts already gone.
            throw IllegalStateException("安全卸载未完成：${failure.message.orEmpty()}", failure)
        }
    }

    fun hasOwnedMounts(id: String): Boolean = !ownedMounts[id]?.mounts.isNullOrEmpty()

    fun reclaimDetachedGuests(config: ContainerConfig) {
        val root = RootfsAccess.canonicalRoot(config, ::rootCommand)
        val helper = if (paths.isAndroid) nativeBinary(ANDROID_CHROOT_HELPER) else null
        rootCommand(ChrootProcessCleanup.script(root, androidHelper = helper))
    }

    private fun sharedStorage(root: File): File {
        val candidate = paths.primaryExternalStorage?.path ?: "/sdcard"
        require(File(candidate).isAbsolute && '\u0000' !in candidate) { "宿主共享存储路径无效" }
        val resolved = rootCommand("""
            set -eu
            source=${shellQuote(candidate)}
            [ -d "${'$'}source" ] || { echo '宿主主外部存储不可用：'"${'$'}source" >&2; exit 1; }
            readlink -f "${'$'}source"
        """.trimIndent()).removeSuffix("\n")
        val source = File(resolved)
        require(source.isAbsolute && '\u0000' !in resolved) { "宿主共享存储解析失败" }
        require(!source.toPath().startsWith(root.toPath()) && !root.toPath().startsWith(source.toPath())) {
            "宿主共享存储不能与 Rootfs 相互包含"
        }
        return source
    }

    private fun currentMounts(namespace: String): List<File> {
        val escaped = Regex("""\\([0-7]{3})""")
        return rootCommand(namespaceCheck(namespace) + "cat /proc/self/mountinfo").lineSequence().filter(String::isNotBlank).map { line ->
            val fields = line.split(' ')
            require(fields.size >= 7) { "无法解析实际挂载信息" }
            File(escaped.replace(fields[4]) { it.groupValues[1].toInt(8).toChar().toString() })
        }.toList()
    }

    private fun mountInfoPath(path: String): String = path.replace("\\", "\\134").replace(" ", "\\040")
        .replace("\t", "\\011").replace("\n", "\\012")

    private fun recursivePrivateCommand(target: File): String {
        val quoted = shellQuote(target.path)
        // Android Toybox's rprivate sets MS_SLAVE, not MS_PRIVATE.
        val isolate = if (paths.isAndroid) "${shellQuote(nativeBinary(ANDROID_CHROOT_HELPER))} rprivate $quoted"
        else "mount --make-rprivate $quoted"
        return """
            (
                $isolate || exit ${'$'}?
                tree=${shellQuote(mountInfoPath(target.path))}
                info=${'$'}(cat /proc/self/mountinfo) || exit ${'$'}?
                found=0
                while IFS=' ' read -r id parent device source point options rest; do
                    case "${'$'}point" in
                    "${'$'}tree"|"${'$'}tree"/*)
                        [ "${'$'}point" != "${'$'}tree" ] || found=1
                        flags=" ${'$'}rest"
                        case "${'$'}{flags%% - *}" in
                            *' shared:'*|*' master:'*|*' propagate_from:'*)
                                printf '挂载传播隔离未生效：%s\n' "${'$'}point" >&2; exit 1 ;;
                        esac ;;
                    esac
                done <<WAWLINK_MOUNTINFO
            ${'$'}info
            WAWLINK_MOUNTINFO
                [ "${'$'}found" = 1 ] || { printf '隔离后未找到挂载点：%s\n' $quoted >&2; exit 1; }
            )
        """.trimIndent()
    }

    private fun namespaceCheck(namespace: String): String =
        "[ \"${'$'}(readlink /proc/self/ns/mnt)\" = ${shellQuote(namespace)} ] || { echo 'su 挂载命名空间已改变，保留挂载并拒绝操作' >&2; exit 125; }\n"

    fun requireGuestPackageRoot(config: ContainerConfig) {
        check(loginIdentity(config, filesystemRootRunner(config)).uid == "0") {
            "容器包操作需要客体 root；请先在容器详情切换登录用户。应用不会自动提权。"
        }
    }

    fun builder(config: ContainerConfig, arguments: List<String>, cwd: String, environment: Map<String, String>, mergeError: Boolean, rootPidFile: File? = null): ProcessBuilder {
        require(arguments.isNotEmpty() && arguments.none { '\u0000' in it }) { "容器启动参数无效" }
        require(cwd.startsWith('/') && '\u0000' !in cwd && !cwd.split('/').contains("..")) { "工作目录必须是容器内绝对路径" }
        val rootRunner = filesystemRootRunner(config)
        if (config.engine == ContainerEngineType.CHROOT) {
            require(hasOwnedMounts(config.id)) { "chroot 尚未完成系统挂载" }
            // prepare already checked migration tools; this launch still validates Rootfs,
            // current login identity, its actual mount namespace, and the Root PID handshake.
        } else rootRunner?.let { RootfsOwnership.preflight(it) }
        val root = validateRoot(config)
        val user = loginIdentity(config, rootRunner)
        val env = linkedMapOf("HOME" to loginHome(config, user), "USER" to user.name, "LOGNAME" to user.name, "TERM" to "xterm-256color", "LANG" to "C.UTF-8", "PATH" to "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin")
        env.putAll(config.environment)
        environment.forEach { (key, value) -> require(key.matches(Regex("[A-Za-z_][A-Za-z0-9_]*")) && '\u0000' !in value) { "进程环境变量无效：$key" }; env[key] = value }
        if (config.engine == ContainerEngineType.PROOT || config.engine == ContainerEngineType.PROROOT) {
            env["WAWLINK_MAPPED_HOST_UID"] = ChrootHostIdentity.uid.toString()
            env["WAWLINK_MAPPED_HOST_GID"] = ChrootHostIdentity.gid.toString()
        } else {
            env.remove("WAWLINK_MAPPED_HOST_UID")
            env.remove("WAWLINK_MAPPED_HOST_GID")
        }
        env["PATH"] = env.getValue("HOME").trimEnd('/') + "/.wawlink/bin:" + env.getValue("PATH")
        // Proroot installs its path hooks in the guest environment; env -i would erase them
        // before the shell exec. PRoot/chroot do not depend on inherited guest LD_* state.
        val guest = listOf("/usr/bin/env") + (if (config.engine == ContainerEngineType.PROROOT) emptyList() else listOf("-i")) + env.map { "${it.key}=${it.value}" } + listOf("/bin/sh", "-c", "cd ${shellQuote(cwd)} || exit; exec \"\$@\"", "wawlink") + arguments
        val command = when (config.engine) {
            ContainerEngineType.PROOT, ContainerEngineType.PROROOT -> buildList {
                add(if (config.engine == ContainerEngineType.PROOT) proot() else nativeBinary("libproroot.so"))
                addAll(listOf("-r", root.path, "-w", cwd))
                if (user.uid == "0") add("-0") else addAll(listOf("-i", "${user.uid}:${user.gid}"))
                if (config.link2symlink) add("--link2symlink")
                if (config.sysvipc) add("--sysvipc")
                if (config.fakeKernel) addAll(listOf("-k", "6.8.0-generic"))
                if (config.engine == ContainerEngineType.PROOT && guestArch(config.arch) != hostArch()) addAll(listOf("-q", paths.qemuExecutable!!))
                // The pinned proroot launcher requires host:guest even for identity binds.
                // Explicit pairs are also accepted by PRoot; never emit its host-only shorthand.
                listOf("/dev", "/proc", "/sys").filter { File(it).exists() }.forEach { addAll(listOf("-b", "$it:$it")) }
                if (!paths.isAndroid && File("/etc/resolv.conf").isFile) addAll(listOf("-b", "/etc/resolv.conf:/etc/resolv.conf"))
                config.mounts.forEach { addAll(listOf("-b", "${File(it.source).canonicalPath}:${it.target}")) }
                addAll(guest)
            }
            ContainerEngineType.CHROOT -> {
                val identityGuest = listOf("/bin/sh", "-c", "PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin; export PATH; umask 0077; exec \"\$@\"", "wawlink") + guest
                val inner = if (user.uid == "0") identityGuest else listOf("/bin/su", "-s", "/bin/sh", user.name, "-c", "exec " + identityGuest.joinToString(" ", transform = ::shellQuote))
                val identityFile = requireNotNull(rootPidFile) { "chroot 启动缺少安全 PID 握手文件" }
                val acknowledgement = shellQuote(identityFile.path + ".ack")
                val handshake = """
                    { printf '%s\n' "${'$'}${'$'}"; cat /proc/${'$'}${'$'}/stat; } > ${shellQuote(identityFile.path)} || exit
                    tries=0
                    while [ ! -f $acknowledgement ]; do
                        tries=${'$'}((tries + 1)); [ "${'$'}tries" -le 100 ] || exit 125
                        sleep 0.1
                    done
                    rm -f $acknowledgement
                """.trimIndent() + "\n"
                val ownership = requireNotNull(ownedMounts[config.id]) { "chroot 尚未完成系统挂载" }
                val mountCheck = ownership.mounts.joinToString(" && ") { "mountpoint -q ${shellQuote(it.target.path)}" }
                require(mountCheck.isNotEmpty()) { "chroot 尚未完成系统挂载" }
                listOf("su", "-c", namespaceCheck(ownership.namespace) + mountCheck + " || { echo 'su 挂载命名空间不共享，拒绝启动 chroot' >&2; exit 125; };\n" + handshake + "exec chroot ${shellQuote(root.path)} " + inner.joinToString(" ", transform = ::shellQuote))
            }
        }
        return ProcessBuilder(command).directory(paths.dataDir).redirectErrorStream(mergeError).also { hostEnvironment(it, config.engine) }
    }

    private fun hostEnvironment(builder: ProcessBuilder, engine: ContainerEngineType) {
        val env = builder.environment()
        env.remove("LD_PRELOAD")
        if (paths.isAndroid) {
            val native = paths.nativeLibraryDir ?: error("缺少 Android 原生库目录")
            // Keep Android's library search path out of the retained guest glibc hooks.
            if (engine == ContainerEngineType.PROROOT) env.remove("LD_LIBRARY_PATH")
            else env["LD_LIBRARY_PATH"] = if (engine == ContainerEngineType.PROOT) prootLibraryPath else native.path
            if (engine == ContainerEngineType.PROOT) {
                env["PROOT_LOADER"] = nativeBinary("libproot_loader.so")
            }
            if (engine == ContainerEngineType.PROROOT) {
                env["PROROOT_TMP_DIR"] = File(paths.dataDir, "tmp").apply { mkdirs() }.path
                env["PROROOT_LIB_PATH"] = nativeBinary("libproroot-runtime.so")
                env["PROROOT_LINKER_PATH"] = nativeBinary("libproroot-linker.so")
            }
            env["PROOT_TMP_DIR"] = File(paths.dataDir, "tmp").apply { mkdirs() }.path
        } else {
            env["QEMU_CPU"] = "max"
            env["PROOT_NO_SECCOMP"] = "1"
            val binary = File(paths.hostProot)
            if (binary.isAbsolute) {
                val lib = File(binary.parentFile.parentFile, "lib")
                val directories = lib.listFiles().orEmpty().filter { it.isDirectory && it.name.endsWith("-linux-gnu") }
                if (directories.isNotEmpty()) env["LD_LIBRARY_PATH"] = (directories.map { it.path } + listOfNotNull(env["LD_LIBRARY_PATH"])).joinToString(":")
            }
        }
    }

    fun rootSnapshot(pids: List<Long>): List<String> {
        if (pids.isEmpty()) return emptyList()
        require(pids.all { it > 0 }) { "进程 PID 无效" }
        val script = """
            # wawlink-root-process
            queue="${pids.joinToString(" ")}"
            seen=" "
            while [ -n "${'$'}queue" ]; do
                pending="${'$'}queue"; queue=""
                for pid in ${'$'}pending; do
                    case "${'$'}seen" in *" ${'$'}pid "*) continue ;; esac
                    seen="${'$'}seen${'$'}pid "
                    stat=${'$'}(cat "/proc/${'$'}pid/stat" 2>/dev/null)
                    if [ -n "${'$'}stat" ]; then
                        rest=${'$'}{stat##*) }
                        printf '%s () %s\n' "${'$'}pid" "${'$'}rest"
                        for children in /proc/${'$'}pid/task/*/children; do
                            childpids=""
                            if [ -r "${'$'}children" ]; then
                                IFS= read -r childpids 2>/dev/null < "${'$'}children" || true
                                queue="${'$'}queue ${'$'}childpids"
                            elif [ -e "${'$'}children" ]; then
                                echo '无法安全读取 Root 子进程' >&2; exit 1
                            fi
                        done
                    elif [ -e "/proc/${'$'}pid/stat" ]; then
                        echo '无法安全读取已跟踪的 Root 进程' >&2; exit 1
                    fi
                done
            done
            printf '%s\n' 'wawlink-snapshot-complete'
        """.trimIndent()
        val output = try { rootCommand(script) } catch (_: Exception) {
            error("无法安全读取已跟踪的 Root 进程：PID ${pids.joinToString()}")
        }
        val rows = output.lineSequence().filter { it.isNotBlank() }.toList()
        check(rows.lastOrNull() == "wawlink-snapshot-complete") {
            "无法确认 Root 进程身份快照：PID ${pids.joinToString()}"
        }
        return rows.dropLast(1)
    }

    private enum class RootCommandStage(val label: String, val timeout: Long = 45, val maxOutputBytes: Int = 4 * 1024 * 1024) {
        OWNERSHIP_SCAN("属主扫描", 300, 256 * 1024 * 1024),
        SIZE_SCAN("Rootfs体积扫描", 300, 256 * 1024 * 1024),
        OWNERSHIP_MIGRATION("属主迁移"),
        PERMISSION_CHECK("Root权限检查"),
        PROCESS("进程身份或信号", 10),
        MOUNT("挂载"),
        CHROOT_CLEANUP("回收 chroot 进程"),
        OTHER("其他 Root 操作"),
    }

    private fun rootCommandStage(command: String): RootCommandStage {
        // Interpolated multiline workers can keep indentation before the leading marker.
        val first = command.indexOfFirst { !it.isWhitespace() }
        return when {
            command.startsWith(OWNERSHIP_SCAN_MARKER, first) -> RootCommandStage.OWNERSHIP_SCAN
            command.startsWith(ROOTFS_SIZE_SCAN_MARKER, first) -> RootCommandStage.SIZE_SCAN
            command.startsWith(ROOTFS_OWNERSHIP_MIGRATION_MARKER, first) -> RootCommandStage.OWNERSHIP_MIGRATION
            command.startsWith(ROOT_PERMISSION_CHECK_MARKER, first) -> RootCommandStage.PERMISSION_CHECK
            command.startsWith("# wawlink-root-process", first) -> RootCommandStage.PROCESS
            command.startsWith(CHROOT_CLEANUP_MARKER, first) -> RootCommandStage.CHROOT_CLEANUP
            command.contains("/proc/self/mountinfo") || command.contains("/proc/self/ns/mnt") || command.contains("mountpoint") || command.contains("mount ") || command.contains("umount ") -> RootCommandStage.MOUNT
            else -> RootCommandStage.OTHER
        }
    }

    private fun filesystemRootRunner(config: ContainerConfig): ((String) -> String)? =
        if (config.engine == ContainerEngineType.CHROOT || RootfsAccess.requiresRoot(config)) this::rootCommand else null

    fun rootCommand(command: String): String {
        val stage = rootCommandStage(command)
        return try {
            if (runRootCommand != null) runRootCommand.invoke(command)
            else HostCommands.run(listOf("su", "-c", command), timeout = stage.timeout, maxOutputBytes = stage.maxOutputBytes)
        } catch (failure: Throwable) {
            val reason = failure.message?.takeIf { it.isNotBlank() } ?: failure::class.simpleName.orEmpty()
            throw IllegalStateException("chroot Root 命令执行失败：阶段=${stage.label}；超时=${stage.timeout}秒；原因=$reason", failure)
        }
    }
}
