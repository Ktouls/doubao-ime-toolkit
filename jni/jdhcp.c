/* jdhcp.c - read-only virtual common phrase lookup hook for Doubao IME 1.5.10
 * Hooks libshell CommonPhraseDict lookups (1.5.11: base+0x6d73f8, base+0x6d75d0; 1.5.10: 0x6be47c, 0x6be654)
 * and appends virtual CommonPhraseRecord items from a binary dict file.
 * No persistence, no sync.
 */
typedef unsigned char u8;
typedef unsigned short u16;
typedef unsigned int u32;
typedef unsigned long u64;
typedef signed long i64;

extern void *malloc(u64);
extern void free(void *);

#define SYS_openat 56
#define SYS_close 57
#define SYS_read 63
#define SYS_write 64
#define SYS_lseek 62
#define SYS_mmap 222
#define SYS_mprotect 226

static long syscall6(long n, long a, long b, long c, long d, long e, long f) {
    register long x0 __asm__("x0") = a;
    register long x1 __asm__("x1") = b;
    register long x2 __asm__("x2") = c;
    register long x3 __asm__("x3") = d;
    register long x4 __asm__("x4") = e;
    register long x5 __asm__("x5") = f;
    register long x8 __asm__("x8") = n;
    __asm__ volatile("svc #0" : "+r"(x0) : "r"(x1), "r"(x2), "r"(x3), "r"(x4), "r"(x5), "r"(x8) : "memory");
    return x0;
}
static long sc_openat(int dirfd, const char *path, int flags) {
    return syscall6(SYS_openat, dirfd, (long)path, flags, 0644, 0, 0);
}
static long sc_read(int fd, void *buf, long len) { return syscall6(SYS_read, fd, (long)buf, len, 0, 0, 0); }
static long sc_write(int fd, const void *buf, long len) { return syscall6(SYS_write, fd, (long)buf, len, 0, 0, 0); }
static long sc_close(int fd) { return syscall6(SYS_close, fd, 0, 0, 0, 0, 0); }
static long sc_mmap(long len, int prot, int flags, int fd, long off) {
    return syscall6(SYS_mmap, 0, len, prot, flags, fd, off);
}
static long sc_mprotect(long addr, long len, int prot) { return syscall6(SYS_mprotect, addr, len, prot, 0, 0, 0); }

static u64 slen(const char *s) { u64 n = 0; while (s[n]) n++; return n; }
static void scpy(char *d, const char *s) { while (*s) *d++ = *s++; *d = 0; }
static void sapp(char *d, const char *s) { while (*d) d++; while (*s) *d++ = *s++; *d = 0; }
static void app_num(char *d, u64 v) {
    char tmp[24]; int n = 0;
    if (!v) { sapp(d, "0"); return; }
    while (v) { tmp[n++] = (char)('0' + (v % 10)); v /= 10; }
    while (n) { char c = tmp[--n]; u64 l = slen(d); d[l] = c; d[l+1] = 0; }
}
static void app_hex(char *d, u64 v) {
    const char *hx = "0123456789abcdef";
    u64 l = slen(d); d[l++] = '0'; d[l++] = 'x';
    int started = 0;
    for (int i = 15; i >= 0; i--) {
        int x = (int)((v >> (i * 4)) & 15);
        if (x || started || i == 0) { d[l++] = hx[x]; started = 1; }
    }
    d[l] = 0;
}

static const char *LOG_PATH = "/data/user/0/com.bytedance.android.doubaoime/files/jdh_cp_native.log";
static void logmsg(const char *msg) {
    long fd = sc_openat(-100, LOG_PATH, 0x441 /* WRONLY|CREAT|APPEND */);
    if (fd < 0) return;
    sc_write((int)fd, msg, (long)slen(msg));
    sc_write((int)fd, "\n", 1);
    sc_close((int)fd);
}
static void logkv(const char *k, const char *v) {
    char buf[512]; scpy(buf, "[JDHCP] "); sapp(buf, k); sapp(buf, "="); sapp(buf, v ? v : "(null)");
    logmsg(buf);
}
static void logkvnum(const char *k, u64 v) {
    char buf[256]; scpy(buf, "[JDHCP] "); sapp(buf, k); sapp(buf, "="); app_num(buf, v); logmsg(buf);
}
static void logkvhex(const char *k, u64 v) {
    char buf[256]; scpy(buf, "[JDHCP] "); sapp(buf, k); sapp(buf, "="); app_hex(buf, v); logmsg(buf);
}

