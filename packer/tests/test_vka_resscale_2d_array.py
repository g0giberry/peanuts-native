"""Test production rs_can_locked (2D_ARRAY), rt_gpu (multi-layer scaled readback), and 2D_ARRAY wiring."""
from pathlib import Path
import shutil
import subprocess
import tempfile
import unittest

REPO = Path(__file__).resolve().parents[2]
VKA_DIR = REPO / 'engine/gfx/vk_android'
NVN_INC = REPO / 'engine/gfx/nvn/include'
VKA_RESSCALE = VKA_DIR / 'vka_resscale.inc'
VKA_TEX = VKA_DIR / 'vka_tex_sync.c'
VKA_DRAW = VKA_DIR / 'vka_draw.c'

RS_CAN_PRELUDE = r'''
#include <assert.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include "nvn.h"
#include "vka_resscale.h"

#define ST_ZERO 0
#define VK_IMAGE_USAGE_STORAGE_BIT 0x00000008u
#define VK_FORMAT_FEATURE_BLIT_SRC_BIT 0x00000400u
#define VK_FORMAT_FEATURE_BLIT_DST_BIT 0x00000800u

typedef int VkFormat;
typedef uint32_t VkFormatFeatureFlags;

typedef struct { uint32_t width, height, target, format, flags; } nvn_texdesc;
typedef struct { VkFormat vk; uint8_t kind; } vka_fmt;
typedef struct {
    nvn_texdesc d;
    vka_fmt f;
    uint32_t layers, levels, samples, depth;
    uint32_t usage;
    int mode, from_mem, track, vtrack, wt, is_video, rs, soft, base, inited;
    void *vpool;
    uint8_t rs_no;
} vka_img;

static struct { struct { struct { uint32_t maxImageDimension2D; } limits; } props; } V = {{{8192}}};
static uint32_t vka_rs_q = 6;
static vkrs_deny g_rs_deny;

static int compressed(const vka_fmt *f) { (void)f; return 0; }
static int rs_blit_ok(VkFormat f) { (void)f; return 1; }
'''

RS_CAN_MAIN = r'''
static vka_img make_img(uint32_t target, uint32_t layers) {
    vka_img im = {0};
    im.inited = 1;
    im.mode = ST_ZERO;
    im.d.width = 1600;
    im.d.height = 896;
    im.d.target = target;
    im.d.format = 0x25;
    im.f.vk = 122;
    im.f.kind = 0;
    im.layers = layers;
    im.levels = 1;
    im.samples = 1;
    im.depth = 1;
    return im;
}

int main(void) {
    vka_img im = make_img(NVN_TEXTURE_TARGET_2D, 1);
    assert(rs_can_locked(&im) == 1);

    im = make_img(NVN_TEXTURE_TARGET_2D_ARRAY, 1);
    assert(rs_can_locked(&im) == 1);
    im = make_img(NVN_TEXTURE_TARGET_2D_ARRAY, 4);
    assert(rs_can_locked(&im) == 1);

    im = make_img(NVN_TEXTURE_TARGET_2D, 2);
    assert(rs_can_locked(&im) == 0 && im.rs_no == 1);
    im = make_img(NVN_TEXTURE_TARGET_2D_ARRAY, 0);
    assert(rs_can_locked(&im) == 0);
    im = make_img(NVN_TEXTURE_TARGET_3D, 1);
    assert(rs_can_locked(&im) == 0);
    im = make_img(NVN_TEXTURE_TARGET_CUBEMAP, 6);
    assert(rs_can_locked(&im) == 0);

    im = make_img(NVN_TEXTURE_TARGET_2D_ARRAY, 4);
    im.levels = 2;
    assert(rs_can_locked(&im) == 0);
    im = make_img(NVN_TEXTURE_TARGET_2D_ARRAY, 4);
    im.samples = 2;
    assert(rs_can_locked(&im) == 0);
    im = make_img(NVN_TEXTURE_TARGET_2D_ARRAY, 4);
    im.depth = 2;
    assert(rs_can_locked(&im) == 0);

    // Deny (2D, layers=1): 2D_ARRAY (1 or 4) stays allowed.
    assert(vkrs_deny_add(&g_rs_deny, 1600, 896, 122, 0, NVN_TEXTURE_TARGET_2D, 1, 0) == 1);
    im = make_img(NVN_TEXTURE_TARGET_2D, 1);
    assert(rs_can_locked(&im) == 0);
    im = make_img(NVN_TEXTURE_TARGET_2D_ARRAY, 1);
    assert(rs_can_locked(&im) == 1);
    im = make_img(NVN_TEXTURE_TARGET_2D_ARRAY, 4);
    assert(rs_can_locked(&im) == 1);

    // Deny (2D_ARRAY, layers=4): only layers=4 is denied; layers=2 stays allowed.
    assert(vkrs_deny_add(&g_rs_deny, 1600, 896, 122, 0, NVN_TEXTURE_TARGET_2D_ARRAY, 4, 0) == 1);
    im = make_img(NVN_TEXTURE_TARGET_2D_ARRAY, 4);
    assert(rs_can_locked(&im) == 0);
    im = make_img(NVN_TEXTURE_TARGET_2D_ARRAY, 2);
    assert(rs_can_locked(&im) == 1);

    printf("ok\n");
    return 0;
}
'''

