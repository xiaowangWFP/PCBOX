#define WIN32_LEAN_AND_MEAN
#include <windows.h>
#include <evntrace.h>
#include <evntcons.h>
#include <dxgi.h>
#include <algorithm>
#include <atomic>
#include <cstdint>
#include <cstring>
#include <mutex>
#include <thread>
#include <unordered_map>
#include <vector>

// Clean-room FPS probe combining:
// 1) Windows ETW (DXGI / D3D9 / filtered DxgKrnl Present events) with per-(PID, provider, SwapChain)
//    tracking so multiple processes, multiple windows/monitors, and multiple providers never sum
//    or double-count frames, and micro-bursts never inflate FPS beyond reality.
// 2) D3DKMTQueryStatistics (Type = 7, VidPnSource counter) fallback when ETW is unavailable (non-admin).

namespace {

// {CA11C036-0102-4A2D-A6AD-F03CFED5D3C9} Microsoft-Windows-DXGI
const GUID DXGI_PROVIDER = {
    0xCA11C036, 0x0102, 0x4A2D, {0xA6, 0xAD, 0xF0, 0x3C, 0xFE, 0xD5, 0xD3, 0xC9}
};
// {783ACA0A-790E-4D7F-8451-AA850511C6B9} Microsoft-Windows-D3D9
const GUID D3D9_PROVIDER = {
    0x783ACA0A, 0x790E, 0x4D7F, {0x84, 0x51, 0xAA, 0x85, 0x05, 0x11, 0xC6, 0xB9}
};
// {802EC45A-1E99-4B83-9920-87C98277BA9D} Microsoft-Windows-DxgKrnl
const GUID DXGKRNL_PROVIDER = {
    0x802EC45A, 0x1E99, 0x4B83, {0x99, 0x20, 0x87, 0xC9, 0x82, 0x77, 0xBA, 0x9D}
};

constexpr wchar_t SESSION_NAME[] = L"PhoneConsoleFpsProbe";

constexpr uint8_t PROVIDER_DXGI = 1;
constexpr uint8_t PROVIDER_D3D9 = 2;
constexpr uint8_t PROVIDER_DXGKRNL = 3;

constexpr size_t MAX_STREAMS = 64;

#ifndef EVENT_FILTER_TYPE_EVENT_ID
#define EVENT_FILTER_TYPE_EVENT_ID 0x80000200
#endif

struct LocalEventFilterEventId {
    BOOLEAN FilterIn;
    UCHAR Reserved;
    USHORT Count;
    USHORT Events[1];
};

typedef LONG NTSTATUS;
typedef struct _D3DKMT_QUERYSTATISTICS {
    ULONG Type;
    LUID AdapterLuid;
    HANDLE hProcess;
    BYTE QueryResult[4096];
    union {
        struct { ULONG VidPnSourceId; } QueryVidPnSource;
        struct { ULONG VidPnSourceId; } QueryProcessVidPnSource;
    };
} D3DKMT_QUERYSTATISTICS;

typedef NTSTATUS (WINAPI *PFN_D3DKMTQueryStatistics)(D3DKMT_QUERYSTATISTICS*);

struct VidPnCounter {
    LUID luid;
    ULONG sourceId;
    uint32_t lastCount;
    bool initialized;
};

struct FrameBucket {
    std::vector<int64_t> timestamps;

    void push(int64_t qpc) {
        if (timestamps.size() >= 8192) {
            timestamps.erase(timestamps.begin(), timestamps.begin() + 4096);
        }
        timestamps.push_back(qpc);
    }

