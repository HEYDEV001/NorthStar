package com.northstar.storage;

import java.util.Objects;
import java.util.regex.Pattern;

/**
 * The tenant's files in Storage (step 4.5a; integration-specs.md section 2, Media storage; data-model.md section 12,
 * Storage). The bucket is private: nothing here makes a URL (step 5.6 signs short-lived ones).
 *
 * <p>Every path is the current tenant's. {@link #put} takes a folder and a name and adds the tenant from the tenant
 * scope, never from the caller; {@link #read} takes a stored path and refuses it with
 * {@link MediaPathRefusedException} unless it is exactly {@code <the current tenant>/<folder>/<name>}. Both run only as
 * the system actor (the worker), call Storage outside any transaction, and throw
 * {@link com.northstar.tenancy.MissingTenantContextException} outside a tenant scope.
 *
 * <p>Results are already classified: retryable (a timeout, 429, 5xx) or permanent, each with a fixed code. Nothing logs
 * a path, a file's bytes or a key.
 */
public interface MediaStore {

    /** A folder: a fixed code, e.g. {@code media}. */
    Pattern FOLDER = Pattern.compile("[a-z][a-z0-9_]{0,31}");

    /** A file's name: lowercase letters, digits and hyphens, a dot and an extension, e.g. {@code <uuid>.ogg}. */
    Pattern NAME = Pattern.compile("[a-z0-9][a-z0-9-]{0,63}\\.[a-z0-9]{1,8}");

    /**
     * Stores the bytes at {@code <the current tenant>/<folder>/<name>} with this content type, replacing what is there:
     * the same file put twice is the same object (P1).
     *
     * @throws MediaPathRefusedException for a folder or name not of its form
     * @throws IllegalStateException for any caller but the system actor
     */
    Put put(String folder, String name, byte[] bytes, String contentType);

    /**
     * Reads a stored file by the path {@link #put} returned.
     *
     * @throws MediaPathRefusedException for a path outside the current tenant's folder, or not of its form
     * @throws IllegalStateException for any caller but the system actor
     */
    Read read(String path);

    sealed interface Put permits Stored, Failed {}

    sealed interface Read permits Found, Failed {}

    /** Stored at this path, which starts with the tenant's ID. Its toString shows no path. */
    record Stored(String path) implements Put {
        public Stored {
            Objects.requireNonNull(path, "path");
        }

        @Override
        public String toString() {
            return "Stored[]";
        }
    }

    /** The file's bytes and its content type as stored. Its toString shows neither. */
    record Found(byte[] bytes, String contentType) implements Read {
        public Found {
            Objects.requireNonNull(bytes, "bytes");
        }

        @Override
        public String toString() {
            return "Found[bytes=" + bytes.length + "]";
        }
    }

    /** Storage did not do it: retryable or not, with a fixed code (lowercase letters, digits and underscores). */
    record Failed(boolean retryable, String code) implements Put, Read {

        private static final Pattern CODE = Pattern.compile("[a-z0-9_]{1,64}");

        public Failed {
            if (code == null || !CODE.matcher(code).matches()) {
                throw new IllegalArgumentException("A failure's code is a fixed code");
            }
        }
    }
}
