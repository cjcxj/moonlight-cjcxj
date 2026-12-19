// Synthetic RTSP-sized responses only. Use POLLPRI to identify a missing urgent byte.
#include <arpa/inet.h>
#include <netinet/tcp.h>
#include <poll.h>
#include <stdio.h>
#include <stdlib.h>
#include <unistd.h>

int main(int argc, char **argv) {
    if (argc != 4) return 1;
    int count = atoi(argv[1]), inline_data = atoi(argv[2]), length = atoi(argv[3]);
    struct sockaddr_in addr = {.sin_family = AF_INET, .sin_port = htons(49756)};
    inet_pton(AF_INET, "10.0.2.2", &addr.sin_addr);
    for (int i = 0; i < count; i++) {
        int fd = socket(AF_INET, SOCK_STREAM, 0), mss = 536, yes = 1;
        if (setsockopt(fd, IPPROTO_TCP, TCP_MAXSEG, &mss, sizeof(mss)) ||
            connect(fd, (struct sockaddr*)&addr, sizeof(addr)) ||
            setsockopt(fd, IPPROTO_TCP, TCP_NODELAY, &yes, sizeof(yes)) ||
            (inline_data && setsockopt(fd, SOL_SOCKET, SO_OOBINLINE, &yes, sizeof(yes)))) return 2;
        unsigned char buf[16384] = {0};
        if (send(fd, buf, 160, 0) != 160) return 3;
        int pos = 0, urgent = -1;
        for (;;) {
            struct pollfd p = {fd, POLLIN | (urgent < 0 ? POLLPRI : 0), 0};
            if (poll(&p, 1, 3000) < 1 || pos >= sizeof(buf)) return 4;
            if (p.revents & POLLPRI) {
                unsigned char byte;
                urgent = recv(fd, &byte, 1, MSG_OOB | MSG_DONTWAIT) == 1 ? byte : 0;
            }
            int got = recv(fd, buf + pos, sizeof(buf) - pos, 0);
            if (got < 0) return 5;
            if (!got) break;
            pos += got;
        }
        close(fd);
        for (int j = 0; j < pos; j++) if (buf[j] != j % 251 + 1) return 6;
        printf("%d %d\n", pos, urgent);
        if (inline_data && pos != length) return 7;
    }
}
