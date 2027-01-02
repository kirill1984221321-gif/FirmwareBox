/* binderd for the SENSES qemu shim (GPL-2.0-or-later). Single thread, poll loop.
 * References are counted per node; one-way calls to a node are delivered one at a time. */
#define _GNU_SOURCE
#include <errno.h>
#include <fcntl.h>
#include <limits.h>
#include <poll.h>
#include <signal.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>
#include <sys/socket.h>
#include <sys/un.h>
#include "binder_proto.h"
#define NC 1024
#define NN 8192
struct msg { struct msg *next; int type, pid, node, oneway, len, nfds, fds[SB_MAXFDS]; struct conn *from; char b[]; };
static struct conn { int fd, pid, uid, waiting, looper, awaiting, async_node, depth, have, nfds, fds[SB_MAXFDS]; int cap; uint32_t out_seq, max_threads; int max_threads_set, spawn_pending; char *buf; struct conn *in[32]; int in_node[32]; } C[NC];
static struct node { int pid; uint64_t ptr, cookie; int strong, weak, buf_s, buf_w, home_s, home_w, held_s, held_w, busy, pend_s, pend_w, calls; } N[NN]; static int nn = 1;   /* node 0 = context manager */
static struct link { struct link *next; int pid, node; uint64_t cookie; int s, w, bs, bw; } *H[NN], *D;
static struct msg *Q;   /* work for any looper of a process */
static volatile sig_atomic_t stopping;
static void request_stop(int signal_number) { (void)signal_number; stopping = 1; }

static int send_all(int fd, const void *data, size_t len) {
    const char *p = data;
    while (len) { ssize_t n = send(fd, p, len, MSG_NOSIGNAL); if (n < 0 && errno == EINTR) continue; if (n <= 0) return -1; p += n; len -= (size_t)n; }
    return 0;
}
static int has_work(int pid) { for (struct msg *m = Q; m; m = m->next) if (m->pid == pid) return 1; return 0; }
/* SOCK_STREAM permits short writes; pass SCM_RIGHTS once, with the first byte. */
static int put(struct conn *c, int type, const void *body, int len, const int *fds, int nfds) {
    if (!c || c->fd < 0 || len < 0 || nfds < 0 || nfds > SB_MAXFDS) { errno = EINVAL; return -1; }
    struct sb_hdr h = { .len = (uint32_t)(sizeof h + len), .type = (uint16_t)type, .nfds = (uint16_t)nfds,
        .tid = ++c->out_seq, .flags = SB_F_MAGIC | (has_work(c->pid) ? SB_F_MORE : 0) };
    if (nfds) {
        char ctl[CMSG_SPACE(SB_MAXFDS * sizeof(int))] = {0};
        struct iovec v[2] = { { &h, sizeof h }, { (void *)body, (size_t)len } };
        struct msghdr m = { .msg_iov = v, .msg_iovlen = len ? 2 : 1, .msg_control = ctl,
            .msg_controllen = CMSG_SPACE((size_t)nfds * sizeof(int)) };
        struct cmsghdr *k = CMSG_FIRSTHDR(&m); k->cmsg_level = SOL_SOCKET; k->cmsg_type = SCM_RIGHTS;
        k->cmsg_len = CMSG_LEN((size_t)nfds * sizeof(int)); memcpy(CMSG_DATA(k), fds, (size_t)nfds * sizeof(int));
        ssize_t n; do { n = sendmsg(c->fd, &m, MSG_NOSIGNAL); } while (n < 0 && errno == EINTR);
        if (n <= 0) return -1;
        size_t sent = (size_t)n;
        if (sent < sizeof h && send_all(c->fd, (const char *)&h + sent, sizeof h - sent) < 0) return -1;
        if (sent > sizeof h) { size_t off = sent - sizeof h; if (off < (size_t)len && send_all(c->fd, (const char *)body + off, (size_t)len - off) < 0) return -1; }
        else if (len && send_all(c->fd, body, (size_t)len) < 0) return -1;
        return 0;
    }
    if (send_all(c->fd, &h, sizeof h) < 0) return -1;
    return len ? send_all(c->fd, body, (size_t)len) : 0;
}
/* handle of a node inside process pid; handle 0 is the context manager */
static uint32_t handle_for(int pid, int node) {
    if (!node) return 0;
    uint32_t n = 1; struct link **p = &H[pid % NN];
    for (; *p; p = &(*p)->next) if ((*p)->pid == pid) { if ((*p)->node == node) return (*p)->cookie; n++; }
    *p = calloc(1, sizeof **p);
    if (!*p) return UINT32_MAX;
    (*p)->pid = pid; (*p)->node = node; (*p)->cookie = n; return n;
}
static int node_of(int pid, uint32_t h) {
    if (!h) return 0;
    for (struct link *l = H[pid % NN]; l; l = l->next) if (l->pid == pid && l->cookie == h) return l->node;
    return -1;
}
static void queue(int type, int pid, const void *body, int len) {
    struct msg *m = calloc(1, sizeof *m + (size_t)len), **p = &Q;
    if (!m) { fprintf(stderr, "binderd: queue allocation failed type=%d pid=%d len=%d\n", type, pid, len); return; }
    m->type = type; m->pid = pid; m->len = len; if (len) memcpy(m->b, body, (size_t)len);
    while (*p) p = &(*p)->next;
    *p = m;
}
static void tell_owner(int n, int op) {
    struct sb_ptr_cookie r = { .op = op, .ptr = N[n].ptr, .cookie = N[n].cookie };
    if (getenv("BINDERD_TRACE")) fprintf(stderr, "tell_owner node=%d pid=%d op=%d ptr=%llx cookie=%llx\\n", n, N[n].pid, op, (unsigned long long)r.ptr, (unsigned long long)r.cookie);
    queue(SB_R_REF, N[n].pid, &r, sizeof r);
}
/* drop what the owner holds once no other process references the node */
static void settle(int n) {
    /* TEMPORARY: releasing is off while system_server memory corruption is investigated (objects leak) */
    if (!getenv("BINDERD_RELEASE")) return;
    if (n <= 0 || n >= NN) return;
    if (!N[n].pid || N[n].calls > 0) return;
    if (getenv("BINDERD_TRACE")) fprintf(stderr, "settle node=%d owner=%d strong=%d weak=%d buf_s=%d buf_w=%d held_s=%d held_w=%d pend_s=%d pend_w=%d\\n", n, N[n].pid, N[n].strong, N[n].weak, N[n].buf_s, N[n].buf_w, N[n].held_s, N[n].held_w, N[n].pend_s, N[n].pend_w);
    if (N[n].strong <= 0 && N[n].buf_s <= 0 && N[n].held_s && !N[n].pend_s) { N[n].held_s = 0; tell_owner(n, SB_REF_RELEASE); }
    if (N[n].strong <= 0 && N[n].weak <= 0 && N[n].buf_s <= 0 && N[n].buf_w <= 0 && N[n].held_w && !N[n].held_s && !N[n].pend_w) { N[n].held_w = 0; tell_owner(n, SB_REF_DECREFS); N[n].ptr = 0; }
}
static void call_done(int n) {
    if (n > 0 && n < NN && N[n].calls > 0 && !--N[n].calls) settle(n);
}
static struct link *link_of(int pid, uint32_t h) {
    for (struct link *l = H[pid % NN]; l; l = l->next) if (l->pid == pid && l->cookie == h) return l;
    return 0;
}
static void ref(int pid, uint32_t h, int strong, int delta) {
    struct link *l = h ? link_of(pid, h) : 0;
    if (!l || (delta < 0 && (strong ? l->s : l->w) <= 0)) return;
    if (strong) { l->s += delta; N[l->node].strong += delta; } else { l->w += delta; N[l->node].weak += delta; }
    if (delta < 0) settle(l->node);
}
/* SENSES distinguishes temporary handle references in a received buffer
 * from the daemon's owner-node reference count. BC_FREE_BUFFER drops only the
 * former; changing the owner count here caused premature node-release reports. */
