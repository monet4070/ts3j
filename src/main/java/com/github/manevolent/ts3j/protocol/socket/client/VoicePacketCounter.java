package com.github.manevolent.ts3j.protocol.socket.client;

import com.github.manevolent.ts3j.protocol.header.PacketHeader;
import com.github.manevolent.ts3j.protocol.packet.transformation.PacketTransformation;
import org.bouncycastle.crypto.InvalidCipherTextException;

import java.nio.ByteBuffer;

/**
 * One counter per incoming voice type. Unreliable audio has no ACK or resend
 * window. The inherited put(id) deliberately cannot advance encrypted state
 * on the strength of a plaintext packet ID alone.
 */
final class VoicePacketCounter extends AbstractTeamspeakClientSocket.RemoteCounterZero {
    private static final int REORDER_WINDOW = 100;
    // Every 32 consecutive misses, spread seven look-ahead attempts over 19
    // packets. No timers or background work are needed when a talker stops.
    private static final int PROBE_PERIOD = 32;
    private static final int MAX_FORWARD_GAP = 8;
    private int probeSlot;
    private int generation;
    private int highestId;
    private long sequenceHint = -1;

    @Override public synchronized int getGeneration(int packetId) { return generation; }
    @Override public synchronized int getCurrentGeneration() { return generation; }
    @Override public synchronized int getCurrentPacketId() { return highestId; }

    @Override public synchronized void reset() {
        probeSlot = 0;
        generation = 0;
        highestId = 0;
        sequenceHint = -1;
    }

    synchronized byte[] decrypt(PacketTransformation cipher, PacketHeader header, ByteBuffer wire, int length)
            throws InvalidCipherTextException {
        header.setGeneration(generation);
        try {
            return cipher.decrypt(header, wire, length);
        } catch (InvalidCipherTextException first) {
            // Retry only specific candidates, never scan a range of keys.
            if (generation > 0 && highestId + 65536 - header.getPacketId() < REORDER_WINDOW) {
                byte[] late = retry(cipher, header, wire, length, generation - 1);
                if (late != null) return late;
            }
            if (generation < Integer.MAX_VALUE) {
                byte[] next = retry(cipher, header, wire, length, generation + 1);
                if (next != null) return next;
            }
            byte[] resumed = recover(cipher, header, wire, length);
            if (resumed != null) return resumed;
            probeSlot = (probeSlot + 1) % PROBE_PERIOD;
            throw first;
        }
    }

    private byte[] recover(PacketTransformation cipher, PacketHeader header, ByteBuffer wire, int length) {
        long hint = extendSequence(header.getPacketId()) >>> 16;
        // A 16-bit gap of half a cycle or more is ambiguous. The closest
        // sequence estimate may be one wrap short or long. Only EAX can decide.
        boolean checkHint = hint > generation + 1L && (probeSlot < 2 || probeSlot % 8 == 0);
        if (checkHint) {
            byte[] resumed = retry(cipher, header, wire, length, hint);
            if (resumed != null) return resumed;
            resumed = retry(cipher, header, wire, length, hint + 1);
            if (resumed != null) return resumed;
            if (hint - 1 > generation + 1L) {
                resumed = retry(cipher, header, wire, length, hint - 1);
                if (resumed != null) return resumed;
            }
        }
        // With no useful plaintext history, recover a bounded encrypted-only gap.
        int gap = 2 + probeSlot / 3;
        if (probeSlot % 3 != 0 || gap > MAX_FORWARD_GAP) return null;
        long candidate = (long) generation + gap;
        if (checkHint && Math.abs(candidate - hint) <= 1) return null;
        return retry(cipher, header, wire, length, candidate);
    }

    private byte[] retry(PacketTransformation cipher, PacketHeader header, ByteBuffer wire, int length, long candidate) {
        if (candidate > Integer.MAX_VALUE) return null;
        header.setGeneration((int) candidate);
        try {
            return cipher.decrypt(header, wire, length);
        } catch (InvalidCipherTextException rejected) {
            header.setGeneration(generation);
            return null; // The caller reports the original failure if no candidate authenticates.
        }
    }

    // Prefer the nearer 16-bit sequence. Recovery also checks the neighboring wraps.
    private long extendSequence(int id) {
        if (sequenceHint < 0) return id;
        int delta = (short) (id - (int) sequenceHint);
        return sequenceHint + Math.max(0, delta);
    }

    // Called after parsing. Long plaintext stretches may span multiple wraps. Their
    // hint never changes the authenticated counter or resets the probe budget.
    synchronized void accept(PacketHeader header, boolean encrypted) {
        if (!encrypted) {
            sequenceHint = extendSequence(header.getPacketId());
            return;
        }
        if (header.getGeneration() < generation) return;
        probeSlot = 0;
        if (header.getGeneration() > generation) {
            generation = header.getGeneration();
            highestId = header.getPacketId();
        } else {
            highestId = Math.max(highestId, header.getPacketId());
        }
        sequenceHint = ((long) generation << 16) | highestId;
    }
}
