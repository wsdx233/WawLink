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
internal fun mountInfoPath(path: String): String = path.replace("\\", "\\134").replace(" ", "\\040")
    .replace("\t", "\\011").replace("\n", "\\012")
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

private fun passwdText(config: ContainerConfig, rootCommand: ((String) -> String)?, resolvedRoot: File? = null): String {
    val lexicalRoot = File(config.rootfsPath).absoluteFile.normalize()
    val passwd = File(resolvedRoot ?: lexicalRoot, "etc/passwd").toPath().normalize()
    val base = (resolvedRoot ?: lexicalRoot).toPath()
    require(passwd.startsWith(base) && passwd != base) { "用户数据库路径越界" }
    if (rootCommand == null) {
        val attributes = Files.readAttributes(passwd, java.nio.file.attribute.BasicFileAttributes::class.java, NOFOLLOW_LINKS)
        require(!attributes.isSymbolicLink && attributes.isRegularFile) { "用户数据库不是普通文件" }
        return passwd.toFile().readText()
    }
    return RootfsHostFiles(config.copy(engine = ContainerEngineType.CHROOT), resolvedRoot, rootCommand).read(passwd.toFile(), 1024 * 1024)?.toString(Charsets.UTF_8)
        ?: error("Rootfs 缺少 /etc/passwd")
}

