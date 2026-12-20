package com.northstar.storage.internal;

import com.northstar.storage.MediaStore;

/**
 * The bucket itself, by object key (step 4.5a): the adapter behind {@link TenantMediaStore}, which alone builds and
 * checks the keys. It knows nothing of tenants, so nothing outside this package may hold one: other modules reach files
 * only through {@link MediaStore} ({@code ModuleDependencyTests} refuses any use of this package from outside).
 */
public interface ObjectStore {

    /** Stores the bytes under the key, replacing what is there. {@link MediaStore.Stored} carries the key. */
    MediaStore.Put put(String key, byte[] bytes, String contentType);

    /** The object under the key; a missing one is the permanent failure {@value #NOT_FOUND}. */
    MediaStore.Read get(String key);

    String NOT_FOUND = "media_not_found";
}