RT_GPU_PRELUDE = r'''
#include <assert.h>
#include <pthread.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

typedef int VkResult;
typedef int VkFormat;
typedef int VkFilter;
typedef uint32_t VkFlags;
typedef VkFlags VkImageAspectFlags;
typedef VkFlags VkFormatFeatureFlags;
typedef VkFlags VkAccessFlags;
typedef VkFlags VkPipelineStageFlags;
typedef uint64_t VkDeviceSize;
typedef void *VkCommandBuffer;
typedef void *VkCommandPool;
typedef void *VkFence;
typedef void *VkImage;
typedef void *VkBuffer;

#define VK_NULL_HANDLE NULL
#define VK_TRUE 1
#define VK_IMAGE_ASPECT_COLOR_BIT 1u
#define VK_IMAGE_LAYOUT_UNDEFINED 0
#define VK_IMAGE_LAYOUT_GENERAL 1
#define VK_FORMAT_FEATURE_SAMPLED_IMAGE_FILTER_LINEAR_BIT 1u
#define VK_FILTER_NEAREST 0
#define VK_FILTER_LINEAR 1
#define VK_ACCESS_MEMORY_WRITE_BIT 1u
#define VK_ACCESS_TRANSFER_READ_BIT 2u
#define VK_ACCESS_TRANSFER_WRITE_BIT 4u
#define VK_ACCESS_HOST_READ_BIT 8u
#define VK_PIPELINE_STAGE_TRANSFER_BIT 1u
#define VK_PIPELINE_STAGE_HOST_BIT 2u
#define VK_PIPELINE_STAGE_ALL_COMMANDS_BIT 4u
#define VK_STRUCTURE_TYPE_COMMAND_POOL_CREATE_INFO 1
#define VK_STRUCTURE_TYPE_COMMAND_BUFFER_ALLOCATE_INFO 2
#define VK_STRUCTURE_TYPE_FENCE_CREATE_INFO 3
#define VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO 4
#define VK_STRUCTURE_TYPE_MEMORY_BARRIER 5
#define VK_STRUCTURE_TYPE_SUBMIT_INFO 6
#define VK_COMMAND_POOL_CREATE_RESET_COMMAND_BUFFER_BIT 1u
#define VK_COMMAND_BUFFER_LEVEL_PRIMARY 0
#define VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT 1u
#define NVN_TEXTURE_TARGET_2D_ARRAY 4
#define NVN_TEXTURE_TARGET_3D 5

typedef struct { int sType; VkFlags flags; uint32_t queueFamilyIndex; } VkCommandPoolCreateInfo;
typedef struct { int sType; VkCommandPool commandPool; int level; uint32_t commandBufferCount; } VkCommandBufferAllocateInfo;
typedef struct { int sType; } VkFenceCreateInfo;
typedef struct { int sType; VkFlags flags; } VkCommandBufferBeginInfo;
typedef struct { int sType; VkAccessFlags srcAccessMask, dstAccessMask; } VkMemoryBarrier;
typedef struct { int sType; uint32_t commandBufferCount; const VkCommandBuffer *pCommandBuffers; } VkSubmitInfo;
typedef struct { int32_t x, y, z; } VkOffset3D;
typedef struct { uint32_t width, height, depth; } VkExtent3D;
typedef struct { VkImageAspectFlags aspectMask; uint32_t mipLevel, baseArrayLayer, layerCount; } VkImageSubresourceLayers;
typedef struct { VkImageSubresourceLayers srcSubresource; VkOffset3D srcOffsets[2]; VkImageSubresourceLayers dstSubresource; VkOffset3D dstOffsets[2]; } VkImageBlit;
typedef struct { VkDeviceSize bufferOffset; uint32_t bufferRowLength, bufferImageHeight; VkImageSubresourceLayers imageSubresource; VkOffset3D imageOffset; VkExtent3D imageExtent; } VkBufferImageCopy;
typedef struct { int32_t xoffset, yoffset, zoffset, width, height, depth; } NVNcopyRegion;
typedef struct { uint32_t target, format; } nvn_texdesc;
typedef struct { VkFormat vk; int bpb, bw, bh; } vka_fmt;
typedef struct {
    nvn_texdesc d;
    vka_fmt f;
    VkImage img;
    VkImageAspectFlags aspect;
    uint32_t layers, samples;
    uint8_t rsc;
} vka_img;

static pthread_mutex_t g_rtmu = PTHREAD_MUTEX_INITIALIZER;
static pthread_mutex_t vka_rs_mu = PTHREAD_MUTEX_INITIALIZER;
static VkCommandPool g_rtpool = (VkCommandPool)(uintptr_t)0x10;
static VkCommandBuffer g_rtcb = (VkCommandBuffer)(uintptr_t)0x20;
static VkFence g_rtfe = (VkFence)(uintptr_t)0x30;
static VkBuffer g_rtbuf = (VkBuffer)(uintptr_t)0x40;
static VkImage g_scratch_img = (VkImage)(uintptr_t)0x50;
static uint8_t g_rtmap_buf[4096];
static uint8_t *g_rtmap = g_rtmap_buf;
static struct { int dev, q; uint32_t qf; pthread_mutex_t qmu; } V = {1, 1, 0, PTHREAD_MUTEX_INITIALIZER};

static int g_blit_calls, g_copy_calls, g_war_barriers, g_raw_barriers;
static uint32_t g_blit_src_layers[16], g_blit_dst_layers[16];
static VkImage g_copy_src_imgs[16];
static uint32_t g_copy_region_counts[16];
static VkDeviceSize g_copy_offsets[16];

static VkResult stub_create_pool(int d, const VkCommandPoolCreateInfo *p, void *a, VkCommandPool *o) { (void)d; (void)p; (void)a; *o = g_rtpool; return 0; }
static VkResult stub_alloc_cb(int d, const VkCommandBufferAllocateInfo *a, VkCommandBuffer *o) { (void)d; (void)a; *o = g_rtcb; return 0; }
static VkResult stub_create_fence(int d, const VkFenceCreateInfo *f, void *a, VkFence *o) { (void)d; (void)f; (void)a; *o = g_rtfe; return 0; }
static VkResult stub_reset_cb(VkCommandBuffer cb, int f) { (void)cb; (void)f; return 0; }
static VkResult stub_reset_fences(int d, uint32_t n, const VkFence *f) { (void)d; (void)n; (void)f; return 0; }
static VkResult stub_begin_cb(VkCommandBuffer cb, const VkCommandBufferBeginInfo *b) { (void)cb; (void)b; return 0; }
static VkResult stub_end_cb(VkCommandBuffer cb) { (void)cb; return 0; }
static VkResult stub_submit(int q, uint32_t n, const VkSubmitInfo *s, VkFence f) { (void)q; (void)n; (void)s; (void)f; return 0; }
static VkResult stub_wait_fences(int d, uint32_t n, const VkFence *f, int w, uint64_t t) { (void)d; (void)n; (void)f; (void)w; (void)t; return 0; }
static void stub_barrier(VkCommandBuffer cb, VkPipelineStageFlags s, VkPipelineStageFlags d, int f, uint32_t mc, const VkMemoryBarrier *mb, uint32_t bc, void *b, uint32_t ic, void *i) {
    (void)cb; (void)s; (void)d; (void)f; (void)bc; (void)b; (void)ic; (void)i;
    if (mc == 1 && mb) {
        if (mb->srcAccessMask == VK_ACCESS_TRANSFER_READ_BIT && mb->dstAccessMask == VK_ACCESS_TRANSFER_WRITE_BIT) g_war_barriers++;
        if (mb->srcAccessMask == VK_ACCESS_TRANSFER_WRITE_BIT && mb->dstAccessMask == VK_ACCESS_TRANSFER_READ_BIT) g_raw_barriers++;
    }
}
static void stub_blit(VkCommandBuffer cb, VkImage s, int sl, VkImage d, int dl, uint32_t n, const VkImageBlit *b, int filt) {
    (void)cb; (void)s; (void)sl; (void)d; (void)dl; (void)n; (void)filt;
    assert(g_blit_calls < 16);
    g_blit_src_layers[g_blit_calls] = b->srcSubresource.baseArrayLayer;
    g_blit_dst_layers[g_blit_calls] = b->dstSubresource.baseArrayLayer;
    g_blit_calls++;
}
static void stub_copy_i2b(VkCommandBuffer cb, VkImage s, int sl, VkBuffer dst, uint32_t n, const VkBufferImageCopy *r) {
    (void)cb; (void)sl; (void)dst;
    assert(g_copy_calls < 16);
    g_copy_src_imgs[g_copy_calls] = s;
    g_copy_region_counts[g_copy_calls] = n;
    g_copy_offsets[g_copy_calls] = r[0].bufferOffset;
    if (s == g_scratch_img && g_blit_calls > 0) {
        uint32_t layer = g_blit_src_layers[g_blit_calls - 1];
        memset(g_rtmap_buf + r[0].bufferOffset, (int)(0x10 + layer), 16);
    } else if (s != g_scratch_img) {
        for (uint32_t i = 0; i < n; i++) memset(g_rtmap_buf + r[i].bufferOffset, (int)(0x30 + r[i].imageSubresource.baseArrayLayer), 16);
    }
    g_copy_calls++;
}

static struct {
    VkResult (*vkCreateCommandPool)(int, const VkCommandPoolCreateInfo *, void *, VkCommandPool *);
    VkResult (*vkAllocateCommandBuffers)(int, const VkCommandBufferAllocateInfo *, VkCommandBuffer *);
    VkResult (*vkCreateFence)(int, const VkFenceCreateInfo *, void *, VkFence *);
    VkResult (*vkResetCommandBuffer)(VkCommandBuffer, int);
    VkResult (*vkResetFences)(int, uint32_t, const VkFence *);
    VkResult (*vkBeginCommandBuffer)(VkCommandBuffer, const VkCommandBufferBeginInfo *);
    VkResult (*vkEndCommandBuffer)(VkCommandBuffer);
    VkResult (*vkQueueSubmit)(int, uint32_t, const VkSubmitInfo *, VkFence);
    VkResult (*vkWaitForFences)(int, uint32_t, const VkFence *, int, uint64_t);
    void (*vkCmdPipelineBarrier)(VkCommandBuffer, VkPipelineStageFlags, VkPipelineStageFlags, int, uint32_t, const VkMemoryBarrier *, uint32_t, void *, uint32_t, void *);
    void (*vkCmdBlitImage)(VkCommandBuffer, VkImage, int, VkImage, int, uint32_t, const VkImageBlit *, int);
    void (*vkCmdCopyImageToBuffer)(VkCommandBuffer, VkImage, int, VkBuffer, uint32_t, const VkBufferImageCopy *);
} vk = {
    stub_create_pool, stub_alloc_cb, stub_create_fence, stub_reset_cb, stub_reset_fences,
    stub_begin_cb, stub_end_cb, stub_submit, stub_wait_fences, stub_barrier, stub_blit, stub_copy_i2b,
};

static int vka_img_lv(const vka_img *im, uint32_t *lv) { (void)im; (void)lv; return 1; }
static int nvn_fmt_bpb(uint32_t fmt, int *bw, int *bh) { (void)fmt; *bw = 1; *bh = 1; return 4; }
static int rt_buf(VkDeviceSize n) { (void)n; return 1; }
static int vka_queue_idle(void) { return 1; }
static int vka_rs_on(void) { return 1; }
static int vka_rs_rect(const vka_img *im, int32_t *x, int32_t *y, int32_t *w, int32_t *h) { (void)im; (void)x; (void)y; (void)w; (void)h; return 1; }
static VkImage rs_rt_scratch(VkFormat f, uint32_t w, uint32_t h) { (void)f; (void)w; (void)h; return g_scratch_img; }
static VkFormatFeatureFlags feats(VkFormat f) { (void)f; return VK_FORMAT_FEATURE_SAMPLED_IMAGE_FILTER_LINEAR_BIT; }
static void vka_img_barrier(VkCommandBuffer cb, VkImage i, VkImageAspectFlags a, int o, int n) { (void)cb; (void)i; (void)a; (void)o; (void)n; }
static uint64_t vka_hang_ns(void) { return 1000000000ull; }
'''

