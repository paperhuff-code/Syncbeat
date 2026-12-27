#pragma once

#include <algorithm>
#include <cstddef>
#include <cstdint>
#include <cstring>

namespace syncbeat {

constexpr uint8_t kProtocolMagic0 = 'S';
constexpr uint8_t kProtocolMagic1 = 'B';
constexpr uint8_t kProtocolVersion = 1;

constexpr uint8_t kPacketTypeAudio = 1;
constexpr uint8_t kPacketTypeNack = 2;
constexpr uint8_t kPacketTypeSyncReq = 3;
constexpr uint8_t kPacketTypeSyncResp = 4;

constexpr uint16_t kPktFlagRetransmit = 1u << 0;

constexpr uint16_t kAudioFrameCount = 240; // 5 ms @ 48 kHz
constexpr size_t kAudioChannels = 2;
constexpr size_t kAudioPayloadBytes = static_cast<size_t>(kAudioFrameCount) * kAudioChannels * sizeof(int16_t); // 960 B
constexpr size_t kPacketHeaderBytes = 24;
constexpr size_t kAudioPacketBytes = kPacketHeaderBytes + kAudioPayloadBytes; // 984 B (< 1500 MTU)
constexpr size_t kMaxNackSeqs = 32;
constexpr size_t kMaxNackPacketBytes = kPacketHeaderBytes + kMaxNackSeqs * sizeof(uint32_t); // 152 B
constexpr size_t kSyncReqPacketBytes = kPacketHeaderBytes + sizeof(uint64_t); // 32 B
constexpr size_t kSyncRespPacketBytes = kPacketHeaderBytes + 3 * sizeof(uint64_t); // 48 B

static_assert(kAudioPayloadBytes == 960, "Audio payload must be 960 bytes");
static_assert(kAudioPacketBytes == 984, "Audio packet must be 984 bytes");
static_assert(kSyncReqPacketBytes == 32, "SYNC_REQ packet must be 32 bytes");
static_assert(kSyncRespPacketBytes == 48, "SYNC_RESP packet must be 48 bytes");
static_assert(kAudioPacketBytes + 28 < 1500, "UDP packet including IPv4/UDP headers must fit within 1500 MTU");

struct PacketHeader {
    uint8_t version = kProtocolVersion;
    uint8_t packetType = 0;
    uint32_t seq = 0;
    uint32_t sessionId = 0;
    uint64_t hostPlayMonoNs = 0;
    uint16_t frameCount = 0;
    uint16_t flags = 0;
};

inline void writeU16LE(uint8_t* dst, uint16_t value) {
    dst[0] = static_cast<uint8_t>(value & 0xFFu);
    dst[1] = static_cast<uint8_t>((value >> 8) & 0xFFu);
}

inline void writeU32LE(uint8_t* dst, uint32_t value) {
    dst[0] = static_cast<uint8_t>(value & 0xFFu);
    dst[1] = static_cast<uint8_t>((value >> 8) & 0xFFu);
    dst[2] = static_cast<uint8_t>((value >> 16) & 0xFFu);
    dst[3] = static_cast<uint8_t>((value >> 24) & 0xFFu);
}

inline void writeU64LE(uint8_t* dst, uint64_t value) {
    for (int i = 0; i < 8; ++i) {
        dst[i] = static_cast<uint8_t>((value >> (i * 8)) & 0xFFu);
    }
}

inline uint16_t readU16LE(const uint8_t* src) {
    return static_cast<uint16_t>(src[0]) | (static_cast<uint16_t>(src[1]) << 8);
}

inline uint32_t readU32LE(const uint8_t* src) {
    return static_cast<uint32_t>(src[0]) |
           (static_cast<uint32_t>(src[1]) << 8) |
           (static_cast<uint32_t>(src[2]) << 16) |
           (static_cast<uint32_t>(src[3]) << 24);
}

inline uint64_t readU64LE(const uint8_t* src) {
    uint64_t out = 0;
    for (int i = 0; i < 8; ++i) {
        out |= (static_cast<uint64_t>(src[i]) << (i * 8));
    }
    return out;
}

// Wrap-safe signed difference (a - b) for uint32_t sequence numbers.
inline int32_t seqDiff(uint32_t a, uint32_t b) {
    return static_cast<int32_t>(a - b);
}

inline void encodeHeader(uint8_t* dst, const PacketHeader& hdr) {
    dst[0] = kProtocolMagic0;
    dst[1] = kProtocolMagic1;
    dst[2] = hdr.version;
    dst[3] = hdr.packetType;
    writeU32LE(dst + 4, hdr.seq);
    writeU32LE(dst + 8, hdr.sessionId);
    writeU64LE(dst + 12, hdr.hostPlayMonoNs);
    writeU16LE(dst + 20, hdr.frameCount);
    writeU16LE(dst + 22, hdr.flags);
}

inline bool decodeHeader(const uint8_t* src, size_t len, PacketHeader& out) {
    if (src == nullptr || len < kPacketHeaderBytes) return false;
    if (src[0] != kProtocolMagic0 || src[1] != kProtocolMagic1) return false;
    if (src[2] != kProtocolVersion) return false;

    out.version = src[2];
    out.packetType = src[3];
    out.seq = readU32LE(src + 4);
    out.sessionId = readU32LE(src + 8);
    out.hostPlayMonoNs = readU64LE(src + 12);
    out.frameCount = readU16LE(src + 20);
    out.flags = readU16LE(src + 22);
    return true;
}

inline size_t encodeAudioPacket(
    uint8_t* outBuf,
    size_t outCap,
    uint32_t seq,
    uint32_t sessionId,
    uint64_t hostPlayMonoNs,
    const int16_t* stereoSamples,
    uint16_t frameCount = kAudioFrameCount,
    uint16_t flags = 0) {
    if (outBuf == nullptr || stereoSamples == nullptr || frameCount != kAudioFrameCount) {
        return 0;
    }
    if (outCap < kAudioPacketBytes) return 0;

    PacketHeader hdr;
    hdr.version = kProtocolVersion;
    hdr.packetType = kPacketTypeAudio;
    hdr.seq = seq;
    hdr.sessionId = sessionId;
    hdr.hostPlayMonoNs = hostPlayMonoNs;
    hdr.frameCount = frameCount;
    hdr.flags = flags;
    encodeHeader(outBuf, hdr);
    std::memcpy(outBuf + kPacketHeaderBytes, stereoSamples, kAudioPayloadBytes);
    return kAudioPacketBytes;
}

inline bool decodeAudioPacket(
    const uint8_t* data,
    size_t len,
    PacketHeader& outHeader,
    int16_t* outStereoSamples) {
    if (outStereoSamples == nullptr || len != kAudioPacketBytes) return false;
    if (!decodeHeader(data, len, outHeader)) return false;
    if (outHeader.packetType != kPacketTypeAudio || outHeader.frameCount != kAudioFrameCount) {
        return false;
    }
    std::memcpy(outStereoSamples, data + kPacketHeaderBytes, kAudioPayloadBytes);
    return true;
}

inline size_t encodeNackPacket(
    uint8_t* outBuf,
    size_t outCap,
    uint32_t sessionId,
    const uint32_t* missingSeqs,
    size_t count) {
    if (outBuf == nullptr || missingSeqs == nullptr || count == 0) return 0;
    const size_t clamped = std::min(count, kMaxNackSeqs);
    const size_t totalBytes = kPacketHeaderBytes + clamped * sizeof(uint32_t);
    if (outCap < totalBytes) return 0;

    PacketHeader hdr;
    hdr.version = kProtocolVersion;
    hdr.packetType = kPacketTypeNack;
    hdr.seq = missingSeqs[0];
    hdr.sessionId = sessionId;
    hdr.hostPlayMonoNs = 0;
    hdr.frameCount = static_cast<uint16_t>(clamped);
    hdr.flags = 0;
    encodeHeader(outBuf, hdr);

    for (size_t i = 0; i < clamped; ++i) {
        writeU32LE(outBuf + kPacketHeaderBytes + i * sizeof(uint32_t), missingSeqs[i]);
    }
    return totalBytes;
}

inline size_t decodeNackPacket(
    const uint8_t* data,
    size_t len,
    PacketHeader& outHeader,
    uint32_t* outSeqs,
    size_t maxSeqs) {
    if (outSeqs == nullptr || maxSeqs == 0) return 0;
    if (!decodeHeader(data, len, outHeader)) return 0;
    if (outHeader.packetType != kPacketTypeNack) return 0;

    const size_t declared = static_cast<size_t>(outHeader.frameCount);
    if (declared == 0 || declared > kMaxNackSeqs) return 0;
    const size_t expectedBytes = kPacketHeaderBytes + declared * sizeof(uint32_t);
    if (len < expectedBytes) return 0;

    const size_t toCopy = std::min(declared, maxSeqs);
    for (size_t i = 0; i < toCopy; ++i) {
        outSeqs[i] = readU32LE(data + kPacketHeaderBytes + i * sizeof(uint32_t));
    }
    return toCopy;
}

inline size_t encodeSyncReqPacket(
    uint8_t* outBuf,
    size_t outCap,
    uint32_t syncSeq,
    uint32_t sessionId,
    uint64_t t1ClientSendNs) {
    if (outBuf == nullptr || outCap < kSyncReqPacketBytes) return 0;

    PacketHeader hdr;
    hdr.version = kProtocolVersion;
    hdr.packetType = kPacketTypeSyncReq;
    hdr.seq = syncSeq;
    hdr.sessionId = sessionId;
    hdr.hostPlayMonoNs = 0;
    hdr.frameCount = 0;
    hdr.flags = 0;
    encodeHeader(outBuf, hdr);
    writeU64LE(outBuf + kPacketHeaderBytes, t1ClientSendNs);
    return kSyncReqPacketBytes;
}

inline bool decodeSyncReqPacket(
    const uint8_t* data,
    size_t len,
    PacketHeader& outHeader,
    uint64_t& outT1ClientSendNs) {
    if (len != kSyncReqPacketBytes) return false;
    if (!decodeHeader(data, len, outHeader)) return false;
    if (outHeader.packetType != kPacketTypeSyncReq) return false;
    outT1ClientSendNs = readU64LE(data + kPacketHeaderBytes);
    return true;
}

inline size_t encodeSyncRespPacket(
    uint8_t* outBuf,
    size_t outCap,
    uint32_t syncSeq,
    uint32_t sessionId,
    uint64_t t1ClientSendNs,
    uint64_t t2HostRecvNs,
    uint64_t t3HostSendNs) {
    if (outBuf == nullptr || outCap < kSyncRespPacketBytes) return 0;

    PacketHeader hdr;
    hdr.version = kProtocolVersion;
    hdr.packetType = kPacketTypeSyncResp;
    hdr.seq = syncSeq;
    hdr.sessionId = sessionId;
    hdr.hostPlayMonoNs = 0;
    hdr.frameCount = 0;
    hdr.flags = 0;
    encodeHeader(outBuf, hdr);
    writeU64LE(outBuf + kPacketHeaderBytes, t1ClientSendNs);
    writeU64LE(outBuf + kPacketHeaderBytes + 8, t2HostRecvNs);
    writeU64LE(outBuf + kPacketHeaderBytes + 16, t3HostSendNs);
    return kSyncRespPacketBytes;
}

inline bool decodeSyncRespPacket(
    const uint8_t* data,
    size_t len,
    PacketHeader& outHeader,
    uint64_t& outT1ClientSendNs,
    uint64_t& outT2HostRecvNs,
    uint64_t& outT3HostSendNs) {
    if (len != kSyncRespPacketBytes) return false;
    if (!decodeHeader(data, len, outHeader)) return false;
    if (outHeader.packetType != kPacketTypeSyncResp) return false;
    outT1ClientSendNs = readU64LE(data + kPacketHeaderBytes);
    outT2HostRecvNs = readU64LE(data + kPacketHeaderBytes + 8);
    outT3HostSendNs = readU64LE(data + kPacketHeaderBytes + 16);
    return true;
}

inline void setPacketFlags(uint8_t* packetBuf, size_t len, uint16_t addFlags) {
    if (packetBuf == nullptr || len < kPacketHeaderBytes) return;
    const uint16_t current = readU16LE(packetBuf + 22);
    writeU16LE(packetBuf + 22, static_cast<uint16_t>(current | addFlags));
}

} // namespace syncbeat
