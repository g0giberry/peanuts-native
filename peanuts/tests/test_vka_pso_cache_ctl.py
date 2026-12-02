"""Exercise production gfx_obtain cache-only probe gating and mtl_pso_line / vka_gpl_line formatting."""
from pathlib import Path
import shutil
import subprocess
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[2]

HARNESS = r'''
#include <assert.h>
#include <pthread.h>
#include <stdatomic.h>
#include <stddef.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/types.h>

#define gettid() ((pid_t)1)
#define VKA_NSTAGE 8
#define VKA_PW_GFX 1
#define GPL_FETCH 1
#define VK_NULL_HANDLE NULL
#define VK_SUCCESS 0
#define VK_PIPELINE_COMPILE_REQUIRED 1000297000
#define VK_PIPELINE_CREATE_FAIL_ON_PIPELINE_COMPILE_REQUIRED_BIT 0x00000100u
#define VKA_ENV(name, fallback) (fallback)
#define VLOG(...) ((void)0)

enum { L_VI, L_PRE, L_FS, L_FO, L_PREFS };

typedef void *VkPipeline;
typedef void *VkPipelineLayout;
typedef void *VkPipelineCache;
typedef int VkResult;
typedef struct { uint64_t key; } vka_shader;
typedef struct { VkPipelineLayout layout; } vka_layout;
typedef struct {
    int fs_variant, alpha_func, a2c, samples, depth_clamp, poly_mode, gl_depth, vin_u, vin_s, gs_fx;
    uint32_t tex_u[8], tex_s[8];
} vka_gkey;
typedef struct {
    vka_shader *sh[VKA_NSTAGE];
    VkPipelineLayout layout;
    vka_gkey k;
} gkey_full;
typedef struct {
    VkPipeline p;
    uint8_t linked, busy, pw;
    pid_t tid;
    uint64_t swh;
} gval;
typedef struct { uint32_t flags; } VkGraphicsPipelineCreateInfo;
typedef struct {
    VkGraphicsPipelineCreateInfo ci;
    int mesh;
} pstate;
typedef struct {
    int n, samples;
    uint8_t md[6][8];
} prec;

static struct {
    int dev;
    int gpl;
    int cache_ctl;
} V;

static int fill_calls, fill_ret, fill_mesh;
static int probe_calls, link_calls, queue_calls, opt_calls, build_calls;
static uint32_t last_probe_flags;
static VkResult probe_res;
static VkPipeline probe_pipe, link_pipe;
static uint64_t fake_ns;
static char async_stub[128];

static VkResult stub_create_gfx(int dev, VkPipelineCache pc, uint32_t n,
                                const VkGraphicsPipelineCreateInfo *ci,
                                const void *alloc, VkPipeline *out) {
    (void)dev; (void)pc; (void)n; (void)alloc;
    probe_calls++;
    last_probe_flags = ci->flags;
    *out = probe_pipe;
    return probe_res;
}

static struct {
    VkResult (*vkCreateGraphicsPipelines)(int, VkPipelineCache, uint32_t,
                                          const VkGraphicsPipelineCreateInfo *,
                                          const void *, VkPipeline *);
} vk = { stub_create_gfx };

static pthread_mutex_t g_mu = PTHREAD_MUTEX_INITIALIZER;
static pthread_mutex_t g_pl_mu = PTHREAD_MUTEX_INITIALIZER;
static pthread_cond_t g_busy_cv = PTHREAD_COND_INITIALIZER;
static VkPipelineCache g_pc;
static int g_gfx;
static _Atomic int g_gpl_off;
static uint64_t g_ngfx, g_ncs, g_nfail, g_ncs_over, g_frame_made, g_nlayouts, g_made;
static uint64_t g_create_ns, g_nlinked, g_nopt, g_opt_waiting;
static double g_create_ms, g_lib_ms, g_link_ms;
static uint64_t g_nlib[5];
static uint64_t g_probe_hit, g_probe_miss, g_probe_miss_ns;
static _Atomic uint64_t g_pfill_n, g_pfill_ns, g_pfill_max_ns;
static _Atomic uint64_t g_ln_n, g_ln_ns, g_ln_max_ns, g_ln_unready;
static _Atomic uint64_t g_mr_unlisted, g_mr_state, g_mr_listed;
static uint64_t *g_pl_set;
static size_t g_pl_cap;
static uint64_t t_sw_h;

static uint64_t now_ns(void) { fake_ns += 1000000ull; return fake_ns; }
static int as_threads(void) { return 1; }
static void pc_open(void) {}
static gval *km_get(int *m, const void *k, uint64_t h) { (void)m; (void)k; (void)h; return NULL; }
static void km_put(int *m, const void *k, uint64_t h, gval *g) { (void)m; (void)k; (void)h; (void)g; }
static void sw_used(gval *g) { (void)g; }
static void busy_wait(gval *g) { (void)g; }
static int pstate_fill(pstate *P, vka_shader *const sh[VKA_NSTAGE], const vka_layout *lay, const vka_gkey *k) {
    (void)sh; (void)lay; (void)k;
    fill_calls++;
    memset(P, 0, sizeof *P);
    P->mesh = fill_mesh;
    return fill_ret;
}
static int link_now_on(void) { return 1; }
static VkPipeline gpl_link(pstate *P, const vka_gkey *k, int mode) {
    (void)P; (void)k; (void)mode;
    link_calls++;
    return link_pipe;
}
static void pf_learn_draw(vka_shader *const sh[VKA_NSTAGE], const vka_gkey *k) { (void)sh; (void)k; }
static uint64_t prec_hash(const prec *r) { (void)r; return 0; }
static void pw_note(int kind, vka_shader *const sh[VKA_NSTAGE], const vka_gkey *k, uint32_t sz) {
    (void)kind; (void)sh; (void)k; (void)sz;
}
static void pw_explain(int kind, vka_shader *const sh[VKA_NSTAGE], const vka_gkey *k, uint32_t sz,
                       double ms, int linked, const char *where) {
    (void)kind; (void)sh; (void)k; (void)sz; (void)ms; (void)linked; (void)where;
}
static void opt_queue(gval *g, vka_shader *const sh[VKA_NSTAGE], const vka_layout *lay, const vka_gkey *k) {
    (void)g; (void)sh; (void)lay; (void)k;
    opt_calls++;
}
static void as_queue(gval *g, size_t len, vka_shader *const sh[VKA_NSTAGE], const vka_layout *lay,
                     const vka_gkey *k, uint64_t t_make) {
    (void)g; (void)len; (void)sh; (void)lay; (void)k; (void)t_make;
    queue_calls++;
}
static void gfx_build(gval *g, size_t len, vka_shader *const sh[VKA_NSTAGE], const vka_layout *lay,
                      const vka_gkey *k, int prewarm, int async, uint64_t t_make) {
    (void)g; (void)len; (void)sh; (void)lay; (void)k; (void)prewarm; (void)async; (void)t_make;
    build_calls++;
}
void vka_gpl_line(char *out, size_t n);
void vka_pso_async_line(char *out, size_t n) { snprintf(out, n, "%s", async_stub); }
void vka_pso_prefetch_line(char *out, size_t n) { if (n) out[0] = 0; }

GPL_ON_FN
VKA_GPL_LINE_FN
MTL_PSO_LINE_FN
GFX_OBTAIN_FN

static void reset_state(int cache_ctl, int gpl, int gpl_off) {
    V.dev = 1;
    V.cache_ctl = cache_ctl;
    V.gpl = gpl;
    atomic_store(&g_gpl_off, gpl_off);
    fill_calls = probe_calls = link_calls = queue_calls = opt_calls = build_calls = 0;
    fill_ret = 1;
    fill_mesh = 0;
    last_probe_flags = 0;
    probe_res = VK_PIPELINE_COMPILE_REQUIRED;
    probe_pipe = NULL;
    link_pipe = NULL;
    g_ngfx = g_frame_made = g_made = g_create_ns = 0;
    g_create_ms = 0.0;
    g_probe_hit = g_probe_miss = g_probe_miss_ns = 0;
    async_stub[0] = 0;
}

static gval *run_obtain(void) {
    vka_shader *sh[VKA_NSTAGE] = {0};
    vka_layout lay = {0};
    vka_gkey k = {0};
    gkey_full fk = {0};
    int made = 0;
    gval *g = gfx_obtain(&fk, 1, sizeof fk, sh, &lay, &k, 0, &made);
    assert(g != NULL && made == 1);
    return g;
}

int main(void) {
    // 1. V.cache_ctl=1, V.gpl=0 (Qualcomm system / Mali): cache-only probe hit.
    reset_state(1, 0, 0);
    probe_res = VK_SUCCESS;
    probe_pipe = (VkPipeline)(uintptr_t)0x1234;
    gval *g = run_obtain();
    assert(fill_calls == 1 && probe_calls == 1);
    assert(last_probe_flags & VK_PIPELINE_CREATE_FAIL_ON_PIPELINE_COMPILE_REQUIRED_BIT);
    assert(link_calls == 0 && queue_calls == 0 && build_calls == 0);
    assert(g->p == probe_pipe && g->busy == 0 && g->linked == 0);
    assert(g_probe_hit == 1 && g_probe_miss == 0 && g_frame_made == 1 && g_ngfx == 1);
    free(g);

    // 2. V.cache_ctl=1, V.gpl=0: cache-only probe miss queues asynchronously.
    reset_state(1, 0, 0);
    g = run_obtain();
    assert(fill_calls == 1 && probe_calls == 1 && link_calls == 0 && queue_calls == 1);
    assert(g->p == NULL && g->busy == 1);
    assert(g_probe_hit == 0 && g_probe_miss == 1 && g_probe_miss_ns > 0 && g_frame_made == 0);
    free(g);

    // 3. V.cache_ctl=1, V.gpl=1, g_gpl_off=1 (post DM_VK_GPL_GIVEUP): hit and miss.
    reset_state(1, 1, 1);
    probe_res = VK_SUCCESS;
    probe_pipe = (VkPipeline)(uintptr_t)0x2345;
    g = run_obtain();
    assert(fill_calls == 1 && probe_calls == 1 && link_calls == 0 && queue_calls == 0);
    assert(g->p == probe_pipe && g->busy == 0 && g->linked == 0);
    free(g);

    reset_state(1, 1, 1);
    g = run_obtain();
    assert(fill_calls == 1 && probe_calls == 1 && link_calls == 0 && queue_calls == 1);
    assert(g->p == NULL && g->busy == 1);
    free(g);

    // 4. V.cache_ctl=1, V.gpl=1, g_gpl_off=0 (Turnip GPL): hit, miss+link, miss+queue.
    reset_state(1, 1, 0);
    probe_res = VK_SUCCESS;
    probe_pipe = (VkPipeline)(uintptr_t)0x3456;
    g = run_obtain();
    assert(probe_calls == 1 && link_calls == 0 && queue_calls == 0 && g->linked == 0);
    free(g);

    reset_state(1, 1, 0);
    link_pipe = (VkPipeline)(uintptr_t)0x4567;
    g = run_obtain();
    assert(probe_calls == 1 && g_probe_miss == 1 && link_calls == 1 && opt_calls == 1 && queue_calls == 0);
    assert(g->p == link_pipe && g->linked == 1);
    free(g);

    reset_state(1, 1, 0);
    g = run_obtain();
    assert(probe_calls == 1 && link_calls == 1 && queue_calls == 1 && g->p == NULL);
    free(g);

    // 5. V.cache_ctl=0, V.gpl=1, g_gpl_off=0: probe skipped, gpl_link runs.
    reset_state(0, 1, 0);
    link_pipe = (VkPipeline)(uintptr_t)0x5678;
    g = run_obtain();
    assert(fill_calls == 1 && probe_calls == 0 && link_calls == 1 && queue_calls == 0 && g->p == link_pipe);
    free(g);

    // 6. V.cache_ctl=0, V.gpl=0: pstate_fill and probe skipped, queued immediately.
    reset_state(0, 0, 0);
    g = run_obtain();
    assert(fill_calls == 0 && probe_calls == 0 && link_calls == 0 && queue_calls == 1);
    free(g);

    // 7. V.cache_ctl=1, V.gpl=0, pstate_fill returns 0: probe skipped, queued.
    reset_state(1, 0, 0);
    fill_ret = 0;
    g = run_obtain();
    assert(fill_calls == 1 && probe_calls == 0 && queue_calls == 1);
    free(g);

    // 8. mtl_pso_line / vka_gpl_line formatting across V.gpl and V.cache_ctl.
    char buf[1024];
    reset_state(1, 0, 0);
    g_probe_hit = 3;
    g_probe_miss = 5;
    g_probe_miss_ns = 12000000ull;
    snprintf(async_stub, sizeof async_stub, "asynchronous: stub");
    mtl_pso_line(buf, sizeof buf);
    assert(strstr(buf, "; cache-only tries 3 hit / 5 missed (12 ms in the misses)") != NULL);
    assert(strstr(buf, "; asynchronous: stub") != NULL);
    assert(strstr(buf, "libraries ") == NULL && strstr(buf, "linked (") == NULL);

    reset_state(1, 1, 0);
    g_probe_hit = 3;
    g_probe_miss = 5;
    g_probe_miss_ns = 12000000ull;
    mtl_pso_line(buf, sizeof buf);
    assert(strstr(buf, "libraries ") != NULL && strstr(buf, "linked (") != NULL);
    assert(strstr(buf, "cache-only tries 3 hit / 5 missed (12 ms in the misses)") != NULL);
    assert(strstr(buf, "OFF for this run") == NULL);

    reset_state(1, 1, 1);
    mtl_pso_line(buf, sizeof buf);
    assert(strstr(buf, "OFF for this run (pre-rasterization refused)") != NULL);

    reset_state(0, 0, 0);
    mtl_pso_line(buf, sizeof buf);
    assert(strstr(buf, "cache-only tries") == NULL && strstr(buf, "libraries ") == NULL);

    return 0;
}
'''


