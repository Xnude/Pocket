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
 * -E LD_PRELOAD milik guest). Constructor memasang DUA lapis pertahanan:
 *
 *  1. Filter seccomp (utama): via prctl(PR_SET_SECCOMP) dipasang filter
 *     tambahan yang mengembalikan -ENOSYS untuk syscall yang diblokir
 *     Android (set_robust_list, get_robust_list, rseq, statx, clone3,
 *     faccessat2, openat2). Filter dievaluasi dari yang terbaru, jadi
 *     filter ini berjalan SEBELUM filter bawaan Android yang akan
 *     membunuh proses — syscall dijawab ENOSYS dan glibc memakai
 *     fallback-nya. Ini bekerja tanpa peduli signal handler qemu.
 *
 *  2. Handler SIGSYS (cadangan): mengubah trap seccomp menjadi return
 *     -ENOSYS. Library ini juga meng-interpose sigaction()/signal()
 *     supaya signal_init() milik qemu tidak diam-diam mengganti handler
 *     SIGSYS kami.
 *
 * Constructor juga menulis satu baris ke stderr supaya kelihatan di log
 * apakah library ini benar-benar ter-load di proses qemu.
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
#include <unistd.h>

#if defined(__aarch64__)
#include <sys/ucontext.h>
#include <sys/prctl.h>
#include <sys/syscall.h>
#include <linux/audit.h>
#include <linux/filter.h>
#include <linux/seccomp.h>
#endif

/* Nomor syscall arm64 (dipakai kalau macro SYS_ tidak tersedia). */
#ifndef SYS_set_robust_list
#define SYS_set_robust_list 99
#endif
#ifndef SYS_get_robust_list
#define SYS_get_robust_list 100
#endif
#ifndef SYS_rseq
#define SYS_rseq 293
#endif
#ifndef SYS_statx
#define SYS_statx 291
#endif
#ifndef SYS_clone3
#define SYS_clone3 435
#endif
#ifndef SYS_faccessat2
#define SYS_faccessat2 439
#endif
#ifndef SYS_openat2
#define SYS_openat2 437
#endif

typedef int (*real_sigaction_fn)(int, const struct sigaction *,
                                 struct sigaction *);
typedef void (*sighandler_fn)(int);

static real_sigaction_fn g_real_sigaction;
static struct sigaction g_qemu_sigsys_act;
static int g_have_qemu_sigsys_act;

static void log_line(const char *msg) {
    size_t len = strlen(msg);
    /* write() aman dipakai di constructor / signal handler. */
    ssize_t ignored = write(STDERR_FILENO, msg, len);
    (void)ignored;
}

static real_sigaction_fn real_sigaction(void) {
    if (g_real_sigaction == NULL) {
        g_real_sigaction =
            (real_sigaction_fn)dlsym(RTLD_NEXT, "sigaction");
    }
    return g_real_sigaction;
}

#if defined(__aarch64__)
/*
 * Pasang filter seccomp yang menjawab -ENOSYS untuk syscall yang diblokir
 * Android, supaya tidak sampai ke filter bawaan yang membunuh proses.
 * Return 0 kalau berhasil, -1 kalau gagal (errno disetel).
 */
static int install_seccomp_filter(void) {
    /* Satu entri per syscall: kalau nr cocok, return ENOSYS. */
#define SECOMP_DENY(nr)                                                     \
    BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, (nr), 0, 1),                        \
    BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_ERRNO | (ENOSYS & 0xffff))

    static struct sock_filter filter[] = {
        /* Hanya proses syscall arm64; yang lain biarkan lewat. */
        BPF_STMT(BPF_LD | BPF_W | BPF_ABS,
                 offsetof(struct seccomp_data, arch)),
        BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, AUDIT_ARCH_AARCH64, 1, 0),
        BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_ALLOW),
        /* Nomor syscall. */
        BPF_STMT(BPF_LD | BPF_W | BPF_ABS,
                 offsetof(struct seccomp_data, nr)),
        SECOMP_DENY(SYS_set_robust_list),
        SECOMP_DENY(SYS_get_robust_list),
        SECOMP_DENY(SYS_rseq),
        SECOMP_DENY(SYS_statx),
        SECOMP_DENY(SYS_clone3),
        SECOMP_DENY(SYS_faccessat2),
        SECOMP_DENY(SYS_openat2),
        BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_ALLOW),
    };
#undef SECOMP_DENY

    struct sock_fprog prog;
    memset(&prog, 0, sizeof(prog));
    prog.len = (unsigned short)(sizeof(filter) / sizeof(filter[0]));
    prog.filter = filter;

    /* Wajib sebelum memasang filter tanpa CAP_SYS_ADMIN. */
    if (prctl(PR_SET_NO_NEW_PRIVS, 1, 0, 0, 0) != 0) {
        return -1;
    }
    if (prctl(PR_SET_SECCOMP, SECCOMP_MODE_FILTER, &prog) != 0) {
        return -1;
    }
    return 0;
}
#endif /* __aarch64__ */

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
    if (install_seccomp_filter() == 0) {
        log_line("sigsysnet: filter seccomp terpasang "
                 "(set_robust_list/rseq/statx/clone3 -> ENOSYS)\n");
    } else {
        log_line("sigsysnet: GAGAL pasang filter seccomp, "
                 "lanjut hanya dengan handler SIGSYS\n");
    }
    install_sigsys_handler();
#endif
}