private fun loginIdentity(config: ContainerConfig, rootCommand: ((String) -> String)? = null, resolvedRoot: File? = null): LoginIdentity {
    if (config.user == "root" || config.user == "0") return LoginIdentity("0", "0", "root", "/root")
    val text = passwdText(config, rootCommand, resolvedRoot)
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
    private data class MountOwnership(val namespace: String, var root: File, val mounts: MutableList<OwnedMount> = mutableListOf())
    private data class ValidatedEngine(val root: File, val namespace: String? = null)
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

    fun validate(config: ContainerConfig): File = validateInternal(config).root

    private fun validateInternal(config: ContainerConfig): ValidatedEngine {
        require(config.id.matches(Regex("[A-Za-z0-9][A-Za-z0-9_-]{0,127}"))) { "容器 ID 只能包含字母、数字、下划线和短横线" }
        require(config.name.isNotBlank()) { "容器名称不能为空" }
        require(config.shell.startsWith('/') && '\u0000' !in config.shell) { "Shell 必须使用容器内绝对路径" }
        config.environment.forEach { (key, value) ->
            require(key.matches(Regex("[A-Za-z_][A-Za-z0-9_]*")) && '\u0000' !in value) { "环境变量格式无效：$key" }
        }
        require(config.mounts.map { it.target.trimEnd('/') }.distinct().size == config.mounts.size) { "不能重复挂载同一目标" }
        if (config.engine == ContainerEngineType.CHROOT && config.hostRootAccess) {
            require(config.mounts.none { it.target.trimEnd('/') == "/sdcard" || it.target.startsWith("/sdcard/") }) {
                "宿主机 Root 访问已管理 /sdcard，不能再添加重叠的自定义挂载"
            }
        }
        val lexicalRoot = File(config.rootfsPath).absoluteFile.normalize()
        config.mounts.forEach { mount ->
            val source = File(mount.source)
            require(source.isAbsolute && source.exists()) { "挂载源不存在：${mount.source}" }
            require(!source.canonicalFile.toPath().startsWith(lexicalRoot.toPath())) { "挂载源不能来自同一个 rootfs" }
            require(mount.target.startsWith('/') && !mount.target.startsWith("//") && mount.target != "/" && mount.target.split('/').none { it == ".." || it == "." } && '\u0000' !in mount.target && ':' !in mount.target && ':' !in mount.source) { "挂载路径无效：${mount.target}" }
            require(mount.target.trimEnd('/') !in setOf("/dev", "/proc", "/sys") && !listOf("/dev/", "/proc/", "/sys/").any(mount.target::startsWith)) { "自定义挂载不能覆盖系统挂载点" }
            if (!mount.readWrite && config.engine != ContainerEngineType.CHROOT) error("PRoot/proroot 无法保证只读挂载；请改用已获 Root 权限的 chroot，或移除此挂载")
        }
        when (config.engine) {
            ContainerEngineType.PROROOT -> {
                require(paths.isAndroid && hostArch() == "arm64") { "proroot 仅支持 Android arm64；本机请切换到 PRoot" }
                require(guestArch(config.arch) == "arm64") { "proroot 仅能运行 arm64 rootfs，请切换到 PRoot + QEMU" }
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
            }
        }
        val rootRunner = filesystemRootRunner(config)
        if (rootRunner == null) {
            val root = validateRoot(config)
            if (config.engine == ContainerEngineType.PROROOT) {
                require(config.distro != "alpine" && !File(root, "lib/ld-musl-aarch64.so.1").exists()) { "proroot 需要 glibc，不能运行 Alpine/musl；请切换到 PRoot" }
            }
            val selectedShell = File(root, config.shell.trimStart('/')).canonicalFile
            require(selectedShell.toPath().startsWith(root.toPath()) && selectedShell.isFile && selectedShell.canExecute()) { "选定 Shell 不存在或不可执行：${config.shell}；请先安装它或改用 /bin/sh" }
            containerHome(config, null)
            config.mounts.forEach { mount ->
                val source = File(mount.source)
                require(!source.canonicalFile.toPath().startsWith(root.toPath())) { "挂载源不能来自同一个 rootfs" }
                guestTarget(root, mount.target, source.isDirectory, null)
            }
            return ValidatedEngine(root)
        }
        val requested = File(config.rootfsPath)
        require(requested.isAbsolute && '\u0000' !in requested.path) { "rootfs 必须是绝对目录路径" }
        require(lexicalRoot.path !in RootfsAccess.reservedRoots) { "拒绝将宿主系统目录作为 rootfs" }
        val mountChecks = config.mounts.joinToString("\n") { mount ->
            guestTargetSnippet(mount.target, File(mount.source).isDirectory)
        }
        val chrootChecks = if (config.engine == ContainerEngineType.CHROOT) {
            "command -v mountpoint >/dev/null && command -v mount >/dev/null && command -v umount >/dev/null && command -v chroot >/dev/null || { echo 'Root 环境缺少 mountpoint/mount/umount/chroot 命令' >&2; exit 127; }"
        } else ""
        val printNamespace = if (config.engine == ContainerEngineType.CHROOT) "readlink /proc/self/ns/mnt" else ""
        val output = rootRunner("""
            $ROOT_PERMISSION_CHECK_MARKER
            set -eu
            uid=${'$'}(id -u)
            [ "${'$'}uid" = 0 ] || { echo 'su 未返回真实 UID 0' >&2; exit 1; }
            root=${shellQuote(lexicalRoot.path)}
            if mode=${'$'}(stat -c '%f' -- "${'$'}root" 2>&1); then :
            else printf 'rootfs 根目录校验失败：%s\n' "${'$'}mode" >&2; exit 1; fi
            case "${'$'}mode" in 4*) ;; *) echo 'rootfs 必须是实际目录，不能是符号链接' >&2; exit 1;; esac
            root=${'$'}(readlink -f -- "${'$'}root")
            check_entry() {
                name=${'$'}1; expected=${'$'}2
                if mode=${'$'}(stat -L -c '%f' -- "${'$'}root/${'$'}name" 2>&1); then :
                else printf 'rootfs 校验失败：/%s：%s\n' "${'$'}name" "${'$'}mode" >&2; exit 1; fi
                case "${'$'}mode" in "${'$'}expected"*) ;; *) printf 'rootfs 校验失败：/%s 类型错误\n' "${'$'}name" >&2; exit 1;; esac
                if resolved=${'$'}(readlink -f -- "${'$'}root/${'$'}name" 2>&1); then :
                else printf 'rootfs 校验失败：/%s：%s\n' "${'$'}name" "${'$'}resolved" >&2; exit 1; fi
                case "${'$'}resolved" in "${'$'}root"/*) ;; *) printf 'rootfs 校验失败：/%s 通过链接越出 Rootfs\n' "${'$'}name" >&2; exit 1;; esac
            }
            check_entry etc 4
            check_entry bin/sh 8
            cd "${'$'}root"
            file=${shellQuote("./" + config.shell.trimStart('/'))}
            [ -f "${'$'}file" ] && [ -x "${'$'}file" ] || { echo '选定 Shell 不存在或不可执行' >&2; exit 1; }
            resolved=${'$'}(readlink -f -- "${'$'}file")
            case "${'$'}resolved" in "${'$'}root"/*) ;; *) echo '选定 Shell 越出 Rootfs' >&2; exit 1;; esac
            $chrootChecks
            $mountChecks
            printf '%s\n' "${'$'}root"
            $printNamespace
        """.trimIndent())
        val lines = output.trimEnd('\n').split('\n')
        val rootPath = lines.firstOrNull().orEmpty()
        require(rootPath.startsWith('/') && '\u0000' !in rootPath) { "Root 返回了无效的 Rootfs 路径" }
        val root = File(rootPath)
        require(root.path !in RootfsAccess.reservedRoots) { "拒绝将宿主系统目录作为 rootfs" }
        require(!paths.dataDir.canonicalFile.toPath().startsWith(root.toPath())) { "rootfs 不能包含应用数据目录" }
        config.mounts.forEach { mount ->
            require(!File(mount.source).canonicalFile.toPath().startsWith(root.toPath())) { "挂载源不能来自同一个 rootfs" }
        }
        loginHome(config, loginIdentity(config, rootRunner, resolvedRoot = root))
        val namespace = if (config.engine == ContainerEngineType.CHROOT) {
            lines.getOrNull(1)?.trim().orEmpty().also {
                require(Regex("mnt:\\[[0-9]+\\]").matches(it)) { "无法识别 su 挂载命名空间" }
            }
        } else null
        return ValidatedEngine(root, namespace)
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

    private fun guestTargetSnippet(target: String, directory: Boolean): String {
        val components = target.trimStart('/').split('/').filter(String::isNotEmpty)
        return buildString {
            append("current=.\n")
            components.forEachIndexed { index, component ->
                val isFinal = index == components.lastIndex
                append("next=\"${'$'}current\"/").append(shellQuote(component)).append("\n")
                if (!isFinal || directory) {
                    append("if [ -e \"${'$'}next\" ] || [ -L \"${'$'}next\" ]; then [ ! -L \"${'$'}next\" ] && [ -d \"${'$'}next\" ] || exit 1; else mkdir \"${'$'}next\"; fi\n")
                } else {
                    append("if [ -e \"${'$'}next\" ] || [ -L \"${'$'}next\" ]; then [ ! -L \"${'$'}next\" ] && [ -f \"${'$'}next\" ] || exit 1; else : > \"${'$'}next\"; fi\n")
                }
                append("current=\"${'$'}next\"\n")
            }
        }
    }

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
        rootCommand("set -eu\ncd ${shellQuote(root.path)}\n" + guestTargetSnippet(target, directory))
        return file
    }

    private data class PlannedMount(
        val guestPath: String,
        val target: File,
        val directory: Boolean,
        val command: String,
        val readOnlySource: File? = null,
        val recursive: Boolean = false,
        val preCheck: String? = null,
    )

    fun prepare(config: ContainerConfig, onProgress: (String, Float?) -> Unit = { _, _ -> }): File {
        onProgress("检查容器引擎与运行身份", null)
        val validated = validateInternal(config)
        var root = validated.root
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
            return root
        }
        val mountOwnership = ownedMounts.getOrPut(config.id) {
            MountOwnership(requireNotNull(validated.namespace) { "无法识别 su 挂载命名空间" }, root)
        }.also { it.root = root }
        val owned = mountOwnership.mounts
        fun mountCommand(command: String): String = rootCommand(namespaceCheck(mountOwnership.namespace) + command)
        try {
            onProgress(if (config.hostRootAccess) "准备宿主机 Root 工具" else "检查宿主机 Root 工具", null)
            synchronizeHostExec(config, root, config.hostRootAccess, ::rootCommand)
            val planned = mutableListOf<PlannedMount>()
            fun plan(guestPath: String, directory: Boolean, command: (File) -> String, readOnlySource: File? = null, recursive: Boolean = false, preCheck: String? = null) {
                val target = File(root, guestPath.trimStart('/'))
                val normalized = target.toPath().toAbsolutePath().normalize()
                require(normalized.startsWith(root.toPath()) && normalized != root.toPath()) { "挂载目标越界：$guestPath" }
                planned += PlannedMount(guestPath, target, directory, command(target), readOnlySource, recursive, preCheck)
            }
            plan("/proc", true, { "mount -t proc proc ${shellQuote(it.path)}" })
            plan("/sys", true, { "mount -t sysfs sysfs ${shellQuote(it.path)}" })
            // /dev must be private before attaching devpts: Android may share the source tree.
            plan("/dev", true, { "mount -o bind /dev ${shellQuote(it.path)}" }, recursive = true)
            plan("/dev/pts", true, { "mount -t devpts devpts ${shellQuote(it.path)}" }, preCheck = "[ -d /dev/pts ]")
            if (config.hostRootAccess) {
                val source = sharedStorage(root)
                plan("/sdcard", true, { "mount -o rbind ${shellQuote(source.path)} ${shellQuote(it.path)}" }, recursive = true)
            }
            config.mounts.forEach { binding ->
                val source = File(binding.source).canonicalFile
                plan(binding.target, source.isDirectory, { "mount -o bind ${shellQuote(source.path)} ${shellQuote(it.path)}" }, source.takeUnless { binding.readWrite })
            }
            onProgress("挂载容器文件系统", null)
            val previouslyOwned = owned.toList()
            val previouslyOwnedTargets = previouslyOwned.map { it.target }.toSet()
            val batchScript = buildString {
                append("set -eu\ncd ").append(shellQuote(root.path)).append('\n')
                for (item in planned) {
                    if (item.target !in previouslyOwnedTargets) {
                        val quoted = shellQuote(item.target.path)
                        append("if mountpoint -q ").append(quoted).append("; then echo 'WAWLINK_MOUNT_OCCUPIED:挂载点已被其他程序占用' >&2; exit 124; fi\n")
                    }
                }
                planned.forEachIndexed { index, item ->
                    val quoted = shellQuote(item.target.path)
                    item.preCheck?.let { append(it).append('\n') }
                    append(guestTargetSnippet(item.guestPath, item.directory))
                    val mountBody = buildString {
                        if (item.recursive) {
                            append(item.command).append(" || exit ${'$'}?\n")
                            append(recursivePrivateCommand(item.target)).append('\n')
                        } else {
                            append(item.command).append('\n')
                            append("mount --make-private ").append(quoted).append(if (paths.isAndroid) " || true\n" else "\n")
                        }
                        if (item.readOnlySource != null) {
                            append("mount -o remount,bind,ro ").append(shellQuote(item.readOnlySource.path)).append(' ').append(quoted).append('\n')
                            val mountpoint = mountInfoPath(item.target.canonicalPath)
                            append("ro_ok=0; ro_tree=").append(shellQuote(mountpoint)).append('\n')
                            append("ro_info=${'$'}(if command -v grep >/dev/null 2>&1; then cat /proc/self/mountinfo | grep -F -- \"${'$'}ro_tree\" || true; else cat /proc/self/mountinfo; fi)\n")
                            append("while IFS=' ' read -r ro_id ro_parent ro_dev ro_root ro_point ro_opts ro_rest; do\n")
                            append("  if [ \"${'$'}ro_point\" = \"${'$'}ro_tree\" ]; then case \",${'$'}ro_opts,\" in *,ro,*) ro_ok=1; break;; esac; fi\n")
                            append("done <<WAWLINK_ROINFO\n${'$'}ro_info\nWAWLINK_ROINFO\n")
                            append("[ \"${'$'}ro_ok\" = 1 ] || { printf 'WAWLINK_RO_UNCONFIRMED:%s\\n' ").append(index).append(" >&2; exit 123; }\n")
                        }
                    }
                    if (item.target in previouslyOwnedTargets) {
                        append("if ! mountpoint -q ").append(quoted).append("; then\n").append(mountBody).append("fi\n")
                    } else {
                        append(mountBody)
                    }
                }
                append(planned.joinToString(" && ") { "mountpoint -q ${shellQuote(it.target.path)}" })
                append(" || { echo 'su 挂载命名空间不共享，无法安全运行 chroot' >&2; exit 125; }\n")
            }
            for (item in planned) {
                if (owned.none { it.target == item.target }) owned += OwnedMount(item.target, item.recursive)
            }
            try {
                mountCommand(batchScript)
            } catch (failure: Throwable) {
                val message = failure.message.orEmpty()
                if ("WAWLINK_MOUNT_OCCUPIED" in message) {
                    owned.clear()
                    owned.addAll(previouslyOwned)
                    throw failure
                }
                val roMatch = Regex("WAWLINK_RO_UNCONFIRMED:([0-9]+)").find(message)
                if (roMatch != null) {
                    val failedTarget = planned[roMatch.groupValues[1].toInt()].target
                    throw IllegalArgumentException("内核未确认只读绑定挂载：$failedTarget", failure)
                }
                throw failure
            }
            onProgress("准备容器登录权限", null)
            val user = loginIdentity(config, this::rootCommand, resolvedRoot = root)
            if (config.ownershipMigrationDeferred && ownership?.physical == ContainerEngineType.PROOT) {
                prepareMappedOwnership(config, root, loginHome(config, user))
            } else prepareChrootOwnership(config, root, user.uid, user.gid, loginHome(config, user), ::mountCommand, owned.map { it.target })
            return root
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

    private fun recursivePrivateCommand(target: File): String {
        val quoted = shellQuote(target.path)
        // Android Toybox's rprivate sets MS_SLAVE, not MS_PRIVATE.
        val isolate = if (paths.isAndroid) "${shellQuote(nativeBinary(ANDROID_CHROOT_HELPER))} rprivate $quoted"
        else "mount --make-rprivate $quoted"
        return """
            (
                $isolate || exit ${'$'}?
                tree=${shellQuote(mountInfoPath(target.path))}
                info=${'$'}(if command -v grep >/dev/null 2>&1; then cat /proc/self/mountinfo | grep -F -- "${'$'}tree" || true; else cat /proc/self/mountinfo; fi) || exit ${'$'}?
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
        val root = if (config.engine == ContainerEngineType.CHROOT) {
            val ownership = requireNotNull(ownedMounts[config.id]) { "chroot 尚未完成系统挂载" }
            require(ownership.mounts.isNotEmpty()) { "chroot 尚未完成系统挂载" }
            ownership.root
        } else {
            validateRoot(config)
        }
        val user = loginIdentity(config, rootRunner, resolvedRoot = root)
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
                        tries=${'$'}((tries + 1)); [ "${'$'}tries" -le 500 ] || exit 125
                        sleep 0.02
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
        OWNERSHIP_MIGRATION("属主迁移", 300),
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