RT_GPU_MAIN = r'''
static void reset_rt(void) {
    g_blit_calls = g_copy_calls = g_war_barriers = g_raw_barriers = 0;
    memset(g_rtmap_buf, 0, sizeof g_rtmap_buf);
}

int main(void) {
    vka_img im = {
        .d = {NVN_TEXTURE_TARGET_2D_ARRAY, 0x25},
        .f = {122, 4, 1, 1},
        .img = (VkImage)(uintptr_t)0x99,
        .aspect = VK_IMAGE_ASPECT_COLOR_BIT,
        .layers = 4,
        .samples = 1,
        .rsc = 1,
    };
    NVNcopyRegion reg = {0, 0, 0, 2, 2, 1};
    uint8_t dst[256];

    // 1. Single layer of scaled 2D_ARRAY (layer 2).
    reset_rt();
    memset(dst, 0, sizeof dst);
    assert(rt_gpu(&im, 0, 2, &reg, dst, 8, 16, 8, 2, 1) == 1);
    assert(g_blit_calls == 1 && g_blit_src_layers[0] == 2 && g_blit_dst_layers[0] == 0);
    assert(g_copy_calls == 1 && g_copy_src_imgs[0] == g_scratch_img && g_copy_offsets[0] == 0);
    assert(g_war_barriers == 0 && g_raw_barriers == 1);
    assert(dst[0] == 0x12 && dst[15] == 0x12);

    // 2. Multi-layer of scaled 2D_ARRAY (layers 1..3).
    reset_rt();
    memset(dst, 0, sizeof dst);
    assert(rt_gpu(&im, 0, 1, &reg, dst, 8, 16, 8, 2, 3) == 1);
    assert(g_blit_calls == 3);
    assert(g_blit_src_layers[0] == 1 && g_blit_src_layers[1] == 2 && g_blit_src_layers[2] == 3);
    assert(g_war_barriers == 2 && g_raw_barriers == 3);
    assert(g_copy_calls == 3);
    assert(g_copy_src_imgs[0] == g_scratch_img && g_copy_offsets[0] == 0);
    assert(g_copy_src_imgs[1] == g_scratch_img && g_copy_offsets[1] == 16);
    assert(g_copy_src_imgs[2] == g_scratch_img && g_copy_offsets[2] == 32);
    assert(dst[0] == 0x11 && dst[16] == 0x12 && dst[32] == 0x13);

    // 3. Out-of-range layers (layer0=1, nz=3 on layers=2) must fail cleanly without partial copies.
    reset_rt();
    im.layers = 2;
    assert(rt_gpu(&im, 0, 1, &reg, dst, 8, 16, 8, 2, 3) == 0);
    assert(g_blit_calls == 0 && g_copy_calls == 0);

    // 4. Unscaled multi-layer 2D_ARRAY: direct copy without scratch blits.
    reset_rt();
    memset(dst, 0, sizeof dst);
    im.layers = 4;
    im.rsc = 0;
    assert(rt_gpu(&im, 0, 1, &reg, dst, 8, 16, 8, 2, 2) == 1);
    assert(g_blit_calls == 0 && g_copy_calls == 1);
    assert(g_copy_src_imgs[0] == im.img && g_copy_region_counts[0] == 2);
    assert(dst[0] == 0x31 && dst[16] == 0x32);

    printf("ok\n");
    return 0;
}
'''


