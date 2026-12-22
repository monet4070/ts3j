package com.github.manevolent.ts3j.protocol.packet.handler.client;

import com.github.manevolent.ts3j.enums.CodecType;
import com.github.manevolent.ts3j.protocol.Packet;
import com.github.manevolent.ts3j.protocol.ProtocolRole;
import com.github.manevolent.ts3j.protocol.header.HeaderFlag;
import com.github.manevolent.ts3j.protocol.header.PacketHeader;
import com.github.manevolent.ts3j.protocol.packet.PacketBody0Voice;

import java.util.Arrays;
import java.util.function.Consumer;

/** TS3 Mobile #36. Dispatch checked server VOICE bodies without changing the original datagram. */
final class LegacyOpusVoice {
    private static final int ALLOWED_FLAGS = HeaderFlag.FRAGMENTED.getIndex()
            | HeaderFlag.COMPRESSED.getIndex() | HeaderFlag.UNENCRYPTED.getIndex();
    private static final int MAX_FRAME_BYTES = 1275;
    private static final int PACKING_MASK = 0x03;

    private LegacyOpusVoice() { }

    static void dispatch(Packet packet, Consumer<PacketBody0Voice> handler) {
        PacketBody0Voice voice = (PacketBody0Voice) packet.getBody();
        PacketHeader header = packet.getHeader();
        byte[] payload = voice.getCodecData();
        if (packet.getRole() != ProtocolRole.SERVER || voice.getCodecType() != CodecType.OPUS_VOICE
                || header == null || !header.getPacketFlag(HeaderFlag.FRAGMENTED)
                || (header.getPacketFlags() & ~ALLOWED_FLAGS) != 0 || payload == null || payload.length < 2) {
            handler.accept(voice);
            return;
        }

        // Test bundles first. Count 4 would otherwise look like an ordinary code-0 frame.
        int count = bundleCount(payload);
        if (count == 1 && !hasSingleFramePrefix(payload)) {
            handler.accept(voice);
            return;
        }

        int width = (payload.length - 1) / count;
        for (int index = 0; index < count; index++) {
            int start = 1 + index * width;
            PacketBody0Voice segment = new PacketBody0Voice(ProtocolRole.SERVER);
            segment.setClientId(voice.getClientId());
            segment.setPacketId((voice.getPacketId() + index) & 0xffff);
            segment.setCodecType(voice.getCodecType());
            segment.setServerFlag0(voice.getServerFlag0());
            segment.setCodecData(Arrays.copyOfRange(payload, start, start + width));
            handler.accept(segment);
        }
    }

    // Validate every segment before delivering any of them. The optional trailer was read by PacketBody0Voice.
    private static int bundleCount(byte[] payload) {
        int count = payload[0] & 0xff;
        int audioBytes = payload.length - 1;
        if (count < 2 || count > 4 || audioBytes % count != 0) return 1;
        int width = audioBytes / count;
        if (width < 3 || width > 1 + MAX_FRAME_BYTES) return 1;
        int toc = payload[1] & 0xff;
        if ((toc & PACKING_MASK) != 0 || !isMono20Ms(toc)) return 1;
        for (int i = 1; i < count; i++) {
            if (payload[1 + i * width] != payload[1]) return 1;
        }
        return count;
    }

    private static boolean hasSingleFramePrefix(byte[] payload) {
        int prefix = payload[0] & 0xff;
        int toc = payload[1] & 0xff;
        if ((prefix & PACKING_MASK) == 0 || !isMono20Ms(toc)) return false;

        // RFC 6716 section 3.2.4. A CELT VBR pair can have a length byte that resembles a TOC.
        if ((prefix & 0x80) != 0 && (prefix & PACKING_MASK) == 2) {
            int secondFrameBytes = payload.length - 2 - toc;
            if (secondFrameBytes >= 0 && secondFrameBytes <= MAX_FRAME_BYTES) return false;
        }
        switch (toc & PACKING_MASK) {
            case 0: return payload.length <= 2 + MAX_FRAME_BYTES;
            case 3: return payload.length >= 3 && (payload[2] & 0x3f) == 1;
            default: return false;
        }
    }

    // RFC 6716 section 3.1, Table 2. Exclude stereo and other frame durations.
    private static boolean isMono20Ms(int toc) {
        switch (toc & ~PACKING_MASK) {
            case 0x08: case 0x28: case 0x48: case 0x68: case 0x78:
            case 0x98: case 0xb8: case 0xd8: case 0xf8:
                return true;
            default:
                return false;
        }
    }
}
