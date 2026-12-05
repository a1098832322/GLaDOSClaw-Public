package com.zl.ai.gladosclaw.runtime;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/** In-process query point for operation state; durable remote state remains authoritative. */
public final class SideEffectOperationRegistry {
    private final Map<String, SideEffectOperation> operations = new ConcurrentHashMap<>();
    private final Map<String, SideEffectOperation> idempotentOperations = new ConcurrentHashMap<>();

    public SideEffectOperation register(SideEffectOperation operation) {
        operations.put(operation.operationId(), operation);
        idempotentOperations.putIfAbsent(operation.idempotencyKey(), operation);
        return operation;
    }

    /** Reuses an existing operation for retries instead of issuing a second effect. */
    public SideEffectOperation registerOrReuse(SideEffectOperation operation) {
        SideEffectOperation existing = idempotentOperations.putIfAbsent(operation.idempotencyKey(), operation);
        SideEffectOperation selected = existing == null ? operation : existing;
        operations.putIfAbsent(selected.operationId(), selected);
        return selected;
    }

    public SideEffectOperation getByIdempotencyKey(String idempotencyKey) {
        return idempotencyKey == null ? null : idempotentOperations.get(idempotencyKey);
    }

    public SideEffectOperation get(String operationId) {
        return operationId == null ? null : operations.get(operationId);
    }

    public Map<String, SideEffectOperation.State> states() {
        Map<String, SideEffectOperation.State> result = new java.util.LinkedHashMap<>();
        operations.forEach((id, operation) -> result.put(id, operation.state()));
        return Map.copyOf(result);
    }
}
