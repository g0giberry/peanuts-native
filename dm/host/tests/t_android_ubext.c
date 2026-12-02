// PEANUTS(upstream-candidate): Unit tests for dm/gfx/vk_android/vka_ubext.h.
#include <assert.h>
#include <stdint.h>
#include <stdio.h>
#include <string.h>
#include "../../gfx/vk_android/vka_ubext.h"

enum {
    SPV_MAGIC = 0x07230203u,
    OP_EXT_INST = 12,
    OP_TYPE_INT = 21,
    OP_TYPE_ARRAY = 28,
    OP_TYPE_STRUCT = 30,
    OP_TYPE_POINTER = 32,
    OP_CONSTANT = 43,
    OP_FUNCTION = 54,
    OP_FUNCTION_CALL = 57,
    OP_VARIABLE = 59,
    OP_COPY_OBJECT = 83,
    OP_ACCESS_CHAIN = 65,
    OP_IN_BOUNDS_ACCESS_CHAIN = 66,
    OP_PTR_ACCESS_CHAIN = 67,
    OP_DECORATE = 71,
    OP_MEMBER_DECORATE = 72,
    OP_LABEL = 248,
    OP_RETURN = 253,
    OP_FUNCTION_END = 56,
};

typedef struct {
    uint32_t w[512];
    size_t n;
} spv_buf;

static void spv_init(spv_buf *b, uint32_t bound) {
    b->w[0] = SPV_MAGIC;
    b->w[1] = 0x00010300u;
    b->w[2] = 0;
    b->w[3] = bound;
    b->w[4] = 0;
    b->n = 5;
}

static void emit3(spv_buf *b, uint16_t op, uint32_t a0, uint32_t a1) {
    b->w[b->n++] = (3u << 16) | op;
    b->w[b->n++] = a0;
    b->w[b->n++] = a1;
}
static void emit4(spv_buf *b, uint16_t op, uint32_t a0, uint32_t a1, uint32_t a2) {
    b->w[b->n++] = (4u << 16) | op;
    b->w[b->n++] = a0;
    b->w[b->n++] = a1;
    b->w[b->n++] = a2;
}
static void emit5(spv_buf *b, uint16_t op, uint32_t a0, uint32_t a1, uint32_t a2, uint32_t a3) {
    b->w[b->n++] = (5u << 16) | op;
    b->w[b->n++] = a0;
    b->w[b->n++] = a1;
    b->w[b->n++] = a2;
    b->w[b->n++] = a3;
}
static void emit6(spv_buf *b, uint16_t op, uint32_t a0, uint32_t a1, uint32_t a2, uint32_t a3, uint32_t a4) {
    b->w[b->n++] = (6u << 16) | op;
    b->w[b->n++] = a0;
    b->w[b->n++] = a1;
    b->w[b->n++] = a2;
    b->w[b->n++] = a3;
    b->w[b->n++] = a4;
}

