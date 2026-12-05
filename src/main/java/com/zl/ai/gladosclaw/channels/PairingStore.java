package com.zl.ai.gladosclaw.channels;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.zl.ai.gladosclaw.util.AtomicJsonStore;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Objects;

/** Atomic persistence for channel pairing requests and approvals. */
public final class PairingStore {
    private static final int DEFAULT_CODE_LENGTH = 6;
    private static final long DEFAULT_TTL_MILLIS = 60 * 60_000L;
    private static final int MAX_PENDING_PER_CHANNEL = 3;
    private static final String ALPHABET = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789";

    private final Path file;
    private final ObjectMapper mapper;
    private final SecureRandom random = new SecureRandom();
    private final List<PairingRecord> records = new ArrayList<>();

    public PairingStore(String workspace) {
        this.file = Path.of(workspace, "security", "channel-pairings.json");
        this.mapper = new ObjectMapper().registerModule(new JavaTimeModule());
        load();
    }

    public synchronized PairingChallenge issue(String channel, String userId) {
        return issue(channel, userId, DEFAULT_CODE_LENGTH, DEFAULT_TTL_MILLIS);
    }

    public synchronized PairingChallenge issue(String channel, String userId, int codeLength, long ttlMillis) {
        requireIdentity(channel, userId);
        Instant now = Instant.now();
        cleanupExpired();
        for (PairingRecord record : records) {
            if (sameIdentity(record, channel, userId) && "pending".equals(record.status)
                    && record.expiresAt != null && record.expiresAt.isAfter(now)) {
                return new PairingChallenge(null, record.expiresAt, false);
            }
        }
        long pending = records.stream().filter(record -> channel.equals(record.channel)
                && "pending".equals(record.status)).count();
        if (pending >= MAX_PENDING_PER_CHANNEL) {
            return new PairingChallenge(null, null, false);
        }

        String code = randomCode(Math.max(4, Math.min(32, codeLength)));
        PairingRecord record = new PairingRecord();
        record.channel = channel;
        record.channelUserId = userId;
        record.status = "pending";
        record.codeHash = sha256(code);
        record.createdAt = now;
        record.expiresAt = now.plusMillis(Math.max(30_000L, ttlMillis));
        record.notificationSent = false;
        records.removeIf(existing -> sameIdentity(existing, channel, userId) && "pending".equals(existing.status));
        records.add(record);
        save();
        return new PairingChallenge(code, record.expiresAt, true);
    }

    public synchronized ApprovalResult approve(String channel, String code, String approvedBy) {
        if (channel == null || channel.isBlank() || code == null || code.isBlank()) {
            return ApprovalResult.failure("channel_and_code_required");
        }
        Instant now = Instant.now();
        String hash = sha256(code.trim().toUpperCase(Locale.ROOT));
        for (PairingRecord record : records) {
            if (!channel.equals(record.channel) || !"pending".equals(record.status)) continue;
            if (record.expiresAt == null || !record.expiresAt.isAfter(now)) {
                record.status = "expired";
                continue;
            }
            if (record.codeHash != null && MessageDigest.isEqual(hash.getBytes(StandardCharsets.UTF_8),
                    record.codeHash.getBytes(StandardCharsets.UTF_8))) {
                record.status = "approved";
                record.approvedAt = now;
                record.approvedBy = approvedBy == null || approvedBy.isBlank() ? "operator" : approvedBy;
                save();
                return ApprovalResult.success(record.channelUserId);
            }
        }
        save();
        return ApprovalResult.failure("invalid_or_expired_code");
    }

    public synchronized boolean isApproved(String channel, String userId) {
        return records.stream().anyMatch(record -> sameIdentity(record, channel, userId)
                && "approved".equals(record.status));
    }

    public synchronized boolean revoke(String channel, String userId) {
        boolean changed = records.stream()
                .filter(record -> sameIdentity(record, channel, userId) && "approved".equals(record.status))
                .peek(record -> record.status = "revoked")
                .findAny().isPresent();
        if (changed) save();
        return changed;
    }

