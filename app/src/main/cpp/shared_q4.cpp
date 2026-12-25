// CPU-only ONNX Runtime custom op for the packed query model. The only shared
// state is immutable, column-tiled weights. Never cache a user's activations.
#include <onnxruntime_c_api.h>
#include <algorithm>
#include <cstring>
#include <memory>
#include <mutex>
#include <vector>
#if defined(__AVX2__) && defined(__FMA__)
#include <immintrin.h>
#elif defined(__aarch64__)
#include <arm_neon.h>
#else
#error SharedQ4 needs AVX2/FMA or ARM64
#endif

namespace {
constexpr int apiVersion = 23; // GetTensorData
constexpr int columns = 16;
struct Weights {
    size_t k, n;
    std::vector<unsigned char> source;
    std::vector<int8_t> panel;
    std::vector<float> scale;
};
struct Kernel {
    const OrtApi* api;
    std::shared_ptr<const Weights> w;
    bool split;
};
std::mutex cacheMutex;
std::vector<std::weak_ptr<const Weights>> cache;

// Compare all bytes, including scales and zero points. Two models of the
// same shape can coexist. Last session close releases the expanded weights.
std::shared_ptr<const Weights> acquire(size_t k, size_t n, const uint8_t* packed,
                                      const float* scales, const uint8_t* zeros) {
    const size_t bytes = n*k/2, scaleBytes = n*k/32*sizeof(float), zpBytes = n*k/64;
    std::lock_guard<std::mutex> lock(cacheMutex);
    for (auto it = cache.begin(); it != cache.end();) {
        auto w = it->lock();
        if (!w) { it = cache.erase(it); continue; }
        ++it;
        const auto* p = w->source.data();
        if (w->k == k && w->n == n && !memcmp(p, packed, bytes) &&
            !memcmp(p + bytes, scales, scaleBytes) &&
            !memcmp(p + bytes + scaleBytes, zeros, zpBytes)) return w;
    }
    auto w = std::make_shared<Weights>();
    w->k = k;
    w->n = n;
    w->source.resize(bytes + scaleBytes + zpBytes);
    auto* p = w->source.data();
    memcpy(p, packed, bytes);
    memcpy(p + bytes, scales, scaleBytes);
    memcpy(p + bytes + scaleBytes, zeros, zpBytes);
    w->panel.resize(k*n);
    w->scale.resize(k*n/32);
    for (size_t col = 0; col < n; ++col) {
        for (size_t d = 0; d < k; d += 32) {
            const size_t block = (col*k + d)/32;
            const int zero = (zeros[block/2] >> (4*(block%2))) & 15;
            w->scale[(col/columns*k + d)/32*columns + col%columns] = scales[block];
            auto* dst = w->panel.data() + (col/columns*k + d)*columns + col%columns;
            for (int j = 0; j < 32; ++j) {
                int q = (packed[block*16 + j/2] >> (4*(j%2))) & 15;
                dst[j*columns] = static_cast<int8_t>(q-zero);
            }
        }
    }
    cache.emplace_back(w);
    return w;
}

struct Work {
    const Weights* weights;
    const float* input;
    float* output[2];
    size_t rows;
};

// Vectorize across independent output columns. Each lane accumulates the
// entire inner dimension in the original order, with explicit fused MACs.
template<int R>
inline void multiply(const float* a, const float* b, float* c, size_t k, size_t n, size_t depth, bool first) {
#if defined(__AVX2__)
    __m256 lo[R], hi[R];
    for (int i=0; i<R; ++i) {
        lo[i] = first ? _mm256_setzero_ps() : _mm256_loadu_ps(c+i*n);
        hi[i] = first ? _mm256_setzero_ps() : _mm256_loadu_ps(c+i*n+8);
    }
    for (size_t d=0; d<depth; ++d, b+=columns) {
        const __m256 l = _mm256_loadu_ps(b), h = _mm256_loadu_ps(b+8);
        #pragma clang loop unroll(full)
        for (int i=0; i<R; ++i) {
            __m256 x = _mm256_broadcast_ss(a+i*k+d);
            lo[i] = _mm256_fmadd_ps(l, x, lo[i]);
            hi[i] = _mm256_fmadd_ps(h, x, hi[i]);
        }
    }
    for (int i=0; i<R; ++i) {
        _mm256_storeu_ps(c+i*n, lo[i]);
        _mm256_storeu_ps(c+i*n+8, hi[i]);
    }
#else
    float32x4_t sums[R][4] = {};
    if (!first) for (int i=0; i<R; ++i)
        for (int j=0; j<4; ++j) sums[i][j] = vld1q_f32(c+i*n+j*4);
    for (size_t d=0; d<depth; ++d, b+=columns) {
        const auto panel = vld1q_f32_x4(b);
        #pragma clang loop unroll(full)
        for (int i=0; i<R; ++i) {
            for (int j=0; j<4; ++j)
                sums[i][j] = vfmaq_n_f32(sums[i][j], panel.val[j], a[i*k+d]);
        }
    }
    for (int i=0; i<R; ++i)
        for (int j=0; j<4; ++j) vst1q_f32(c+i*n+j*4, sums[i][j]);
#endif
}

// q - zero is exactly representable in a signed byte. Expand one slab to
// float with the original block scales, without quantizing the activations.
inline void expand(float* b, const int8_t* q, const float* scale, size_t depth) {
    for (size_t d=0; d<depth; d+=32, scale+=columns) {
#if defined(__AVX2__)
        const auto lo = _mm256_loadu_ps(scale), hi = _mm256_loadu_ps(scale+8);
        for (int t=0; t<32; ++t, q+=columns, b+=columns) {
            const auto x = _mm_loadu_si128(reinterpret_cast<const __m128i*>(q));
            _mm256_store_ps(b,_mm256_mul_ps(lo,_mm256_cvtepi32_ps(_mm256_cvtepi8_epi32(x))));
            _mm256_store_ps(b+8,_mm256_mul_ps(hi,_mm256_cvtepi32_ps(_mm256_cvtepi8_epi32(_mm_srli_si128(x,8)))));
        }
#else
        for (int t=0; t<32; ++t, q+=columns, b+=columns)
            for (int i=0; i<columns; ++i) b[i] = float(q[i])*scale[i];
#endif
    }
}

void tile(void* context, size_t index) {
    const auto& x = *static_cast<Work*>(context);
    const size_t k = x.weights->k, n = x.output[1] ? x.weights->n/2 : x.weights->n;
    // Gate and up projections consume the same inputs. Write their disjoint
    // columns straight into the two tensors consumed by GELU and Mul.
    const size_t col = index*columns;
    float* dst = col < n ? x.output[0]+col : x.output[1]+(col-n);
    // One 16 KiB slab stays hot across all rows. Storing an FP32 partial
    // sum does not change the FMA order or the accumulator's precision.
    constexpr size_t slab = 256;
    alignas(64) float b[slab*columns];
    for (size_t start=0; start<k; start+=slab) {
        const size_t depth = std::min(k-start, slab);
        const size_t offset = (index*k + start)*columns;
        expand(b, x.weights->panel.data() + offset, x.weights->scale.data() + offset/32, depth);
        const float* a = x.input + start;
        float* c = dst;
        size_t left = x.rows;
        // Specialize the hot loop for the model's three row strides. This
        // turns a chain of dependent address additions into fixed offsets.
        auto fullRows = [&](size_t stride) {
            for (; left >= 6; left -= 6, a += 6*stride, c += 6*n)
                multiply<6>(a,b,c,stride,n,depth,start==0);
        };
        switch (k) {
            case 512: fullRows(512); break;
            case 1024: fullRows(1024); break;
            case 2048: fullRows(2048); break;
            default: fullRows(k); break;
        }
        switch (left) {
            case 5: multiply<5>(a,b,c,k,n,depth,start==0); break;
            case 4: multiply<4>(a,b,c,k,n,depth,start==0); break;
            case 3: multiply<3>(a,b,c,k,n,depth,start==0); break;
            case 2: multiply<2>(a,b,c,k,n,depth,start==0); break;
            case 1: multiply<1>(a,b,c,k,n,depth,start==0); break;
        }
    }
}

#define TRY(expr) do { if (auto* status = (expr)) return status; } while (0)
#define REQUIRE(expr) do { if (!(expr)) return api->CreateStatus(ORT_INVALID_ARGUMENT, "SharedQ4: " #expr); } while (0)
struct Shape {
    const OrtApi* api;
    OrtTensorTypeAndShapeInfo* info = nullptr;
    ~Shape() { if (info) api->ReleaseTensorTypeAndShapeInfo(info); }
};
OrtStatus* ORT_API_CALL create(const OrtCustomOp* op, const OrtApi* api, const OrtKernelInfo* info, void** out) {
    int64_t k, n, bits, block;
    TRY(api->KernelInfoGetAttribute_int64(info, "K", &k));
    TRY(api->KernelInfoGetAttribute_int64(info, "N", &n));
    TRY(api->KernelInfoGetAttribute_int64(info, "bits", &bits));
    TRY(api->KernelInfoGetAttribute_int64(info, "block_size", &block));
    REQUIRE(bits == 4 && block == 32 && k > 0 && k <= 2048 && k%64 == 0 &&
            n > 0 && n <= 12288 && n%columns == 0);
    const bool split = op->GetOutputTypeCount(op) == 2;
    REQUIRE(!split || n%(columns*2) == 0);
    const void* data[3];
    size_t elements[] = {size_t(k*n/2), size_t(k*n/32), size_t(k*n/64)};
    for (size_t i=0; i<3; ++i) {
        int constant = 0;
        const OrtValue* value = nullptr;
        TRY(api->KernelInfoGetConstantInput_tensor(info, i+1, &constant, &value));
        REQUIRE(constant && value);
        Shape shape{api};
        TRY(api->GetTensorTypeAndShape(value, &shape.info));
        size_t count = 0;
        TRY(api->GetTensorShapeElementCount(shape.info, &count));
        REQUIRE(count == elements[i]);
        TRY(api->GetTensorData(value, &data[i]));
    }
    try {
        auto w = acquire(k, n, static_cast<const uint8_t*>(data[0]), static_cast<const float*>(data[1]),
                         static_cast<const uint8_t*>(data[2]));
        *out = new Kernel{api, std::move(w), split};
        return nullptr;
    } catch (...) {
        return api->CreateStatus(ORT_FAIL, "Cannot allocate shared weight panel");
    }
}

OrtStatus* ORT_API_CALL compute(void* ptr, OrtKernelContext* ctx) {
    const auto& kernel = *static_cast<Kernel*>(ptr);
    const auto* api = kernel.api;
    const OrtValue* input = nullptr;
    TRY(api->KernelContext_GetInput(ctx, 0, &input));
    Shape shape{api};
    TRY(api->GetTensorTypeAndShape(input, &shape.info));
    size_t rank, count;
    TRY(api->GetDimensionsCount(shape.info, &rank));
    REQUIRE(rank >= 2 && rank <= 4);
    int64_t dims[4];
    TRY(api->GetDimensions(shape.info, dims, rank));
    TRY(api->GetTensorShapeElementCount(shape.info, &count));
    REQUIRE(dims[rank-1] == int64_t(kernel.w->k) && count > 0);
    const size_t outputs = kernel.split ? 2 : 1;
    dims[rank-1] = int64_t(kernel.w->n / outputs);
    const void* a = nullptr;
    TRY(api->GetTensorData(input, &a));
    Work work{kernel.w.get(), static_cast<const float*>(a), {}, count/kernel.w->k};
    for (size_t i=0; i<outputs; ++i) {
        OrtValue* output = nullptr;
        void* c = nullptr;
        TRY(api->KernelContext_GetOutput(ctx, i, dims, rank, &output));
        TRY(api->GetTensorMutableData(output, &c));
        work.output[i] = static_cast<float*>(c);
    }
    return api->KernelContext_ParallelFor(ctx, tile, kernel.w->n/columns, 0, &work);
}

struct Registration {
    OrtCustomOp op{};
    OrtCustomOp gate{};
    OrtCustomOpDomain* domain = nullptr;
    const OrtApi* api;
    explicit Registration(const OrtApi* a) : api(a) {
        op.version = apiVersion;
        op.GetName = [](const OrtCustomOp*) { return "SharedQ4"; };
        op.GetExecutionProviderType = [](const OrtCustomOp*) -> const char* { return nullptr; };
        op.GetInputTypeCount = [](const OrtCustomOp*) -> size_t { return 4; };
        op.GetOutputTypeCount = [](const OrtCustomOp*) -> size_t { return 1; };
        op.GetInputType = [](const OrtCustomOp*, size_t i) {
            return i%2 ? ONNX_TENSOR_ELEMENT_DATA_TYPE_UINT8 : ONNX_TENSOR_ELEMENT_DATA_TYPE_FLOAT;
        };
        op.GetOutputType = [](const OrtCustomOp*, size_t) { return ONNX_TENSOR_ELEMENT_DATA_TYPE_FLOAT; };
        op.GetInputCharacteristic = op.GetOutputCharacteristic =
            [](const OrtCustomOp*, size_t) { return INPUT_OUTPUT_REQUIRED; };
        op.GetInputMemoryType = [](const OrtCustomOp*, size_t) { return OrtMemTypeDefault; };
        op.CreateKernelV2 = create;
        op.KernelComputeV2 = compute;
        op.KernelDestroy = [](void* p) { delete static_cast<Kernel*>(p); };
        gate = op;
        gate.GetName = [](const OrtCustomOp*) { return "SharedQ4Gate"; };
        gate.GetOutputTypeCount = [](const OrtCustomOp*) -> size_t { return 2; };
    }
    ~Registration() { if (domain) api->ReleaseCustomOpDomain(domain); }
};
} // namespace

#if defined(_WIN32)
#define VAULT_EXPORT __declspec(dllexport)
#else
#define VAULT_EXPORT __attribute__((visibility("default")))
#endif
extern "C" VAULT_EXPORT OrtStatus* ORT_API_CALL RegisterCustomOps(OrtSessionOptions* options, const OrtApiBase* base) {
    const OrtApi* api = base->GetApi(apiVersion);
    static Registration registration(api);
    std::lock_guard<std::mutex> lock(cacheMutex);
    if (!registration.domain) {
        OrtCustomOpDomain* domain = nullptr;
        TRY(api->CreateCustomOpDomain("com.amar.vault", &domain));
        for (auto* op : {&registration.op, &registration.gate}) {
            if (auto* status = api->CustomOpDomain_Add(domain, op)) {
                api->ReleaseCustomOpDomain(domain);
                return status;
            }
        }
        registration.domain = domain;
    }
    return api->AddCustomOpDomain(options, registration.domain);
}
