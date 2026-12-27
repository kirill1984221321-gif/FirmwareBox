# QEMU 8.2 on a 32-bit host with 64-bit time_t (musl 1.2): use the old syscalls with old structures,
# so that kernels before 5.1 work and sub-second timeouts are not lost.
p = 'linux-user/syscall.c'; s = open(p).read()
def sub(a, b, n):
    global s
    assert s.count(a) == n, (a, s.count(a)); s = s.replace(a, b)
# futex: never futex_time64; convert the timeout only for the operations that have one (others pass a number)
sub('if (sizeof(timeout->tv_sec) == 8) {', 'if (0) {', 2)
sub('return sys_futex(uaddr, op, val, timeout, uaddr2, val3);\n#endif\n#endif /* HOST', 'long o[2];\n    return sys_futex(uaddr, op, val, old_ts(op, timeout, o), uaddr2, val3);\n#endif\n#endif /* HOST', 1)
sub('return get_errno(safe_futex(uaddr, op, val, timeout, uaddr2, val3));\n#endif\n#endif /* HOST', 'long o[2];\n    return get_errno(safe_futex(uaddr, op, val, old_ts(op, timeout, o), uaddr2, val3));\n#endif\n#endif /* HOST', 1)
sub('static int do_sys_futex(', '''static const struct timespec *old_ts(int op, const struct timespec *t, long o[2])
{
    int c = op & 127;   /* WAIT, LOCK_PI, WAIT_BITSET, WAIT_REQUEUE_PI */
    if (!t || (c != 0 && c != 6 && c != 9 && c != 11)) {
        return t;
    }
    o[0] = t->tv_sec > 0x7fffffff ? 0x7fffffff : t->tv_sec; o[1] = t->tv_nsec;
    return (const struct timespec *)o;
}

static int do_sys_futex(''', 1)
# sleeps and polls: these already use the old syscall numbers, but passed the new structure
sub('#define safe_ioctl(...) safe_syscall(__NR_ioctl, __VA_ARGS__)\n', '''#define safe_ioctl(...) safe_syscall(__NR_ioctl, __VA_ARGS__)

static inline void to_old(const struct timespec *t, long o[2])
{
    o[0] = t->tv_sec > 0x7fffffff ? 0x7fffffff : t->tv_sec; o[1] = t->tv_nsec;
}
static inline void from_old(struct timespec *t, const long o[2])
{
    t->tv_sec = o[0]; t->tv_nsec = o[1];
}
#define OLD_SLEEP(call, req, rem) do { long q[2], r[2] = { 0, 0 }; int ret; to_old(req, q); \\
    ret = call; if (rem) { from_old(rem, r); } return ret; } while (0)
#if defined(TARGET_NR_nanosleep)
static inline int old_nanosleep(const struct timespec *req, struct timespec *rem)
{
    OLD_SLEEP(safe_nanosleep((void *)q, rem ? (void *)r : NULL), req, rem);
}
#define safe_nanosleep old_nanosleep
#endif
#if defined(TARGET_NR_clock_nanosleep) || defined(TARGET_NR_clock_nanosleep_time64)
static inline int old_clock_nanosleep(clockid_t c, int f, const struct timespec *req, struct timespec *rem)
{
    OLD_SLEEP(safe_clock_nanosleep(c, f, (void *)q, rem ? (void *)r : NULL), req, rem);
}
#define safe_clock_nanosleep old_clock_nanosleep
#endif
#if defined(TARGET_NR_ppoll) || defined(TARGET_NR_ppoll_time64)
static inline int old_ppoll(struct pollfd *fds, unsigned n, struct timespec *t, const sigset_t *m, size_t z)
{
    long o[2]; int ret;
    if (t) { to_old(t, o); }
    ret = safe_ppoll(fds, n, t ? (void *)o : NULL, (void *)m, z);
    if (t) { from_old(t, o); }
    return ret;
}
#define safe_ppoll old_ppoll
#endif
#if defined(TARGET_NR_select) || defined(TARGET_NR__newselect) || \\
    defined(TARGET_NR_pselect6) || defined(TARGET_NR_pselect6_time64)
static inline int old_pselect6(int n, fd_set *r, fd_set *w, fd_set *e, struct timespec *t, void *sig)
{
    long o[2]; int ret;
    if (t) { to_old(t, o); }
    ret = safe_pselect6(n, r, w, e, t ? (void *)o : NULL, sig);
    if (t) { from_old(t, o); }
    return ret;
}
#define safe_pselect6 old_pselect6
#endif
''', 1)
open(p, 'w').write(s)