    /** Rejects a pending request without granting access. */
    public synchronized boolean reject(String channel, String userId) {
        boolean changed = records.stream()
                .filter(record -> sameIdentity(record, channel, userId) && "pending".equals(record.status))
                .peek(record -> record.status = "rejected")
                .findAny().isPresent();
        if (changed) save();
        return changed;
    }

    public synchronized List<PairingRecord> list(String channel) {
        cleanupExpired();
        List<PairingRecord> result = records.stream()
                .filter(record -> channel == null || channel.isBlank() || channel.equals(record.channel))
                .map(PairingRecord::copy)
                .toList();
        return Collections.unmodifiableList(result);
    }

    /** Marks the one-time pairing response as sent. */
    public synchronized boolean markNotificationSent(String channel, String userId) {
        for (PairingRecord record : records) {
            if (sameIdentity(record, channel, userId) && "pending".equals(record.status)
                    && !record.notificationSent) {
                record.notificationSent = true;
                save();
                return true;
            }
        }
        return false;
    }

    private void cleanupExpired() {
        Instant now = Instant.now();
        boolean changed = false;
        for (PairingRecord record : records) {
            if ("pending".equals(record.status) && (record.expiresAt == null || !record.expiresAt.isAfter(now))) {
                record.status = "expired";
                changed = true;
            }
        }
        if (changed) save();
    }

    private void load() {
        try {
            if (!Files.exists(file)) return;
            List<PairingRecord> loaded = AtomicJsonStore.readJsonOrNull(
                    file, mapper, new TypeReference<List<PairingRecord>>() {});
            if (loaded != null) records.addAll(loaded);
        } catch (RuntimeException e) {
            // AtomicJsonStore already logs and attempts backup recovery.
        }
    }

    private void save() {
        try {
            AtomicJsonStore.write(file, mapper.writeValueAsString(records));
        } catch (Exception e) {
            throw new IllegalStateException("Unable to persist channel pairing state", e);
        }
    }

    private String randomCode(int length) {
        StringBuilder code = new StringBuilder(length);
        for (int i = 0; i < length; i++) code.append(ALPHABET.charAt(random.nextInt(ALPHABET.length())));
        return code.toString();
    }

    private static boolean sameIdentity(PairingRecord record, String channel, String userId) {
        return record != null && Objects.equals(record.channel, channel)
                && Objects.equals(record.channelUserId, userId);
    }

    private static void requireIdentity(String channel, String userId) {
        if (channel == null || channel.isBlank() || userId == null || userId.isBlank()) {
            throw new IllegalArgumentException("channel and userId are required");
        }
    }

    private static String sha256(String value) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(StandardCharsets.UTF_8));
            StringBuilder result = new StringBuilder(digest.length * 2);
            for (byte b : digest) result.append(String.format("%02x", b));
            return result.toString();
        } catch (Exception e) {
            throw new IllegalStateException("SHA-256 is unavailable", e);
        }
    }

    public record PairingChallenge(String code, Instant expiresAt, boolean newlyIssued) {}
    public record ApprovalResult(boolean approved, String channelUserId, String reason) {
        static ApprovalResult success(String userId) { return new ApprovalResult(true, userId, "approved"); }
        static ApprovalResult failure(String reason) { return new ApprovalResult(false, null, reason); }
    }

    public static class PairingRecord {
        public String channel;
        public String channelUserId;
        public String status;
        public String codeHash;
        public Instant createdAt;
        public Instant expiresAt;
        public Instant approvedAt;
        public String approvedBy;
        public boolean notificationSent;

        public PairingRecord copy() {
            PairingRecord copy = new PairingRecord();
            copy.channel = channel;
            copy.channelUserId = channelUserId;
            copy.status = status;
            copy.createdAt = createdAt;
            copy.expiresAt = expiresAt;
            copy.approvedAt = approvedAt;
            copy.approvedBy = approvedBy;
            copy.notificationSent = notificationSent;
            copy.codeHash = codeHash == null ? null : "[redacted]";
            return copy;
        }
    }
}
