# qemu-android — patch + build qemu-i386 untuk Android

Pocket menjalankan `samp03svr` (32-bit x86) lewat `libqemu_i386.so`
(QEMU 9.1.1 linux-user). Di Android, seccomp-BPF whitelist membunuh
proses dengan SIGSYS (exit 159) saat qemu meneruskan syscall guest
glibc (`set_robust_list`, `rseq`, ...) ke kernel.

## Kenapa bukan filter seccomp / handler SIGSYS

- Handler SIGSYS via LD_PRELOAD kalah dari `signal_init()` qemu
  (qemu memasang `host_signal_handler` sendiri, tanpa penanganan
  SIGSYS).
- Filter seccomp tambahan tidak bisa membatalkan kill Android: kernel
  memakai aksi precedence TERTINGGI dari semua filter
  (`KILL_PROCESS > KILL_THREAD > TRAP > ERRNO > ...`), jadi
  KILL/TRAP Android selalu menang atas ERRNO.
  (Dokumen resmi kernel: `Documentation/userspace-api/seccomp_filter.rst`.)

## Fix: patch qemu (satu-satunya yang benar)

`patches/001-android-seccomp-enosys.patch` mencegat ketujuh syscall
guest di awal `do_syscall()` (`linux-user/syscall.c`) dan langsung
mengembalikan `-TARGET_ENOSYS` TANPA memanggil syscall host. glibc
memakai jalur fallback untuk semuanya.

Nomor syscall GUEST (i386) — dari `linux-user/i386/syscall_32.tbl`
qemu 9.1.1 (BUKAN nomor arm64/x86_64):

| syscall           | i386 |
|-------------------|------|
| set_robust_list   | 311  |
| get_robust_list   | 312  |
| statx             | 383  |
| rseq              | 386  |
| clone3            | 435  |
| openat2           | 437  |
| faccessat2        | 439  |

Catatan: rseq i386 = **386**, bukan 334 (334 itu nomor x86_64).
Patch memakai macro `TARGET_NR_*` (bukan hardcode), masing-masing
dijaga `#ifdef`.

String penanda di binary (cek dengan `strings`):
`qemu-android-seccomp-enosys`

## Patch 002: kompatibilitas Bionic (`002-android-bionic-compat.patch`)

Bionic (libc Android) tidak punya dua hal yang dipakai qemu
linux-user, sehingga build gagal di `linux-user/mmap.c` dan
`linux-user/signal.c` (340/342 target berhasil, hanya 2 file ini
gagal):

- **SysV shared memory** (`shmctl`/`shmat`/`shmdt`): Bionic tidak
  menyediakannya. `target_shmat()`/`target_shmdt()` di-stub jadi
  `return -TARGET_ENOSYS` di bawah `#ifdef __ANDROID__` (guest
  tidak memakainya).
- **`sigorset()`**: fungsi glibc yang tidak ada di Bionic. Diganti
  helper `qemu_sigorset()` (OR dua sigset lewat
  `sigismember`/`sigaddset`) + `#define sigorset qemu_sigorset`,
  juga di bawah `#ifdef __ANDROID__`.
- **POSIX message queues** (`<mqueue.h>`, `mq_open`/`mq_unlink`/
  `mq_timedsend`/…): Bionic tidak punya header maupun fungsinya.
  Kedua guard `#if defined(TARGET_NR_mq_open) &&
  defined(__NR_mq_open)` di `linux-user/syscall.c` (include +
  helper, dan semua case mq di `do_syscall1`) ditambah
  `&& !defined(__ANDROID__)`, jadi di Android case mq tidak
  dikompilasi dan guest otomatis mendapat `-ENOSYS` dari
  `default:` di `do_syscall1` (guest tidak memakai mq).
- **SysV IPC** (`semget`/`semctl`/`msgget`/`msgctl`/`shmget`/
  `shmctl`): Bionic tidak punya fungsinya (struct-nya ada,
  fungsinya tidak). Di-stub sebagai fungsi `static` yang
  mengembalikan `-1` + `errno = ENOSYS` di `linux-user/syscall.c`
  (guest tidak memakai SysV IPC). Definisi `union semun` qemu
  dibungkus `#ifndef __ANDROID__` karena Bionic `<sys/sem.h>`
  sudah mendefinisikannya (redefinition error).
- **`struct host_termios`**: NDK `<linux/termios.h>` tidak
  mendefinisikan `struct termios`, sehingga `#define termios
  host_termios` membuat `struct host_termios` incomplete.
  Didefinisikan langsung di `linux-user/syscall.c` (layout
  standar Linux) di bawah `#ifdef __ANDROID__`.
- **Fungsi lain yang tidak ada di Bionic** (`futimesat`,
  `vhangup`, `setdomainname`): di-stub `static` yang
  mengembalikan `-1` + `errno = ENOSYS` (guest tidak
  memakainya).
- **Nama field struct IPC**: `struct msqid_ds` Bionic memakai
  `msg_cbytes`, bukan `__msg_cbytes` (glibc). Dua baris di
  `target_to_host_msqid_ds`/`host_to_target_msqid_ds` yang
  mengakses field host diganti kondisional di bawah
  `#ifdef __ANDROID__`.

Kedua patch hanya aktif saat `__ANDROID__` terdefinisi (NDK clang),
jadi build Linux biasa tidak berubah.

## Verifikasi tanpa HP (wajib sebelum kirim APK)

Build qemu-i386 dari source yang sudah dipatch di Linux x86_64,
jalankan program test 32-bit statis yang memanggil ketujuh syscall
dan `pthread_create`:

- Ketujuh syscall harus kembali `-1 ENOSYS` (errno 38).
- `pthread_create` harus tetap jalan (clone3 ditolak, glibc jatuh
  ke `clone`).
- `strace` host: tidak ada syscall guest yang sampai ke kernel
  (hanya panggilan internal qemu/glibc sendiri yang muncul).

## Build Android (CI)

Workflow `.github/workflows/build-qemu-android.yml` (manual /
`workflow_dispatch`):

1. Unduh qemu 9.1.1, terapkan patch di atas.
2. Build dari source (static) untuk Android arm64 (API 24, NDK r27):
   zlib → libffi → pcre2 → glib. pixman TIDAK diperlukan
   (`--disable-system`).
3. Cross-compile qemu `--target-list=i386-linux-user` dengan meson
   cross file (system `android`, cpu `aarch64`, clang NDK).
   qemu di-link statis terhadap glib dkk, dinamis terhadap Bionic.
4. Output: `libqemu_i386.so` (artifact `libqemu_i386-patched-android`).

File hasil build diganti ke `app/src/main/jniLibs/arm64-v8a/libqemu_i386.so`
(drop-in replacement), lalu build APK seperti biasa
(`build-debug-apk.yml`).