class Resscale2dArrayTests(unittest.TestCase):
    def _compile_and_run(self, src: str, flags: list[str], name: str) -> None:
        cc = shutil.which('cc')
        if not cc:
            self.skipTest('needs a C compiler')
        with tempfile.TemporaryDirectory() as tmp:
            c_path = Path(tmp) / f'{name}.c'
            exe_path = Path(tmp) / name
            c_path.write_text(src, encoding='utf-8')
            build = subprocess.run(
                [cc, '-std=c11', '-O1', '-Wall', '-Werror', '-fsanitize=undefined', '-fno-sanitize-recover=all',
                 *flags, str(c_path), '-o', str(exe_path)],
                capture_output=True, text=True,
            )
            self.assertEqual(build.returncode, 0, build.stderr)
            run = subprocess.run([str(exe_path)], capture_output=True, text=True)
            self.assertEqual(run.returncode, 0, run.stdout + run.stderr)

    def test_rs_can_locked_2d_array(self):
        rs_src = VKA_RESSCALE.read_text(encoding='utf-8')
        start = rs_src.index('static int rs_can_locked(')
        end = rs_src.index('static void rs_event(')
        fn_src = rs_src[start:end]
        self._compile_and_run(
            RS_CAN_PRELUDE + fn_src + RS_CAN_MAIN,
            ['-Wno-unused-function', '-I', str(VKA_DIR), '-I', str(NVN_INC)],
            'rs_can_locked',
        )

    def test_rt_gpu_scaled_layers(self):
        tex_src = VKA_TEX.read_text(encoding='utf-8')
        start = tex_src.index('static int rt_gpu(')
        end = tex_src.index('// (nvn_texture.c read_texels:')
        fn_src = tex_src[start:end]
        self._compile_and_run(RT_GPU_PRELUDE + fn_src + RT_GPU_MAIN, ['-pthread'], 'rt_gpu')

    def test_production_wiring(self):
        rs_src = VKA_RESSCALE.read_text(encoding='utf-8')
        draw_src = VKA_DRAW.read_text(encoding='utf-8')
        self.assertIn('VkImageSubresourceLayers sr = {im->aspect, 0, 0, im->layers};', rs_src)
        self.assertIn('(r[i].dim & (DMSH_VK_DIM_MASK | DMSH_VK_DIM_MS)) != 1', draw_src)
        self.assertIn('vka_tex_rs_mix_note(im, n);', draw_src)


if __name__ == '__main__':
    unittest.main()
