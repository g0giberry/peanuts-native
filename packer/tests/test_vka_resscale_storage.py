"""Test production img_storage_upgrade and res-scale storage wiring without a Vulkan device."""
from pathlib import Path
import shutil
import subprocess
import tempfile
import unittest

REPO = Path(__file__).resolve().parents[2]
VKA_TEX = REPO / 'engine/gfx/vk_android/vka_tex.c'
VKA_TEX_DESC = REPO / 'engine/gfx/vk_android/vka_tex_desc.c'
VKA_RESSCALE = REPO / 'engine/gfx/vk_android/vka_resscale.inc'

PRELUDE = r'''
#include <assert.h>
#include <stdatomic.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

typedef int VkFormat;
typedef void *VkCommandBuffer;
#define VK_FORMAT_UNDEFINED 0
#define VK_IMAGE_USAGE_STORAGE_BIT 0x00000008u
#define NVN_TEXTURE_FLAGS_IMAGE 0x00000004u
#define RS_WHY_STORAGE 3

#define VRED(...) ((void)0)
#define VRED_ONCE(...) ((void)0)
#define VLOG(...) ((void)(0 && printf(__VA_ARGS__)))

typedef struct { uint32_t width, height, format, flags; } nvn_texdesc;
typedef struct { nvn_texdesc d; uint64_t serial; uint8_t *mem; int L; } tex_t;
typedef struct { VkFormat vk; } vka_fmt;
typedef struct {
    uint64_t serial;
    uint8_t *mem;
    nvn_texdesc d;
    int L;
    vka_fmt f;
    uint32_t base;
    uint32_t w, h;
    uint32_t usage;
    uint64_t bytes;
    int holds, rb_holds;
    int par, nkids;
    int no_storage;
    uint8_t rsc, rs_no, rs_img;
    VkFormat listed_fmt;
} vka_img;

static struct { uint64_t skip; } vka_rs_st;
static uint64_t g_img_bytes = 1000;

static int g_rp_open;
static VkCommandBuffer g_rp_cb;
static VkCommandBuffer vka_rp_cb(void) { return g_rp_cb; }
static int vka_rp_is_open(void) { return g_rp_open; }

static int g_rs_ret = 1;
static int g_rs_grant_storage = 1;
static VkFormat g_rs_grant_listed;
static int g_rs_calls, g_rs_last_up, g_rs_last_why, g_rs_last_self;

static int rs_set_locked(vka_img *im, VkCommandBuffer cb, int up, int why, int self) {
    (void)cb;
    g_rs_calls++;
    g_rs_last_up = up;
    g_rs_last_why = why;
    g_rs_last_self = self;
    if (g_rs_ret <= 0) return g_rs_ret;
    im->rsc = (uint8_t)(up != 0);
    if (!up && why == RS_WHY_STORAGE && g_rs_grant_storage) {
        im->usage |= VK_IMAGE_USAGE_STORAGE_BIT;
        if (g_rs_grant_listed) im->listed_fmt = g_rs_grant_listed;
    }
    return g_rs_ret;
}

static int img_lists(const vka_img *im, VkFormat f) {
    return !f || im->listed_fmt == f;
}

static int g_storage_able = 1;
static int storage_able(const vka_img *im, VkFormat need) {
    (void)im; (void)need;
    return g_storage_able;
}

static int g_create_calls, g_create_null, g_create_no_storage;
static VkFormat g_create_listed;
static uint32_t g_create_last_flags;
static int g_destroy_calls;
static int g_swap_calls;

static vka_img *img_create(const tex_t *t, const vka_fmt *f, uint32_t base) {
    (void)f; (void)base;
    g_create_calls++;
    g_create_last_flags = t->d.flags;
    if (g_create_null) return NULL;
    vka_img *n = calloc(1, sizeof *n);
    assert(n != NULL);
    n->usage = g_create_no_storage ? 0u : VK_IMAGE_USAGE_STORAGE_BIT;
    n->listed_fmt = g_create_listed;
    n->bytes = 128;
    g_img_bytes += n->bytes;
    return n;
}

static void img_destroy(vka_img *im) {
    g_destroy_calls++;
    free(im);
}

static int img_swap_in(vka_img *im, vka_img *n, VkCommandBuffer cb) {
    (void)cb;
    g_swap_calls++;
    im->usage = n->usage;
    im->listed_fmt = n->listed_fmt;
    free(n);
    return 1;
}
'''

