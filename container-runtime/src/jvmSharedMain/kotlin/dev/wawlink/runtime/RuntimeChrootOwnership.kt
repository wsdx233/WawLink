package dev.wawlink.runtime

import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path

/** Real host identity is used only by mapped-engine access repair and legacy inference. */
internal object ChrootHostIdentity {
    private val status by lazy { File("/proc/self/status").readLines() }
    val uid: Int by lazy { effective("Uid:") }
    val gid: Int by lazy { effective("Gid:") }
    private fun effective(field: String): Int = status.first { it.startsWith(field) }
        .substringAfter(':').trim().split(Regex("\\s+"))[1].toInt()
}

/** Prepare target-owned managed directories offline; never traverse bindings. */
fun prepareContainerHostDirectory(
    config: ContainerConfig, directory: File,
    rootCommand: (String) -> String = ::runHostRootCommand,
) {
    if (RootfsAccess.requiresRoot(config)) RootfsHostFiles(config, rootCommand).prepareDirectory(directory)
    else {
        prepareMappedHostDirectory(config, directory)
        RootfsOwnership.recordHostWrite(config, directory)
    }
}

/** Finalize ownership after writing bytes. New writers should use the atomic offline host store. */
fun prepareContainerHostFile(
    config: ContainerConfig, file: File,
    rootCommand: (String) -> String = ::runHostRootCommand,
) {
    if (RootfsAccess.requiresRoot(config)) RootfsHostFiles(config, rootCommand).prepareFile(file)
    else {
        prepareMappedHostFile(config, file)
        RootfsOwnership.recordHostWrite(config, file)
    }
}

internal fun containerHostPath(config: ContainerConfig, requested: File): Pair<Path, Path> {
    val lexicalRoot = File(config.rootfsPath).absoluteFile.normalize().toPath()
    require(!Files.isSymbolicLink(lexicalRoot) && Files.isDirectory(lexicalRoot, NOFOLLOW_LINKS)) { "容器 Rootfs 无效" }
    val root = lexicalRoot.toRealPath()
    val path = requested.absoluteFile.normalize().toPath()
    val target = if (path.startsWith(lexicalRoot)) root.resolve(lexicalRoot.relativize(path)) else path
    require(target.startsWith(root) && target != root) { "容器管理路径越出 Rootfs" }
    val excluded = listOf("/dev", "/proc", "/sys", "/host-rootfs") + config.mounts.map { it.target }
    for (name in excluded) {
        val boundary = root.resolve(name.trimStart('/')).normalize()
        require(!target.startsWith(boundary)) { "容器管理路径不能位于宿主或系统挂载内：$requested" }
    }
    var current = root
    for (part in root.relativize(target)) {
        current = current.resolve(part)
        require(!Files.isSymbolicLink(current)) { "容器管理路径不能包含符号链接：$current" }
    }
    return root to target
}

internal val reservedContainerHomes = setOf("/", "/home", "/etc", "/usr", "/bin", "/sbin", "/lib", "/lib64", "/var", "/tmp", "/opt", "/run", "/boot")

internal fun prepareChrootOwnership(
    config: ContainerConfig, root: File, uid: String, gid: String, homeName: String,
    rootCommand: (String) -> String,
    knownMounts: List<File> = emptyList(),
) {
    require(File(homeName).toPath().normalize().toString() !in reservedContainerHomes) { "chroot HOME 不能使用系统目录根，拒绝接管其所有权" }
    val home = File(root, homeName.trimStart('/'))
    containerHostPath(config, home)
    val workspace = File(root, "workspace").takeUnless { candidate ->
        config.mounts.any { candidate.toPath().startsWith(root.toPath().resolve(it.target.trimStart('/'))) }
    }
    if (workspace != null) containerHostPath(config, workspace)
    val mounts = knownMounts.filter { it.toPath().startsWith(root.toPath()) }
    require(mounts.none { home.toPath().startsWith(it.toPath()) }) { "chroot HOME 不能位于已有挂载内" }
    val writableWorkspace = workspace?.takeUnless { candidate -> mounts.any { candidate.toPath().startsWith(it.toPath()) } }
    rootCommand(chrootOwnershipScript(root, home, writableWorkspace, uid, gid, mounts +
        listOf("dev", "proc", "sys", "host-rootfs").map { File(root, it) } +
        config.mounts.map { File(root, it.target.trimStart('/')).canonicalFile }))
}