static void ref_buffer(int pid, uint32_t h, int strong, int delta) {
    struct link *l = h ? link_of(pid, h) : 0;
    if (!l || (delta < 0 && (strong ? l->bs : l->bw) <= 0)) return;
    int *local = strong ? &l->bs : &l->bw;
    int *total = strong ? &N[l->node].buf_s : &N[l->node].buf_w;
    *local += delta;
    *total += delta;
    if (getenv("BINDERD_TRACE")) fprintf(stderr, "buffer_ref pid=%d handle=%u node=%d strong=%d delta=%d local=%d total=%d\\n", pid, h, l->node, strong, delta, *local, *total);
    if (delta < 0) settle(l->node);
}
/* A Binder object translated back to its owning process must stay alive
 * until that process releases the transaction buffer (SB_NODE_FREE). */
static void hold_returned_nodes(int pid, int type, const void *body, int len) {
    if ((type != SB_R_TRANSACTION && type != SB_R_REPLY) || len < (int)sizeof(struct sb_txn)) return;
    const struct sb_txn *x = body;
    size_t remain = (size_t)len - sizeof *x;
    if (x->data_size > remain || x->offsets_size > remain - x->data_size ||
        x->data_size + x->offsets_size != remain || (x->offsets_size % sizeof(uint64_t))) return;
    const char *data = (const char *)(x + 1);
    for (uint64_t i = 0; i < x->offsets_size / sizeof(uint64_t); i++) {
        uint64_t off;
        memcpy(&off, data + x->data_size + i * sizeof off, sizeof off);
        if ((off & 3u) || off > x->data_size || x->data_size - off < sizeof(struct flat_binder_object)) continue;
        struct flat_binder_object obj;
        memcpy(&obj, data + off, sizeof obj);
        if (obj.type != BINDER_TYPE_BINDER && obj.type != BINDER_TYPE_WEAK_BINDER) continue;
        for (int n = 1; n < nn; n++) {
            if (N[n].pid == pid && N[n].ptr == obj.binder && N[n].cookie == obj.cookie) {
                /* Match binder_transaction_buffer_release(): transaction buffers
                 * own a local strong/weak reference until the guest frees them. */
                if (obj.type == BINDER_TYPE_BINDER) {
                    if (N[n].strong < 0x3fffffff) { N[n].strong++; N[n].home_s++; }
                } else if (N[n].weak < 0x3fffffff) { N[n].weak++; N[n].home_w++; }
                break;
            }
        }
    }
}
/* Ask an existing guest looper to create another Binder thread when all
 * current loopers are occupied by synchronous work. The new thread announces
 * itself with SB_LOOPER; that registration consumes one outstanding request. */
