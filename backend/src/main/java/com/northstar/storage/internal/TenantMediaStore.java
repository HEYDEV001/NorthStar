package com.northstar.storage.internal;

import com.northstar.storage.MediaPathRefusedException;
import com.northstar.storage.MediaStore;
import com.northstar.tenancy.TenantContext;
import com.northstar.tenancy.TenantScope;
import java.util.Objects;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * {@link MediaStore}: every key is {@code <the current tenant>/<folder>/<name>} (step 4.5a; integration-specs.md section
 * 2, Media storage). A put's key is built here from the tenant scope; a read's path is checked against it, character
 * for character, before the bucket is called. Storage's own policies do not apply to the worker's S3 keys, so this is
 * the only thing keeping a tenant's files from another's: the bucket adapter never sees a key that did not pass here.
 *
 * <p>The checks come first, in this order: a tenant scope ({@link TenantScope#require}), the system actor, then the path.
 * A refused path throws {@link MediaPathRefusedException} with a reason that never holds the path.
 */
final class TenantMediaStore implements MediaStore {

    /** A stored path: a tenant's ID as {@link UUID#toString} writes it, a folder and a name, nothing else. */
    private static final Pattern PATH =
            Pattern.compile("([0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12})/(" + FOLDER.pattern()
                    + ")/(" + NAME.pattern() + ")");

    /** A content type's base, as stored: {@code type/subtype}, lowercase, no parameters. */
    static final Pattern CONTENT_TYPE = Pattern.compile("[a-z0-9][a-z0-9.+-]{0,63}/[a-z0-9][a-z0-9.+-]{0,127}");

    private final ObjectStore objects;

    TenantMediaStore(ObjectStore objects) {
        this.objects = Objects.requireNonNull(objects, "objects");
    }

    @Override
    public Put put(String folder, String name, byte[] bytes, String contentType) {
        UUID tenant = systemTenant();
        if (folder == null || !FOLDER.matcher(folder).matches()) {
            throw new MediaPathRefusedException("A folder is a fixed code");
        }
        if (name == null || !NAME.matcher(name).matches()) {
            throw new MediaPathRefusedException("A file's name is a plain name and an extension");
        }
        Objects.requireNonNull(bytes, "bytes");
        if (bytes.length == 0) throw new IllegalArgumentException("An empty file is not stored");
        if (contentType == null || !CONTENT_TYPE.matcher(contentType).matches()) {
            throw new IllegalArgumentException("A content type is a type's base, in lower case");
        }
        String key = tenant + "/" + folder + "/" + name;
        return switch (objects.put(key, bytes, contentType)) {
            case Stored stored -> new Stored(key);
            case Failed failed -> failed;
        };
    }

    @Override
    public Read read(String path) {
        UUID tenant = systemTenant();
        if (path == null) throw new MediaPathRefusedException("No path");
        Matcher matcher = PATH.matcher(path);
        if (!matcher.matches()) throw new MediaPathRefusedException("Not a stored file's path");
        if (!matcher.group(1).equals(tenant.toString())) {
            throw new MediaPathRefusedException("A path outside the current tenant's folder");
        }
        return objects.get(path);
    }

    private static UUID systemTenant() {
        TenantContext context = TenantScope.require();
        if (!context.isSystem()) throw new IllegalStateException("Only the system actor reaches stored files");
        return context.tenantId();
    }
}
