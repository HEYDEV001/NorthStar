package com.northstar.storage.internal;

import com.northstar.storage.MediaStore;

/**
 * The adapter when no store is configured (step 4.5a): {@code NORTHSTAR_MEDIA_STORE} is {@code none} or blank, or the
 * process does not run the worker. Every call fails permanently as {@value #NOT_CONFIGURED} and calls nothing, so a
 * download fails visibly, in needs-attention, instead of pretending to have stored a file.
 */
final class NoObjectStore implements ObjectStore {

    static final String NOT_CONFIGURED = "media_store_not_configured";

    private static final MediaStore.Failed FAILED = new MediaStore.Failed(false, NOT_CONFIGURED);

    @Override
    public MediaStore.Put put(String key, byte[] bytes, String contentType) {
        return FAILED;
    }

    @Override
    public MediaStore.Read get(String key) {
        return FAILED;
    }
}
