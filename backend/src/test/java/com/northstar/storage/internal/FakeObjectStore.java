package com.northstar.storage.internal;

import com.northstar.storage.MediaStore;
import com.northstar.tenancy.TenantContext;
import com.northstar.tenancy.TenantScope;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Test-only (step 4.5a): the bucket in memory, behind the real {@link TenantMediaStore}, so every test's files still go
 * through the tenant checks. Tests read what is stored by key, script failures per key in order, and see every call with
 * the tenant scope it ran in (P9).
 */
public final class FakeObjectStore implements ObjectStore {

    /** One stored object. */
    public record StoredObject(byte[] bytes, String contentType) {}

    /** One call the fake answered: put or get, its key, and the tenant in scope (null if none). */
    public record Call(String method, String key, UUID tenantId) {}

    private final Map<String, StoredObject> objects = new ConcurrentHashMap<>();
    private final Map<String, Deque<MediaStore.Failed>> failures = new ConcurrentHashMap<>();
    private final List<Call> calls = new CopyOnWriteArrayList<>();

    /** The next calls for this key fail with these, in order; then they succeed. */
    public void fail(String key, MediaStore.Failed... next) {
        failures.put(key, new ArrayDeque<>(List.of(next)));
    }

    public Optional<StoredObject> object(String key) {
        return Optional.ofNullable(objects.get(key));
    }

    /** Stores an object directly, as an earlier attempt that stopped after its upload would have left it. */
    public void preload(String key, byte[] bytes, String contentType) {
        objects.put(key, new StoredObject(bytes.clone(), contentType));
    }

    public List<Call> calls() {
        return List.copyOf(calls);
    }

    public List<Call> calls(String key) {
        return calls.stream().filter(call -> call.key().equals(key)).toList();
    }

    @Override
    public MediaStore.Put put(String key, byte[] bytes, String contentType) {
        calls.add(new Call("put", key, tenant()));
        MediaStore.Failed failed = nextFailure(key);
        if (failed != null) return failed;
        objects.put(key, new StoredObject(bytes.clone(), contentType));
        return new MediaStore.Stored(key);
    }

    @Override
    public MediaStore.Read get(String key) {
        calls.add(new Call("get", key, tenant()));
        MediaStore.Failed failed = nextFailure(key);
        if (failed != null) return failed;
        StoredObject object = objects.get(key);
        if (object == null) return new MediaStore.Failed(false, NOT_FOUND);
        return new MediaStore.Found(object.bytes().clone(), object.contentType());
    }

    private MediaStore.Failed nextFailure(String key) {
        Deque<MediaStore.Failed> scripted = failures.get(key);
        return scripted == null ? null : scripted.poll();
    }

    private static UUID tenant() {
        return TenantScope.current().map(TenantContext::tenantId).orElse(null);
    }
}