/* ---------------- virtual dictionary ---------------- */
static const char *DICT_PATH = "/data/user/0/com.bytedance.android.doubaoime/files/jdh_cp_native.bin";
static const u8 *g_dict = 0;
static u32 g_count = 0;
static const u8 *g_offsets = 0; /* u32 offsets from start of file */

static int dict_load(void) {
    if (g_dict) return 1;
    long fd = sc_openat(-100, DICT_PATH, 0);
    if (fd < 0) { logkvnum("dict_open_fail", (u64)(-fd)); return 0; }
    /* lseek SEEK_END */
    long size = syscall6(SYS_lseek, fd, 0, 2, 0, 0, 0);
    if (size < 32) { sc_close((int)fd); logkvnum("dict_size_bad", (u64)size); return 0; }
    long addr = sc_mmap(size, 1 /*PROT_READ*/, 2 /*MAP_PRIVATE*/, (int)fd, 0);
    if (addr < 0 && addr > -4096) { sc_close((int)fd); logkvnum("dict_mmap_fail", (u64)(-addr)); return 0; }
    const u8 *p = (const u8 *)addr;
    static const char magic[8] = {'J','D','H','C','P','B','0','1'};
    for (int i = 0; i < 8; i++) if (p[i] != (u8)magic[i]) { sc_close((int)fd); logmsg("[JDHCP] dict_magic_bad"); return 0; }
    g_count = (u32)p[8] | ((u32)p[9] << 8) | ((u32)p[10] << 16) | ((u32)p[11] << 24);
    g_offsets = p + 12;
    g_dict = p;
    sc_close((int)fd);
    logkvnum("dict_loaded_count", g_count);
    return 1;
}

/* 重新加载词库：先让 dict_load 重走一次 mmap（旧映射保留不再 munmap，泄漏一次无害）。 */
static int dict_reload(void) {
    g_dict = 0;
    g_count = 0;
    g_offsets = 0;
    return dict_load();
}

/* binary search: returns entry offset or 0 */
static const u8 *dict_find(const char *code, u64 clen) {
    if (!dict_load()) return 0;
    u32 lo = 0, hi = g_count;
    while (lo < hi) {
        u32 mid = lo + (hi - lo) / 2;
        u32 off = (u32)g_offsets[mid*4] | ((u32)g_offsets[mid*4+1] << 8) | ((u32)g_offsets[mid*4+2] << 16) | ((u32)g_offsets[mid*4+3] << 24);
        const u8 *e = g_dict + off;
        u16 elen = (u16)(e[0] | (e[1] << 8));
        u64 n = elen < clen ? elen : clen;
        int cmp = 0;
        for (u64 i = 0; i < n; i++) { int a = e[4+i], b = (u8)code[i]; if (a != b) { cmp = a < b ? -1 : 1; break; } }
        if (cmp == 0) cmp = (elen < clen) ? -1 : (elen > clen ? 1 : 0);
        if (cmp == 0) return e;
        if (cmp < 0) lo = mid + 1; else hi = mid;
    }
    return 0;
}

