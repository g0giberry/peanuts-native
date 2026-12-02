// PEANUTS(upstream-candidate): Sorted, disjoint, physically-coalesced mapped-run table for NVN virtual memory pools.
// Pure C with no platform/Vulkan dependencies; checked by dm/host/tests/t_android_vprun.c.
#pragma once
#include <stdint.h>
#include <stdlib.h>
#include <string.h>

typedef struct {
    uint64_t vlo, vhi, plo;
} nvn_vprun;

typedef struct {
    nvn_vprun *r;
    int n, cap;
} nvn_vpruns;

static inline void nvn_vpruns_free(nvn_vpruns *t) {
    free(t->r);
    t->r = NULL;
    t->n = 0;
    t->cap = 0;
}

static inline int nvn_vprun_contig(const nvn_vprun *a, const nvn_vprun *b) {
    return a->vhi == b->vlo && a->plo + (a->vhi - a->vlo) == b->plo;
}

// Map [vlo, vlo + size) -> [plo, plo + size) when plo != 0, or unmap when plo == 0.
// Returns 1 on success (or size == 0), 0 on allocation failure without mutating t.
static inline int nvn_vpruns_set(nvn_vpruns *t, uint64_t vlo, uint64_t size, uint64_t plo) {
    if (!size) return 1;
    if (vlo > UINT64_MAX - size) return 0;
    uint64_t vhi = vlo + size;

    int lo = 0, hi = t->n;
    while (lo < hi) {
        int m = lo + (hi - lo) / 2;
        if (t->r[m].vhi <= vlo) lo = m + 1;
        else hi = m;
    }
    int first = lo, last = first;
    while (last < t->n && t->r[last].vlo < vhi) last++;

    nvn_vprun rep[3];
    int nrep = 0;
    if (first < last && t->r[first].vlo < vlo)
        rep[nrep++] = (nvn_vprun){t->r[first].vlo, vlo, t->r[first].plo};
    if (plo)
        rep[nrep++] = (nvn_vprun){vlo, vhi, plo};
    if (first < last && t->r[last - 1].vhi > vhi) {
        uint64_t rplo = t->r[last - 1].plo + (vhi - t->r[last - 1].vlo);
        rep[nrep++] = (nvn_vprun){vhi, t->r[last - 1].vhi, rplo};
    }

    int w = 0;
    for (int i = 0; i < nrep; i++) {
        if (w > 0 && nvn_vprun_contig(&rep[w - 1], &rep[i]))
            rep[w - 1].vhi = rep[i].vhi;
        else
            rep[w++] = rep[i];
    }
    nrep = w;

    if (nrep > 0 && first > 0 && nvn_vprun_contig(&t->r[first - 1], &rep[0])) {
        rep[0].vlo = t->r[first - 1].vlo;
        rep[0].plo = t->r[first - 1].plo;
        first--;
    }
    if (nrep > 0 && last < t->n && nvn_vprun_contig(&rep[nrep - 1], &t->r[last])) {
        rep[nrep - 1].vhi = t->r[last].vhi;
        last++;
    }

    int new_n = t->n - (last - first) + nrep;
    if (new_n > t->cap) {
        int ncap = t->cap ? t->cap : 16;
        while (ncap < new_n) {
            if (ncap > INT32_MAX / 2) return 0;
            ncap *= 2;
        }
        nvn_vprun *nr = (nvn_vprun *)realloc(t->r, (size_t)ncap * sizeof *t->r);
        if (!nr) return 0;
        t->r = nr;
        t->cap = ncap;
    }

    if (last < t->n && first + nrep != last)
        memmove(&t->r[first + nrep], &t->r[last], (size_t)(t->n - last) * sizeof *t->r);
    if (nrep > 0)
        memcpy(&t->r[first], rep, (size_t)nrep * sizeof *t->r);
    t->n = new_n;
    return 1;
}

static inline const nvn_vprun *nvn_vpruns_find(const nvn_vpruns *t, uint64_t offset) {
    int lo = 0, hi = t->n;
    while (lo < hi) {
        int m = lo + (hi - lo) / 2;
        if (t->r[m].vhi <= offset) lo = m + 1;
        else hi = m;
    }
    if (lo < t->n && t->r[lo].vlo <= offset) return &t->r[lo];
    return NULL;
}
