#include <fcntl.h>
#include <linux/ashmem.h>
#include <linux/futex.h>
#include <stdio.h>
#include <sys/ioctl.h>
#include <sys/mman.h>
#include <sys/syscall.h>
#include <sys/wait.h>
#include <unistd.h>
int main(void) {
    int fd = open("/dev/ashmem", O_RDWR); ioctl(fd, ASHMEM_SET_SIZE, 4096);
    int *a = mmap(0, 4096, PROT_READ | PROT_WRITE, MAP_SHARED, fd, 0);
    if (!fork()) { int *b = mmap(0, 4096, PROT_READ | PROT_WRITE, MAP_SHARED, fd, 0); sleep(2); *b = 1; syscall(SYS_futex, b, FUTEX_WAKE, 1, 0, 0, 0); _exit(0); }
    struct timespec t = { 20, 0 }; long r = syscall(SYS_futex, a, FUTEX_WAIT, 0, &t, 0, 0);
    printf("FUTEX fd=%d wait=%ld value=%d\n", fd, r, *a); wait(0); return 0;
}