/* ---------------- CommonPhraseRecord layout helpers ---------------- */
/* record size 0x80; strings at 0x18 and 0x40; flags 0x30/0x31; int 0x34 */
static u64 utf8_to_u16(const u8 *s, u64 len, u16 *out) {
    u64 i = 0, n = 0;
    while (i < len) {
        u32 c = s[i];
        if (c < 0x80) { out[n++] = (u16)c; i++; }
        else if ((c & 0xE0) == 0xC0 && i + 1 < len) { out[n++] = (u16)(((c & 0x1F) << 6) | (s[i+1] & 0x3F)); i += 2; }
        else if ((c & 0xF0) == 0xE0 && i + 2 < len) { out[n++] = (u16)(((c & 0x0F) << 12) | ((s[i+1] & 0x3F) << 6) | (s[i+2] & 0x3F)); i += 3; }
        else if ((c & 0xF8) == 0xF0 && i + 3 < len) {
            u32 cp = ((c & 7) << 18) | ((s[i+1] & 0x3F) << 12) | ((s[i+2] & 0x3F) << 6) | (s[i+3] & 0x3F);
            cp -= 0x10000;
            out[n++] = (u16)(0xD800 + (cp >> 10));
            out[n++] = (u16)(0xDC00 + (cp & 0x3FF));
            i += 4;
        } else { out[n++] = 0xFFFD; i++; }
        if (n >= 40) break;
    }
    return n;
}

/* record string fields are UTF-16 (libc++ basic_string<char16_t>) short layout:
 * byte0 = units<<1, UTF-16LE code units from offset 1 (max 11 units -> 24B field). */
static void set_u16_str(u8 *dst, const char *utf8, u64 len) {
    u16 units[24];
    u64 n = utf8_to_u16((const u8 *)utf8, len, units);
    if (n > 11) n = 11;
    dst[0] = (u8)(n << 1);
    dst[1] = 0;
    for (u64 i = 0; i < n; i++) {
        dst[2 + i*2] = (u8)(units[i] & 0xFF);
        dst[3 + i*2] = (u8)(units[i] >> 8);
    }
}

typedef struct { void *b; void *e; void *cap; } Vec;

static void copy_bytes(void *d, const void *s, u64 n) { u8 *dd = (u8*)d; const u8 *ss = (const u8*)s; for (u64 i = 0; i < n; i++) dd[i] = ss[i]; }
static void zero_bytes(void *d, u64 n) { u8 *dd = (u8*)d; for (u64 i = 0; i < n; i++) dd[i] = 0; }

static u64 g_append_log = 0;

static void vec_append_record(Vec *v, const u8 *rec) {
    u64 origN = 0;
    if (v->b && v->e) origN = ((u64)v->e - (u64)v->b) / 0x80;
    u64 capN = 0;
    if (v->b && v->cap) capN = ((u64)v->cap - (u64)v->b) / 0x80;
    if (v->b && v->e && v->cap && origN + 1 <= capN && (u64)v->e >= (u64)v->b) {
        copy_bytes(v->e, rec, 0x80);
        v->e = (void *)((u64)v->e + 0x80);
        return;
    }
    u64 newCap = capN ? capN * 2 : 8;
    if (newCap < origN + 1) newCap = origN + 1;
    u8 *nb = (u8 *)malloc(newCap * 0x80);
    if (!nb) return;
    if (v->b && v->e) copy_bytes(nb, v->b, origN * 0x80);
    copy_bytes(nb + origN * 0x80, rec, 0x80);
    if (v->b) free(v->b);
    v->b = nb;
    v->e = nb + (origN + 1) * 0x80;
    v->cap = nb + newCap * 0x80;
}

