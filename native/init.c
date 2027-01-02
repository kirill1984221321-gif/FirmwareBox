/* init for the 2.3 guest: real init.rc / default.prop / build.prop, virtual users, property area.
 * usage: init ROOT ENGINE service...   (GPL-2.0-or-later) */
#define _GNU_SOURCE
#include <ctype.h>
#include <dirent.h>
#include <errno.h>
#include <fcntl.h>
#include <poll.h>
#include <signal.h>
#include <linux/futex.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>
#include <sys/mman.h>
#include <sys/mount.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/syscall.h>
#include <sys/un.h>
#include <sys/wait.h>
#include <time.h>
struct info { char name[32]; volatile uint32_t serial; char value[92]; };
struct area { volatile uint32_t count, serial; uint32_t magic, version, reserved[4], toc[247]; };
struct action { char trigger[256]; char *argv[32][24]; int argc[32], ncmd, queued; };
static struct action Actions[128]; static int nactions;
static struct area *A; static int area_fd; static const char *root, *engine;
static struct svc { char name[32], class[32], *argv[24], *sock[4], *env[8]; int argc, nsock, nenv, uid, gid, started, pid, oneshot, disabled, stopping, critical, restart_delay; time_t restart_at; char groups[128]; } S[64]; static int ns;
static char imported[32][256]; static int nimported, rc_depth;
static char fired_events[32][64]; static int nfired_events;
static void queue_property(const char *key, const char *value);
static void start(const char *name);
static void stop(const char *name);
static void setprop(const char *key, const char *value);
static void class_start(const char *name) {
    for (int i = 0; i < ns; i++)
        if (!strcmp(S[i].class, name) && !S[i].disabled) start(S[i].name);
}
static void class_stop(const char *name) {
    for (int i = 0; i < ns; i++) if (!strcmp(S[i].class, name)) stop(S[i].name);
}
static void class_reset(const char *name) {
    for (int i = 0; i < ns; i++) if (!strcmp(S[i].class, name)) {
        S[i].restart_at = 0;
        if (S[i].pid <= 0) { S[i].started = 0; char key[64]; snprintf(key, sizeof key, "init.svc.%s", S[i].name); setprop(key, "stopped"); }
    }
}
static void queue_event(const char *name);
static void run_actions(void);

