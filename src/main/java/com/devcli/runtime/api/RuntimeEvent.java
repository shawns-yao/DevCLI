package com.devcli.runtime.api;

import java.time.Instant;
import java.security.MessageDigest;
import java.nio.charset.StandardCharsets;
import java.util.HexFormat;
import java.util.List;

public record RuntimeEvent(long id, String threadId, String branchId,
                           String type, String data, Instant createdAt) {
    public RuntimeEvent(long id, String threadId, String type, String data, Instant createdAt) {
        this(id, threadId, "main", type, data, createdAt);
    }

    static String rangeHash(List<RuntimeEvent> events, long start, long end) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            for (RuntimeEvent event : events) {
                if (event.id() <= start || event.id() > end) continue;
                digest.update(Long.toString(event.id()).getBytes(StandardCharsets.UTF_8));
                digest.update((byte) 0);
                digest.update(event.type().getBytes(StandardCharsets.UTF_8));
                digest.update((byte) 0);
                digest.update((event.data() == null ? "" : event.data()).getBytes(StandardCharsets.UTF_8));
                digest.update((byte) '\n');
            }
            return HexFormat.of().formatHex(digest.digest());
        } catch (Exception e) {
            throw new IllegalStateException("计算 runtime event range hash 失败", e);
        }
    }
}