def extract_block(source: str, start_marker: str, end_marker: str) -> str:
    start = source.index(start_marker)
    end = source.index(end_marker, start) + len(end_marker)
    return source[start:end]


class VkaPsoCacheCtlTest(unittest.TestCase):
    @unittest.skipUnless(shutil.which('cc'), 'C compiler required')
    def test_gfx_obtain_and_pso_line(self):
        source = (ROOT / 'dm/gfx/vk_android/vka_pso.c').read_text(encoding='utf-8')
        gpl_on_fn = extract_block(source, 'static int gpl_on(void)', '\n')
        vka_gpl_line_fn = extract_block(source, 'void vka_gpl_line(char *out, size_t n) {', '\n}')
        mtl_pso_line_fn = extract_block(source, 'void mtl_pso_line(char *out, size_t n) {', '\n}')
        gfx_obtain_fn = extract_block(source, 'static gval *gfx_obtain(const gkey_full *fk, uint64_t h, size_t len, vka_shader *const sh[VKA_NSTAGE], const vka_layout *lay, const vka_gkey *k, int prewarm, int *made) {', '// A new entry g (busy) made and published.')
        gfx_obtain_fn = gfx_obtain_fn[:gfx_obtain_fn.rindex('\n')]

        c_src = (
            HARNESS
            .replace('GPL_ON_FN', gpl_on_fn)
            .replace('VKA_GPL_LINE_FN', vka_gpl_line_fn)
            .replace('MTL_PSO_LINE_FN', mtl_pso_line_fn)
            .replace('GFX_OBTAIN_FN', gfx_obtain_fn)
        )
        with tempfile.TemporaryDirectory(prefix='peanuts-cache-ctl-') as td:
            src = Path(td) / 'test_cache_ctl.c'
            exe = Path(td) / 'test_cache_ctl'
            src.write_text(c_src, encoding='utf-8')
            subprocess.run(
                ['cc', '-std=c11', '-Wall', '-Wextra', '-Werror', '-pthread',
                 '-fsanitize=address,undefined', str(src), '-o', str(exe)],
                check=True,
            )
            subprocess.run([str(exe)], cwd=td, check=True)


if __name__ == '__main__':
    unittest.main()