    double computeFps(int64_t now, int64_t freq) {
        if (freq <= 0 || timestamps.empty()) {
            return 0.0;
        }
        // Keep 2.5s of timestamps to survive ETW FlushTimer=1s buffer delivery delay cleanly.
        const int64_t keepCutoff = now - (freq * 5) / 2;
        const int64_t futureLimit = now + freq / 4;
        size_t keep = 0;
        int64_t maxTs = 0;
        for (size_t i = 0; i < timestamps.size(); ++i) {
            int64_t ts = timestamps[i];
            if (ts >= keepCutoff && ts <= futureLimit) {
                timestamps[keep++] = ts;
                if (keep == 1 || ts > maxTs) {
                    maxTs = ts;
                }
            }
        }
        timestamps.resize(keep);
        if (keep == 0) {
            return 0.0;
        }
        // Treat stream as idle if no frame has been presented for > 1.5s.
        const int64_t staleLimit = (freq * 3) / 2;
        if (now - maxTs > staleLimit) {
            return 0.0;
        }

        // Count frames in half-open trailing 1.0s window (maxTs - 1.0s, maxTs].
        const int64_t winStart = maxTs - freq;
        size_t count = 0;
        int64_t minInWin = maxTs;
        for (size_t i = 0; i < keep; ++i) {
            int64_t ts = timestamps[i];
            if (ts > winStart && ts <= maxTs) {
                ++count;
                if (ts < minInWin) {
                    minInWin = ts;
                }
            }
        }
        if (count == 0) {
            return 0.0;
        }
        if (count == 1) {
            return 1.0;
        }
        double span = static_cast<double>(maxTs - minInWin) / static_cast<double>(freq);
        // Only compute interval rate (count - 1) / span when frames cover nearly the full 1s window
        // (>= 0.90s), avoiding fencepost +1 jitter on steady streams while preventing micro-burst spikes.
        if (span >= 0.90) {
            return static_cast<double>(count - 1) / span;
        }
        return static_cast<double>(count);
    }
};

struct FrameStream {
    uint32_t pid;
    uint8_t provider;
    uint64_t swapChain;
    int64_t lastEventQpc;
    FrameBucket bucket;
};

struct PidFps {
    double maxDxgi = 0.0;
    double maxD3d9 = 0.0;
    double maxDxgKrnl = 0.0;

