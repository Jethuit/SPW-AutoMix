// Persistent Windows x64 Beat This! ONNX Runtime worker for SPW AutoMix.
// Loads onnxruntime.dll dynamically from its own directory (no MSVC/MinGW .lib ABI friction)
// and serves multiple tracks over a simple binary stdin/stdout protocol.

#define NOMINMAX
#include <windows.h>
#include <fcntl.h>
#include <io.h>

#include <algorithm>
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <string>
#include <vector>

#include "onnxruntime_c_api.h"

namespace {

constexpr uint32_t kBins = 128;
constexpr uint32_t kMaxFrames = 50 * 15 * 60 + 2048; // > 15 minutes at 50 fps

struct RequestHeader {
    uint32_t frames;
    uint32_t chunk_size;
    uint32_t border_size;
};

struct ResponseHeader {
    uint32_t status;
    uint32_t frames;
};

bool read_exact(void* dst, size_t bytes) {
    auto* ptr = static_cast<uint8_t*>(dst);
    size_t done = 0;
    while (done < bytes) {
        size_t got = std::fread(ptr + done, 1, bytes - done, stdin);
        if (got == 0) return false;
        done += got;
    }
    return true;
}

bool write_exact(const void* src, size_t bytes) {
    const auto* ptr = static_cast<const uint8_t*>(src);
    size_t done = 0;
    while (done < bytes) {
        size_t put = std::fwrite(ptr + done, 1, bytes - done, stdout);
        if (put == 0) return false;
        done += put;
    }
    return true;
}

std::wstring exe_directory() {
    std::wstring buf(32768, L'\0');
    DWORD len = GetModuleFileNameW(nullptr, buf.data(), static_cast<DWORD>(buf.size()));
    buf.resize(len);
    size_t sep = buf.find_last_of(L"\\/");
    return sep == std::wstring::npos ? L"." : buf.substr(0, sep);
}

bool check_ort(const OrtApi* ort, OrtStatus* status, const char* context) {
    if (!status) return true;
    const char* msg = ort->GetErrorMessage(status);
    std::fprintf(stderr, "automix-beat: %s: %s\n", context, msg ? msg : "unknown error");
    std::fflush(stderr);
    ort->ReleaseStatus(status);
    return false;
}

bool run_chunk(
    const OrtApi* ort,
    OrtSession* session,
    OrtMemoryInfo* mem_info,
    const std::vector<float>& chunk_data,
    int64_t chunk_frames,
    std::vector<float>& out_beat,
    std::vector<float>& out_downbeat
) {
    const int64_t shape[3] = {1, chunk_frames, static_cast<int64_t>(kBins)};
    OrtValue* input_tensor = nullptr;
    if (!check_ort(ort, ort->CreateTensorWithDataAsOrtValue(
            mem_info,
            const_cast<float*>(chunk_data.data()),
            chunk_data.size() * sizeof(float),
            shape, 3,
            ONNX_TENSOR_ELEMENT_DATA_TYPE_FLOAT,
            &input_tensor), "CreateTensorWithDataAsOrtValue")) {
        return false;
    }

    const char* input_names[1] = {"spect"};
    const char* output_names[2] = {"beat", "downbeat"};
    OrtValue* outputs[2] = {nullptr, nullptr};

    bool ok = check_ort(ort, ort->Run(
        session, nullptr,
        input_names, &input_tensor, 1,
        output_names, 2, outputs), "Run");

    ort->ReleaseValue(input_tensor);
    if (!ok) {
        if (outputs[0]) ort->ReleaseValue(outputs[0]);
        if (outputs[1]) ort->ReleaseValue(outputs[1]);
        return false;
    }

    float* beat_ptr = nullptr;
    float* downbeat_ptr = nullptr;
    ok = check_ort(ort, ort->GetTensorMutableData(outputs[0], reinterpret_cast<void**>(&beat_ptr)), "GetTensorData(beat)") &&
         check_ort(ort, ort->GetTensorMutableData(outputs[1], reinterpret_cast<void**>(&downbeat_ptr)), "GetTensorData(downbeat)");

    if (ok) {
        out_beat.assign(beat_ptr, beat_ptr + chunk_frames);
        out_downbeat.assign(downbeat_ptr, downbeat_ptr + chunk_frames);
    }
    ort->ReleaseValue(outputs[0]);
    ort->ReleaseValue(outputs[1]);
    return ok;
}

bool infer_track(
    const OrtApi* ort,
    OrtSession* session,
    OrtMemoryInfo* mem_info,
    const std::vector<float>& spect,
    int frames,
    int chunk_size,
    int border_size,
    std::vector<float>& full_beat,
    std::vector<float>& full_downbeat
) {
    const int step = std::max(1, chunk_size - 2 * border_size);
    std::vector<int> starts;
    for (int s = -border_size; s < frames - border_size; s += step) {
        starts.push_back(s);
    }
    if (starts.empty()) {
        starts.push_back(-border_size);
    }
    if (frames > step) {
        starts.back() = frames - (chunk_size - border_size);
    }

    std::vector<std::vector<float>> chunk_beats(starts.size());
    std::vector<std::vector<float>> chunk_downbeats(starts.size());
    std::vector<float> seg;

    for (size_t idx = 0; idx < starts.size(); ++idx) {
        int start = starts[idx];
        int copy_lo = std::max(0, start);
        int copy_hi = std::min(start + chunk_size, frames);
        int left_pad = std::max(0, -start);
        int right_pad = std::max(0, std::min(border_size, start + chunk_size - frames));
        int body_len = std::max(0, copy_hi - copy_lo);
        int seg_len = left_pad + body_len + right_pad;

        seg.assign(static_cast<size_t>(seg_len) * kBins, 0.0f);
        if (body_len > 0) {
            std::memcpy(
                seg.data() + static_cast<size_t>(left_pad) * kBins,
                spect.data() + static_cast<size_t>(copy_lo) * kBins,
                static_cast<size_t>(body_len) * kBins * sizeof(float)
            );
        }

        if (!run_chunk(ort, session, mem_info, seg, seg_len, chunk_beats[idx], chunk_downbeats[idx])) {
            return false;
        }
    }

    full_beat.assign(static_cast<size_t>(frames), -1000.0f);
    full_downbeat.assign(static_cast<size_t>(frames), -1000.0f);

    // overlap_mode == "keep_first": write chunks in reverse so earlier chunks win overlaps.
    for (size_t rev = starts.size(); rev > 0; --rev) {
        size_t idx = rev - 1;
        int start = starts[idx];
        const auto& cb = chunk_beats[idx];
        const auto& cd = chunk_downbeats[idx];
        int src_begin = border_size;
        int src_end = static_cast<int>(cb.size()) - border_size;
        if (src_end <= src_begin) continue;
        int dst_begin = start + border_size;
        for (int i = src_begin; i < src_end; ++i) {
            int dst = dst_begin + (i - src_begin);
            if (dst >= 0 && dst < frames) {
                full_beat[static_cast<size_t>(dst)] = cb[static_cast<size_t>(i)];
                full_downbeat[static_cast<size_t>(dst)] = cd[static_cast<size_t>(i)];
            }
        }
    }
    return true;
}

} // namespace

