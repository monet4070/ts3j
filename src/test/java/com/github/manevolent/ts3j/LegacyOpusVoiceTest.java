package com.github.manevolent.ts3j;

import com.github.manevolent.ts3j.enums.CodecType;
import com.github.manevolent.ts3j.protocol.Packet;
import com.github.manevolent.ts3j.protocol.ProtocolRole;
import com.github.manevolent.ts3j.protocol.header.ServerPacketHeader;
import com.github.manevolent.ts3j.protocol.packet.PacketBody0Voice;
import com.github.manevolent.ts3j.protocol.packet.PacketBody1VoiceWhisper;
import com.github.manevolent.ts3j.protocol.packet.PacketBodyType;
import com.github.manevolent.ts3j.protocol.packet.handler.client.LocalClientHandlerConnected;
import com.github.manevolent.ts3j.protocol.socket.client.LocalTeamspeakClientSocket;
import com.github.manevolent.ts3j.util.Ts3Debugging;
import org.junit.Test;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.Assert.*;

public class LegacyOpusVoiceTest {
    private final LocalTeamspeakClientSocket client = new LocalTeamspeakClientSocket();
    private final LocalClientHandlerConnected handler = new LocalClientHandlerConnected(client);

    private static Packet read(int flags, int sequence, byte[] payload) {
        ServerPacketHeader header = new ServerPacketHeader();
        header.setType(PacketBodyType.VOICE);
        header.setPacketFlags(flags);
        ByteBuffer body = ByteBuffer.allocate(5 + payload.length);
        body.putShort((short) sequence).putShort((short) 42).put((byte) CodecType.OPUS_VOICE.getIndex());
        body.put(payload).flip();
        Packet packet = new Packet(ProtocolRole.SERVER, header);
        packet.readBody(body);
        return packet;
    }

    private List<PacketBody0Voice> dispatch(Packet packet) throws Exception {
        List<PacketBody0Voice> delivered = new ArrayList<>();
        client.setVoiceHandler(delivered::add);
        handler.handlePacket(packet);
        return delivered;
    }

