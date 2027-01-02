// ggml's matrix products against plain sums, for lengths, rows and columns that don't divide evenly, as attention over a
// stretch of sound has: what patches/transcribe-fast-weights.patch gives the quick ARM code. Run by speech-arm.yml.
#include "ggml-cpu.h"
#include "ggml.h"

#include <cmath>
#include <cstdio>
#include <cstdlib>
#include <vector>

// The sums of one product that are wrong
static int wrong(ggml_type type, int k, int m, int n, int threads) {
    ggml_init_params room{ 16 << 20, nullptr, false };
    ggml_context *   ctx = ggml_init(room);
    ggml_tensor *    a   = ggml_new_tensor_2d(ctx, type, k, m);
    ggml_tensor *    b   = ggml_new_tensor_2d(ctx, GGML_TYPE_F32, k, n);
    // Quarters, so every sum is exact in either type
    std::vector<float> as(k * m), bs(k * n);
    for (float & x : as) x = (rand() % 17 - 8) / 4.0f;
    for (float & x : bs) x = (rand() % 17 - 8) / 4.0f;
    for (size_t i = 0; i < as.size(); i++) {
        if (type == GGML_TYPE_F16) {
            static_cast<ggml_fp16_t *>(a->data)[i] = ggml_fp32_to_fp16(as[i]);
        } else {
            static_cast<float *>(a->data)[i] = as[i];
        }
    }
    for (size_t i = 0; i < bs.size(); i++) static_cast<float *>(b->data)[i] = bs[i];
    ggml_tensor * product = ggml_mul_mat(ctx, a, b);
    ggml_cgraph * graph   = ggml_new_graph(ctx);
    ggml_build_forward_expand(graph, product);
    ggml_graph_compute_with_ctx(ctx, graph, threads);
    int bad = 0;
    for (int j = 0; j < n; j++) {
        for (int i = 0; i < m; i++) {
            float sum = 0;
            for (int l = 0; l < k; l++) sum += as[i * k + l] * bs[j * k + l];
            bad += std::fabs(sum - static_cast<float *>(product->data)[j * m + i]) > 1e-3f;
        }
    }
    ggml_free(ctx);
    if (bad > 0) std::printf("%s, %d long, %d rows, %d columns, %d threads: %d wrong\n", ggml_type_name(type), k, m, n, threads, bad);
    return bad;
}

int main() {
    int products = 0, bad = 0;
    for (ggml_type type : { GGML_TYPE_F32, GGML_TYPE_F16 })
        for (int k : { 1, 3, 4, 5, 8, 13, 16, 31, 96 })
            for (int m : { 1, 3, 4, 5, 6, 7, 8, 9, 18, 35, 51 })
                for (int n : { 1, 4, 5, 7, 13 })
                    for (int threads : { 1, 3, 4 }) {
                        bad += wrong(type, k, m, n, threads) > 0;
                        products++;
                    }
    std::printf("%d products, %d wrong\n", products, bad);
    return bad > 0;
}
