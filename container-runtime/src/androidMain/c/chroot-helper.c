#define _GNU_SOURCE
#include <dirent.h>
#include <errno.h>
#include <limits.h>
#include <stdio.h>
#include <string.h>
#include <sys/mount.h>
#include <unistd.h>

/* Only discovery runs in bulk. The caller pins and rechecks the matched PID before signaling. */
static int scan_roots(const char *root, const char *proc) {
    DIR *dir = opendir(proc);
    if (!dir) return -1;
    const int fd = dirfd(dir);
    const size_t length = strlen(root);
    int error = 0;
    for (;;) {
        errno = 0;
        const struct dirent *entry = readdir(dir);
        if (!entry) {
            error = errno;
            break;
        }
        const char *pid = entry->d_name;
        const size_t digits = strspn(pid, "0123456789");
        if (!digits || digits > 10 || pid[0] == '0' || pid[digits]) continue;
        char link[16], target[PATH_MAX];
        memcpy(link, pid, digits);
        memcpy(link + digits, "/root", sizeof("/root"));
        const ssize_t count = readlinkat(fd, link, target, sizeof(target));
        if (count < 0) {
            // No root for kernel threads or exited processes; unreadable hosts are not candidates.
            if (errno == ENOENT || errno == ESRCH || errno == EACCES || errno == EPERM) continue;
            error = errno;
            break;
        }
        if ((size_t)count == sizeof(target)) {
            error = ENAMETOOLONG;
            break;
        }
        if ((size_t)count >= length && !memcmp(target, root, length)
                && ((size_t)count == length || target[length] == '/')) {
            if (printf("./%s/root\n", pid) < 0) {
                error = errno;
                break;
            }
        }
    }
    if (closedir(dir) && !error) error = errno;
    if (error) {
        errno = error;
        return -1;
    }
    return puts("./self/root") == EOF || fflush(stdout) == EOF ? -1 : 0;
}

int main(int argc, char **argv) {
    if (argc >= 3 && argv[2][0] == '/' && argv[2][1]) {
        if (argc == 4 && !strcmp(argv[1], "scan")) {
            if (!scan_roots(argv[2], argv[3])) return 0;
            perror("scan /proc roots");
            return 1;
        }
        if (argc == 3 && !strcmp(argv[1], "rprivate")) {
            if (!mount(NULL, argv[2], NULL, MS_PRIVATE | MS_REC, NULL)) return 0;
            perror("mount MS_PRIVATE|MS_REC");
            return 1;
        }
    }
    fputs("usage: chroot-helper scan ROOT PROC | rprivate TARGET\n", stderr);
    return 2;
}
