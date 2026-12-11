/*
 * libsigsysnet.so — SIGSYS net untuk qemu-i386 di Android.
 *
 * Masalah: Android memasang seccomp-BPF whitelist di semua proses aplikasi.
 * Saat qemu meneruskan syscall guest glibc yang tidak ada di whitelist
 * (set_robust_list, rseq, ...) ke kernel, kernel membunuh proses dengan
 * SIGSYS (exit 159), bukan mengembalikan -ENOSYS. Akibatnya qemu mati
 * sebelum samp03svr sempat jalan — padahal glibc baik-baik saja kalau
 * syscall itu dijawab -ENOSYS (dia punya jalur fallback).
 *
 * Library ini di-load ke dalam proses QEMU via LD_PRELOAD (sisi host, bukan
 * -E LD_PRELOAD milik guest). Constructor memasang handler SIGSYS yang
 * mengubah trap seccomp menjadi return -ENOSYS. Library ini juga
 * meng-interpose sigaction()/signal() supaya signal_init() milik qemu tidak
 * diam-diam mengganti handler SIGSYS kami: untuk SIGSYS kami tetap pakai
 * handler kami (dan meneruskan SIGSYS non-seccomp ke handler qemu), sinyal
 * lain diteruskan ke sigaction() asli.
 *
 * Hanya arm64 yang diimplementasikan penuh (qemu-i386 di app ini hanya
 * untuk arm64). Untuk ABI lain constructor tidak melakukan apa-apa.
 */

#define _GNU_SOURCE
#include <dlfcn.h>
#include <errno.h>
#include <signal.h>
#include <stddef.h>
#include <stdint.h>
#include <string.h>

#if defined(__aarch64__)
#include <sys/ucontext.h>
#endif

typedef int (*real_sigaction_fn)(int, const struct sigaction *,
                                 struct sigaction *);
typedef void (*sighandler_fn)(int);

static real_sigaction_fn g_real_sigaction;
static struct sigaction g_qemu_sigsys_act;
static int g_have_qemu_sigsys_act;

static real_sigaction_fn real_sigaction(void) {
    if (g_real_sigaction == NULL) {
        g_real_sigaction =
            (real_sigaction_fn)dlsym(RTLD_NEXT, "sigaction");
    }
    return g_real_sigaction;
}

/* Handler SIGSYS: ubah trap seccomp jadi -ENOSYS. */
static void sigsys_handler(int sig, siginfo_t *info, void *ucontext) {
#if defined(__aarch64__)
    if (info != NULL && info->si_code == SYS_SECCOMP && ucontext != NULL) {
        ucontext_t *uc = (ucontext_t *)ucontext;
        /* x0 = return value syscall; pc += 4 lewati instruksi svc. */
        uc->uc_mcontext.regs[0] = (uint64_t)(int64_t)(-ENOSYS);
        uc->uc_mcontext.pc += 4;
        return;
    }
#endif
    /* Bukan trap seccomp (mis. SIGSYS dikirim via kill): teruskan ke
     * handler qemu kalau ada. */
    if (g_have_qemu_sigsys_act) {
        const struct sigaction *act = &g_qemu_sigsys_act;
        if ((act->sa_flags & SA_SIGINFO) != 0 &&
            act->sa_sigaction != NULL) {
            act->sa_sigaction(sig, info, ucontext);
            return;
        }
        if (act->sa_handler != NULL && act->sa_handler != SIG_DFL &&
            act->sa_handler != SIG_IGN) {
            act->sa_handler(sig);
            return;
        }
    }
    /* Tidak ada handler qemu: kembalikan ke default (proses mati seperti
     * biasa). */
    {
        struct sigaction dfl;
        memset(&dfl, 0, sizeof(dfl));
        dfl.sa_handler = SIG_DFL;
        sigemptyset(&dfl.sa_mask);
        real_sigaction_fn real_sa = real_sigaction();
        if (real_sa != NULL) {
            real_sa(SIGSYS, &dfl, NULL);
        }
        raise(SIGSYS);
    }
}

static void install_sigsys_handler(void) {
    real_sigaction_fn real_sa = real_sigaction();
    if (real_sa == NULL) {
        return;
    }
    struct sigaction act;
    memset(&act, 0, sizeof(act));
    act.sa_sigaction = sigsys_handler;
    act.sa_flags = SA_SIGINFO;
    sigemptyset(&act.sa_mask);
    real_sa(SIGSYS, &act, NULL);
}

/* Interpose sigaction(): jaga handler SIGSYS kami dari signal_init() qemu. */
int sigaction(int signum, const struct sigaction *act,
              struct sigaction *oldact) {
    real_sigaction_fn real_sa = real_sigaction();
    if (real_sa == NULL) {
        errno = ENOSYS;
        return -1;
    }
    if (signum == SIGSYS && act != NULL) {
        /* Simpan handler qemu untuk chaining, tapi tetap pasang handler
         * kami. */
        g_qemu_sigsys_act = *act;
        g_have_qemu_sigsys_act = 1;
        struct sigaction mine;
        memset(&mine, 0, sizeof(mine));
        mine.sa_sigaction = sigsys_handler;
        mine.sa_flags = SA_SIGINFO;
        sigemptyset(&mine.sa_mask);
        return real_sa(SIGSYS, &mine, oldact);
    }
    return real_sa(signum, act, oldact);
}

/* Interpose signal() juga, untuk jaga-jaga kalau ada yang pakai API lama. */
sighandler_fn signal(int signum, sighandler_fn handler) {
    if (signum == SIGSYS && handler != SIG_DFL && handler != SIG_IGN) {
        struct sigaction act;
        memset(&act, 0, sizeof(act));
        act.sa_handler = handler;
        sigemptyset(&act.sa_mask);
        struct sigaction old;
        if (sigaction(SIGSYS, &act, &old) == 0) {
            return old.sa_handler;
        }
        return SIG_ERR;
    }
    {
        typedef sighandler_fn (*real_signal_fn)(int, sighandler_fn);
        static real_signal_fn real_signal;
        if (real_signal == NULL) {
            real_signal = (real_signal_fn)dlsym(RTLD_NEXT, "signal");
        }
        if (real_signal == NULL) {
            return SIG_ERR;
        }
        return real_signal(signum, handler);
    }
}

__attribute__((constructor)) static void sigsysnet_init(void) {
#if defined(__aarch64__)
    install_sigsys_handler();
#endif
}