static void request_looper(int pid) {
    uint32_t maximum = 15;
    int registered = 0, requested = 0;
    struct conn *target = 0;
    for (int i = 0; i < NC; i++) {
        struct conn *c = &C[i];
        if (c->fd < 0 || c->pid != pid) continue;
        if (c->max_threads_set) maximum = c->max_threads;
        if (c->looper) {
            registered++;
            if (!c->spawn_pending && !target) target = c;
        }
        if (c->spawn_pending) requested++;
    }
    if (!target || (uint32_t)(registered + requested) >= maximum) return;
    target->spawn_pending = 1;
    if (put(target, SB_R_SPAWN, 0, 0, 0, 0) < 0) target->spawn_pending = 0;
}
static void deliver(struct conn *t, struct msg *m) {
    if (put(t, m->type, m->b, m->len, m->fds, m->nfds) < 0) { if (t && t->fd >= 0) shutdown(t->fd, SHUT_RDWR); }
    else hold_returned_nodes(t->pid, m->type, m->b, m->len);
    for (int i = 0; i < m->nfds; i++) close(m->fds[i]);
    free(m);
}
static void flush(void) {
    for (struct msg **p = &Q; *p;) {
        struct msg *m = *p; struct conn *t = 0;
        int call = m->type == SB_R_TRANSACTION;
        if (!(call && m->oneway && N[m->node].busy))
            /* like the driver: process work goes only to an idle looper, never to a thread awaiting a reply */
            for (int i = 0; i < NC; i++) if (C[i].fd >= 0 && C[i].pid == m->pid && C[i].waiting && C[i].looper && !C[i].awaiting && !C[i].depth) { t = &C[i]; break; }
        if (!t && getenv("BINDERD_TRACE")) {
            fprintf(stderr, "flush pending pid=%d type=%d call=%d\\n", m->pid, m->type, call);
            for (int i = 0; i < NC; i++) if (C[i].fd >= 0 && C[i].pid == m->pid)
                fprintf(stderr, "  conn=%d wait=%d looper=%d awaiting=%d depth=%d\\n", i, C[i].waiting, C[i].looper, C[i].awaiting, C[i].depth);
        }
        if (!t) {
            if (call) request_looper(m->pid);
            p = &m->next; continue;
        }
        *p = m->next; t->waiting = 0;
        if (call && m->oneway) { N[m->node].busy = 1; t->async_node = m->node + 1; }
        else if (call && t->depth < 32) { t->in_node[t->depth] = m->node; t->in[t->depth++] = m->from; }
        deliver(t, m);
    }
}
static void transact(struct conn *c, int reply, char *body, int len, int *fds, int nfds) {
    if (len < (int)sizeof(struct sb_txn)) goto dead;
    struct sb_txn *x = (void *)body;
    if (x->data_size > (uint64_t)(len - (int)sizeof *x) || x->offsets_size > (uint64_t)(len - (int)sizeof *x) - x->data_size ||
        x->data_size + x->offsets_size != (uint64_t)(len - (int)sizeof *x) || (x->offsets_size % sizeof(uint64_t)) != 0) goto dead;
    struct conn *to = 0; int pid = 0;
    if (reply) {
        if (c->depth) { to = c->in[--c->depth]; call_done(c->in_node[c->depth]); }
        if (!to) goto dead;
        pid = to->pid;
    } else {
        int n = node_of(c->pid, x->handle);
        if (n < 0 || !N[n].pid) goto dead;
        pid = N[n].pid; x->node_ptr = N[n].ptr; x->node_cookie = N[n].cookie;
        if (n && (!N[n].held_s || N[n].pend_s))   /* the owner may free the object before this call arrives */
            fprintf(stderr, "binderd: warn call to unacquired node %d owner %d held=%d pending=%d code %u\n", n, pid, N[n].held_s, N[n].pend_s, x->code);
    }
    x->sender_pid = (x->flags & TF_ONE_WAY) ? 0 : c->pid; x->sender_euid = c->uid;
    char *data = body + sizeof *x; uint64_t *off = (void *)(data + x->data_size);
    int fdi = 0, target = reply ? 0 : node_of(c->pid, x->handle);
    for (unsigned i = 0; i < x->offsets_size / 8; i++) {
        uint64_t o; memcpy(&o, off + i, 8);
        if ((o & 3u) || o > x->data_size || x->data_size - o < sizeof(struct flat_binder_object)) goto dead;
        struct flat_binder_object *f = (void *)(data + o);
        int weak = f->type == BINDER_TYPE_WEAK_BINDER || f->type == BINDER_TYPE_WEAK_HANDLE, n;
        if (f->type == BINDER_TYPE_BINDER || f->type == BINDER_TYPE_WEAK_BINDER) {
            for (n = 1; n < nn; n++) if (N[n].pid == c->pid && N[n].ptr == f->binder && N[n].cookie == f->cookie) break;
            if (n == nn) {
                if (nn == NN) goto dead;
                N[nn++] = (struct node){ .pid = c->pid, .ptr = f->binder, .cookie = f->cookie };
            }
            /* a weak binder gets only a weak reference; these must precede the ack */
            for (int op = SB_REF_INCREFS; op <= (weak ? SB_REF_INCREFS : SB_REF_ACQUIRE); op++) {
                int *held = op == SB_REF_INCREFS ? &N[n].held_w : &N[n].held_s;
                if (*held) continue;
                *held = 1;
                if (op == SB_REF_INCREFS) N[n].pend_w++; else N[n].pend_s++;
                struct sb_ptr_cookie r = { .op = op, .ptr = f->binder, .cookie = f->cookie };
                put(c, SB_R_REF, &r, sizeof r, 0, 0);
            }
        } else if (f->type == BINDER_TYPE_HANDLE || f->type == BINDER_TYPE_WEAK_HANDLE) {
            if ((n = node_of(c->pid, f->handle)) < 0) goto dead;
        } else {
            /* The receiver expects a dense SCM_RIGHTS index, never a guessed fd. */
            if (f->type == BINDER_TYPE_FD) { if (fdi >= nfds) goto dead; f->handle = (uint32_t)fdi++; }
            continue;
        }
        if (N[n].pid == pid) { f->type = weak ? BINDER_TYPE_WEAK_BINDER : BINDER_TYPE_BINDER; f->binder = N[n].ptr; f->cookie = N[n].cookie; }
        else {
            uint32_t h = handle_for(pid, n);
            if (h == UINT32_MAX) goto dead;
            f->type = weak ? BINDER_TYPE_WEAK_HANDLE : BINDER_TYPE_HANDLE;
            f->handle = h; f->cookie = 0; ref_buffer(pid, f->handle, !weak, 1);
        }
    }
    if (getenv("BINDERD_TRACE")) fprintf(stderr, "%s %d>%d code=%u flags=%x len=%u offs=%u nfds=%d\n", reply ? "R" : "T", c->pid, pid, x->code, x->flags, (unsigned)x->data_size, (unsigned)x->offsets_size, nfds);
    put(c, SB_R_ACK, 0, 0, 0, 0);
    put(c, SB_R_COMPLETE, 0, 0, 0, 0);
    if (!reply && target > 0) N[target].calls++;
    if (reply) { if (to->awaiting) to->awaiting--; put(to, SB_R_REPLY, body, len, fds, nfds); goto done; }
    if (!(x->flags & TF_ONE_WAY)) c->awaiting++;
    /* nested call: it must go to the thread already waiting in this chain */
    if (!(x->flags & TF_ONE_WAY))
        for (struct conn *w = c; w->depth && w->in[w->depth - 1]; w = w->in[w->depth - 1])
            if (w->in[w->depth - 1]->pid == pid) { to = w->in[w->depth - 1]; break; }
    if (to && to->depth < 32) { to->in_node[to->depth] = target; to->in[to->depth++] = c; if (put(to, SB_R_TRANSACTION, body, len, fds, nfds) == 0) hold_returned_nodes(pid, SB_R_TRANSACTION, body, len); else shutdown(to->fd, SHUT_RDWR); goto done; }
    struct msg *m = calloc(1, sizeof *m + (size_t)len), **p = &Q;
    if (!m) {
        fprintf(stderr, "binderd: transaction queue allocation failed pid=%d len=%d\n", c->pid, len);
        if (!(x->flags & TF_ONE_WAY)) put(c, SB_R_FAILED_REPLY, 0, 0, 0, 0);
        goto done;
    }
    m->type = SB_R_TRANSACTION; m->pid = pid; m->len = len; m->from = c; m->node = target;
    m->oneway = x->flags & TF_ONE_WAY; memcpy(m->b, body, (size_t)len);
    for (int i = 0; i < nfds; i++) {
        int copy = fcntl(fds[i], F_DUPFD_CLOEXEC, 0);
        if (copy < 0) {
            fprintf(stderr, "binderd: cannot duplicate transaction fd pid=%d index=%d: %s\n", c->pid, i, strerror(errno));
            for (int j = 0; j < m->nfds; j++) close(m->fds[j]);
            free(m);
            if (!(x->flags & TF_ONE_WAY)) put(c, SB_R_FAILED_REPLY, 0, 0, 0, 0);
            goto done;
        }
        m->fds[m->nfds++] = copy;
    }
    while (*p) p = &(*p)->next;
    *p = m; goto done;
dead:
    put(c, SB_R_ACK, 0, 0, 0, 0);
    put(c, SB_R_DEAD_REPLY, 0, 0, 0, 0);
done:
    for (int i = 0; i < nfds; i++) close(fds[i]);
}
static void drop(struct conn *c) {
    int pid = c->pid;
    close(c->fd); c->fd = -1; free(c->buf); c->buf = 0;
    for (int i = 0; i < c->nfds; i++) close(c->fds[i]);
    c->nfds = 0;
    for (int i = 0; i < c->depth; i++) if (c->in[i]) { if (c->in[i]->awaiting) c->in[i]->awaiting--; put(c->in[i], SB_R_DEAD_REPLY, 0, 0, 0, 0); }
    for (int i = 0; i < NC; i++) for (int k = 0; k < C[i].depth; k++) if (C[i].in[k] == c) C[i].in[k] = 0;
    for (struct msg *m = Q; m; m = m->next) if (m->from == c) m->from = 0;
    if (c->async_node) { N[c->async_node - 1].busy = 0; call_done(c->async_node - 1); }
    for (int i = 0; i < c->depth; i++) call_done(c->in_node[i]);
    for (int i = 0; i < NC; i++) if (C[i].fd >= 0 && C[i].pid == pid) return;
    /* Fail synchronous work queued for a process that has no Binder threads left. */
    for (struct msg **p = &Q; *p;) {
        struct msg *m = *p;
        if (m->pid != pid) { p = &m->next; continue; }
        *p = m->next;
        if (m->from && m->from->fd >= 0 && !m->oneway) {
            if (m->from->awaiting > 0) m->from->awaiting--;
            put(m->from, SB_R_DEAD_REPLY, 0, 0, 0, 0);
        }
        if (m->node > 0) call_done(m->node);
        for (int i = 0; i < m->nfds; i++) close(m->fds[i]);
        free(m);
    }
    /* A process owns its death watches and handles until its last Binder thread exits. */
    for (struct link **p = &D; *p;) {
        if ((*p)->pid == pid) { struct link *old = *p; *p = old->next; free(old); }
        else p = &(*p)->next;
    }
    for (struct link **p = &H[pid % NN]; *p;) {
        struct link *l = *p;
        if (l->pid == pid) {
            N[l->node].strong -= l->s; N[l->node].weak -= l->w;
            N[l->node].buf_s -= l->bs; N[l->node].buf_w -= l->bw;
            *p = l->next; settle(l->node); free(l);
        } else p = &l->next;
    }
    for (int n = 0; n < nn; n++) if (pid && N[n].pid == pid) {
        /* Buffers owned by the exiting process can no longer issue NODE_FREE. */
        N[n].strong -= N[n].home_s; N[n].weak -= N[n].home_w;
        N[n].home_s = N[n].home_w = 0;
        N[n].pid = 0;
        for (struct link *d = D; d; d = d->next) if (d->node == n) {
            queue(SB_R_DEAD_BINDER, d->pid, &d->cookie, 8);
        }
    }
}
/* the virtual uid init gave the process (GUEST_UID); there is no real setuid */
static int service_uid(int pid, int uid) {
    char path[64], env[8192];
    snprintf(path, sizeof path, "/proc/%d/environ", pid);
    FILE *f = fopen(path, "r");
    if (!f) return uid;
    size_t n = fread(env, 1, sizeof env - 1, f); fclose(f); env[n] = 0;
    for (char *e = env; e < env + n; e += strlen(e) + 1) if (!strncmp(e, "GUEST_UID=", 10)) return atoi(e + 10);
    return uid;
}
static int valid_message(const struct sb_hdr *h, int len) {
    if (len < 0 || h->nfds > SB_MAXFDS) return 0;
    switch (h->type) {
    case SB_HELLO: return len == (int)sizeof(struct sb_hello);
    case SB_SET_CTX_MGR: return len == 0;
    case SB_SET_MAX_THREADS: return len == (int)sizeof(uint32_t);
    case SB_TRANSACT: case SB_REPLY: return len >= (int)sizeof(struct sb_txn);
    case SB_REF: return len == (int)sizeof(struct sb_ref);
    case SB_REF_DONE: case SB_NODE_FREE: return len == (int)sizeof(struct sb_ptr_cookie);
    case SB_LOOPER: return len == (int)sizeof(uint32_t);
    case SB_DEATH: return len == (int)sizeof(struct sb_death);
    case SB_DEAD_DONE: return len == (int)sizeof(uint64_t);
    case SB_WAIT: case SB_UNWAIT: case SB_BYE: case SB_ASYNC_DONE: return len == 0;
    default: return 0;
    }
}
static void handle(struct conn *c, struct sb_hdr *h, char *b, int len) {
    if (h->nfds > SB_MAXFDS || h->nfds > c->nfds) { fprintf(stderr, "binderd: fd count mismatch pid=%d header=%u received=%d\n", c->pid, h->nfds, c->nfds); drop(c); return; }
    int fds[SB_MAXFDS], nf = h->nfds;
    memcpy(fds, c->fds, (size_t)nf * sizeof(int)); memmove(c->fds, c->fds + nf, (size_t)(c->nfds -= nf) * sizeof(int));
    if (!valid_message(h, len) || (nf && h->type != SB_TRANSACT && h->type != SB_REPLY)) {
        fprintf(stderr, "binderd: invalid message pid=%d type=%u len=%d nfds=%d\n", c->pid, h->type, len, nf);
        for (int i = 0; i < nf; i++) close(fds[i]);
        drop(c);
        return;
    }
    /* A connection must identify exactly one guest process before using Binder. */
    if ((c->pid == 0 && h->type != SB_HELLO) || (c->pid != 0 && h->type == SB_HELLO)) {
        fprintf(stderr, "binderd: unexpected handshake pid=%d type=%u\n", c->pid, h->type);
        for (int i = 0; i < nf; i++) close(fds[i]);
        drop(c);
        return;
    }
    switch (h->type) {
    case SB_HELLO: {
        uint32_t guest_pid = ((struct sb_hello *)b)->pid;
        if (!guest_pid || guest_pid > INT_MAX) { drop(c); break; }
        c->pid = (int)guest_pid;
        c->max_threads = 15;
        for (int i = 0; i < NC; i++) if (C[i].fd >= 0 && C[i].pid == c->pid) {
            c->max_threads = C[i].max_threads;
            c->max_threads_set = C[i].max_threads_set;
            break;
        }
        c->uid = service_uid(c->pid, ((struct sb_hello *)b)->uid);
        put(c, SB_R_OK, 0, 0, 0, 0); break;
    }
    case SB_SET_CTX_MGR:
        if (N[0].pid) {
            int32_t error = -EBUSY;
            put(c, SB_R_ERROR, &error, sizeof error, 0, 0);
        } else {
            N[0] = (struct node){ .pid = c->pid };
            put(c, SB_R_OK, 0, 0, 0, 0);
            fprintf(stderr, "binderd: context manager pid %d\n", c->pid);
        }
        break;
    case SB_TRANSACT: case SB_REPLY: transact(c, h->type == SB_REPLY, b, len, fds, nf); return;
    case SB_LOOPER: {
        uint32_t state; memcpy(&state, b, sizeof state);
        if (state > 2) { drop(c); break; }
        int was_looper = c->looper;
        c->looper = state != 2;
        if (getenv("BINDERD_TRACE")) fprintf(stderr, "looper pid=%d state=%u conn=%ld looper=%d waiting=%d\\n", c->pid, state, (long)(c - C), c->looper, c->waiting);
        if (state == 2) c->spawn_pending = 0;
        else if (!was_looper) {
            if (c->spawn_pending) c->spawn_pending = 0;
            else for (int i = 0; i < NC; i++) {
                if (&C[i] != c && C[i].fd >= 0 && C[i].pid == c->pid && C[i].spawn_pending) {
                    C[i].spawn_pending = 0; break;
                }
            }
        }
        break;
    }
    case SB_SET_MAX_THREADS: {
        uint32_t maximum; memcpy(&maximum, b, sizeof maximum);
        for (int i = 0; i < NC; i++) if (C[i].fd >= 0 && C[i].pid == c->pid) {
            C[i].max_threads = maximum; C[i].max_threads_set = 1;
        }
        break;
    }
    case SB_DEAD_DONE: {
        uint64_t cookie; memcpy(&cookie, b, sizeof cookie);
        for (struct link **p = &D; *p; p = &(*p)->next) {
            if ((*p)->pid == c->pid && (*p)->cookie == cookie) {
                struct link *old = *p; *p = old->next; free(old); break;
            }
        }
        break;
    }
    case SB_WAIT:
        c->waiting = 1;
        if (getenv("BINDERD_TRACE")) fprintf(stderr, "wait pid=%d conn=%ld looper=%d awaiting=%d depth=%d\\n", c->pid, (long)(c - C), c->looper, c->awaiting, c->depth);
        break;
    case SB_UNWAIT:
        c->waiting = 0;
        if (getenv("BINDERD_TRACE")) fprintf(stderr, "unwait pid=%d conn=%ld\\n", c->pid, (long)(c - C));
        break;
    case SB_DEATH: {
        struct sb_death *d = (void *)b; int n = node_of(c->pid, d->handle);
        if (d->op > 1 || n < 0) { drop(c); break; }
        if (d->op == 0) {
            struct link *l = calloc(1, sizeof *l);
            if (!l) { drop(c); break; }
            *l = (struct link){ .next = D, .pid = c->pid, .node = n, .cookie = d->cookie }; D = l;
        } else if (d->op == 1) {
            for (struct link **p = &D; *p; p = &(*p)->next) {
                if ((*p)->pid == c->pid && (*p)->cookie == d->cookie) {
                    struct link *old = *p; *p = old->next; free(old); break;
                }
            }
            put(c, SB_R_CLEAR_DEATH_DONE, &d->cookie, 8, 0, 0);
        }
        break; }
    case SB_REF: {
        struct sb_ref *r = (void *)b;
        if (r->op > SB_REF_DECREFS_BUF) { drop(c); break; }
        int strong = r->op == SB_REF_ACQUIRE || r->op == SB_REF_RELEASE || r->op == SB_REF_RELEASE_BUF;
        if (r->op == SB_REF_RELEASE_BUF || r->op == SB_REF_DECREFS_BUF)
            ref_buffer(c->pid, r->handle, strong, -1);
        else
            ref(c->pid, r->handle, strong, r->op == SB_REF_INCREFS || r->op == SB_REF_ACQUIRE ? 1 : -1);
        break; }
    case SB_ASYNC_DONE:
        if (c->async_node) { int n = c->async_node - 1; N[n].busy = 0; c->async_node = 0; call_done(n); }
        break;
    case SB_REF_DONE: {
        if (len != (int)sizeof(struct sb_ptr_cookie)) break;
        struct sb_ptr_cookie *d = (void *)b;
        if (d->op > SB_REF_ACQUIRE) { drop(c); break; }
        for (int n = 1; n < nn; n++) if (N[n].pid == c->pid && N[n].ptr == d->ptr && N[n].cookie == d->cookie) {
            int *pend = d->op == SB_REF_INCREFS ? &N[n].pend_w : &N[n].pend_s;
            if (*pend > 0) (*pend)--;
            settle(n);
            break;
        }
        break; }
    case SB_NODE_FREE: {
        if (len != (int)sizeof(struct sb_ptr_cookie)) break;
        struct sb_ptr_cookie *d = (void *)b;
        if (d->op > 1) { drop(c); break; }
        for (int n = 1; n < nn; n++) {
            if (N[n].pid == c->pid && N[n].ptr == d->ptr && N[n].cookie == d->cookie) {
                int *refs = d->op ? &N[n].strong : &N[n].weak;
                int *home = d->op ? &N[n].home_s : &N[n].home_w;
                if (*refs > 0 && *home > 0) { (*refs)--; (*home)--; settle(n); }
                else fprintf(stderr, "binderd: unmatched NODE_FREE pid=%d ptr=%llx cookie=%llx op=%u\n",
                    c->pid, (unsigned long long)d->ptr, (unsigned long long)d->cookie, d->op);
                break;
            }
        }
        break; }
    case SB_BYE: drop(c); break;
    }
    for (int i = 0; i < nf; i++) close(fds[i]);
}
/* "--socket NAME PATH command...": what init does for a service that declares a socket */
static int with_socket(const char *name, const char *path, char **cmd) {
    struct sockaddr_un a = { .sun_family = AF_UNIX }; strncpy(a.sun_path, path, sizeof a.sun_path - 1); unlink(path);
    int fd = socket(AF_UNIX, SOCK_STREAM, 0);
    if (fd < 0) { perror("socket"); return 1; }
    if (bind(fd, (void *)&a, sizeof a)) { perror("bind socket"); close(fd); return 1; }
    char var[96], value[16];
    snprintf(var, sizeof var, "ANDROID_SOCKET_%s", name); snprintf(value, sizeof value, "%d", fd); setenv(var, value, 1);
    execv(cmd[0], cmd);
    perror("exec"); close(fd); return 1;
}
int main(int argc, char **argv) {
    if (argc > 4 && !strcmp(argv[1], "--socket")) return with_socket(argv[2], argv[3], argv + 4);
    if (argc < 2) return 2;
    signal(SIGPIPE, SIG_IGN);
    signal(SIGTERM, request_stop);
    signal(SIGINT, request_stop);
    struct sockaddr_un a = { .sun_family = AF_UNIX }; strncpy(a.sun_path, argv[1], sizeof a.sun_path - 1); unlink(argv[1]);
    int ls = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0);
    if (ls < 0) { perror("binderd socket"); return 1; }
    if (bind(ls, (void *)&a, sizeof a) || listen(ls, 64)) { perror("binderd"); close(ls); return 1; }
    for (int i = 0; i < NC; i++) C[i].fd = -1;
    for (;;) {
        struct pollfd p[NC + 1] = { { ls, POLLIN, 0 } }; int map[NC + 1], n = 1;
        for (int i = 0; i < NC; i++) if (C[i].fd >= 0) { p[n] = (struct pollfd){ C[i].fd, POLLIN, 0 }; map[n++] = i; }
        int ready = poll(p, n, 1000);
        if (stopping) break;
        if (ready < 0) {
            if (errno == EINTR && stopping) break;
            if (errno == EINTR) continue;
            perror("binderd: poll");
            continue;
        }
        if (p[0].revents & POLLIN) { int fd = accept4(ls, 0, 0, SOCK_CLOEXEC); if (fd >= 0) { int slot = -1; for (int i = 0; i < NC; i++) if (C[i].fd < 0) { slot = i; break; } if (slot >= 0) { memset(&C[slot], 0, sizeof C[slot]); C[slot].fd = fd; } else close(fd); } }
        for (int k = 1; k < n; k++) {
            struct conn *c = &C[map[k]];
            if (!p[k].revents || c->fd != p[k].fd) continue;
            if (c->cap - c->have < 65536) {
                int next_cap = c->have + 131072;
                char *next = realloc(c->buf, (size_t)next_cap);
                if (!next) { fprintf(stderr, "binderd: receive buffer allocation failed\n"); drop(c); break; }
                c->buf = next; c->cap = next_cap;
            }
            char ctl[CMSG_SPACE(SB_MAXFDS * sizeof(int))];
            struct iovec v = { c->buf + c->have, c->cap - c->have };
            struct msghdr m = { .msg_iov = &v, .msg_iovlen = 1, .msg_control = ctl, .msg_controllen = sizeof ctl };
            ssize_t r = recvmsg(c->fd, &m, MSG_CMSG_CLOEXEC);
            if (r <= 0) { drop(c); continue; }
            int bad_control = 0;
            for (struct cmsghdr *q = CMSG_FIRSTHDR(&m); q; q = CMSG_NXTHDR(&m, q)) {
                if (q->cmsg_level != SOL_SOCKET || q->cmsg_type != SCM_RIGHTS) continue;
                if (q->cmsg_len < CMSG_LEN(0) || (q->cmsg_len - CMSG_LEN(0)) % sizeof(int)) { bad_control = 1; break; }
                unsigned count = (unsigned)((q->cmsg_len - CMSG_LEN(0)) / sizeof(int));
                for (unsigned j = 0; j < count; j++) {
                    int received;
                    memcpy(&received, CMSG_DATA(q) + j * sizeof(int), sizeof received);
                    if (c->nfds >= SB_MAXFDS) { close(received); bad_control = 1; break; }
                    c->fds[c->nfds++] = received;
                }
                if (bad_control) break;
            }
            if (bad_control || (m.msg_flags & (MSG_CTRUNC | MSG_TRUNC))) {
                fprintf(stderr, "binderd: invalid/truncated ancillary data pid=%d\n", c->pid);
                drop(c);
                continue;
            }
            c->have += r;
            struct sb_hdr h;
            while (c->fd >= 0 && c->have >= (int)sizeof h) {
                memcpy(&h, c->buf, sizeof h);
                if ((h.flags & SB_F_MAGIC_MASK) != SB_F_MAGIC || h.len < sizeof h || h.len > (4u << 20)) {
                    fprintf(stderr, "binderd: bad frame header pid=%d len=%u flags=%08x\n", c->pid, h.len, h.flags);
                    drop(c); break;
                }
                if (c->have < (int)h.len) {
                    if (c->cap < (int)h.len) {
                        char *next = realloc(c->buf, (size_t)h.len + 65536);
                        if (!next) { fprintf(stderr, "binderd: frame allocation failed\n"); drop(c); break; }
                        c->buf = next; c->cap = (int)h.len + 65536;
                    }
                    break;
                }
                char *copy = malloc(h.len);
                if (!copy) { fprintf(stderr, "binderd: message allocation failed\n"); drop(c); break; }
                memcpy(copy, c->buf, h.len);
                memmove(c->buf, c->buf + h.len, c->have -= h.len);
                handle(c, &h, copy + sizeof h, h.len - sizeof h); free(copy);
            }
        }
        flush();
    }

    /* Clean shutdown releases queued SCM_RIGHTS, client descriptors, buffers
     * and reference/death tables before the daemon exits. */
    for (int i = 0; i < NC; i++) {
        if (C[i].fd >= 0) close(C[i].fd);
        free(C[i].buf);
        for (int j = 0; j < C[i].nfds; j++) close(C[i].fds[j]);
        C[i].fd = -1; C[i].buf = 0; C[i].nfds = 0;
    }
    while (Q) {
        struct msg *m = Q; Q = m->next;
        for (int i = 0; i < m->nfds; i++) close(m->fds[i]);
        free(m);
    }
    for (int i = 0; i < NN; i++) while (H[i]) {
        struct link *l = H[i]; H[i] = l->next; free(l);
    }
    while (D) { struct link *l = D; D = l->next; free(l); }
    close(ls);
    unlink(argv[1]);
    return 0;
}