MAIN = r'''
static void reset_stubs(void) {
    vka_rs_st.skip = 0;
    g_rp_open = 0;
    g_rp_cb = (VkCommandBuffer)(uintptr_t)0x1;
    g_rs_ret = 1;
    g_rs_grant_storage = 1;
    g_rs_grant_listed = VK_FORMAT_UNDEFINED;
    g_rs_calls = g_rs_last_up = g_rs_last_why = g_rs_last_self = 0;
    g_storage_able = 1;
    g_create_calls = g_create_null = g_create_no_storage = 0;
    g_create_listed = VK_FORMAT_UNDEFINED;
    g_create_last_flags = 0;
    g_destroy_calls = 0;
    g_swap_calls = 0;
}

int main(void) {
    VkCommandBuffer cb = (VkCommandBuffer)(uintptr_t)0x1;

    // 1. Scaled image downgraded with storage ready (need == 0): must return 2 (so id_view calls rewrite_pool_slots_now) and not double-recreate.
    reset_stubs();
    vka_img im = {.serial = 10, .w = 1268, .h = 716, .rsc = 1, .holds = 1};
    assert(img_storage_upgrade(&im, cb, VK_FORMAT_UNDEFINED) == 2);
    assert(g_rs_calls == 1 && g_rs_last_up == 0 && g_rs_last_why == RS_WHY_STORAGE && g_rs_last_self == 1);
    assert(g_create_calls == 0 && g_swap_calls == 0);
    assert(im.rs_img == 1 && im.rs_no == 1 && im.rsc == 0);

    // 2. Scaled image downgraded with need != 0 already listed: returns 2 without a second recreate.
    reset_stubs();
    g_rs_grant_listed = 44;
    im = (vka_img){.serial = 11, .w = 1268, .h = 716, .rsc = 1, .holds = 1};
    assert(img_storage_upgrade(&im, cb, 44) == 2);
    assert(g_rs_calls == 1 && g_create_calls == 0 && g_swap_calls == 0);

    // 3. Scaled image downgraded, but need is not listed and fallback img_create also lacks need: returns -1 so caller still rewrites pool slots.
    reset_stubs();
    im = (vka_img){.serial = 12, .w = 1268, .h = 716, .rsc = 1, .holds = 1};
    assert(img_storage_upgrade(&im, cb, 99) == -1);
    assert(g_rs_calls == 1 && g_create_calls == 1 && g_destroy_calls == 1 && g_swap_calls == 0);

    // 4. Scaled image downgraded, but format lacks STORAGE_IMAGE_BIT (storage_able == 0): returns -1.
    reset_stubs();
    g_rs_grant_storage = 0;
    g_storage_able = 0;
    im = (vka_img){.serial = 13, .w = 1268, .h = 716, .rsc = 1, .holds = 1};
    assert(img_storage_upgrade(&im, cb, VK_FORMAT_UNDEFINED) == -1);
    assert(g_rs_calls == 1 && g_create_calls == 0 && g_swap_calls == 0);

    // 5. Scaled image with open render pass, NULL cb, or rs_set_locked returning 0/-1: returns 0 and increments skip.
    reset_stubs();
    g_rp_open = 1;
    im = (vka_img){.serial = 14, .w = 1268, .h = 716, .rsc = 1, .holds = 1};
    assert(img_storage_upgrade(&im, cb, VK_FORMAT_UNDEFINED) == 0);
    assert(vka_rs_st.skip == 1 && g_rs_calls == 0 && g_create_calls == 0);
    g_rp_open = 0;
    assert(img_storage_upgrade(&im, NULL, VK_FORMAT_UNDEFINED) == 0);
    assert(vka_rs_st.skip == 2 && g_rs_calls == 0);
    g_rs_ret = -1;
    assert(img_storage_upgrade(&im, cb, VK_FORMAT_UNDEFINED) == 0);
    assert(vka_rs_st.skip == 3 && g_rs_calls == 1 && g_create_calls == 0);

    // 6. Unscaled image already having STORAGE_BIT and listed: returns 1 without swap, marks rs_img/rs_no.
    reset_stubs();
    im = (vka_img){.serial = 15, .w = 1268, .h = 716, .rsc = 0, .usage = VK_IMAGE_USAGE_STORAGE_BIT};
    assert(img_storage_upgrade(&im, cb, VK_FORMAT_UNDEFINED) == 1);
    assert(g_rs_calls == 0 && g_create_calls == 0 && g_swap_calls == 0);
    assert(im.rs_img == 1 && im.rs_no == 1);

    // 7. Unscaled image missing STORAGE_BIT: creates with NVN_TEXTURE_FLAGS_IMAGE, swaps in, returns 2.
    reset_stubs();
    im = (vka_img){.serial = 16, .w = 1268, .h = 716, .rsc = 0, .holds = 1};
    assert(img_storage_upgrade(&im, cb, VK_FORMAT_UNDEFINED) == 2);
    assert(g_rs_calls == 0 && g_create_calls == 1 && g_swap_calls == 1);
    assert((g_create_last_flags & NVN_TEXTURE_FLAGS_IMAGE) != 0);

    printf("ok\n");
    return 0;
}
'''


