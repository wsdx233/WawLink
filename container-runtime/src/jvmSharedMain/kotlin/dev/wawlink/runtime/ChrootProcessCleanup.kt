package dev.wawlink.runtime

import java.io.File

internal const val CHROOT_CLEANUP_MARKER = "# wawlink-chroot-process-cleanup"

/** Stop-time safety net for double-forked/reparented guests. Probe only /proc/PID/root in bulk. */
internal object ChrootProcessCleanup {
    fun script(root: File, procRoot: File = File("/proc"), termPolls: Int = 30, killPolls: Int = 20, androidHelper: String? = null): String {
        require(root.isAbsolute && root.path != "/" && '\u0000' !in root.path)
        require(procRoot.isAbsolute && '\u0000' !in procRoot.path)
        require(termPolls in 1..100 && killPolls in 1..100)
        val rootPath = root.path.trimEnd('/')
        val discover = if (androidHelper != null) {
            "${shellQuote(androidHelper)} scan \"\$root\" \"\$proc\""
        } else {
            val pattern = buildString(rootPath.length) {
                for (char in rootPath) {
                    if (char in "\\[*?") append('\\')
                    append(char)
                }
            }
            """
                cd "${'$'}proc" || exit 2
                set +f
                find ./[0-9]*/root ./self/root -maxdepth 0 \( -path ./self/root -o -lname ${shellQuote(pattern)} -o -lname ${shellQuote("$pattern/*")} \) -print 2>/dev/null
            """.trimIndent()
        }
        return """
            $CHROOT_CLEANUP_MARKER
            set -eu
            set -f
            export LC_ALL=C
            root=${shellQuote(rootPath)}
            proc=${shellQuote(procRoot.path)}
            fail() { printf '%s\n' "无法安全回收 chroot 进程：${'$'}*" >&2; exit 1; }
            [ -r "${'$'}proc/self/stat" ] && [ -r "${'$'}proc" ] && [ -x "${'$'}proc" ] || fail 'Root /proc 不可读取'
            read_stat() {
                row=${'$'}(cat "${'$'}proc/${'$'}pid/stat" 2>/dev/null) || {
                    [ ! -d "${'$'}proc/${'$'}pid" ] && return 1
                    fail "stat 不可读取 PID ${'$'}pid"
                }
                if [ -z "${'$'}row" ]; then
                    [ ! -d "${'$'}proc/${'$'}pid" ] && return 1
                    fail "stat 为空 PID ${'$'}pid"
                fi
                case "${'$'}row" in "${'$'}pid ("*) ;; *) fail "stat PID 无效 ${'$'}pid" ;; esac
                rest=${'$'}{row##*) }
                set -- ${'$'}rest
                [ "${'$'}#" -ge 20 ] || fail "stat 格式无效 PID ${'$'}pid"
                state=${'$'}1
                shift 19
                start=${'$'}1
                case "${'$'}start" in ''|*[!0-9]*) fail "stat starttime 无效 PID ${'$'}pid" ;; esac
                [ "${'$'}state" != Z ] && [ "${'$'}state" != X ] || return 1
            }
            read_root() {
                # A sentinel preserves literal trailing newlines through command substitution.
                actual=${'$'}(readlink "${'$'}proc/${'$'}pid/root" 2>/dev/null && printf '.') || return 2
                actual=${'$'}{actual%.}
                # readlink appends exactly one newline; do not strip path whitespace/backslashes.
                actual=${'$'}{actual%?}
                case "${'$'}actual" in "${'$'}root"|"${'$'}root"/*) return 0 ;; *) return 1 ;; esac
            }
            scan() {
                candidates=''
                last=''
                # Desktop find can exit 1 for a vanished PID. A trailing self/root proves it finished.
                rows=${'$'}($discover) || [ "${'$'}?" = 1 ] || fail '批量扫描 /proc 失败'
                for entry in ${'$'}rows; do
                    last=${'$'}entry
                    pid=${'$'}{entry#./}; pid=${'$'}{pid%/root}
                    case "${'$'}pid" in *[!0-9]*|0*|'') continue ;; esac
                    # Only root matches need PID/starttime checks; never signal from the scan alone.
                    read_stat || continue
                    identity="${'$'}pid:${'$'}start"
                    matches || continue
                    candidates="${'$'}candidates ${'$'}pid:${'$'}start"
                done
                [ "${'$'}last" = ./self/root ] || fail '批量扫描 /proc 未完成'
            }
            matches() {
                pid=${'$'}{identity%%:*}
                expected=${'$'}{identity#*:}
                read_stat || return 1
                [ "${'$'}start" = "${'$'}expected" ] || return 1
                root_status=0
                read_root || root_status=${'$'}?
                if [ "${'$'}root_status" = 2 ]; then
                    read_stat || return 1
                    [ "${'$'}start" = "${'$'}expected" ] || return 1
                    fail "root 不可读取（Root/SELinux）PID ${'$'}pid"
                fi
                [ "${'$'}root_status" = 0 ] || return 1
                read_stat || return 1
                [ "${'$'}start" = "${'$'}expected" ] || return 1
            }
            signal_all() {
                for identity in ${'$'}candidates; do
                    matches || continue
                    if ! msg=${'$'}(kill -"${'$'}signal" "${'$'}pid" 2>&1); then
                        case "${'$'}msg" in
                            *'No such process'*) continue ;;
                            *'Operation not permitted'*) errno='EPERM(1)' ;;
                            *'Permission denied'*) errno='EACCES(13)' ;;
                            *'Invalid argument'*) errno='EINVAL(22)' ;;
                            *) errno='unavailable' ;;
                        esac
                        fail "PID ${'$'}pid signal=${'$'}signal errno=${'$'}errno"
                    fi
                done
            }
            wait_all() {
                remaining=${'$'}1
                while :; do
                    live=''
                    for identity in ${'$'}candidates; do
                        matches && live="${'$'}live ${'$'}identity"
                    done
                    candidates=${'$'}live
                    [ -n "${'$'}candidates" ] || return 0
                    [ "${'$'}remaining" -gt 0 ] || return 1
                    sleep 0.1
                    remaining=${'$'}((remaining - 1))
                done
            }
            # A guest may fork during TERM; rescan only at phase boundaries. Persistent
            # forking or inaccessible identities fail closed and leave mounts retryable.
            round=0
            while [ "${'$'}round" -lt 3 ]; do
                scan
                [ -n "${'$'}candidates" ] || exit 0
                signal=TERM; signal_all
                wait_all $termPolls || true
                signal=KILL; signal_all
                wait_all $killPolls || fail "KILL 后进程仍未退出 ${'$'}candidates"
                round=${'$'}((round + 1))
            done
            scan
            [ -z "${'$'}candidates" ] || fail "仍有新生进程 ${'$'}candidates"
        """.trimIndent()
    }
}
