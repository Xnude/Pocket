cmake_minimum_required(VERSION 3.22.1)

project("sigsysnet")

# libsigsysnet.so: SIGSYS net untuk qemu-i386 di Android (lihat sigsys_net.c).
# Dibangun untuk tiap ABI di abiFilters; implementasi penuh hanya untuk arm64.
add_library(sigsysnet SHARED sigsys_net.c)

target_link_libraries(sigsysnet dl)