    double best() const {
        if (maxDxgi > 0.0) return maxDxgi;
        if (maxD3d9 > 0.0) return maxD3d9;
        return maxDxgKrnl;
    }
};

std::atomic<bool> g_running{false};
std::atomic<uint32_t> g_targetPid{0};
std::atomic<bool> g_etwSeenEvents{false};
std::thread g_etwThread;
std::mutex g_etwMu;
TRACEHANDLE g_sessionHandle = 0;
TRACEHANDLE g_traceHandle = INVALID_PROCESSTRACE_HANDLE;
int64_t g_qpcFreq = 0;

std::mutex g_streamsMu;
std::vector<FrameStream> g_streams;

std::mutex g_kmtMu;
HMODULE g_gdi32 = nullptr;
PFN_D3DKMTQueryStatistics g_pQueryStats = nullptr;
std::vector<VidPnCounter> g_counters;
int64_t g_lastKmtQpc = 0;
double g_lastKmtFps = 0.0;

void initKmtCounters() {
    std::lock_guard<std::mutex> lock(g_kmtMu);
    g_counters.clear();
    g_lastKmtFps = 0.0;
    LARGE_INTEGER now{};
    QueryPerformanceCounter(&now);
    g_lastKmtQpc = now.QuadPart;

    if (!g_gdi32) {
        g_gdi32 = LoadLibraryA("gdi32.dll");
    }
    if (g_gdi32 && !g_pQueryStats) {
        g_pQueryStats = reinterpret_cast<PFN_D3DKMTQueryStatistics>(
            reinterpret_cast<void*>(GetProcAddress(g_gdi32, "D3DKMTQueryStatistics")));
    }
    if (!g_pQueryStats) return;

    IDXGIFactory* fac = nullptr;
    if (FAILED(CreateDXGIFactory(__uuidof(IDXGIFactory), reinterpret_cast<void**>(&fac))) || !fac) {
        return;
    }

    std::vector<LUID> seenLuids;
    for (UINT i = 0; i < 8; ++i) {
        IDXGIAdapter* adp = nullptr;
        if (fac->EnumAdapters(i, &adp) != S_OK || !adp) break;
        DXGI_ADAPTER_DESC desc{};
        if (SUCCEEDED(adp->GetDesc(&desc))) {
            bool dup = false;
            for (const LUID& l : seenLuids) {
                if (l.LowPart == desc.AdapterLuid.LowPart && l.HighPart == desc.AdapterLuid.HighPart) {
                    dup = true;
                    break;
                }
            }
            if (!dup) {
                seenLuids.push_back(desc.AdapterLuid);
                for (ULONG src = 0; src < 4; ++src) {
                    D3DKMT_QUERYSTATISTICS qs{};
                    qs.Type = 7; // D3DKMT_QUERYSTATISTICS_VIDPNSOURCE
                    qs.AdapterLuid = desc.AdapterLuid;
                    qs.QueryVidPnSource.VidPnSourceId = src;
                    if (g_pQueryStats(&qs) == 0) {
                        uint32_t val = *reinterpret_cast<uint32_t*>(qs.QueryResult);
                        g_counters.push_back({desc.AdapterLuid, src, val, true});
                    }
                }
            }
        }
        adp->Release();
    }
    fac->Release();
}

double sampleKmtScreenFps(int64_t nowQpc) {
    std::lock_guard<std::mutex> lock(g_kmtMu);
    if (!g_pQueryStats || g_counters.empty() || g_qpcFreq <= 0) {
        return -1.0;
    }

    double elapsed = static_cast<double>(nowQpc - g_lastKmtQpc) / static_cast<double>(g_qpcFreq);
    if (elapsed < 0.40) {
        return g_lastKmtFps;
    }

    uint32_t maxDelta = 0;
    for (VidPnCounter& c : g_counters) {
        D3DKMT_QUERYSTATISTICS qs{};
        qs.Type = 7; // D3DKMT_QUERYSTATISTICS_VIDPNSOURCE
        qs.AdapterLuid = c.luid;
        qs.QueryVidPnSource.VidPnSourceId = c.sourceId;
        if (g_pQueryStats(&qs) == 0) {
            uint32_t cur = *reinterpret_cast<uint32_t*>(qs.QueryResult);
            if (c.initialized && cur >= c.lastCount) {
                uint32_t delta = cur - c.lastCount;
                if (delta > maxDelta) {
                    maxDelta = delta;
                }
            }
            c.lastCount = cur;
            c.initialized = true;
        }
    }

    g_lastKmtQpc = nowQpc;
    g_lastKmtFps = static_cast<double>(maxDelta) / elapsed;
    return g_lastKmtFps;
}

inline bool guidEquals(const GUID& a, const GUID& b) {
    return std::memcmp(&a, &b, sizeof(GUID)) == 0;
}

void recordStreamEvent(uint32_t pid, uint8_t provider, uint64_t swapChain, int64_t eventQpc) {
    std::lock_guard<std::mutex> lock(g_streamsMu);
    for (FrameStream& s : g_streams) {
        if (s.pid == pid && s.provider == provider && s.swapChain == swapChain) {
            if (eventQpc > s.lastEventQpc) {
                s.lastEventQpc = eventQpc;
            }
            s.bucket.push(eventQpc);
            return;
        }
    }
    if (g_streams.size() >= MAX_STREAMS) {
        size_t oldestIdx = 0;
        for (size_t i = 1; i < g_streams.size(); ++i) {
            if (g_streams[i].lastEventQpc < g_streams[oldestIdx].lastEventQpc) {
                oldestIdx = i;
            }
        }
        g_streams[oldestIdx].pid = pid;
        g_streams[oldestIdx].provider = provider;
        g_streams[oldestIdx].swapChain = swapChain;
        g_streams[oldestIdx].lastEventQpc = eventQpc;
        g_streams[oldestIdx].bucket.timestamps.clear();
        g_streams[oldestIdx].bucket.push(eventQpc);
        return;
    }
    FrameStream s{};
    s.pid = pid;
    s.provider = provider;
    s.swapChain = swapChain;
    s.lastEventQpc = eventQpc;
    s.bucket.push(eventQpc);
    g_streams.push_back(std::move(s));
}

VOID WINAPI onEtwEvent(PEVENT_RECORD ev) {
    if (!g_running.load(std::memory_order_relaxed) || !ev) return;

    const GUID& prov = ev->EventHeader.ProviderId;
    const USHORT id = ev->EventHeader.EventDescriptor.Id;
    const uint32_t pid = ev->EventHeader.ProcessId;
    const bool is64 = (ev->EventHeader.Flags & EVENT_HEADER_FLAG_64_BIT_HEADER) != 0;
    const size_t ptrSize = is64 ? 8 : 4;

    uint8_t provider = 0;
    uint64_t swapChain = 0;

    if (guidEquals(prov, DXGI_PROVIDER)) {
        // DXGI Present_Start (42) / PresentMultiplaneOverlay_Start (55)
        if (id != 42 && id != 55) return;
        provider = PROVIDER_DXGI;
        if (ev->UserData && ev->UserDataLength >= ptrSize) {
            if (is64) {
                std::memcpy(&swapChain, ev->UserData, 8);
            } else {
                uint32_t sc32 = 0;
                std::memcpy(&sc32, ev->UserData, 4);
                swapChain = sc32;
            }
            if (ev->UserDataLength >= ptrSize + sizeof(uint32_t)) {
                uint32_t flags = 0;
                std::memcpy(&flags, static_cast<const uint8_t*>(ev->UserData) + ptrSize, sizeof(uint32_t));
                if ((flags & 0x1u) != 0) {
                    // Ignore DXGI_PRESENT_TEST probes (not actual presented frames).
                    return;
                }
            }
        }
    } else if (guidEquals(prov, D3D9_PROVIDER)) {
        // D3D9 Present_Start (1)
        if (id != 1) return;
        provider = PROVIDER_D3D9;
        if (ev->UserData && ev->UserDataLength >= ptrSize) {
            if (is64) {
                std::memcpy(&swapChain, ev->UserData, 8);
            } else {
                uint32_t sc32 = 0;
                std::memcpy(&sc32, ev->UserData, 4);
                swapChain = sc32;
            }
        }
    } else if (guidEquals(prov, DXGKRNL_PROVIDER)) {
        // DxgKrnl Present (184) ONLY — do not mix with Flip (168).
        if (id != 184) return;
        provider = PROVIDER_DXGKRNL;
        swapChain = 0;
    } else {
        return;
    }

    LARGE_INTEGER nowQpc{};
    QueryPerformanceCounter(&nowQpc);
    int64_t ts = ev->EventHeader.TimeStamp.QuadPart;
    int64_t eventQpc = (ts > 0 && g_qpcFreq > 0 && ts <= nowQpc.QuadPart + g_qpcFreq
            && nowQpc.QuadPart - ts < g_qpcFreq * 5) ? ts : nowQpc.QuadPart;

    g_etwSeenEvents.store(true, std::memory_order_relaxed);
    recordStreamEvent(pid, provider, swapChain, eventQpc);
}

void controlStopTraceByNameOrHandle(TRACEHANDLE sessionHandle) {
    const size_t propSize = sizeof(EVENT_TRACE_PROPERTIES) + sizeof(SESSION_NAME) + 64;
    std::vector<uint8_t> buf(propSize, 0);
    auto* props = reinterpret_cast<EVENT_TRACE_PROPERTIES*>(buf.data());
    props->Wnode.BufferSize = static_cast<ULONG>(propSize);
    props->LoggerNameOffset = sizeof(EVENT_TRACE_PROPERTIES);
    std::memcpy(buf.data() + props->LoggerNameOffset, SESSION_NAME, sizeof(SESSION_NAME));

    ControlTraceW(sessionHandle, SESSION_NAME, props, EVENT_TRACE_CONTROL_STOP);
}

void stopEtwSession() {
    TRACEHANDLE trace = INVALID_PROCESSTRACE_HANDLE;
    TRACEHANDLE session = 0;
    {
        std::lock_guard<std::mutex> lock(g_etwMu);
        trace = g_traceHandle;
        g_traceHandle = INVALID_PROCESSTRACE_HANDLE;
        session = g_sessionHandle;
        g_sessionHandle = 0;
    }
    if (trace != INVALID_PROCESSTRACE_HANDLE) {
        CloseTrace(trace);
    }
    controlStopTraceByNameOrHandle(session);
}

void etwWorker() {
    stopEtwSession();
    if (!g_running.load(std::memory_order_acquire)) {
        return;
    }

    const size_t propSize = sizeof(EVENT_TRACE_PROPERTIES) + sizeof(SESSION_NAME) + 64;
    std::vector<uint8_t> buf(propSize, 0);
    auto* props = reinterpret_cast<EVENT_TRACE_PROPERTIES*>(buf.data());
    props->Wnode.BufferSize = static_cast<ULONG>(propSize);
    props->Wnode.Flags = WNODE_FLAG_TRACED_GUID;
    props->Wnode.ClientContext = 1; // QPC
    props->LogFileMode = EVENT_TRACE_REAL_TIME_MODE;
    props->BufferSize = 16;
    props->MinimumBuffers = 4;
    props->MaximumBuffers = 32;
    props->FlushTimer = 1;
    props->LoggerNameOffset = sizeof(EVENT_TRACE_PROPERTIES);
    std::memcpy(buf.data() + props->LoggerNameOffset, SESSION_NAME, sizeof(SESSION_NAME));

    TRACEHANDLE localSession = 0;
    ULONG status = StartTraceW(&localSession, SESSION_NAME, props);
    if (status != ERROR_SUCCESS) {
        return;
    }

    {
        std::lock_guard<std::mutex> lock(g_etwMu);
        if (!g_running.load(std::memory_order_acquire)) {
            controlStopTraceByNameOrHandle(localSession);
            return;
        }
        g_sessionHandle = localSession;
    }

    // DXGI & D3D9: keyword 0x2 ("Events") only, avoiding Objects/JournalEntries spam.
    EnableTraceEx2(localSession, &DXGI_PROVIDER, EVENT_CONTROL_CODE_ENABLE_PROVIDER,
                   TRACE_LEVEL_INFORMATION, 0x2, 0, 0, nullptr);
    EnableTraceEx2(localSession, &D3D9_PROVIDER, EVENT_CONTROL_CODE_ENABLE_PROVIDER,
                   TRACE_LEVEL_INFORMATION, 0x2, 0, 0, nullptr);

    // DxgKrnl: keyword 0x1 ("Base") filtered strictly to Event 184 (Present) via EVENT_FILTER_TYPE_EVENT_ID.
    LocalEventFilterEventId dxgFilter{};
    dxgFilter.FilterIn = TRUE;
    dxgFilter.Reserved = 0;
    dxgFilter.Count = 1;
    dxgFilter.Events[0] = 184;

    EVENT_FILTER_DESCRIPTOR filterDesc{};
    filterDesc.Ptr = reinterpret_cast<ULONGLONG>(&dxgFilter);
    filterDesc.Size = sizeof(dxgFilter);
    filterDesc.Type = EVENT_FILTER_TYPE_EVENT_ID;

    ENABLE_TRACE_PARAMETERS enableParams{};
    enableParams.Version = ENABLE_TRACE_PARAMETERS_VERSION_2;
    enableParams.EnableProperty = 0;
    enableParams.ControlFlags = 0;
    enableParams.EnableFilterDesc = &filterDesc;
    enableParams.FilterDescCount = 1;

    EnableTraceEx2(localSession, &DXGKRNL_PROVIDER, EVENT_CONTROL_CODE_ENABLE_PROVIDER,
                   TRACE_LEVEL_INFORMATION, 0x1, 0, 0, &enableParams);

    EVENT_TRACE_LOGFILEW logfile{};
    logfile.LoggerName = const_cast<LPWSTR>(SESSION_NAME);
    logfile.ProcessTraceMode = PROCESS_TRACE_MODE_REAL_TIME | PROCESS_TRACE_MODE_EVENT_RECORD;
    logfile.EventRecordCallback = onEtwEvent;

    TRACEHANDLE localTrace = OpenTraceW(&logfile);
    if (localTrace == INVALID_PROCESSTRACE_HANDLE) {
        stopEtwSession();
        return;
    }

    {
        std::lock_guard<std::mutex> lock(g_etwMu);
        if (!g_running.load(std::memory_order_acquire)) {
            CloseTrace(localTrace);
            g_sessionHandle = 0;
            controlStopTraceByNameOrHandle(localSession);
            return;
        }
        g_traceHandle = localTrace;
    }

    ProcessTrace(&localTrace, 1, nullptr, nullptr);
    stopEtwSession();
}

} // namespace

