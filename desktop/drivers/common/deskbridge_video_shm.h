#pragma once
#include <cstdint>

// Shared-memory ABI matching Rust `bridge_win_native::av::SharedVideoHeader` byte-for-byte.
// Used by both Windows 10 DirectShow x64 COM Source Filter and Windows 11 MFCreateVirtualCamera DLL.
namespace deskbridge {

constexpr const wchar_t* kSharedVideoName = L"Local\\DeskBridgeVideoV1";
constexpr uint32_t kSharedVideoMagic = 0x44425631u; // "DBV1"
constexpr uint32_t kSharedVideoVersion = 1u;
constexpr uint32_t kSharedVideoFormatNv12 = 1u;
constexpr uint32_t kMaxVideoWidth = 1920u;
constexpr uint32_t kMaxVideoHeight = 1080u;

struct SharedVideoHeader {
    uint32_t magic;
    uint32_t version;
    uint32_t format;
    uint32_t width;
    uint32_t height;
    uint32_t stride_y;
    uint32_t stride_uv;
    uint32_t seq;
    uint64_t timestamp_us;
};

static_assert(sizeof(SharedVideoHeader) == 40, "SharedVideoHeader must match Rust ABI (40 bytes)");

} // namespace deskbridge
