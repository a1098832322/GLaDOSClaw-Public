package com.zl.ai.gladosclaw.web;

import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/** Server-side media extension, MIME and container policy. */
public final class MediaFilePolicy {
    public record Format(String mime, boolean inline) { }

    private static final Map<String, Format> FORMATS = Map.ofEntries(
            Map.entry("mp4", new Format("video/mp4", true)),
            Map.entry("m4v", new Format("video/x-m4v", true)),
            Map.entry("webm", new Format("video/webm", true)),
            Map.entry("mov", new Format("video/quicktime", false)),
            Map.entry("avi", new Format("video/x-msvideo", false)),
            Map.entry("mkv", new Format("video/x-matroska", false)),
            Map.entry("mpeg", new Format("video/mpeg", false)),
            Map.entry("mpg", new Format("video/mpeg", false)),
            Map.entry("3gp", new Format("video/3gpp", false)),
            Map.entry("mp3", new Format("audio/mpeg", true)),
            Map.entry("m4a", new Format("audio/mp4", true)),
            Map.entry("aac", new Format("audio/aac", true)),
            Map.entry("wav", new Format("audio/wav", true)),
            Map.entry("ogg", new Format("audio/ogg", true)),
            Map.entry("oga", new Format("audio/ogg", true)),
            Map.entry("opus", new Format("audio/opus", true)),
            Map.entry("flac", new Format("audio/flac", false)));

    private MediaFilePolicy() { }

    public static boolean isMediaExtension(String extension) {
        return FORMATS.containsKey(AttachmentPolicy.extension(extension));
    }

    public static Format declaredFormat(String extension) {
        return FORMATS.get(AttachmentPolicy.extension(extension));
    }

    public static boolean mimeMatches(String extension, String mime, Format detected) {
        if (mime == null || detected == null) return false;
        String normalized = mime.trim().toLowerCase(Locale.ROOT);
        return normalized.equals(detected.mime())
                || ("audio/x-wav".equals(normalized) && "audio/wav".equals(detected.mime()))
                || ("audio/x-m4a".equals(normalized) && "audio/mp4".equals(detected.mime()));
    }

    /** Detect using bounded file prefix and total length. Returns null for mismatches. */
    public static Format detect(String extension, byte[] b, long size) {
        String ext = AttachmentPolicy.extension(extension);
        Format format = FORMATS.get(ext);
        if (format == null || b == null || size < 12 || b.length < 12) return null;
        boolean valid = switch (ext) {
            case "mp4", "m4v", "mov", "m4a", "3gp" -> isoBmff(ext, b, size);
            case "webm", "mkv" -> ebml(ext, b) != 0;
            case "wav" -> riff(b, size, "WAVE");
            case "avi" -> riff(b, size, "AVI ");
            case "mp3" -> mp3(b);
            case "aac" -> aac(b, size);
            case "ogg", "oga" -> ogg(b, false);
            case "opus" -> ogg(b, true);
            case "flac" -> ascii(b, 0, "fLaC") && b.length >= 42
                    && (b[4] & 0x7f) == 0 && b[5] == 0 && b[6] == 0 && b[7] == 34;
            case "mpeg", "mpg" -> ascii(b, 0, "\u0000\u0000\u0001\u00ba") ||
                    (b[0] == 0 && b[1] == 0 && b[2] == 1 && (b[3] & 255) == 0xb3);
            default -> false;
        };
        if (!valid) return null;
        if ("webm".equals(ext)) {
            int tracks = ebml(ext, b);
            if (tracks == 0) return null;
            return new Format((tracks & 1) != 0 ? "video/webm" : "audio/webm", true);
        }
        return format;
    }

    private static boolean isoBmff(String ext, byte[] b, long size) {
        if (!ascii(b, 4, "ftyp")) return false;
        long boxSize = u32(b, 0);
        if (boxSize < 16 || boxSize > size || boxSize > b.length || (boxSize & 3) != 0) return false;
        boolean audio = false, quicktime = false, threeGp = false;
        for (int i = 8; i + 4 <= boxSize; i += 4) {
            if (i == 12) continue;
            String brand = new String(b, i, 4, StandardCharsets.US_ASCII);
            audio |= Set.of("M4A ", "M4B ", "M4P ").contains(brand);
            quicktime |= "qt  ".equals(brand);
            threeGp |= brand.startsWith("3g");
        }
        return switch (ext) {
            case "m4a" -> audio;
            case "mov" -> quicktime;
            case "3gp" -> threeGp;
            default -> !audio && !quicktime && !threeGp;
        };
    }

    private static boolean riff(byte[] b, long size, String kind) {
        if (!ascii(b, 0, "RIFF") || !ascii(b, 8, kind) || u32le(b, 4) + 8 > size) return false;
        if (!"WAVE".equals(kind)) return true;
        boolean hasFormat = false, hasData = false;
        for (long pos = 12; pos + 8 <= b.length;) {
            int offset = (int) pos;
            long length = u32le(b, offset + 4);
            if (length > size - pos - 8) return false;
            if (ascii(b, offset, "fmt ")) hasFormat = length >= 16;
            if (ascii(b, offset, "data")) hasData = length > 0;
            if (hasFormat && hasData) return true;
            pos += 8 + length + (length & 1);
        }
        return false;
    }

