package com.zl.ai.gladosclaw.web;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.util.Set;

/** Bounded ISO BMFF metadata and codec inspection for inline MP4 media. */
public final class GeneratedMp4Validator {
    private static final int MAX_MOOV_BYTES = 16 * 1024 * 1024;
    private static final Set<String> VIDEO_CODECS = Set.of("avc1", "avc3", "hvc1", "hev1", "vp09", "av01");
    private static final Set<String> AUDIO_CODECS = Set.of("mp4a", "Opus", "alac", "ac-3", "ec-3");

    private GeneratedMp4Validator() { }

    public static boolean isValid(FileChannel file, boolean requireVideo) throws IOException {
        long size = file.size(), position = 0;
        boolean mediaData = false;
        ByteBuffer moov = null;
        while (position < size) {
            if (size - position < 8) return false;
            ByteBuffer header = ByteBuffer.allocate(16);
            int count = file.read(header, position);
            if (count < 8) return false;
            header.flip();
            long length = Integer.toUnsignedLong(header.getInt());
            byte[] name = new byte[4];
            header.get(name);
            String type = new String(name, StandardCharsets.US_ASCII);
            int headerSize = 8;
            if (length == 1) {
                if (count < 16) return false;
                length = header.getLong();
                headerSize = 16;
            } else if (length == 0) {
                length = size - position;
            }
            if (length < headerSize || length > size - position) return false;
            if ("mdat".equals(type) && length > headerSize) mediaData = true;
            if ("moov".equals(type)) {
                if (moov != null || length > MAX_MOOV_BYTES) return false;
                moov = ByteBuffer.allocate((int) length - headerSize);
                long offset = position + headerSize;
                while (moov.hasRemaining()) {
                    int read = file.read(moov, offset);
                    if (read <= 0) return false;
                    offset += read;
                }
                moov.flip();
            }
            position += length;
        }
        if (!mediaData || moov == null) return false;
        int tracks = inspect(moov, 0, moov.limit(), 0, null);
        return tracks > 0 && (tracks & (requireVideo ? 1 : 2)) != 0;
    }

    /** Returns a bitmask of allowed track kinds, or -1 on malformed/unsupported tracks. */
    private static int inspect(ByteBuffer bytes, int start, int end, int depth, String trackType) {
        if (depth > 8) return -1;
        int found = 0;
        for (int pos = start; pos < end;) {
            if (end - pos < 8) return -1;
            long length = Integer.toUnsignedLong(bytes.getInt(pos));
            String type = fourcc(bytes, pos + 4);
            int headerSize = 8;
            if (length == 1) {
                if (end - pos < 16) return -1;
                length = bytes.getLong(pos + 8);
                headerSize = 16;
            } else if (length == 0) length = end - pos;
            if (length < headerSize || length > end - pos) return -1;
            int payload = pos + headerSize, limit = (int) (pos + length);
            if ("trak".equals(type)) {
                int value = inspectTrack(bytes, payload, limit);
                if (value < 0) return -1;
                found |= value;
            } else if ("mdia".equals(type) || "minf".equals(type) || "stbl".equals(type)) {
                int value = inspect(bytes, payload, limit, depth + 1, trackType);
                if (value < 0) return -1;
                found |= value;
            } else if ("stsd".equals(type) && trackType != null) {
                if (limit - payload < 8) return -1;
                long entries = Integer.toUnsignedLong(bytes.getInt(payload + 4));
                if (entries == 0 || entries > 32) return -1;
                int sample = payload + 8;
                for (int i = 0; i < entries; i++) {
                    if (limit - sample < 8) return -1;
                    long entrySize = Integer.toUnsignedLong(bytes.getInt(sample));
                    if (entrySize < 8 || entrySize > limit - sample) return -1;
                    String codec = fourcc(bytes, sample + 4);
                    if ("vide".equals(trackType) && !VIDEO_CODECS.contains(codec)
                            || "soun".equals(trackType) && !AUDIO_CODECS.contains(codec)) return -1;
                    sample += (int) entrySize;
                }
                found |= "vide".equals(trackType) ? 1 : 2;
            }
            pos = limit;
        }
        return found;
    }

    private static int inspectTrack(ByteBuffer bytes, int start, int end) {
        int mdiaStart = -1, mdiaEnd = -1;
        for (int pos = start; pos < end;) {
            if (end - pos < 8) return -1;
            long length = Integer.toUnsignedLong(bytes.getInt(pos));
            if (length < 8 || length > end - pos) return -1;
            if ("mdia".equals(fourcc(bytes, pos + 4))) {
                if (mdiaStart != -1) return -1;
                mdiaStart = pos + 8;
                mdiaEnd = (int) (pos + length);
            }
            pos += (int) length;
        }
        if (mdiaStart < 0) return -1;
        String kind = null;
        for (int pos = mdiaStart; pos < mdiaEnd;) {
            if (mdiaEnd - pos < 8) return -1;
            long length = Integer.toUnsignedLong(bytes.getInt(pos));
            if (length < 8 || length > mdiaEnd - pos) return -1;
            if ("hdlr".equals(fourcc(bytes, pos + 4))) {
                if (length < 20 || kind != null) return -1;
                kind = fourcc(bytes, pos + 16);
            }
            pos += (int) length;
        }
        if (!"vide".equals(kind) && !"soun".equals(kind)) return 0;
        int result = inspect(bytes, mdiaStart, mdiaEnd, 0, kind);
        return result == 0 ? -1 : result;
    }

    private static String fourcc(ByteBuffer bytes, int offset) {
        return new String(new byte[]{bytes.get(offset), bytes.get(offset + 1),
                bytes.get(offset + 2), bytes.get(offset + 3)}, StandardCharsets.US_ASCII);
    }
}
