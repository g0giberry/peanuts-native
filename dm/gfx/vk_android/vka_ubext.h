// PEANUTS(upstream-candidate): static byte-extent analysis for set-0 uniform blocks from SPIR-V, free of Vulkan so a unit test can check it.
// For each Uniform-storage-class single-array Block variable in descriptor set 0 whose every access in function bodies is a constant-indexed
// OpAccessChain / OpInBoundsAccessChain, records the tight byte extent (max_index + 1) * ArrayStride (< 65536).
// When the replay must shadow a uniform block overlapping deferred inline updates, it copies only this proven byte extent instead of 64 KiB.
#ifndef VKA_UBEXT_H
#define VKA_UBEXT_H
#include <stdint.h>
#include <stdlib.h>

#define VKUE_MAX 16
typedef struct {
    uint16_t b[VKUE_MAX];
    uint32_t bytes[VKUE_MAX];
    uint8_t n;
} vkue_tab;

static inline uint32_t vkue_find(const vkue_tab *t, uint32_t binding) {
    for (int i = 0; i < t->n; i++)
        if (t->b[i] == binding) return t->bytes[i];
    return 0;
}

static inline int vkue_spv_scan(const uint32_t *w, size_t nw, vkue_tab *t) {
    t->n = 0;
    if (nw < 5 || w[0] != 0x07230203u) return 0;
    uint32_t bound = w[3];
    if (!bound || bound > (1u << 22)) return 0;

    typedef struct {
        uint32_t bind, stride, arr_len, arr_ty, cval;
        uint8_t has_bind, set1, is_block, mem0_bad, is_int32, has_const, is_arr, var_idx1;
    } ent;
    ent *id = (ent *)calloc(bound, sizeof *id);
    if (!id) return 0;

    enum { VKUE_VARS = 64 };
    typedef struct {
        uint32_t bind, stride, arr_len;
        int64_t max_idx;
        uint8_t dyn;
    } ubv;
    ubv vars[VKUE_VARS];
    int nvars = 0, in_fn = 0;

    for (size_t p = 5; p < nw;) {
        uint32_t op = w[p] & 0xffffu, n = w[p] >> 16;
        const uint32_t *a = w + p + 1;
        if (!n || p + n > nw) break;
        if (op == 54) in_fn = 1;   // OpFunction

        if (!in_fn) {
            if (op == 71 && n >= 3 && a[0] < bound) {   // OpDecorate
                if (a[1] == 33 && n >= 4) { id[a[0]].bind = a[2]; id[a[0]].has_bind = 1; }
                else if (a[1] == 34 && n >= 4) id[a[0]].set1 = (uint8_t)(a[2] < 254 ? a[2] + 1 : 255);
                else if (a[1] == 6 && n >= 4) id[a[0]].stride = a[2];
                else if (a[1] == 2) id[a[0]].is_block = 1;
            } else if (op == 72 && n >= 5 && a[0] < bound) {   // OpMemberDecorate
                if (a[1] == 0 && a[2] == 35 && a[3] != 0) id[a[0]].mem0_bad = 1;
            } else if (op == 21 && n >= 4 && a[0] < bound && a[1] == 32) {   // OpTypeInt (32-bit)
                id[a[0]].is_int32 = 1;
            } else if (op == 43 && n == 4 && a[0] < bound && a[1] < bound && id[a[0]].is_int32) {   // OpConstant
                id[a[1]].has_const = 1;
                id[a[1]].cval = a[2];
            } else if (op == 28 && n == 4 && a[0] < bound && a[2] < bound && id[a[2]].has_const) {   // OpTypeArray
                id[a[0]].is_arr = 1;
                id[a[0]].arr_len = id[a[2]].cval;
            } else if (op == 30 && n == 3 && a[0] < bound && a[1] < bound) {   // OpTypeStruct (single array member)
                if (id[a[0]].is_block && !id[a[0]].mem0_bad && id[a[1]].is_arr)
                    id[a[0]].arr_ty = a[1];
            } else if (op == 32 && n == 4 && a[0] < bound && a[1] == 2 && a[2] < bound) {   // OpTypePointer Uniform
                if (id[a[2]].arr_ty) id[a[0]].arr_ty = id[a[2]].arr_ty;
            } else if (op == 59 && n >= 4 && a[0] < bound && a[1] < bound && a[2] == 2) {   // OpVariable Uniform
                uint32_t aty = id[a[0]].arr_ty;
                if (aty && aty < bound && id[a[1]].has_bind && id[a[1]].set1 <= 1 &&
                    id[aty].stride > 0 && id[aty].stride <= 256 && id[aty].arr_len > 0 && nvars < VKUE_VARS) {
                    vars[nvars] = (ubv){id[a[1]].bind, id[aty].stride, id[aty].arr_len, -1, 0};
                    id[a[1]].var_idx1 = (uint8_t)(++nvars);
                }
            }
        } else {
            if (op == 67 || op == 70) {   // OpPtrAccessChain / OpInBoundsPtrAccessChain
                free(id);
                t->n = 0;
                return 0;
            } else if (op == 65 || op == 66) {   // OpAccessChain / OpInBoundsAccessChain
                if (n >= 4 && a[2] < bound && id[a[2]].var_idx1) {
                    ubv *v = &vars[id[a[2]].var_idx1 - 1];
                    if (n >= 6 && a[3] < bound && id[a[3]].has_const && id[a[3]].cval == 0 &&
                        a[4] < bound && id[a[4]].has_const && id[a[4]].cval < v->arr_len) {
                        int64_t idx = (int64_t)id[a[4]].cval;
                        if (idx > v->max_idx) v->max_idx = idx;
                    } else {
                        v->dyn = 1;
                    }
                }
                for (size_t k = 0; k + 1 < n; k++) {
                    if (k == 2) continue;
                    if (a[k] < bound && id[a[k]].var_idx1) vars[id[a[k]].var_idx1 - 1].dyn = 1;
                }
            } else if (op != 8 && op != 317 && op != 248 && op != 251) {   // OpLine, OpNoLine, OpLabel, OpSwitch
                size_t start = (op == 12) ? 4 : 0;   // OpExtInst: skip literal instruction number at a[3]
                for (size_t k = start; k + 1 < n; k++) {
                    if (a[k] < bound && id[a[k]].var_idx1) vars[id[a[k]].var_idx1 - 1].dyn = 1;
                }
            }
        }
        p += n;
    }

    for (int i = 0; i < nvars && t->n < VKUE_MAX; i++) {
        if (!vars[i].dyn && vars[i].max_idx >= 0) {
            uint64_t bytes = (uint64_t)(vars[i].max_idx + 1) * (uint64_t)vars[i].stride;
            if (bytes > 0 && bytes < 65536 && vars[i].bind <= UINT16_MAX) {
                t->b[t->n] = (uint16_t)vars[i].bind;
                t->bytes[t->n++] = (uint32_t)bytes;
            }
        }
    }

    free(id);
    return t->n;
}
#endif