static void setprop(const char *k, const char *v) {
    if (strlen(k) >= 32 || strlen(v) >= 92) return;
    struct info *p = (void *)((char *)A + 1024); uint32_t i;
    for (i = 0; i < A->count; i++) if (!strcmp(p[i].name, k)) break;
    if (i == 247 || (i < A->count && !strncmp(k, "ro.", 3))) return;   /* ro.* is write-once */
    strcpy(p[i].name, k); strcpy(p[i].value, v); p[i].serial = strlen(v) << 24 | ((p[i].serial + 2) & 0xffffff);
    if (i == A->count) { A->toc[i] = strlen(k) << 24 | (1024 + i * sizeof *p); A->count++; }
    A->serial++; syscall(SYS_futex, &A->serial, FUTEX_WAKE, 1000, 0, 0, 0);
    queue_property(k, v);
}
static int aid(const char *n) {
    static const struct { const char *n; int id; } t[] = { {"root",0},{"system",1000},{"radio",1001},{"bluetooth",1002},{"graphics",1003},{"input",1004},
        {"audio",1005},{"camera",1006},{"log",1007},{"compass",1008},{"mount",1009},{"wifi",1010},{"adb",1011},{"install",1012},{"media",1013},{"dhcp",1014},
        {"sdcard_rw",1015},{"vpn",1016},{"keystore",1017},{"shell",2000},{"cache",2001},{"diag",2002},{"net_bt_admin",3001},{"net_bt",3002},{"inet",3003},
        {"net_raw",3004},{"net_admin",3005},{"misc",9998},{"nobody",9999} };
    for (unsigned i = 0; i < sizeof t / sizeof *t; i++) if (!strcmp(n, t[i].n)) return t[i].id;
    return atoi(n);
}
static FILE *guest_file(const char *rel) { char p[1024]; snprintf(p, sizeof p, "%s/%s", root, rel); return fopen(p, "r"); }
static int write_all(int fd, const void *data, size_t len) {
    const char *p = data;
    while (len) {
        ssize_t n = write(fd, p, len);
        if (n < 0 && errno == EINTR) continue;
        if (n <= 0) return -1;
        p += n; len -= (size_t)n;
    }
    return 0;
}
static void props(const char *rel) {
    FILE *f = guest_file(rel); char l[512];
    while (f && fgets(l, sizeof l, f)) { l[strcspn(l, "\r\n")] = 0; char *e = strchr(l, '='); if (l[0] != '#' && e) { *e = 0; setprop(l, e + 1); } }
    if (f) fclose(f);
}
static int split_words(char *line, char **words, int max) {
    char *r = line, *w = line; int n = 0;
    while (*r) {
        while (*r && isspace((unsigned char)*r)) r++;
        if (!*r || *r == '#') break;
        if (n == max) break;
        words[n++] = w;
        int quote = 0, escaped = 0;
        while (*r) {
            char c = *r++;
            if (escaped) { *w++ = c; escaped = 0; continue; }
            if (c == '\\' && quote != '\'') { escaped = 1; continue; }
            if (quote) { if (c == quote) quote = 0; else *w++ = c; continue; }
            if (c == '\'' || c == '"') { quote = c; continue; }
            if (c == '#') { r--; break; }
            if (isspace((unsigned char)c)) break;
            *w++ = c;
        }
        if (escaped) *w++ = '\\';
        if (quote) fprintf(stderr, "init: unterminated quote in rc line\\n");
        *w++ = 0;
        if (*r == '#') break;
    }
    return n;
}
static void rc(const char *rel) {
    if (rc_depth >= 8 || nimported >= 32) { fprintf(stderr, "init: import depth/limit exceeded: %s\\n", rel); return; }
    for (int i = 0; i < nimported; i++) if (!strcmp(imported[i], rel)) return;
    snprintf(imported[nimported++], sizeof imported[0], "%s", rel);
    rc_depth++;
    FILE *f = guest_file(rel); char line[1024]; struct svc *svc = 0; struct action *action = 0;
    if (!f) { rc_depth--; return; }
    while (fgets(line, sizeof line, f)) {
        char raw[sizeof line]; memcpy(raw, line, sizeof raw);
        char *w[32]; int n = split_words(line, w, 31);
        if (!n) continue;
        if (!strcmp(w[0], "import") && n == 2) {
            const char *path = w[1][0] == '/' ? w[1] + 1 : w[1];
            rc(path); svc = 0; action = 0; continue;
        }
        if (!strcmp(w[0], "on") && n > 1) {
            svc = 0;
            if (nactions < 128) {
                action = &Actions[nactions++]; memset(action, 0, sizeof *action);
                char *trigger = raw + 2; while (*trigger && isspace((unsigned char)*trigger)) trigger++;
                trigger[strcspn(trigger, "\\r\\n")] = 0;
                snprintf(action->trigger, sizeof action->trigger, "%s", trigger);
            } else action = 0;
            continue;
        }
        if (!strcmp(w[0], "service") && n > 2) {
            svc = 0; action = 0;
            if (ns == 64) { fprintf(stderr, "init: service table full at %s\\n", w[1]); continue; }
            svc = &S[ns++]; memset(svc, 0, sizeof *svc); svc->uid = svc->gid = 0;
            snprintf(svc->name, sizeof svc->name, "%s", w[1]);
            snprintf(svc->class, sizeof svc->class, "default");
            for (int i = 2; i < n && svc->argc < 23; i++) svc->argv[svc->argc++] = strdup(w[i]);
            continue;
        }
        if (svc) {
            if (!strcmp(w[0], "user") && n > 1) svc->uid = aid(w[1]);
            else if (!strcmp(w[0], "group") && n > 1) {
                svc->gid = aid(w[1]);
                for (int i = 2; i < n && strlen(svc->groups) < sizeof svc->groups - 16; i++)
                    snprintf(svc->groups + strlen(svc->groups), sizeof svc->groups - strlen(svc->groups), "%s%d", i > 2 ? "," : "", aid(w[i]));
            } else if (!strcmp(w[0], "socket") && n > 1 && svc->nsock < 4) svc->sock[svc->nsock++] = strdup(w[1]);
            else if (!strcmp(w[0], "setenv") && n > 2 && svc->nenv < 8) {
                char *entry = 0; if (asprintf(&entry, "%s=%s", w[1], w[2]) >= 0) svc->env[svc->nenv++] = entry;
            } else if (!strcmp(w[0], "class") && n > 1) snprintf(svc->class, sizeof svc->class, "%s", w[1]);
            else if (!strcmp(w[0], "oneshot")) svc->oneshot = 1;
            else if (!strcmp(w[0], "disabled")) svc->disabled = 1;
            else if (!strcmp(w[0], "critical")) svc->critical = 1;
            else if (!strcmp(w[0], "restart_period") && n > 1) {
                int delay = atoi(w[1]); if (delay > 0 && delay <= 3600) svc->restart_delay = delay;
            } else if (!strcmp(w[0], "seclabel") || !strcmp(w[0], "capabilities") ||
                     !strcmp(w[0], "priority") || !strcmp(w[0], "ioprio") ||
                     !strcmp(w[0], "oom_score_adjust")) {
                fprintf(stderr, "init: service option %s parsed but host credential enforcement is virtualized\\n", w[0]);
            } else fprintf(stderr, "init: unknown service option %s for %s\\n", w[0], svc->name);
            continue;
        }
        if (action && action->ncmd < 32) {
            int ci = action->ncmd, argc = 0;
            for (int i = 0; i < n && argc < 24; i++) action->argv[ci][argc++] = strdup(w[i]);
            action->argc[ci] = argc; action->ncmd++;
        }
    }
    fclose(f); rc_depth--;
}
static int listen_at(const char *name) {
    struct sockaddr_un a = { .sun_family = AF_UNIX }; snprintf(a.sun_path, sizeof a.sun_path, "%s/dev/socket/%s", root, name); unlink(a.sun_path);
    int fd = socket(AF_UNIX, SOCK_STREAM, 0);
    if (fd < 0) { perror("init: socket"); return -1; }
    if (bind(fd, (void *)&a, sizeof a) || listen(fd, 16)) { perror(name); close(fd); return -1; }
    return fd;
}
static void stop(const char *name);
static void start(const char *name) {
    struct svc *s = 0;
    for (int i = 0; i < ns; i++) if (!strcmp(S[i].name, name)) s = &S[i];
    if (!s) {
        if (ns == 64) return;
        s = &S[ns++]; snprintf(s->name, sizeof s->name, "%s", name);
        if (asprintf(&s->argv[s->argc++], "/system/bin/%s", name) < 0) { s->argc = 0; return; }
    }
    if (s->started || s->pid > 0) return;
    s->restart_at = 0; s->stopping = 0;
    pid_t child = fork();
    if (child < 0) { perror("init: fork"); return; }
    s->started = 1;
    s->pid = child;
    { char key[64]; snprintf(key, sizeof key, "init.svc.%s", s->name); setprop(key, "running"); }
    fprintf(stderr, "init: start %s uid=%d gid=%d sockets=%d\n", name, s->uid, s->gid, s->nsock);
    if (child > 0) return;
    s->pid = 0;
    const char *traced = getenv("INIT_STRACE");   /* diagnostics: guest syscall trace of one service and its children */
    if (traced && !strcmp(traced, name)) setenv("QEMU_STRACE", "1", 1);
    char v[1200], k[96], *av[32]; int n = 0;
    for (int i = 0; i < s->nsock; i++) {
        int fd = listen_at(s->sock[i]);
        if (fd < 0) _exit(126);
        snprintf(k, sizeof k, "ANDROID_SOCKET_%s", s->sock[i]); snprintf(v, sizeof v, "%d", fd); setenv(k, v, 1);
    }
    for (int i = 0; i < s->nenv; i++) putenv(s->env[i]);
    sprintf(v, "%d", s->uid); setenv("GUEST_UID", v, 1); sprintf(v, "%d", s->gid); setenv("GUEST_GID", v, 1);
    setenv("GUEST_GROUPS", s->groups, 1); setenv("GUEST_FWINIT", "1", 1);
    sprintf(v, "%d,%d", area_fd, 32768); setenv("ANDROID_PROPERTY_WORKSPACE", v, 1);
    snprintf(v, sizeof v, "%s/%s.log", root, name);
    int log = open(v, O_WRONLY | O_CREAT | O_TRUNC, 0600);
    if (log >= 0) { dup2(log, 1); dup2(log, 2); if (log > 2) close(log); }
    snprintf(v, sizeof v, "%s/binder-%s.log", root, name);
    setenv("GUEST_BINDER_LOG", v, 1);
    av[n++] = (char *)engine; av[n++] = "-L"; av[n++] = (char *)root;
    if (asprintf(&av[n++], "%s%s", root, s->argv[0]) < 0) _exit(126);
    for (int i = 1; i < s->argc; i++) av[n++] = s->argv[i];
    av[n] = 0; execv(engine, av); perror("exec"); _exit(127);
}
static void stop(const char *name) {
    for (int i = 0; i < ns; i++) if (!strcmp(S[i].name, name)) {
        struct svc *s = &S[i]; char key[64];
        snprintf(key, sizeof key, "init.svc.%s", s->name);
        if (s->pid > 0) { s->stopping = 1; setprop(key, "stopping"); kill(s->pid, SIGTERM); }
        else { s->started = 0; setprop(key, "stopped"); }
        return;
    }
}
static int event_seen(const char *name) {
    for (int i = 0; i < nfired_events; i++) if (!strcmp(fired_events[i], name)) return 1;
    return 0;
}
static int trigger_matches(const char *expr) {
    char copy[256]; snprintf(copy, sizeof copy, "%s", expr);
    char *save = 0;
    for (char *part = strtok_r(copy, "&", &save); part; part = strtok_r(0, "&", &save)) {
        while (*part == ' ') part++;
        char *end = part + strlen(part); while (end > part && end[-1] == ' ') *--end = 0;
        if (!*part) continue;
        if (!strncmp(part, "property:", 9)) {
            char *eq = strchr(part + 9, '='); if (!eq) return 0;
            *eq++ = 0;
            struct info *p = (void *)((char *)A + 1024); int match = 0;
            for (uint32_t i = 0; i < A->count; i++)
                if (!strcmp(p[i].name, part + 9) && !strcmp(p[i].value, eq)) { match = 1; break; }
            if (!match) return 0;
        } else if (!event_seen(part)) return 0;
    }
    return 1;
}
static void queue_event(const char *name) {
    if (!event_seen(name) && nfired_events < 32) snprintf(fired_events[nfired_events++], 64, "%s", name);
    for (int i = 0; i < nactions; i++) if (trigger_matches(Actions[i].trigger)) Actions[i].queued = 1;
}
static void queue_property(const char *key, const char *value) {
    (void)key; (void)value;
    for (int i = 0; i < nactions; i++) if (trigger_matches(Actions[i].trigger)) Actions[i].queued = 1;
}
static int guest_path(const char *in, char *out, size_t size) {
    if (!in || in[0] != '/' || strstr(in, "/../") || !strcmp(in, "/..") ||
        (strlen(in) >= 3 && !strcmp(in + strlen(in) - 3, "/.."))) return -1;
    int n = snprintf(out, size, "%s%s", root, in);
    return n < 0 || (size_t)n >= size ? -1 : 0;
}
static void action_exec(char **v, int n) {
    if (n < 2 || n > 28) return;
    char path[1024]; if (guest_path(v[1], path, sizeof path)) { fprintf(stderr, "init: invalid exec path %s\\n", v[1]); return; }
    pid_t p = fork();
    if (p < 0) { perror("init: exec fork"); return; }
    if (!p) {
        char *av[32]; int k = 0;
        av[k++] = (char *)engine; av[k++] = "-L"; av[k++] = (char *)root; av[k++] = path;
        for (int i = 2; i < n && k < 31; i++) av[k++] = v[i];
        av[k] = 0; execv(engine, av); _exit(127);
    }
    int status; while (waitpid(p, &status, 0) < 0 && errno == EINTR) {}
}
static void run_actions(void) {
    for (int i = 0; i < nactions; i++) {
        struct action *a = &Actions[i];
        if (!a->queued) continue;
        a->queued = 0;
        for (int c = 0; c < a->ncmd; c++) {
            char **v = a->argv[c]; int n = a->argc[c]; char path[1024];
            if (!n) continue;
            if (!strcmp(v[0], "setprop") && n >= 3) setprop(v[1], v[2]);
            else if (!strcmp(v[0], "start") && n >= 2) start(v[1]);
            else if (!strcmp(v[0], "stop") && n >= 2) stop(v[1]);
            else if (!strcmp(v[0], "class_start") && n >= 2) class_start(v[1]);
            else if (!strcmp(v[0], "class_stop") && n >= 2) class_stop(v[1]);
            else if (!strcmp(v[0], "class_reset") && n >= 2) class_reset(v[1]);
            else if (!strcmp(v[0], "class_restart") && n >= 2) { class_stop(v[1]); class_start(v[1]); }
            else if (!strcmp(v[0], "trigger") && n >= 2) queue_event(v[1]);
            else if (!strcmp(v[0], "export") && n >= 3) setenv(v[1], v[2], 1);
            else if (!strcmp(v[0], "mkdir") && n >= 2 && !guest_path(v[1], path, sizeof path)) {
                mode_t mode = n > 2 ? (mode_t)strtol(v[2], 0, 8) : 0755;
                if (mkdir(path, mode) && errno != EEXIST) fprintf(stderr, "init: mkdir %s: %s\\n", path, strerror(errno));
                if (n > 3) chown(path, aid(v[3]), n > 4 ? aid(v[4]) : (gid_t)-1);
            } else if (!strcmp(v[0], "write") && n >= 3 && !guest_path(v[1], path, sizeof path)) {
                int fd = open(path, O_WRONLY | O_CREAT | O_TRUNC | O_CLOEXEC, 0644);
                if (fd < 0) fprintf(stderr, "init: write %s: %s\\n", path, strerror(errno));
                else { if (write_all(fd, v[2], strlen(v[2])) < 0) fprintf(stderr, "init: write %s failed: %s\\n", path, strerror(errno)); close(fd); }
            } else if (!strcmp(v[0], "chmod") && n >= 3 && !guest_path(v[2], path, sizeof path)) {
                if (chmod(path, (mode_t)strtol(v[1], 0, 8))) fprintf(stderr, "init: chmod %s: %s\\n", path, strerror(errno));
            } else if ((!strcmp(v[0], "chown") || !strcmp(v[0], "chgrp")) && n >= 3 && !guest_path(v[2], path, sizeof path)) {
                char *sep = strchr(v[1], ':'); int uid = -1, gid = -1;
                if (!strcmp(v[0], "chgrp")) gid = aid(v[1]);
                else if (sep) { *sep++ = 0; uid = aid(v[1]); gid = aid(sep); }
                else uid = aid(v[1]);
                if (chown(path, uid < 0 ? (uid_t)-1 : (uid_t)uid, gid < 0 ? (gid_t)-1 : (gid_t)gid))
                    fprintf(stderr, "init: %s %s: %s\\n", v[0], path, strerror(errno));
            } else if (!strcmp(v[0], "symlink") && n >= 3 && !guest_path(v[2], path, sizeof path)) {
                unlink(path); if (symlink(v[1], path)) fprintf(stderr, "init: symlink %s: %s\\n", path, strerror(errno));
            } else if (!strcmp(v[0], "rm") && n >= 2 && !guest_path(v[1], path, sizeof path)) {
                if (unlink(path) && errno != ENOENT) fprintf(stderr, "init: rm %s: %s\\n", path, strerror(errno));
            } else if (!strcmp(v[0], "rmdir") && n >= 2 && !guest_path(v[1], path, sizeof path)) {
                if (rmdir(path) && errno != ENOENT) fprintf(stderr, "init: rmdir %s: %s\\n", path, strerror(errno));
            } else if (!strcmp(v[0], "wait") && n >= 2 && !guest_path(v[1], path, sizeof path)) {
                int timeout = n > 2 ? atoi(v[2]) : 5; time_t end = time(0) + (timeout > 0 ? timeout : 5);
                while (access(path, F_OK) && time(0) < end) usleep(50000);
                if (access(path, F_OK)) fprintf(stderr, "init: wait timed out: %s\\n", path);
            } else if (!strcmp(v[0], "exec")) action_exec(v, n);
            else if (!strcmp(v[0], "mount") && n >= 4 && !guest_path(v[3], path, sizeof path)) {
                unsigned long flags = 0; char opts[256] = {0};
                for (int j = 4; j < n; j++) {
                    if (!strcmp(v[j], "ro")) flags |= MS_RDONLY;
                    else if (!strcmp(v[j], "rw")) flags &= ~MS_RDONLY;
                    else if (!strcmp(v[j], "nosuid")) flags |= MS_NOSUID;
                    else if (!strcmp(v[j], "nodev")) flags |= MS_NODEV;
                    else if (!strcmp(v[j], "noexec")) flags |= MS_NOEXEC;
                    else if (!strcmp(v[j], "remount")) flags |= MS_REMOUNT;
                    else if (!strcmp(v[j], "bind")) flags |= MS_BIND;
                    else { if (*opts) strncat(opts, ",", sizeof opts - strlen(opts) - 1); strncat(opts, v[j], sizeof opts - strlen(opts) - 1); }
                }
                if (mount(v[2], path, v[1], flags, *opts ? opts : 0))
                    fprintf(stderr, "init: mount %s on %s: %s\\n", v[1], path, strerror(errno));
            } else if (!strcmp(v[0], "umount") && n >= 2 && !guest_path(v[1], path, sizeof path)) {
                if (umount(path) && errno != EINVAL && errno != ENOENT) fprintf(stderr, "init: umount %s: %s\\n", path, strerror(errno));
            } else if (!strcmp(v[0], "hostname") && n >= 2) setprop("init.hostname", v[1]);
            else if (!strcmp(v[0], "domainname") && n >= 2) setprop("init.domainname", v[1]);
            else if (!strcmp(v[0], "loglevel") && n >= 2) setprop("init.loglevel", v[1]);
            else fprintf(stderr, "init: unsupported/invalid rc command '%s' in trigger '%s'\\n", v[0], a->trigger);
        }
    }
}
static void virtual_battery(void) {
    static const char *files[][2] = { {"ac/type","Mains"}, {"ac/online","1"}, {"usb/type","USB"}, {"usb/online","0"},
        {"battery/type","Battery"}, {"battery/present","1"}, {"battery/capacity","90"}, {"battery/status","Charging"},
        {"battery/health","Good"}, {"battery/technology","Li-ion"}, {"battery/batt_vol","4200"}, {"battery/voltage_now","4200000"},
        {"battery/batt_temp","250"}, {"battery/temp","250"} };
    static const char *dirs[] = { "sys", "sys/class", "sys/class/power_supply", "sys/class/power_supply/ac",
        "sys/class/power_supply/usb", "sys/class/power_supply/battery" };
    char p[1024];
    for (unsigned i = 0; i < sizeof dirs / sizeof *dirs; i++) { snprintf(p, sizeof p, "%s/%s", root, dirs[i]); mkdir(p, 0755); }
    for (unsigned i = 0; i < sizeof files / sizeof *files; i++) {
        snprintf(p, sizeof p, "%s/sys/class/power_supply/%s", root, files[i][0]);
        FILE *f = fopen(p, "w"); if (f) { fprintf(f, "%s\n", files[i][1]); fclose(f); }
    }
}
/* processes running under the engine: Android 12 kills app child processes above a device-wide limit */
static int guests(void) {
    DIR *d = opendir("/proc"); struct dirent *e; int n = 0;
    while (d && (e = readdir(d))) {
        char p[300], c[256] = {0};
        if (!isdigit((unsigned char)e->d_name[0])) continue;
        snprintf(p, sizeof p, "/proc/%s/cmdline", e->d_name);
        FILE *f = fopen(p, "r");
        if (f) { if (fread(c, 1, sizeof c - 1, f) > 0 && strstr(c, "senses")) n++; fclose(f); }
    }
    if (d) closedir(d);
    return n;
}
int main(int argc, char **argv) {
    if (argc < 4) return 2;
    root = argv[1]; engine = argv[2];
    virtual_battery();
    /* EventHub scans /dev/input; the engine emulates event0 when it is opened */
    { char d[1024]; snprintf(d, sizeof d, "%s/dev", root); mkdir(d, 0755); snprintf(d, sizeof d, "%s/dev/input", root); mkdir(d, 0755);
      snprintf(d, sizeof d, "%s/dev/input/event0", root); close(open(d, O_CREAT | O_WRONLY, 0660)); }
    char path[1024];
    snprintf(path, sizeof path, "%s/dev", root); mkdir(path, 0700);
    snprintf(path, sizeof path, "%s/dev/socket", root); mkdir(path, 0700);
    snprintf(path, sizeof path, "%s/dev/__properties__", root);
    area_fd = open(path, O_RDWR | O_CREAT | O_TRUNC, 0600);
    if (area_fd < 0 || ftruncate(area_fd, 32768)) return 1;
    A = mmap(0, 32768, PROT_READ | PROT_WRITE, MAP_SHARED, area_fd, 0);
    if (A == MAP_FAILED) { perror("init: mmap property area"); close(area_fd); return 1; }
    A->magic = 0x504f5250; A->version = 0x45434f76;
    setenv("PATH", "/system/bin", 1); setenv("LD_LIBRARY_PATH", "/system/lib", 1);
    setprop("ro.kernel.android.checkjni", "0");
    props("default.prop"); rc("init.rc"); rc("init.goldfish.rc"); props("system/build.prop");
    /* Evaluate property triggers against the complete initial property set. */
    { struct info *initial = (void *)((char *)A + 1024);
      for (uint32_t i = 0; i < A->count; i++) queue_property(initial[i].name, initial[i].value); }
    queue_event("early-init"); queue_event("init"); queue_event("late-init"); queue_event("boot"); run_actions();
    snprintf(path, sizeof path, "%s/dev/creds", root); mkdir(path, 0700); setenv("GUEST_CREDS", path, 1);
    int ps = listen_at("property_service");
    if (ps < 0) { perror("init: property socket"); return 1; }
    fprintf(stderr, "init: %u properties, %d services\n", A->count, ns);
    /* touch events: the app writes input_event records to stdin, the guest's event0 reads them from this socket */
    snprintf(path, sizeof path, "%s/dev/socket/input", root); setenv("GUEST_INPUT", path, 1);
    int in = listen_at("input"), touch = -1, quit_on_eof = getenv("INIT_QUIT_ON_EOF") != 0;
    if (in < 0) { perror("init: input socket"); close(ps); return 1; }
    signal(SIGPIPE, SIG_IGN); setpgid(0, 0);
    for (int i = 3; i < argc; i++) { start(argv[i]); sleep(i == 3 ? 3 : 1); }
    for (;;) {
        struct pollfd p[3] = { { ps, POLLIN, 0 }, { in, POLLIN, 0 }, { quit_on_eof ? 0 : -1, POLLIN, 0 } };
        run_actions();
        int ready = poll(p, 3, 250), status, dead;
        static int peak; int now = guests();
        if (now > peak) { peak = now; fprintf(stderr, "init: guest processes peak %d\n", peak); }
        while ((dead = waitpid(-1, &status, WNOHANG)) > 0)
            for (int i = 0; i < ns; i++) if (S[i].pid == dead) {
                struct svc *svc = &S[i]; char key[64];
                fprintf(stderr, "init: %s exited with %d guest processes left, %s %d\n", svc->name, now, WIFSIGNALED(status) ? "signal" : "code",
                        WIFSIGNALED(status) ? WTERMSIG(status) : WEXITSTATUS(status));
                svc->pid = 0; svc->started = 0;
                snprintf(key, sizeof key, "init.svc.%s", svc->name);
                if (svc->stopping) { svc->stopping = 0; setprop(key, "stopped"); }
                else if (!svc->oneshot && !svc->disabled) {
                    svc->restart_at = time(NULL) + (svc->restart_delay > 0 ? svc->restart_delay : 5);
                    setprop(key, "restarting");
                }
                else setprop(key, "stopped");
            }
        for (int i = 0; i < ns; i++) if (S[i].restart_at && time(NULL) >= S[i].restart_at) start(S[i].name);
        if (ready <= 0) continue;
        if (p[1].revents) { if (touch >= 0) close(touch); touch = accept(in, 0, 0); }
        if (p[2].revents) {
            char ev[512]; ssize_t n = read(0, ev, sizeof ev);
            if (n <= 0) { kill(0, SIGKILL); return 0; }   /* the app closed us: take every service with us */
            if (touch >= 0 && write_all(touch, ev, (size_t)n) < 0) { close(touch); touch = -1; }
        }
        if (!p[0].revents) continue;
        int c = accept(ps, 0, 0); if (c < 0) continue;
        struct { uint32_t cmd; char name[32], value[92]; } m;
        if (recv(c, &m, sizeof m, MSG_WAITALL) == sizeof m && m.cmd == 1) {
            m.name[31] = m.value[91] = 0; fprintf(stderr, "init: set %s=%s\n", m.name, m.value);
            if (!strcmp(m.name, "ctl.start")) start(m.value);
            else if (!strcmp(m.name, "ctl.stop")) stop(m.value);
            else if (strncmp(m.name, "ctl.", 4)) setprop(m.name, m.value);
            run_actions();
        }
        close(c);
    }
}
