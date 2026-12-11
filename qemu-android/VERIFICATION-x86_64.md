# Verifikasi patch (Linux x86_64, sebelum build Android)

Tanggal: 2026-12-11. Patch: `patches/001-android-seccomp-enosys.patch`
terhadap qemu 9.1.1 (`linux-user/syscall.c`, `do_syscall()`).

## Build x86_64

- Configure: `--target-list=i386-linux-user --disable-system
  --disable-tools --disable-docs --disable-guest-agent
  --disable-capstone --disable-slirp --disable-curl --disable-libssh
  --disable-werror` (glib 2.80.0, pixman 0.42.2, meson 1.12.1).
- Hasil: `qemu-i386` 14.145.752 byte, BUILD_EXIT=0.
- Marker: `strings qemu-i386 | grep qemu-android-seccomp-enosys` → ketemu (1x).

## Program test (32-bit statis, `gcc -m32 -static`)

Memanggil ketujuh syscall guest + `pthread_create`. Hasil:

```
== 7 syscall yang harus dijawab ENOSYS oleh qemu ==
set_robust_list    nr=311 -> r=-1 errno=38 (Function not implemented) PASS
get_robust_list    nr=312 -> r=-1 errno=38 (Function not implemented) PASS
statx              nr=383 -> r=-1 errno=38 (Function not implemented) PASS
rseq               nr=386 -> r=-1 errno=38 (Function not implemented) PASS
clone3             nr=435 -> r=-1 errno=38 (Function not implemented) PASS
openat2            nr=437 -> r=-1 errno=38 (Function not implemented) PASS
faccessat2         nr=439 -> r=-1 errno=38 (Function not implemented) PASS
== pthread_create (clone3 ditolak, fallback ke clone) ==
pthread_create -> OK (thread jalan) PASS
SEMUA PASS
```

## strace host

`strace -f -e trace=set_robust_list,get_robust_list,rseq,statx,clone3,
faccessat2,openat2 ./qemu-i386 ./test` — TIDAK ADA syscall guest yang
sampai ke kernel host. Yang muncul hanya panggilan internal qemu/glibc
sendiri (set_robust_list/rseq/clone3 oleh thread qemu sendiri, alamat
host 0x7196..., return 0) — itu wajar di build glibc dan tidak berlaku
untuk build Android (Bionic; binary Android yang lama terbukti jalan
sampai guest start tanpa mati di startup).

## qemu -strace

`qemu-i386 -strace ./test` mencatat 26 baris untuk syscall lain
(brk, set_thread_area, ...) dan 0 baris untuk ketujuh syscall yang
di-intercept — sesuai desain (intercept ada SEBELUM logging di
`do_syscall()`, seperti disarankan panduan Claude poin 1).

## Koreksi terhadap panduan Claude

- rseq i386 = **386** (dari `linux-user/i386/syscall_32.tbl`), BUKAN
  334 (itu nomor x86_64) dan bukan 387. Patch memakai macro
  `TARGET_NR_*` sehingga sudah benar.
- Panduan Claude mengharapkan `qemu -strace` menampilkan
  `= -1 ENOSYS`, tapi karena intercept ada sebelum logging, syscall
  yang di-intercept tidak muncul di `-strace` sama sekali. Bukti
  yang benar adalah output langsung program test (di atas).
