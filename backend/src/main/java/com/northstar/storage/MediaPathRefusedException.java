package com.northstar.storage;

/**
 * A path {@link MediaStore} will not touch (step 4.5a): one outside the current tenant's folder, another tenant's above
 * all, or one not of the exact form {@code <tenant>/<folder>/<name>}. Thrown before any call to Storage. A caller never
 * catches it to carry on: like a missing tenant context, it means the code asked for something it must not have. The
 * message never holds the path.
 */
public class MediaPathRefusedException extends RuntimeException {

    public MediaPathRefusedException(String reason) {
        super(reason);
    }
}