# Android's app seccomp filter traps forbidden calls with SIGSYS. Fail the call with EPERM and report
# its number instead of passing a fatal signal to the guest.
import re
p = 'linux-user/signal.c'; s = open(p).read()
m = re.search(r'static void host_signal_handler\(int (\w+), siginfo_t \*(\w+), void \*(\w+)\)\n\{\n', s)
assert m, 'host_signal_handler not found'
sig, info, uc = m.groups()
s = s[:m.end()] + f'''    if ({sig} == SIGSYS && {info}->si_code == 1 /* SYS_SECCOMP */) {{
        char line[48];
        int len = snprintf(line, sizeof line, "blocked syscall %d\\\\n", {info}->si_syscall);
        if (write(2, line, len) < 0) {{
        }}
        ((ucontext_t *){uc})->uc_mcontext.arm_r0 = -EPERM;
        return;
    }}
''' + s[m.end():]
open(p, 'w').write(s)

# QEMU only installs its host handler for core-dump signals, so SIGSYS would keep the default (kill).
# Install it at start-up and do not let a guest sigaction() remove it.
s = open(p).read()
a = '        sigact_table[tsig - 1]._sa_handler = thand;\n    }\n'
assert s.count(a) == 1, 'signal_init loop'
s = s.replace(a, a + '    sigaction(SIGSYS, &act, NULL);\n')
b = 'if (host_sig != SIGSEGV && host_sig != SIGBUS) {'
assert b in s, 'do_sigaction guard'
s = s.replace(b, 'if (host_sig != SIGSEGV && host_sig != SIGBUS && host_sig != SIGSYS) {')
open(p, 'w').write(s)

# chmod/chown are forbidden to Android apps in their legacy forms. The guest expects success:
# chmod is redone with fchmodat, ownership is virtual (init hands out guest ids) so chown just succeeds.
s = open(p).read()
start = s.index('        char line[48];'); end = s.index('        return;\n    }\n', start)
u = f'((ucontext_t *){uc})->uc_mcontext'
s = s[:start] + f'''        int nr = {info}->si_syscall, saved = errno;
        if (nr == 15) {{                                  /* chmod */
            long r = syscall(SYS_fchmodat, -100, (const char *){u}.arm_r0, (int){u}.arm_r1);
            {u}.arm_r0 = r < 0 ? -errno : 0;
        }} else if (nr == 9 || nr == 10 || nr == 33 || nr == 38 || nr == 39 || nr == 40 || nr == 83 || nr == 85) {{
            /* legacy path calls: redo with the *at form the app filter allows */
            long a = {u}.arm_r0, b = {u}.arm_r1, c = {u}.arm_r2, r;
            r = nr == 9 ? syscall(SYS_linkat, -100, a, -100, b, 0) : nr == 10 ? syscall(SYS_unlinkat, -100, a, 0)
              : nr == 33 ? syscall(SYS_faccessat, -100, a, b) : nr == 38 ? syscall(SYS_renameat, -100, a, -100, b)
              : nr == 39 ? syscall(SYS_mkdirat, -100, a, b) : nr == 40 ? syscall(SYS_unlinkat, -100, a, 0x200)
              : nr == 83 ? syscall(SYS_symlinkat, a, -100, b) : syscall(SYS_readlinkat, -100, a, b, c);
            {u}.arm_r0 = r < 0 ? -errno : r;
        }} else if (nr == 16 || nr == 95 || nr == 182 || nr == 198 || nr == 207 || nr == 212) {{   /* chown family */
            {u}.arm_r0 = 0;
        }} else {{
            char line[48];
            int len = snprintf(line, sizeof line, "blocked syscall %d\\n", nr);
            if (write(2, line, len) < 0) {{
            }}
            {u}.arm_r0 = -EPERM;
        }}
        errno = saved;
''' + s[end:]
s = s.replace('#include "qemu/osdep.h"\n', '#include "qemu/osdep.h"\n#include <sys/syscall.h>\n', 1)
open(p, 'w').write(s)

# 32 MB of translated code is far too small for Dalvik plus system_server: the cache is flushed over and over
p = 'tcg/region.c'; s = open(p).read()
a = '#define DEFAULT_CODE_GEN_BUFFER_SIZE_1 (32 * MiB)'
assert a in s, 'code buffer size'
open(p, 'w').write(s.replace(a, '#define DEFAULT_CODE_GEN_BUFFER_SIZE_1 (96 * MiB)', 1))