static void append_virtual(Vec *v, void *key) {
    u8 *ks = (u8 *)key;
    if (!ks) return;
    u64 klen; const char *kptr;
    if (ks[0] & 1) { klen = *(u64 *)(ks + 8); kptr = *(const char **)(ks + 16); }
    else { klen = (u64)(ks[0] >> 1); kptr = (const char *)(ks + 1); }
    if (!kptr || klen == 0 || klen > 64) return;
    char kbuf[40]; u64 kn = 0;
    for (u64 i = 0; i < klen && kn < 39; i++) {
        char c = kptr[i];
        if (c == '\'' || c == ' ') continue;
        if (c >= 'A' && c <= 'Z') c = (char)(c + 32);
        kbuf[kn++] = c;
    }
    kbuf[kn] = 0;
    if (kn == 0) return;
    if (g_append_log < 12) logkv("lookup", kbuf);
    const u8 *e = dict_find(kbuf, kn);
    if (!e) return;
    u16 nw = (u16)(e[2] | (e[3] << 8));
    const u8 *p = e + 4 + kn;
    for (u16 i = 0; i < nw; i++) {
        u16 wlen = (u16)(p[0] | (p[1] << 8));
        const char *w = (const char *)(p + 2);
        p += 2 + wlen;
        u8 rec[128];
        zero_bytes(rec, 128);
        set_u16_str(rec + 0x18, w, wlen);
        rec[0x30] = 0; rec[0x31] = 0; /* flags: visible, no length filter */
        *(u32 *)(rec + 0x34) = 0;
        /* +0x40 string left empty */
        vec_append_record(v, rec);
        if (g_append_log < 8) {
            char wb[64]; u64 n = wlen < 63 ? wlen : 63; for (u64 j = 0; j < n; j++) wb[j] = w[j]; wb[n] = 0;
            logkv("append_word", wb);
        }
    }
    g_append_log++;
}

/* ---------------- hook plumbing ---------------- */
struct Vec;
typedef Vec (*fn_t)(void *, void *);

extern char jdh_tramp1[];
extern char jdh_tramp2[];
__attribute__((visibility("hidden"))) void *jdh_target1;
__attribute__((visibility("hidden"))) void *jdh_target2;

static Vec jdh_hook_impl1(void *self, void *key) {
    Vec (*orig)(void *, void *) = (fn_t)jdh_tramp1;
    Vec v = orig(self, key);
    append_virtual(&v, key);
    return v;
}
static Vec jdh_hook_impl2(void *self, void *key) {
    Vec (*orig)(void *, void *) = (fn_t)jdh_tramp2;
    Vec v = orig(self, key);
    append_virtual(&v, key);
    return v;
}

__asm__(
".text\n"
".global jdh_tramp1\n"
"jdh_tramp1:\n"
"  sub sp, sp, #0x60\n"
"  stp x29, x30, [sp, #16]\n"
"  str x25, [sp, #32]\n"
"  stp x24, x23, [sp, #48]\n"
"  adrp x16, jdh_target1\n"
"  ldr x16, [x16, :lo12:jdh_target1]\n"
"  br x16\n"
".global jdh_tramp2\n"
"jdh_tramp2:\n"
"  sub sp, sp, #0x60\n"
"  stp x29, x30, [sp, #16]\n"
"  str x25, [sp, #32]\n"
"  stp x24, x23, [sp, #48]\n"
"  adrp x16, jdh_target2\n"
"  ldr x16, [x16, :lo12:jdh_target2]\n"
"  br x16\n"
);

static void clear_icache(u64 start, u64 len) {
    u64 p = start & ~63UL, end = start + len;
    for (; p < end; p += 64) __asm__ volatile("dc cvau, %0" :: "r"(p) : "memory");
    __asm__ volatile("dsb ish" ::: "memory");
    p = start & ~63UL;
    for (; p < end; p += 64) __asm__ volatile("ic ivau, %0" :: "r"(p) : "memory");
    __asm__ volatile("dsb ish\n isb" ::: "memory");
}

static u64 parse_hex(const char *s, const char **out) {
    u64 v = 0; int any = 0;
    while (1) { char c = *s; int d;
        if (c >= '0' && c <= '9') d = c - '0';
        else if (c >= 'a' && c <= 'f') d = c - 'a' + 10;
        else if (c >= 'A' && c <= 'F') d = c - 'A' + 10;
        else break;
        v = (v << 4) | (u64)d; any = 1; s++;
    }
    if (out) *out = s;
    return any ? v : 0;
}

