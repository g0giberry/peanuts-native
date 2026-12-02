// PEANUTS(upstream-candidate): Unit and fuzz tests for dm/gfx/nvn/nvn_vprun.h.
#include <assert.h>
#include <stdint.h>
#include <stdio.h>
#include <string.h>
#include "../../gfx/nvn/nvn_vprun.h"

enum { NPAGES = 64, PG = 4096 };

static void check_against_ref(const nvn_vpruns *t, const uint64_t ref[NPAGES]) {
    // 1. Check structural invariants
    for (int i = 0; i < t->n; i++) {
        assert(t->r[i].vlo < t->r[i].vhi);
        assert(t->r[i].plo != 0);
        if (i + 1 < t->n) {
            assert(t->r[i].vhi <= t->r[i + 1].vlo);
            assert(!nvn_vprun_contig(&t->r[i], &t->r[i + 1]));
        }
    }
    // 2. Check every 4-KiB page against reference table + nvn_vpruns_find
    for (int p = 0; p < NPAGES; p++) {
        uint64_t off = (uint64_t)p * PG;
        const nvn_vprun *r = nvn_vpruns_find(t, off);
        if (ref[p] == 0) {
            assert(r == NULL);
        } else {
            assert(r != NULL);
            assert(r->vlo <= off && off < r->vhi);
            assert(r->plo + (off - r->vlo) == ref[p]);
            // Also check mid-page offset
            const nvn_vprun *r2 = nvn_vpruns_find(t, off + 123);
            assert(r2 == r);
        }
    }
}

static void ref_set(uint64_t ref[NPAGES], uint64_t vlo, uint64_t size, uint64_t plo) {
    assert((vlo % PG) == 0 && (size % PG) == 0);
    int p0 = (int)(vlo / PG), np = (int)(size / PG);
    for (int i = 0; i < np; i++) {
        ref[p0 + i] = plo ? (plo + (uint64_t)i * PG) : 0;
    }
}

static void do_set(nvn_vpruns *t, uint64_t ref[NPAGES], uint64_t vlo, uint64_t size, uint64_t plo) {
    assert(nvn_vpruns_set(t, vlo, size, plo));
    if (size) ref_set(ref, vlo, size, plo);
    check_against_ref(t, ref);
}

int main(void) {
    nvn_vpruns t = {0};
    uint64_t ref[NPAGES] = {0};
    const uint64_t PA = 0x100000000ULL;
    const uint64_t PB = 0x200000000ULL;

    // Zero-size no-ops
    do_set(&t, ref, 0, 0, PA);
    do_set(&t, ref, 4 * PG, 0, 0);
    assert(t.n == 0);

    // Single map
    do_set(&t, ref, 2 * PG, 4 * PG, PA + 2 * PG);
    assert(t.n == 1);

    // Physically contiguous forward & reverse -> coalesce into 1 run
    do_set(&t, ref, 6 * PG, 2 * PG, PA + 6 * PG);
    assert(t.n == 1);
    do_set(&t, ref, 0, 2 * PG, PA);
    assert(t.n == 1 && t.r[0].vlo == 0 && t.r[0].vhi == 8 * PG && t.r[0].plo == PA);

    // Adjacent physically non-contiguous -> stays 2 runs
    do_set(&t, ref, 8 * PG, 4 * PG, PB);
    assert(t.n == 2);

    // Middle overwrite splitting 1 run into 3
    do_set(&t, ref, 3 * PG, 2 * PG, PB + 0x50000);
    assert(t.n == 4);

    // Overwrite bridging 2 runs into 1 contiguous run
    do_set(&t, ref, 3 * PG, 2 * PG, PA + 3 * PG);
    assert(t.n == 2);

    // Overwrite completely covering multiple runs
    do_set(&t, ref, 0, 14 * PG, PB + 0x100000);
    assert(t.n == 1 && t.r[0].vlo == 0 && t.r[0].vhi == 14 * PG);

    // Partial unmaps: left, right, middle split, spanning multiple
    do_set(&t, ref, 0, 2 * PG, 0);
    assert(t.n == 1 && t.r[0].vlo == 2 * PG && t.r[0].vhi == 14 * PG);
    do_set(&t, ref, 12 * PG, 2 * PG, 0);
    assert(t.n == 1 && t.r[0].vlo == 2 * PG && t.r[0].vhi == 12 * PG);
    do_set(&t, ref, 5 * PG, 2 * PG, 0);
    assert(t.n == 2);
    do_set(&t, ref, 16 * PG, 4 * PG, PA);
    assert(t.n == 3);
    do_set(&t, ref, 4 * PG, 14 * PG, 0);
    assert(t.n == 2);

    // Full unmap
    do_set(&t, ref, 0, NPAGES * PG, 0);
    assert(t.n == 0);

    // Randomized fuzz loop (500 operations)
    uint64_t rng = 0x9e3779b97f4a7c15ULL;
    for (int step = 0; step < 500; step++) {
        rng = rng * 6364136223846793005ULL + 1442695040888963407ULL;
        int p0 = (int)((rng >> 16) % NPAGES);
        int max_len = NPAGES - p0;
        int np = 1 + (int)((rng >> 24) % (max_len < 16 ? max_len : 16));
        int unmap = ((rng >> 32) & 3) == 0;
        uint64_t plo = 0;
        if (!unmap) {
            // Mix of contiguous-pool offsets and disjoint pools
            uint64_t pool = ((rng >> 34) & 1) ? PA : PB;
            uint64_t poff = (((rng >> 36) & 1) ? (uint64_t)p0 : ((rng >> 40) % 32)) * PG;
            plo = pool + poff;
        }
        do_set(&t, ref, (uint64_t)p0 * PG, (uint64_t)np * PG, plo);
    }

    nvn_vpruns_free(&t);
    printf("t_android_vprun: ok\n");
    return 0;
}
