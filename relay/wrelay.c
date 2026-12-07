/* wrelay — 手表端微型中继（绕过 MTK adbd reverse bug）
 *
 * 背景：Archos teemo 手表 (MTK, Android 7.1.1) 的 adbd 处理
 *       reverse:forward 时返回 "more than one device/emulator"
 *       （设备端已知 bug，scrcpy#5/#900 同款），adb reverse 不可用。
 *
 * 方案：本程序运行在手表上（adb shell 权限即可），监听
 *       127.0.0.1:8717 供 DeepSeek 手表应用连接；应用流量经
 *       stdin/stdout（由主机 adb exec-out 提供的双向管道）与
 *       主机驱动 host_relay.py 通信，由后者转发到本机 zysher。
 *
 * 帧协议（双向一致，大端）：
 *   [1B type][4B length][payload]
 *   type 1 = OPEN  新的应用连接已 accept
 *   type 2 = DATA  payload 为数据
 *   type 3 = CLOSE 发送方的写方向已结束（对端应理解为半关闭）
 *
 * 串行单连接：一次只服务一个应用连接，关闭后再 accept 下一个。
 * （手表应用 UI 单线程发起 HTTP 请求，串行足够。）
 *
 * 编译：arm-linux-gnueabihf-gcc -static -O2 -o wrelay wrelay.c
 */

#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>
#include <errno.h>
#include <signal.h>
#include <stdint.h>
#include <fcntl.h>
#include <sys/types.h>
#include <sys/socket.h>
#include <sys/select.h>
#include <netinet/in.h>
#include <arpa/inet.h>

#define LISTEN_PORT 8717
#define BUF_SIZE    (128 * 1024)

#define T_OPEN  1
#define T_DATA  2
#define T_CLOSE 3

static int write_all(int fd, const void *buf, size_t n) {
    const unsigned char *p = (const unsigned char *)buf;
    while (n > 0) {
        ssize_t w = write(fd, p, n);
        if (w < 0) {
            if (errno == EINTR) continue;
            return -1;
        }
        p += w;
        n -= (size_t)w;
    }
    return 0;
}

static int send_frame(int fd, unsigned char type,
                      const unsigned char *payload, uint32_t len) {
    unsigned char hdr[5];
    hdr[0] = type;
    hdr[1] = (unsigned char)(len >> 24);
    hdr[2] = (unsigned char)(len >> 16);
    hdr[3] = (unsigned char)(len >> 8);
    hdr[4] = (unsigned char)(len);
    if (write_all(fd, hdr, 5) < 0) return -1;
    if (len > 0 && write_all(fd, payload, len) < 0) return -1;
    return 0;
}

/* ---- stdin 帧解析器（流式，处理任意粘包/拆包） ---- */
typedef struct {
    unsigned char buf[BUF_SIZE];
    size_t fill;                 /* buf 中已有字节数 */
    unsigned char payload[BUF_SIZE];
    int have_hdr;
    unsigned char ftype;
    uint32_t flen;
} framer_t;

/* 从 framer 取出一条完整帧；返回 1=有帧, 0=数据不足, -1=stdin 结束/错误 */
static int framer_next(framer_t *fr, unsigned char *type,
                       const unsigned char **payload, uint32_t *len) {
    for (;;) {
        if (!fr->have_hdr) {
            if (fr->fill >= 5) {
                fr->ftype = fr->buf[0];
                fr->flen = ((uint32_t)fr->buf[1] << 24)
                         | ((uint32_t)fr->buf[2] << 16)
                         | ((uint32_t)fr->buf[3] << 8)
                         |  (uint32_t)fr->buf[4];
                if (fr->flen > BUF_SIZE) return -1;   /* 帧过大：协议错 */
                memmove(fr->buf, fr->buf + 5, fr->fill - 5);
                fr->fill -= 5;
                fr->have_hdr = 1;
            }
        }
        if (fr->have_hdr) {
            if (fr->flen == 0) {
                *type = fr->ftype; *len = 0; *payload = NULL;
                fr->have_hdr = 0;
                return 1;
            }
            if (fr->fill >= fr->flen) {
                memcpy(fr->payload, fr->buf, fr->flen);
                memmove(fr->buf, fr->buf + fr->flen, fr->fill - fr->flen);
                fr->fill -= fr->flen;
                *type = fr->ftype; *len = fr->flen; *payload = fr->payload;
                fr->have_hdr = 0;
                return 1;
            }
        }
        /* 数据不足，继续读 stdin */
        ssize_t r = read(STDIN_FILENO, fr->buf + fr->fill,
                         BUF_SIZE - fr->fill);
        if (r < 0) {
            if (errno == EINTR) continue;
            return -1;
        }
        if (r == 0) return -1;   /* 主机通道关闭 */
        fr->fill += (size_t)r;
    }
}