int wmain(int argc, wchar_t** argv) {
    if (argc < 2) {
        std::fprintf(stderr, "Usage: automix-beat.exe <model.onnx> [threads]\n");
        return 2;
    }

    _setmode(_fileno(stdin), _O_BINARY);
    _setmode(_fileno(stdout), _O_BINARY);

    std::wstring model_path = argv[1];
    int threads = 4;
    if (argc >= 3) {
        threads = std::clamp(static_cast<int>(std::wcstol(argv[2], nullptr, 10)), 1, 8);
    }

    std::wstring dll_path = exe_directory() + L"\\onnxruntime.dll";
    HMODULE ort_module = LoadLibraryW(dll_path.c_str());
    if (!ort_module) {
        std::fprintf(stderr, "automix-beat: failed to load onnxruntime.dll (err=%lu)\n", GetLastError());
        return 3;
    }

    using GetApiBaseFn = const OrtApiBase* (ORT_API_CALL*)();
    auto get_api_base = reinterpret_cast<GetApiBaseFn>(GetProcAddress(ort_module, "OrtGetApiBase"));
    if (!get_api_base) {
        std::fprintf(stderr, "automix-beat: OrtGetApiBase symbol missing\n");
        return 4;
    }

    const OrtApi* ort = get_api_base()->GetApi(ORT_API_VERSION);
    if (!ort) {
        std::fprintf(stderr, "automix-beat: failed to initialize OrtApi version %d\n", ORT_API_VERSION);
        return 5;
    }

    OrtEnv* env = nullptr;
    OrtSessionOptions* opts = nullptr;
    OrtSession* session = nullptr;
    OrtMemoryInfo* mem_info = nullptr;

    if (!check_ort(ort, ort->CreateEnv(ORT_LOGGING_LEVEL_ERROR, "automix-beat", &env), "CreateEnv") ||
        !check_ort(ort, ort->CreateSessionOptions(&opts), "CreateSessionOptions") ||
        !check_ort(ort, ort->SetIntraOpNumThreads(opts, threads), "SetIntraOpNumThreads") ||
        !check_ort(ort, ort->SetInterOpNumThreads(opts, 1), "SetInterOpNumThreads") ||
        !check_ort(ort, ort->SetSessionGraphOptimizationLevel(opts, ORT_ENABLE_ALL), "SetGraphOpt") ||
        !check_ort(ort, ort->DisableCpuMemArena(opts), "DisableCpuMemArena") ||
        !check_ort(ort, ort->CreateSession(env, model_path.c_str(), opts, &session), "CreateSession") ||
        !check_ort(ort, ort->CreateCpuMemoryInfo(OrtArenaAllocator, OrtMemTypeDefault, &mem_info), "CreateCpuMemoryInfo")) {
        return 6;
    }

    // Signal ready to parent process.
    const char magic[4] = {'A', 'B', 'T', '1'};
    if (!write_exact(magic, 4)) return 7;
    std::fflush(stdout);

    std::vector<float> spect;
    std::vector<float> full_beat;
    std::vector<float> full_downbeat;

    while (true) {
        RequestHeader req{};
        if (!read_exact(&req, sizeof(req))) {
            break; // Clean EOF
        }
        if (req.frames == 0) {
            break; // Graceful shutdown
        }
        if (req.frames > kMaxFrames || req.chunk_size < 64 || req.chunk_size > 3000 || req.border_size > 32) {
            ResponseHeader err{1, 0};
            write_exact(&err, sizeof(err));
            std::fflush(stdout);
            continue;
        }

        spect.resize(static_cast<size_t>(req.frames) * kBins);
        if (!read_exact(spect.data(), spect.size() * sizeof(float))) {
            break;
        }

        bool ok = infer_track(
            ort, session, mem_info, spect,
            static_cast<int>(req.frames),
            static_cast<int>(req.chunk_size),
            static_cast<int>(req.border_size),
            full_beat, full_downbeat
        );

        if (!ok) {
            ResponseHeader err{2, 0};
            if (!write_exact(&err, sizeof(err))) break;
            std::fflush(stdout);
            continue;
        }

        ResponseHeader resp{0, req.frames};
        if (!write_exact(&resp, sizeof(resp)) ||
            !write_exact(full_beat.data(), full_beat.size() * sizeof(float)) ||
            !write_exact(full_downbeat.data(), full_downbeat.size() * sizeof(float))) {
            break;
        }
        std::fflush(stdout);
    }

    ort->ReleaseMemoryInfo(mem_info);
    ort->ReleaseSession(session);
    ort->ReleaseSessionOptions(opts);
    ort->ReleaseEnv(env);
    // Do not call FreeLibrary(onnxruntime.dll) right before process exit:
    // ORT worker threads can deadlock under the Windows loader lock.
    std::fflush(stdout);
    std::fflush(stderr);
    return 0;
}