class ResscaleStorageUpgradeTests(unittest.TestCase):
    def test_img_storage_upgrade_returns(self):
        cc = shutil.which('cc')
        if not cc:
            self.skipTest('needs a C compiler')
        source = VKA_TEX_DESC.read_text(encoding='utf-8')
        start = source.index('static _Thread_local int t_decl_remake;')
        end = source.index('static VkFormat img_view_learn_fmt(')
        fn_src = source[start:end]
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp) / 'resscale_storage.c'
            exe = Path(tmp) / 'resscale_storage'
            path.write_text(PRELUDE + fn_src + MAIN, encoding='utf-8')
            build = subprocess.run(
                [cc, '-std=c11', '-O1', '-Wall', '-Werror', '-fsanitize=undefined', '-fno-sanitize-recover=all',
                 str(path), '-o', str(exe)],
                capture_output=True, text=True,
            )
            self.assertEqual(build.returncode, 0, build.stderr)
            run = subprocess.run([str(exe)], capture_output=True, text=True)
            self.assertEqual(run.returncode, 0, run.stdout + run.stderr)

    def test_production_wiring(self):
        tex_src = VKA_TEX.read_text(encoding='utf-8')
        desc_src = VKA_TEX_DESC.read_text(encoding='utf-8')
        rs_src = VKA_RESSCALE.read_text(encoding='utf-8')
        id_view = desc_src[desc_src.index('static VkImageView id_view('):]
        alias_copy = desc_src[desc_src.index('VkImageView vka_tex_alias_copy('):desc_src.index('void rewrite_pool_slots_now(vka_img *im) {')]
        img_create = tex_src[tex_src.index('static vka_img *img_create_(const tex_t *t, const vka_fmt *f, uint32_t base, int res, int *why, uint64_t *need) {'):tex_src.index('int nvn_flushed(const void *p, uint64_t n);')]
        self.assertIn('if (ok == 2 || ok < 0) rewrite_pool_slots_now(im);', id_view)
        self.assertIn('rewrite_pool_slots_now(im);', alias_copy)
        self.assertIn('int img_use = !g_rswant && (d->flags & NVN_TEXTURE_FLAGS_IMAGE) != 0;', img_create)
        self.assertIn('if (!up && (why == RS_WHY_STORAGE || (im->usage & VK_IMAGE_USAGE_STORAGE_BIT))) t.d.flags |= NVN_TEXTURE_FLAGS_IMAGE;', rs_src)


if __name__ == '__main__':
    unittest.main()
