// Persistent Windows x64 worker using the ONNX Runtime and WebGPU EP shipped by SPW.
#define NOMINMAX
#include <windows.h>
#include <fcntl.h>
#include <io.h>

#include <algorithm>
#include <cmath>
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <cwchar>
#include <string>
#include <vector>

#include "onnxruntime_c_api.h"

namespace {

constexpr int kBins = 128;
constexpr int kMaxFrames = 50 * 15 * 60 + 2048;
constexpr int kChunk = 750;
constexpr int kBorder = 100;
constexpr int kOverlap = 2 * kBorder;
constexpr int kStep = kChunk - kOverlap;
constexpr uint32_t kOrtApi = 28;

struct RequestHeader { uint32_t frames, chunk_size, border_size; };
struct ResponseHeader { uint32_t status, frames; };

bool read_exact(void* data, size_t size) {
    return std::fread(data, 1, size, stdin) == size;
}

bool write_exact(const void* data, size_t size) {
    return std::fwrite(data, 1, size, stdout) == size;
}

bool check_ort(const OrtApi* ort, OrtStatus* status, const char* context) {
    if (!status) return true;
    std::fprintf(stderr, "automix-beat: %s: %s\n", context, ort->GetErrorMessage(status));
    ort->ReleaseStatus(status);
    return false;
}

class Inference {
public:
    explicit Inference(const OrtApi* api) : ort(api), input(kChunk * kBins), beat(kChunk), downbeat(kChunk) {
        for (int i = 0; i < kOverlap; ++i) {
            constexpr double pi = 3.14159265358979323846;
            ramp[i] = static_cast<float>(0.5 - 0.5 * std::cos(pi * (i + 0.5) / kOverlap));
        }
    }

    ~Inference() {
        for (auto* tensor : tensors) if (tensor) ort->ReleaseValue(tensor);
        if (memory) ort->ReleaseMemoryInfo(memory);
        if (session) ort->ReleaseSession(session);
        if (env) ort->ReleaseEnv(env);
        // ORT owns the registered provider until env teardown. The process owns the core DLL.
    }

    bool initialize() {
        if (!check_ort(ort, ort->CreateEnv(ORT_LOGGING_LEVEL_ERROR, "automix-beat", &env), "CreateEnv") ||
            !check_ort(ort, ort->CreateCpuMemoryInfo(OrtArenaAllocator, OrtMemTypeDefault, &memory), "CreateCpuMemoryInfo")) {
            return false;
        }
        const int64_t in_shape[] = {1, kChunk, kBins};
        const int64_t out_shape[] = {1, kChunk};
        return tensor(input, in_shape, 3, &tensors[0]) &&
            tensor(beat, out_shape, 2, &tensors[1]) && tensor(downbeat, out_shape, 2, &tensors[2]);
    }

    const OrtEpDevice* webgpu(const std::wstring& path) {
        if (GetFileAttributesW(path.c_str()) == INVALID_FILE_ATTRIBUTES) return nullptr;
        if (!check_ort(ort, ort->RegisterExecutionProviderLibrary(env, "automix-webgpu", path.c_str()), "register WebGPU")) {
            return nullptr;
        }
        const OrtEpDevice* const* devices = nullptr;
        size_t count = 0;
        if (!check_ort(ort, ort->GetEpDevices(env, &devices, &count), "GetEpDevices")) return nullptr;
        for (size_t i = 0; i < count; ++i) {
            const char* name = ort->EpDevice_EpName(devices[i]);
            if (name && std::strcmp(name, "WebGpuExecutionProvider") == 0) return devices[i];
        }
        return nullptr;
    }

    bool open(const std::wstring& model, int threads, const OrtEpDevice* device) {
        if (session) {
            ort->ReleaseSession(session);
            session = nullptr;
        }
        OrtSessionOptions* options = nullptr;
        if (!check_ort(ort, ort->CreateSessionOptions(&options), "CreateSessionOptions")) return false;
        bool ok = check_ort(ort, ort->SetIntraOpNumThreads(options, threads), "SetIntraOpNumThreads") &&
            check_ort(ort, ort->SetInterOpNumThreads(options, 1), "SetInterOpNumThreads") &&
            check_ort(ort, ort->SetSessionGraphOptimizationLevel(options, ORT_ENABLE_ALL), "SetGraphOptimization") &&
            check_ort(ort, ort->AddFreeDimensionOverrideByName(options, "time", kChunk), "set fixed time dimension");
        if (ok && device) {
            ok = check_ort(ort, ort->SessionOptionsAppendExecutionProvider_V2(
                options, env, &device, 1, nullptr, nullptr, 0), "attach WebGPU");
        }
        if (ok) ok = check_ort(ort, ort->CreateSession(env, model.c_str(), options, &session), "CreateSession");
        ort->ReleaseSessionOptions(options);
        return ok;
    }