static u64 find_libshell_base(void) {
    long fd = sc_openat(-100, "/proc/self/maps", 0);
    if (fd < 0) { logkvnum("maps_fd", (u64)(-fd)); return 0; }
    static char buf[131072];
    long n = 0;
    while (n < (long)sizeof(buf) - 1) {
        long r = sc_read((int)fd, buf + n, (long)sizeof(buf) - 1 - n);
        if (r <= 0) break;
        n += r;
    }
    sc_close((int)fd);
    if (n <= 0) { logkvnum("maps_read_n", (u64)n); return 0; }
    buf[n] = 0;
    static int maps_logged = 0;
    if (!maps_logged) { maps_logged = 1; logkvnum("maps_read_ok", (u64)n); }
    for (long i = 0; i < n; ) {
        long ls = i;
        while (i < n && buf[i] != '\n') i++;
        long le = i;
        if (i < n) i++;
        /* find "libshell.so" in line */
        long hit = -1;
        for (long j = ls; j + 11 <= le; j++) {
            if (buf[j]=='l'&&buf[j+1]=='i'&&buf[j+2]=='b'&&buf[j+3]=='s'&&buf[j+4]=='h'&&buf[j+5]=='e'&&buf[j+6]=='l'&&buf[j+7]=='l'&&buf[j+8]=='.'&&buf[j+9]=='s'&&buf[j+10]=='o') { hit = j; break; }
        }
        if (hit < 0) continue;
        const char *p = buf + ls;
        u64 start = parse_hex(p, &p);
        if (*p == '-') p++;
        u64 end = parse_hex(p, &p);
        (void)end;
        while (*p == ' ') p++;
        /* perms token */
        while (*p && *p != ' ') p++;
        while (*p == ' ') p++;
        u64 off = parse_hex(p, &p);
        if (start) return start - off;
    }
    return 0;
}

/* returns 1 on success */
long Java_com_jdh_simplehe_CpNative_initNative(void *env, void *cls) {
    (void)env; (void)cls;
    static int done = 0;
    if (done) return 1;
    u64 base = find_libshell_base();
    if (!base) { logmsg("[JDHCP] libshell_base not found"); return 0; }
    logkvhex("libshell_base", base);
    /* 1.5.11 偏移；若不匹配则回退到 1.5.10 偏移（同一份 so 兼容两版） */
    u64 f1 = base + 0x6d73f8UL;
    u64 f2 = base + 0x6d75d0UL;
    if (*(u32 *)f1 != 0xd10183ffU || *(u32 *)f2 != 0xd10183ffU) {
        f1 = base + 0x6be47cUL;
        f2 = base + 0x6be654UL;
    }
    u32 orig1 = *(u32 *)f1;
    if (orig1 != 0xd10183ffU) { logkvhex("bad_sig1", orig1); return 0; }
    if (*(u32 *)f2 != 0xd10183ffU) { logmsg("[JDHCP] bad sig2"); return 0; }
    if (!dict_load()) { /* still install; dict may arrive later? we load once; return 0 to retry */ return 0; }
    jdh_target1 = (void *)(f1 + 16);
    jdh_target2 = (void *)(f2 + 16);
    long pg1 = (long)(f1 & ~4095UL);
    long pg2 = (long)(f2 & ~4095UL);
    if (sc_mprotect(pg1, 4096, 7) != 0) { logmsg("[JDHCP] mprotect1 fail"); return 0; }
    if (pg2 != pg1 && sc_mprotect(pg2, 4096, 7) != 0) { logmsg("[JDHCP] mprotect2 fail"); return 0; }
    u32 *p1 = (u32 *)f1;
    p1[0] = 0x58000051U; /* ldr x17, #8 */
    p1[1] = 0xD61F0220U; /* br x17 */
    *(u64 *)(p1 + 2) = (u64)&jdh_hook_impl1;
    u32 *p2 = (u32 *)f2;
    p2[0] = 0x58000051U;
    p2[1] = 0xD61F0220U;
    *(u64 *)(p2 + 2) = (u64)&jdh_hook_impl2;
    clear_icache(f1, 16);
    clear_icache(f2, 16);
    sc_mprotect(pg1, 4096, 5);
    if (pg2 != pg1) sc_mprotect(pg2, 4096, 5);
    done = 1;
    logmsg("[JDHCP] hooks installed");
    return 1;
}

long Java_com_jdh_simplehe_CpNative_reloadNative(void *env, void *cls) {
    (void)env; (void)cls;
    return (long)dict_reload();
}