    private static List<String[]> fixture(String name) throws Exception {
        List<String[]> rows = new ArrayList<>();
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(
                LegacyOpusVoiceTest.class.getResourceAsStream("/legacy-opus-bundles-" + name + ".tsv"),
                StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (!line.startsWith("#") && !line.isEmpty()) rows.add(line.split("\t"));
            }
        }
        return rows;
    }

    @Test
    public void matchesIndependentlyEncodedFramesForCountsTwoThreeAndFour() throws Exception {
        List<String[]> reference = fixture("reference");
        assertEquals(19, reference.size());
        int index = 0;
        for (String[] row : fixture("wire")) {
            Packet packet = read(Integer.parseInt(row[2], 16), Integer.parseInt(row[1]),
                    Ts3Debugging.hexStringToByteArray(row[3]));
            for (PacketBody0Voice segment : dispatch(packet)) {
                String[] expected = reference.get(index++);
                assertEquals(expected[0], row[0]);
                assertEquals(Integer.parseInt(expected[1]), segment.getPacketId());
                assertArrayEquals(Ts3Debugging.hexStringToByteArray(expected[2]), segment.getCodecData());
            }
        }
        assertEquals(reference.size(), index);
    }

    @Test
    public void wrapsInnerSequencePreservesTrailerAndLeavesWireBodyIntact() throws Exception {
        byte[] wire = {3, 0x48, 1, 2, 0x48, 3, 4, 0x48, 5, 6, 7};
        for (int flags : new int[] {0x50, 0xd0}) {
            Packet packet = read(flags, 65535, wire);
            PacketBody0Voice original = (PacketBody0Voice) packet.getBody();
            List<PacketBody0Voice> segments = dispatch(packet);
            assertEquals(3, segments.size());
            for (int i = 0; i < 3; i++) {
                PacketBody0Voice segment = segments.get(i);
                assertEquals((65535 + i) & 0xffff, segment.getPacketId());
                assertEquals(42, segment.getClientId());
                assertEquals(CodecType.OPUS_VOICE, segment.getCodecType());
                assertEquals(Byte.valueOf((byte) 7), segment.getServerFlag0());
                assertArrayEquals(Arrays.copyOfRange(wire, 1 + i * 3, 4 + i * 3), segment.getCodecData());
            }
            segments.get(0).getCodecData()[0] = 0;
            assertEquals(0x48, segments.get(1).getCodecData()[0]);
            assertArrayEquals(Arrays.copyOf(wire, wire.length - 1), original.getCodecData());
            assertEquals(3, dispatch(packet).size());
        }
    }

    @Test
    public void invalidBundleNeverPartiallyDispatchesAndUsesSingleFrameFallback() throws Exception {
        byte[] mismatch = {2, 0x48, 1, 2, 0x78, 3, 4};
        byte[] truncated = {2, 0x48, 1, 2, 0x48, 3};
        byte[] tooShort = {2, 0x48, 1, 0x48, 3};
        byte[] explicit = {1, 0x4b, 0x41, 1, 0x55, 0};
        for (byte[] input : new byte[][] {mismatch, truncated, tooShort, explicit, {2, (byte) 0xf8}}) {
            Packet packet = read(0x10, 12, input);
            List<PacketBody0Voice> delivered = dispatch(packet);
            assertEquals(1, delivered.size());
            assertEquals(12, delivered.get(0).getPacketId());
            assertArrayEquals(Arrays.copyOfRange(input, 1, input.length), delivered.get(0).getCodecData());
            assertArrayEquals(input, ((PacketBody0Voice) packet.getBody()).getCodecData());
        }
    }

    private void assertUnchanged(Packet packet) throws Exception {
        List<PacketBody0Voice> delivered = dispatch(packet);
        assertEquals(1, delivered.size());
        assertSame(packet.getBody(), delivered.get(0));
    }

    @Test
    public void preservesEndMarkersOrdinaryFramesAndCeltVbrLengthsThatLookLikeTocs() throws Exception {
        byte[] pair = new byte[2 + 72 + 73];
        pair[0] = (byte) 0xf2;
        pair[1] = 0x48;
        for (byte[] input : new byte[][] {pair, {}, {0x48, 1, 2}, {2, 0x4c, 2}, {2, 0x40, 1}, {2, 0x49, 1},
                {4, 0x48, 1, 2, 0x48, 3, 4, 0x48, 5, 6, 0x78, 7, 8}}) {
            assertUnchanged(read(0x10, 1, input));
        }
    }

    @Test
    public void onlyAppliesToLegacyServerOpusVoice() throws Exception {
        byte[] bundle = {2, 0x48, 1, 2, 0x48, 3, 4};
        for (int flags : new int[] {0, 0x80, 0x30, 0xb0, 0x18, 0x110}) {
            assertUnchanged(read(flags, 1, bundle));
        }
        Packet packet = read(0x10, 1, bundle);
        PacketBody0Voice body = (PacketBody0Voice) packet.getBody();
        body.setCodecType(CodecType.OPUS_MUSIC);
        assertUnchanged(packet);
        body.setCodecType(CodecType.OPUS_VOICE);
        Packet noHeader = new Packet(ProtocolRole.SERVER);
        noHeader.setBody(body);
        assertUnchanged(noHeader);
        Packet outgoing = new Packet(ProtocolRole.CLIENT, packet.getHeader());
        PacketBody0Voice outbound = new PacketBody0Voice(ProtocolRole.CLIENT);
        outbound.setCodecData(bundle);
        outbound.setCodecType(CodecType.OPUS_VOICE);
        outgoing.setBody(outbound);
        assertUnchanged(outgoing);
        PacketBody1VoiceWhisper whisper = new PacketBody1VoiceWhisper(ProtocolRole.SERVER);
        whisper.setCodecType(CodecType.OPUS_VOICE);
        whisper.setCodecData(bundle);
        packet.getHeader().setType(PacketBodyType.VOICE_WHISPER);
        packet.setBody(whisper);
        List<PacketBody1VoiceWhisper> whispers = new ArrayList<>();
        client.setWhisperHandler(whispers::add);
        assertTrue(dispatch(packet).isEmpty());
        assertEquals(Arrays.asList(whisper), whispers);
        assertArrayEquals(bundle, whisper.getCodecData());
    }
}