    private static boolean aac(byte[] b, long size) {
        if ((b[0] & 255) != 255 || (b[1] & 0xf6) != 0xf0 || (b[2] & 0x3c) == 0x3c) return false;
        int length = ((b[3] & 3) << 11) | ((b[4] & 255) << 3) | ((b[5] & 0xe0) >>> 5);
        return length >= 7 && length <= size;
    }

    private static boolean mp3(byte[] b) {
        int offset = 0;
        if (ascii(b, 0, "ID3")) {
            if (b.length < 10 || (b[6] | b[7] | b[8] | b[9]) < 0) return false;
            offset = 10 + ((b[6] & 127) << 21) + ((b[7] & 127) << 14) + ((b[8] & 127) << 7) + (b[9] & 127);
        }
        return offset + 4 <= b.length && (b[offset] & 255) == 255 && (b[offset + 1] & 0xe0) == 0xe0
                && (b[offset + 1] & 6) != 0 && (b[offset + 2] & 0xf0) != 0xf0
                && (b[offset + 2] & 0xf0) != 0 && (b[offset + 2] & 0x0c) != 0x0c;
    }

    private static boolean ogg(byte[] b, boolean opus) {
        if (!ascii(b, 0, "OggS") || b[4] != 0 || b.length < 28) return false;
        int offset = 27 + (b[26] & 255);
        if (offset > b.length) return false;
        long pageSize = offset;
        for (int i = 27; i < offset; i++) pageSize += b[i] & 255;
        if (pageSize > b.length) return false;
        return opus ? ascii(b, offset, "OpusHead")
                : ascii(b, offset, "\u0001vorbis") || ascii(b, offset, "OpusHead")
                || ascii(b, offset, "\u007fFLAC");
    }

    private static int ebml(String ext, byte[] b) {
        if (b.length < 16 || (b[0] & 255) != 0x1a || (b[1] & 255) != 0x45
                || (b[2] & 255) != 0xdf || (b[3] & 255) != 0xa3) return 0;
        Element header = element(b, 0, b.length);
        if (header == null || header.end() > b.length) return 0;
        boolean docType = false;
        for (int pos = header.start(); pos < header.end();) {
            Element child = element(b, pos, header.end());
            if (child == null || child.end() > header.end()) return 0;
            String expected = "webm".equals(ext) ? "webm" : "matroska";
            if (child.id() == 0x4282 && child.end() - child.start() == expected.length()
                    && ascii(b, child.start(), expected)) docType = true;
            pos = child.end();
        }
        if (!docType) return 0;
        Element segment = element(b, header.end(), b.length);
        if (segment == null || segment.id() != 0x18538067) return 0;
        int limit = Math.min(segment.end(), b.length);
        for (int pos = segment.start(); pos < limit;) {
            Element child = element(b, pos, limit);
            if (child == null || child.end() > limit) return 0;
            if (child.id() == 0x1654ae6b) return trackTypes(b, child.start(), child.end());
            pos = child.end();
        }
        return 0;
    }

    private static int trackTypes(byte[] b, int start, int end) {
        int tracks = 0;
        for (int pos = start; pos < end;) {
            Element entry = element(b, pos, end);
            if (entry == null || entry.end() > end) return 0;
            if (entry.id() == 0xae) {
                for (int p = entry.start(); p < entry.end();) {
                    Element field = element(b, p, entry.end());
                    if (field == null || field.end() > entry.end()) return 0;
                    if (field.id() == 0x83 && field.end() - field.start() == 1) {
                        if (b[field.start()] == 1) tracks |= 1;
                        if (b[field.start()] == 2) tracks |= 2;
                    }
                    p = field.end();
                }
            }
            pos = entry.end();
        }
        return tracks;
    }

    private record Element(long id, int start, int end) { }

    private static Element element(byte[] b, int pos, int limit) {
        if (pos >= limit || b[pos] == 0) return null;
        int idLength = Integer.numberOfLeadingZeros(b[pos] & 255) - 23;
        if (idLength < 1 || idLength > 4 || pos + idLength >= limit) return null;
        long id = 0;
        for (int i = 0; i < idLength; i++) id = (id << 8) | (b[pos + i] & 255);
        int sizePos = pos + idLength;
        if (b[sizePos] == 0) return null;
        int sizeLength = Integer.numberOfLeadingZeros(b[sizePos] & 255) - 23;
        if (sizeLength < 1 || sizeLength > 8 || sizePos + sizeLength > limit) return null;
        long size = b[sizePos] & (255 >>> sizeLength);
        for (int i = 1; i < sizeLength; i++) size = (size << 8) | (b[sizePos + i] & 255);
        int start = sizePos + sizeLength;
        long unknown = (1L << (7 * sizeLength)) - 1;
        long end = size == unknown ? limit : start + size;
        if (end > Integer.MAX_VALUE || end < start) return null;
        return new Element(id, start, (int) end);
    }

    private static boolean ascii(byte[] b, int offset, String value) {
        if (offset < 0 || offset + value.length() > b.length) return false;
        for (int i = 0; i < value.length(); i++) if ((b[offset + i] & 255) != value.charAt(i)) return false;
        return true;
    }

    private static long u32(byte[] b, int i) {
        return ((long) (b[i] & 255) << 24) | ((long) (b[i + 1] & 255) << 16)
                | ((long) (b[i + 2] & 255) << 8) | (b[i + 3] & 255);
    }

    private static long u32le(byte[] b, int i) {
        return ((long) (b[i + 3] & 255) << 24) | ((long) (b[i + 2] & 255) << 16)
                | ((long) (b[i + 1] & 255) << 8) | (b[i] & 255);
    }
}