extern "C" {

__declspec(dllexport) int __cdecl fps_start() {
    if (g_running.exchange(true)) {
        return 1;
    }
    LARGE_INTEGER freq{};
    QueryPerformanceFrequency(&freq);
    g_qpcFreq = freq.QuadPart;

    g_etwSeenEvents.store(false, std::memory_order_relaxed);
    {
        std::lock_guard<std::mutex> lock(g_streamsMu);
        g_streams.clear();
    }
    initKmtCounters();

    g_etwThread = std::thread(etwWorker);
    return 1;
}

__declspec(dllexport) void __cdecl fps_set_target_pid(unsigned int pid) {
    g_targetPid.store(pid, std::memory_order_relaxed);
}

__declspec(dllexport) int __cdecl fps_get(double* outAppFps, double* outScreenFps) {
    if (!g_running.load(std::memory_order_relaxed) || g_qpcFreq <= 0) {
        if (outAppFps) *outAppFps = -1.0;
        if (outScreenFps) *outScreenFps = -1.0;
        return 0;
    }

    LARGE_INTEGER now{};
    QueryPerformanceCounter(&now);
    const int64_t nowQpc = now.QuadPart;
    const uint32_t target = g_targetPid.load(std::memory_order_relaxed);

    double etwScreen = 0.0;
    double appFps = -1.0;

    {
        std::lock_guard<std::mutex> lock(g_streamsMu);
        std::unordered_map<uint32_t, PidFps> perPid;
        perPid.reserve(g_streams.size());

        const int64_t pruneLimit = g_qpcFreq * 3;
        size_t writeIdx = 0;
        for (size_t i = 0; i < g_streams.size(); ++i) {
            FrameStream& s = g_streams[i];
            if (nowQpc - s.lastEventQpc > pruneLimit) {
                continue;
            }
            double fps = s.bucket.computeFps(nowQpc, g_qpcFreq);
            if (fps > 0.0) {
                PidFps& pf = perPid[s.pid];
                if (s.provider == PROVIDER_DXGI) {
                    pf.maxDxgi = std::max(pf.maxDxgi, fps);
                } else if (s.provider == PROVIDER_D3D9) {
                    pf.maxD3d9 = std::max(pf.maxD3d9, fps);
                } else if (s.provider == PROVIDER_DXGKRNL) {
                    pf.maxDxgKrnl = std::max(pf.maxDxgKrnl, fps);
                }
            }
            if (writeIdx != i) {
                g_streams[writeIdx] = std::move(s);
            }
            ++writeIdx;
        }
        g_streams.resize(writeIdx);

        for (const auto& entry : perPid) {
            double pidBest = entry.second.best();
            if (pidBest > etwScreen) {
                etwScreen = pidBest;
            }
            if (target != 0 && entry.first == target && pidBest > 0.0) {
                appFps = pidBest;
            }
        }
    }

    // Use ETW screen FPS directly once ETW has delivered events (0.0 genuinely means idle screen);
    // fall back to D3DKMTQueryStatistics only when ETW is unavailable or has not received events.
    double screenFps = g_etwSeenEvents.load(std::memory_order_relaxed)
        ? etwScreen
        : sampleKmtScreenFps(nowQpc);

    if (outAppFps) *outAppFps = appFps;
    if (outScreenFps) *outScreenFps = screenFps;
    return 1;
}

__declspec(dllexport) void __cdecl fps_stop() {
    if (!g_running.exchange(false)) {
        return;
    }
    stopEtwSession();
    if (g_etwThread.joinable()) {
        g_etwThread.join();
    }
    g_etwSeenEvents.store(false, std::memory_order_relaxed);
    {
        std::lock_guard<std::mutex> lock(g_streamsMu);
        g_streams.clear();
    }
}

} // extern "C"