int main(void) {
    spv_buf b;
    vkue_tab t;

    // 1. Static-only UBO: binding 3, stride 16, max index 8 -> 144 bytes
    spv_init(&b, 64);
    emit3(&b, OP_DECORATE, 5, 2);              // Block on struct 5
    emit4(&b, OP_DECORATE, 4, 6, 16);          // ArrayStride 16 on array 4
    emit4(&b, OP_DECORATE, 7, 33, 3);          // Binding 3 on var 7
    emit4(&b, OP_DECORATE, 7, 34, 0);          // DescriptorSet 0 on var 7
    emit4(&b, OP_TYPE_INT, 1, 32, 0);          // id 1 = u32
    emit4(&b, OP_CONSTANT, 1, 2, 4096);        // id 2 = 4096
    emit4(&b, OP_CONSTANT, 1, 3, 0);           // id 3 = 0
    emit4(&b, OP_CONSTANT, 1, 8, 8);           // id 8 = 8
    emit4(&b, OP_TYPE_ARRAY, 4, 1, 2);         // id 4 = arr[4096]
    emit3(&b, OP_TYPE_STRUCT, 5, 4);           // id 5 = struct { arr }
    emit4(&b, OP_TYPE_POINTER, 6, 2, 5);       // id 6 = Uniform ptr to struct 5
    emit4(&b, OP_VARIABLE, 6, 7, 2);           // id 7 = var
    emit5(&b, OP_FUNCTION, 1, 10, 0, 1);
    emit6(&b, OP_ACCESS_CHAIN, 6, 11, 7, 3, 8);
    b.w[b.n++] = (1u << 16) | OP_RETURN;
    b.w[b.n++] = (1u << 16) | OP_FUNCTION_END;
    assert(vkue_spv_scan(b.w, b.n, &t) == 1);
    assert(vkue_find(&t, 3) == 144);
    assert(vkue_find(&t, 4) == 0);

    // 2. Dynamic-indexed UBO -> omitted
    spv_init(&b, 64);
    emit3(&b, OP_DECORATE, 5, 2);
    emit4(&b, OP_DECORATE, 4, 6, 16);
    emit4(&b, OP_DECORATE, 7, 33, 3);
    emit4(&b, OP_TYPE_INT, 1, 32, 0);
    emit4(&b, OP_CONSTANT, 1, 2, 4096);
    emit4(&b, OP_CONSTANT, 1, 3, 0);
    emit4(&b, OP_TYPE_ARRAY, 4, 1, 2);
    emit3(&b, OP_TYPE_STRUCT, 5, 4);
    emit4(&b, OP_TYPE_POINTER, 6, 2, 5);
    emit4(&b, OP_VARIABLE, 6, 7, 2);
    emit5(&b, OP_FUNCTION, 1, 10, 0, 1);
    emit6(&b, OP_ACCESS_CHAIN, 6, 11, 7, 3, 12); // id 12 is non-constant
    b.w[b.n++] = (1u << 16) | OP_FUNCTION_END;
    assert(vkue_spv_scan(b.w, b.n, &t) == 0);
    assert(vkue_find(&t, 3) == 0);

    // 3. Mixed static + dynamic + unused UBOs
    spv_init(&b, 64);
    emit3(&b, OP_DECORATE, 5, 2);
    emit4(&b, OP_DECORATE, 4, 6, 16);
    emit4(&b, OP_DECORATE, 7, 33, 1);          // var 7 -> binding 1 (static -> 32B)
    emit4(&b, OP_DECORATE, 8, 33, 2);          // var 8 -> binding 2 (dynamic)
    emit4(&b, OP_DECORATE, 9, 33, 3);          // var 9 -> binding 3 (unused)
    emit4(&b, OP_TYPE_INT, 1, 32, 0);
    emit4(&b, OP_CONSTANT, 1, 2, 64);
    emit4(&b, OP_CONSTANT, 1, 3, 0);
    emit4(&b, OP_CONSTANT, 1, 10, 1);
    emit4(&b, OP_TYPE_ARRAY, 4, 1, 2);
    emit3(&b, OP_TYPE_STRUCT, 5, 4);
    emit4(&b, OP_TYPE_POINTER, 6, 2, 5);
    emit4(&b, OP_VARIABLE, 6, 7, 2);
    emit4(&b, OP_VARIABLE, 6, 8, 2);
    emit4(&b, OP_VARIABLE, 6, 9, 2);
    emit5(&b, OP_FUNCTION, 1, 15, 0, 1);
    emit6(&b, OP_IN_BOUNDS_ACCESS_CHAIN, 6, 16, 7, 3, 10);
    emit6(&b, OP_ACCESS_CHAIN, 6, 17, 8, 3, 20);
    b.w[b.n++] = (1u << 16) | OP_FUNCTION_END;
    assert(vkue_spv_scan(b.w, b.n, &t) == 1);
    assert(vkue_find(&t, 1) == 32);
    assert(vkue_find(&t, 2) == 0);
    assert(vkue_find(&t, 3) == 0);

    // 4. Non-zero member-0 Offset -> omitted
    spv_init(&b, 64);
    emit3(&b, OP_DECORATE, 5, 2);
    emit5(&b, OP_MEMBER_DECORATE, 5, 0, 35, 16); // Offset 16 on member 0
    emit4(&b, OP_DECORATE, 4, 6, 16);
    emit4(&b, OP_DECORATE, 7, 33, 3);
    emit4(&b, OP_TYPE_INT, 1, 32, 0);
    emit4(&b, OP_CONSTANT, 1, 2, 64);
    emit4(&b, OP_CONSTANT, 1, 3, 0);
    emit4(&b, OP_TYPE_ARRAY, 4, 1, 2);
    emit3(&b, OP_TYPE_STRUCT, 5, 4);
    emit4(&b, OP_TYPE_POINTER, 6, 2, 5);
    emit4(&b, OP_VARIABLE, 6, 7, 2);
    emit5(&b, OP_FUNCTION, 1, 10, 0, 1);
    emit6(&b, OP_ACCESS_CHAIN, 6, 11, 7, 3, 3);
    b.w[b.n++] = (1u << 16) | OP_FUNCTION_END;
    assert(vkue_spv_scan(b.w, b.n, &t) == 0);

    // 5. OpCopyObject / OpFunctionCall referencing UBO var -> omitted
    spv_init(&b, 64);
    emit3(&b, OP_DECORATE, 5, 2);
    emit4(&b, OP_DECORATE, 4, 6, 16);
    emit4(&b, OP_DECORATE, 7, 33, 3);
    emit4(&b, OP_DECORATE, 8, 33, 4);
    emit4(&b, OP_TYPE_INT, 1, 32, 0);
    emit4(&b, OP_CONSTANT, 1, 2, 64);
    emit4(&b, OP_CONSTANT, 1, 3, 0);
    emit4(&b, OP_TYPE_ARRAY, 4, 1, 2);
    emit3(&b, OP_TYPE_STRUCT, 5, 4);
    emit4(&b, OP_TYPE_POINTER, 6, 2, 5);
    emit4(&b, OP_VARIABLE, 6, 7, 2);
    emit4(&b, OP_VARIABLE, 6, 8, 2);
    emit5(&b, OP_FUNCTION, 1, 10, 0, 1);
    emit6(&b, OP_ACCESS_CHAIN, 6, 11, 7, 3, 3);
    emit6(&b, OP_ACCESS_CHAIN, 6, 12, 8, 3, 3);
    emit4(&b, OP_COPY_OBJECT, 6, 13, 7);
    emit5(&b, OP_FUNCTION_CALL, 1, 14, 10, 8);
    b.w[b.n++] = (1u << 16) | OP_FUNCTION_END;
    assert(vkue_spv_scan(b.w, b.n, &t) == 0);

    // 6. OpPtrAccessChain anywhere in module -> whole module omitted
    spv_init(&b, 64);
    emit3(&b, OP_DECORATE, 5, 2);
    emit4(&b, OP_DECORATE, 4, 6, 16);
    emit4(&b, OP_DECORATE, 7, 33, 3);
    emit4(&b, OP_TYPE_INT, 1, 32, 0);
    emit4(&b, OP_CONSTANT, 1, 2, 64);
    emit4(&b, OP_CONSTANT, 1, 3, 0);
    emit4(&b, OP_TYPE_ARRAY, 4, 1, 2);
    emit3(&b, OP_TYPE_STRUCT, 5, 4);
    emit4(&b, OP_TYPE_POINTER, 6, 2, 5);
    emit4(&b, OP_VARIABLE, 6, 7, 2);
    emit5(&b, OP_FUNCTION, 1, 10, 0, 1);
    emit6(&b, OP_ACCESS_CHAIN, 6, 11, 7, 3, 3);
    emit6(&b, OP_PTR_ACCESS_CHAIN, 6, 12, 20, 3, 3);
    b.w[b.n++] = (1u << 16) | OP_FUNCTION_END;
    assert(vkue_spv_scan(b.w, b.n, &t) == 0);

    // 7. OpExtInst literal instruction number colliding with UBO var ID (7) -> still bounded!
    spv_init(&b, 64);
    emit3(&b, OP_DECORATE, 5, 2);
    emit4(&b, OP_DECORATE, 4, 6, 16);
    emit4(&b, OP_DECORATE, 7, 33, 3);
    emit4(&b, OP_TYPE_INT, 1, 32, 0);
    emit4(&b, OP_CONSTANT, 1, 2, 64);
    emit4(&b, OP_CONSTANT, 1, 3, 0);
    emit4(&b, OP_CONSTANT, 1, 8, 2);
    emit4(&b, OP_TYPE_ARRAY, 4, 1, 2);
    emit3(&b, OP_TYPE_STRUCT, 5, 4);
    emit4(&b, OP_TYPE_POINTER, 6, 2, 5);
    emit4(&b, OP_VARIABLE, 6, 7, 2);
    emit5(&b, OP_FUNCTION, 1, 10, 0, 1);
    emit6(&b, OP_ACCESS_CHAIN, 6, 11, 7, 3, 8);
    emit6(&b, OP_EXT_INST, 1, 12, 30, 7, 11); // literal inst = 7 (same as var ID 7!)
    b.w[b.n++] = (1u << 16) | OP_FUNCTION_END;
    assert(vkue_spv_scan(b.w, b.n, &t) == 1);
    assert(vkue_find(&t, 3) == 48);

    // 8. Out-of-bounds / 0xFFFFFFFFu signed-negative index -> omitted
    spv_init(&b, 64);
    emit3(&b, OP_DECORATE, 5, 2);
    emit4(&b, OP_DECORATE, 4, 6, 16);
    emit4(&b, OP_DECORATE, 7, 33, 3);
    emit4(&b, OP_TYPE_INT, 1, 32, 0);
    emit4(&b, OP_CONSTANT, 1, 2, 64);
    emit4(&b, OP_CONSTANT, 1, 3, 0);
    emit4(&b, OP_CONSTANT, 1, 8, 0xFFFFFFFFu);
    emit4(&b, OP_TYPE_ARRAY, 4, 1, 2);
    emit3(&b, OP_TYPE_STRUCT, 5, 4);
    emit4(&b, OP_TYPE_POINTER, 6, 2, 5);
    emit4(&b, OP_VARIABLE, 6, 7, 2);
    emit5(&b, OP_FUNCTION, 1, 10, 0, 1);
    emit6(&b, OP_ACCESS_CHAIN, 6, 11, 7, 3, 8);
    b.w[b.n++] = (1u << 16) | OP_FUNCTION_END;
    assert(vkue_spv_scan(b.w, b.n, &t) == 0);

    // 9. DescriptorSet 1 UBO -> ignored
    spv_init(&b, 64);
    emit3(&b, OP_DECORATE, 5, 2);
    emit4(&b, OP_DECORATE, 4, 6, 16);
    emit4(&b, OP_DECORATE, 7, 33, 3);
    emit4(&b, OP_DECORATE, 7, 34, 1);          // DescriptorSet 1
    emit4(&b, OP_TYPE_INT, 1, 32, 0);
    emit4(&b, OP_CONSTANT, 1, 2, 64);
    emit4(&b, OP_CONSTANT, 1, 3, 0);
    emit4(&b, OP_TYPE_ARRAY, 4, 1, 2);
    emit3(&b, OP_TYPE_STRUCT, 5, 4);
    emit4(&b, OP_TYPE_POINTER, 6, 2, 5);
    emit4(&b, OP_VARIABLE, 6, 7, 2);
    emit5(&b, OP_FUNCTION, 1, 10, 0, 1);
    emit6(&b, OP_ACCESS_CHAIN, 6, 11, 7, 3, 3);
    b.w[b.n++] = (1u << 16) | OP_FUNCTION_END;
    assert(vkue_spv_scan(b.w, b.n, &t) == 0);

    // 10. Extent >= 65536 -> omitted (4095 * 16 + 16 = 65536)
    spv_init(&b, 64);
    emit3(&b, OP_DECORATE, 5, 2);
    emit4(&b, OP_DECORATE, 4, 6, 16);
    emit4(&b, OP_DECORATE, 7, 33, 3);
    emit4(&b, OP_TYPE_INT, 1, 32, 0);
    emit4(&b, OP_CONSTANT, 1, 2, 4096);
    emit4(&b, OP_CONSTANT, 1, 3, 0);
    emit4(&b, OP_CONSTANT, 1, 8, 4095);
    emit4(&b, OP_TYPE_ARRAY, 4, 1, 2);
    emit3(&b, OP_TYPE_STRUCT, 5, 4);
    emit4(&b, OP_TYPE_POINTER, 6, 2, 5);
    emit4(&b, OP_VARIABLE, 6, 7, 2);
    emit5(&b, OP_FUNCTION, 1, 10, 0, 1);
    emit6(&b, OP_ACCESS_CHAIN, 6, 11, 7, 3, 8);
    b.w[b.n++] = (1u << 16) | OP_FUNCTION_END;
    assert(vkue_spv_scan(b.w, b.n, &t) == 0);

    puts("t_android_ubext: ok");
    return 0;
}