/** Only managed roots and files: never walk HOME or project/dependency trees on startup. */
internal fun chrootOwnershipScript(
    root: File, home: File, workspace: File?, uid: String, gid: String,
    exclusions: List<File>,
): String {
    val boundaries = exclusions.distinct().joinToString("|") { shellQuote(it.path.trimEnd('/') + "/") + "*" }
    val worker = """
        set -eu
        root=${shellQuote(root.path)}
        home=${shellQuote(home.path)}
        workspace=${shellQuote(workspace?.path.orEmpty())}
        uid=${shellQuote(uid)}
        gid=${shellQuote(gid)}
        fail() { echo "${'$'}*" >&2; exit 1; }
        excluded() { ${if (boundaries.isEmpty()) "return 1" else "case \"\$1/\" in $boundaries) return 0;; *) return 1;; esac"}; }
        checked() {
            case "${'$'}1/" in "${'$'}root/"*) ;; *) fail 'chroot 权限路径越出 Rootfs';; esac
            excluded "${'$'}1" && fail "chroot 权限路径位于挂载内：${'$'}1"
            [ ! -L "${'$'}1" ] && [ "${'$'}(readlink -f "${'$'}1")" = "${'$'}1" ] || fail "chroot 权限路径无效：${'$'}1"
        }
        repair() (
            location=${'$'}1
            [ -e "${'$'}location" ] || exit 0
            [ ! -L "${'$'}location" ] || exit 0
            excluded "${'$'}location" && exit 0
            if [ -d "${'$'}location" ]; then
                kind=directory
            elif [ -f "${'$'}location" ]; then
                kind=file
            else
                exit 0
            fi
            set -- ${'$'}(stat -c '%h %u %g %a' "${'$'}location")
            links=${'$'}1; owner=${'$'}2; group=${'$'}3; mode=${'$'}4
            [ "${'$'}kind" != file ] || [ "${'$'}links" = 1 ] || exit 0
            if [ "${'$'}owner" != "${'$'}uid" ] || [ "${'$'}group" != "${'$'}gid" ]; then
                checked "${'$'}location"
                chown -h "${'$'}uid:${'$'}gid" "${'$'}location"
                chmod "${'$'}mode" "${'$'}location"
            fi
        )
        repair_tree() (
            location=${'$'}1
            [ ! -L "${'$'}location" ] && [ -d "${'$'}location" ] || exit 0
            excluded "${'$'}location" && exit 0
            repair "${'$'}location"
            for entry in "${'$'}location"/* "${'$'}location"/.[!.]* "${'$'}location"/..?*; do
                [ -e "${'$'}entry" ] || [ -L "${'$'}entry" ] || continue
                [ ! -L "${'$'}entry" ] || continue
                excluded "${'$'}entry" && continue
                name=${'$'}{entry##*/}
                case "${'$'}name" in node_modules|.git|.bun|.cache|.venv) continue;; esac
                if [ -d "${'$'}entry" ]; then
                    repair_tree "${'$'}entry"
                elif [ -f "${'$'}entry" ]; then
                    repair "${'$'}entry"
                fi
            done
        )
        ensure_root() (
            location=${'$'}1
            if [ -d "${'$'}location" ] && [ ! -L "${'$'}location" ]; then checked "${'$'}location"; exit 0; fi
            parent=${'$'}{location%/*}
            [ "${'$'}parent" = "${'$'}root" ] || ensure_root "${'$'}parent"
            checked "${'$'}parent"
            [ ! -L "${'$'}location" ] || fail 'chroot HOME/工作区不能是符号链接'
            created=0
            if [ ! -e "${'$'}location" ]; then
                umask 077
                if error=${'$'}(mkdir "${'$'}location" 2>&1); then created=1
                elif [ ! -L "${'$'}location" ] && [ -d "${'$'}location" ]; then :
                else fail "${'$'}error"; fi
            fi
            checked "${'$'}location"
            [ -d "${'$'}location" ] || fail 'chroot HOME/工作区不是目录'
            if [ "${'$'}created" = 1 ]; then
                case "${'$'}location/" in
                    "${'$'}home/"*) chown -h "${'$'}uid:${'$'}gid" "${'$'}location"; chmod 700 "${'$'}location";;
                    *) if [ -n "${'$'}workspace" ] && [ "${'$'}location" = "${'$'}workspace" ]; then
                        chown -h "${'$'}uid:${'$'}gid" "${'$'}location"; chmod 700 "${'$'}location"
                       else chown -h 0:0 "${'$'}location"; chmod 755 "${'$'}location"; fi;;
                esac
            fi
        )
    """.trimIndent()
    return worker + "\n" + """
        ensure_root "${'$'}home"
        repair "${'$'}home"
        ensure_root "${'$'}home/.wawlink"
        repair "${'$'}home/.wawlink"
        ensure_root "${'$'}home/.omp"
        repair "${'$'}home/.omp"
        ensure_root "${'$'}home/.omp/agent"
        repair "${'$'}home/.omp/agent"
        for dir in bin feature-debug features; do
            repair "${'$'}home/.wawlink/${'$'}dir"
        done
        repair "${'$'}home/.wawlink/container.json"
        repair "${'$'}home/.wawlink/feature-cards.json"
        repair "${'$'}home/.wawlink/bin/wawlink-feature"
        for file in owner installation.json endpoint.json; do
            repair "${'$'}home/.wawlink/feature-debug/${'$'}file"
        done
        for dir in skills wawlink sessions rules prompts agents advisors; do
            repair "${'$'}home/.omp/agent/${'$'}dir"
        done
        for entry in "${'$'}home/.omp/agent"/* "${'$'}home/.omp/agent"/.[!.]* "${'$'}home/.omp/agent"/..?*; do
            if [ ! -L "${'$'}entry" ] && [ -f "${'$'}entry" ]; then
                repair "${'$'}entry"
            fi
        done
        for tree in "${'$'}home/.omp/agent/wawlink/sessions" "${'$'}home/.omp/agent/wawlink/management" "${'$'}home/.omp/agent/sessions"; do
            repair_tree "${'$'}tree"
        done
        repair "${'$'}home/.omp/agent/skills/wawlink-functions"
        repair "${'$'}home/.omp/agent/skills/wawlink-functions/SKILL.md"
        repair "${'$'}home/.omp/agent/skills/wawlink-functions/.wawlink-builtin.sha256"
        if [ -n "${'$'}workspace" ]; then
            ensure_root "${'$'}workspace"
            repair "${'$'}workspace"
        fi
    """.trimIndent()
}