    bool run(const std::vector<float>& spect, int frames, std::vector<float>& out_beat, std::vector<float>& out_downbeat) {
        out_beat.assign(frames, 0.0f);
        out_downbeat.assign(frames, 0.0f);
        weights.assign(frames, 0.0f);
        for (int start = -kBorder; ; start += kStep) {
            const int first = std::max(0, start);
            const int end = std::min(start + kChunk, frames);
            const int offset = first - start;
            if (offset > 0 || end - start < kChunk) std::fill(input.begin(), input.end(), 0.0f);
            std::memcpy(input.data() + offset * kBins, spect.data() + first * kBins,
                static_cast<size_t>(end - first) * kBins * sizeof(float));

            const char* input_names[] = {"spect"};
            const char* output_names[] = {"beat", "downbeat"};
            if (!check_ort(ort, ort->Run(session, nullptr, input_names, tensors, 1, output_names, 2, tensors + 1), "Run")) {
                return false;
            }
            for (int frame = first; frame < end; ++frame) {
                const int index = frame - start;
                const int distance = std::min(index, kChunk - 1 - index);
                const float weight = distance < kOverlap ? ramp[distance] : 1.0f;
                out_beat[frame] += weight * beat[index];
                out_downbeat[frame] += weight * downbeat[index];
                weights[frame] += weight;
            }
            if (start + kChunk - kBorder >= frames) break;
        }
        for (int i = 0; i < frames; ++i) {
            out_beat[i] /= weights[i];
            out_downbeat[i] /= weights[i];
        }
        return true;
    }

private:
    bool tensor(std::vector<float>& data, const int64_t* shape, size_t dimensions, OrtValue** value) {
        return check_ort(ort, ort->CreateTensorWithDataAsOrtValue(memory, data.data(),
            data.size() * sizeof(float), shape, dimensions, ONNX_TENSOR_ELEMENT_DATA_TYPE_FLOAT, value), "reuse tensor");
    }

    const OrtApi* ort;
    OrtEnv* env = nullptr;
    OrtSession* session = nullptr;
    OrtMemoryInfo* memory = nullptr;
    OrtValue* tensors[3]{};
    std::vector<float> input, beat, downbeat, weights;
    float ramp[kOverlap]{};
};

} // namespace

int wmain(int argc, wchar_t** argv) {
    if (argc < 3) {
        std::fprintf(stderr, "Usage: automix-beat.exe <model.onnx> <SPW resources> [threads] [--cpu]\n");
        return 2;
    }
    _setmode(_fileno(stdin), _O_BINARY);
    _setmode(_fileno(stdout), _O_BINARY);
    const std::wstring model = argv[1];
    const std::wstring resources = argv[2];
    const int threads = argc > 3 ? std::clamp(static_cast<int>(std::wcstol(argv[3], nullptr, 10)), 1, 8) : 4;
    const bool cpu_only = argc > 4 && std::wcscmp(argv[4], L"--cpu") == 0;

    SetDefaultDllDirectories(LOAD_LIBRARY_SEARCH_DEFAULT_DIRS);
    AddDllDirectory(resources.c_str());
    const auto ort_path = resources + L"\\onnxruntime.dll";
    HMODULE module = LoadLibraryExW(ort_path.c_str(), nullptr,
        LOAD_LIBRARY_SEARCH_DLL_LOAD_DIR | LOAD_LIBRARY_SEARCH_DEFAULT_DIRS);
    if (!module) {
        std::fprintf(stderr, "automix-beat: failed to load host ONNX Runtime (err=%lu)\n", GetLastError());
        return 3;
    }
    using GetApiBase = const OrtApiBase* (ORT_API_CALL*)();
    auto get_base = reinterpret_cast<GetApiBase>(GetProcAddress(module, "OrtGetApiBase"));
    if (!get_base) return 4;
    const OrtApi* ort = get_base()->GetApi(kOrtApi);
    if (!ort) return 5;

    Inference inference(ort);
    if (!inference.initialize()) return 6;
    const auto* device = cpu_only ? nullptr : inference.webgpu(resources + L"\\onnxruntime_providers_webgpu.dll");
    bool gpu = device && inference.open(model, threads, device);
    if (!gpu && !inference.open(model, threads, nullptr)) return 6;
    std::fprintf(stderr, "automix-beat: host ORT %s, %s\n", get_base()->GetVersionString(), gpu ? "WebGPU" : "CPU");
    const char magic[5] = {'A', 'B', 'T', '2', gpu ? 'G' : 'C'};
    if (!write_exact(magic, sizeof(magic))) return 7;
    std::fflush(stdout);

    std::vector<float> spect, beat, downbeat;
    while (true) {
        RequestHeader req{};
        if (!read_exact(&req, sizeof(req)) || req.frames == 0) break;
        if (req.frames > kMaxFrames || req.chunk_size != kChunk || req.border_size != kBorder) return 8;
        spect.resize(static_cast<size_t>(req.frames) * kBins);
        if (!read_exact(spect.data(), spect.size() * sizeof(float))) break;
        bool ok = inference.run(spect, req.frames, beat, downbeat);
        if (!ok && gpu) {
            gpu = false;
            std::fprintf(stderr, "automix-beat: retrying on CPU\n");
            if (!inference.open(model, threads, nullptr)) return 6;
            ok = inference.run(spect, req.frames, beat, downbeat);
        }
        ResponseHeader response{ok ? 0u : 2u, ok ? req.frames : 0u};
        if (!write_exact(&response, sizeof(response))) break;
        if (ok && (!write_exact(beat.data(), beat.size() * sizeof(float)) ||
            !write_exact(downbeat.data(), downbeat.size() * sizeof(float)))) break;
        std::fflush(stdout);
    }
    return 0;
}