int main(int argc, char **argv) {
    int listen_port = (argc > 1) ? atoi(argv[1]) : LISTEN_PORT;
    signal(SIGPIPE, SIG_IGN);
    setvbuf(stdout, NULL, _IONBF, 0);

    int ls = socket(AF_INET, SOCK_STREAM, 0);
    if (ls < 0) { perror("socket"); return 1; }
    int one = 1;
    setsockopt(ls, SOL_SOCKET, SO_REUSEADDR, &one, sizeof(one));

    struct sockaddr_in sa;
    memset(&sa, 0, sizeof(sa));
    sa.sin_family = AF_INET;
    sa.sin_addr.s_addr = htonl(INADDR_LOOPBACK);
    sa.sin_port = htons(listen_port);
    if (bind(ls, (struct sockaddr *)&sa, sizeof(sa)) < 0) {
        perror("bind"); return 1;
    }
    if (listen(ls, 4) < 0) { perror("listen"); return 1; }

    for (;;) {
        int c = accept(ls, NULL, NULL);
        if (c < 0) {
            if (errno == EINTR) continue;
            perror("accept");
            return 1;
        }
        if (send_frame(STDOUT_FILENO, T_OPEN, NULL, 0) < 0) {
            close(c);
            return 1;            /* 主机通道没了，退出让驱动重启 */
        }

        /* 双向桥接：app(c) <-> 主机(stdin/stdout) */
        framer_t fr;
        memset(&fr, 0, sizeof(fr));
        int app_eof_sent = 0;    /* app 的 FIN 是否已用 CLOSE 通知主机 */
        int host_closed = 0;     /* 主机是否已 CLOSE */
        int done = 0;

        while (!done) {
            fd_set rf;
            FD_ZERO(&rf);
            FD_SET(c, &rf);
            if (!host_closed) FD_SET(STDIN_FILENO, &rf);
            int maxfd = c > STDIN_FILENO ? c : STDIN_FILENO;

            struct timeval tv = {1, 0};   /* 周期性回来检查状态 */
            if (select(maxfd + 1, &rf, NULL, NULL, &tv) < 0) {
                if (errno == EINTR) continue;
                break;
            }

            if (!host_closed && FD_ISSET(STDIN_FILENO, &rf)) {
                unsigned char type;
                const unsigned char *payload;
                uint32_t len;
                int r = framer_next(&fr, &type, &payload, &len);
                if (r < 0) { done = 1; break; }   /* 通道断开 */
                if (type == T_DATA) {
                    if (len > 0 && write_all(c, payload, len) < 0) {
                        /* 应用把连接关了：通知主机并结束本连接 */
                        send_frame(STDOUT_FILENO, T_CLOSE, NULL, 0);
                        done = 1;
                        break;
                    }
                } else if (type == T_CLOSE) {
                    shutdown(c, SHUT_WR);         /* 主机写方向结束 */
                    host_closed = 1;
                    /* 若 app 的 EOF 也已送达，可以收尾 */
                    if (app_eof_sent) { done = 1; break; }
                }
            }

            if (FD_ISSET(c, &rf)) {
                unsigned char buf[BUF_SIZE];
                ssize_t r = read(c, buf, sizeof(buf));
                if (r < 0) {
                    if (errno == EINTR) continue;
                    r = 0;
                }
                if (r == 0) {
                    /* 应用半关闭：转告主机 */
                    if (!app_eof_sent) {
                        if (send_frame(STDOUT_FILENO, T_CLOSE, NULL, 0) < 0) {
                            done = 1; break;
                        }
                        app_eof_sent = 1;
                        shutdown(c, SHUT_RD);
                    }
                    if (host_closed) { done = 1; break; }
                } else if (!app_eof_sent) {
                    if (send_frame(STDOUT_FILENO, T_DATA, buf, (uint32_t)r) < 0) {
                        done = 1; break;
                    }
                }
            }
        }
        close(c);
    }
    /* not reached */
    return 0;
}
