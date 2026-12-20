package com.northstar.storage.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.northstar.jobs.SystemScope;
import com.northstar.storage.MediaPathRefusedException;
import com.northstar.storage.MediaStore;
import com.northstar.tenancy.MissingTenantContextException;
import com.northstar.tenancy.Role;
import com.northstar.tenancy.TenantContext;
import com.northstar.tenancy.TenantScope;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/**
 * The tenant's part of the bucket (step 4.5a; integration-specs.md section 2, Media storage): {@link TenantMediaStore}
 * builds every key from the tenant scope and refuses any path outside the current tenant's folder, another tenant's
 * above all, before the bucket is called, whatever the caller tries (P9). Storage's own policies do not apply to the
 * worker's S3 keys, so these checks are the only ones.
 */
class TenantMediaStoreTests {

    private static final byte[] FILE = {(byte) 0xFF, (byte) 0xD8, (byte) 0xFF, 1, 2, 3};

    private final FakeObjectStore bucket = new FakeObjectStore();
    private final MediaStore store = new TenantMediaStore(bucket);
    private final UUID tenantA = UUID.randomUUID();
    private final UUID tenantB = UUID.randomUUID();

    @Test
    void P9_aPutsKeyIsTheCurrentTenantsFolderAndAReadOfItsOwnPathFindsTheFile() {
        String name = UUID.randomUUID() + ".jpg";

        MediaStore.Put put = SystemScope.call(tenantA, () -> store.put("media", name, FILE, "image/jpeg"));

        String path = tenantA + "/media/" + name;
        assertThat(put).isInstanceOf(MediaStore.Stored.class);
        assertThat(((MediaStore.Stored) put).path()).isEqualTo(path);
        assertThat(put.toString()).as("no path in toString").doesNotContain(name);
        assertThat(bucket.object(path)).hasValueSatisfying(object -> {
            assertThat(object.bytes()).isEqualTo(FILE);
            assertThat(object.contentType()).isEqualTo("image/jpeg");
        });
        assertThat(bucket.calls()).containsExactly(new FakeObjectStore.Call("put", path, tenantA));

        MediaStore.Read read = SystemScope.call(tenantA, () -> store.read(path));
        assertThat(read)
                .isInstanceOfSatisfying(
                        MediaStore.Found.class,
                        found -> assertThat(found.bytes()).isEqualTo(FILE));
    }

    @Test
    void P9_anotherTenantsPathIsRefusedBeforeTheBucketIsCalledEvenWhenTheFileExists() {
        String name = UUID.randomUUID() + ".jpg";
        String pathOfB = ((MediaStore.Stored)
                        SystemScope.call(tenantB, () -> store.put("media", name, FILE, "image/jpeg")))
                .path();
        int callsBefore = bucket.calls().size();

        // Tenant A's worker asks for tenant B's file by its exact stored path.
        assertThatThrownBy(() -> SystemScope.call(tenantA, () -> store.read(pathOfB)))
                .isInstanceOf(MediaPathRefusedException.class)
                .hasMessage("A path outside the current tenant's folder")
                .satisfies(refused -> assertThat(refused.getMessage()).doesNotContain(tenantB.toString(), name));
        assertThat(bucket.calls()).as("the bucket is never called").hasSize(callsBefore);

        // Tenant B reads its own file.
        assertThat(SystemScope.call(tenantB, () -> store.read(pathOfB))).isInstanceOf(MediaStore.Found.class);
    }

    @Test
    void P9_noPathThatTriesToLeaveTheTenantsFolderReachesTheBucket() {
        String a = tenantA.toString();
        String b = tenantB.toString();
        String file = UUID.randomUUID() + ".jpg";
        List<String> tries = List.of(
                b + "/media/" + file, // another tenant's
                a.toUpperCase() + "/media/" + file, // the same ID in another form
                a + "/../" + b + "/media/" + file, // climbing out
                a + "/media/../../" + b + "/media/" + file,
                a + "/media/%2e%2e/" + file, // an encoded climb
                a + "/media/..%2f" + file,
                a + "/" + file, // no folder
                a + "/media/sub/" + file, // a deeper folder
                "/" + a + "/media/" + file, // absolute
                a + "x/media/" + file, // the tenant's ID as a prefix of another name
                a.substring(0, 35) + "/media/" + file,
                a + "/media/" + file + "/", // a trailing slash
                a + "/Media/" + file, // a folder not of its form
                a + "/media/.hidden.jpg",
                a + "/media/" + file + "\n" + b + "/media/" + file, // a second line
                a + "\\media\\" + file,
                a + "/media/" + file + "?x=1",
                "",
                " " + a + "/media/" + file);

        for (String path : tries) {
            assertThatThrownBy(() -> SystemScope.call(tenantA, () -> store.read(path)))
                    .as(path)
                    .isInstanceOf(MediaPathRefusedException.class)
                    .satisfies(refused -> assertThat(refused.getMessage()).doesNotContain(file));
        }
        assertThatThrownBy(() -> SystemScope.call(tenantA, () -> store.read(null)))
                .isInstanceOf(MediaPathRefusedException.class);
        assertThat(bucket.calls()).as("none of them reached the bucket").isEmpty();
    }

    @Test
    void P9_aPutCannotNameATenantOrClimbOutThroughItsFolderOrName() {
        String b = tenantB.toString();
        for (String[] attempt : new String[][] {
            {b + "/media", "x.jpg"},
            {"../" + b, "x.jpg"},
            {"media/../" + b, "x.jpg"},
            {"media", "../" + b + "/media/x.jpg"},
            {"media", b + "/x.jpg"},
            {"media", "x"},
            {"media", ".jpg"},
            {"media", "X.JPG"},
            {"Media", "x.jpg"},
            {"", "x.jpg"},
            {"media", ""},
            {null, "x.jpg"},
            {"media", null}
        }) {
            assertThatThrownBy(() ->
                            SystemScope.call(tenantA, () -> store.put(attempt[0], attempt[1], FILE, "image/jpeg")))
                    .as(attempt[0] + " | " + attempt[1])
                    .isInstanceOf(MediaPathRefusedException.class);
        }
        assertThat(bucket.calls()).isEmpty();
    }

    @Test
    void aPutNeedsBytesAndAPlainContentType() {
        for (String type : new String[] {null, "", "image/jpeg; charset=x", "IMAGE/JPEG", "image", "image/jpeg\nx"}) {
            assertThatThrownBy(() -> SystemScope.call(tenantA, () -> store.put("media", "x.jpg", FILE, type)))
                    .as(String.valueOf(type))
                    .isInstanceOf(IllegalArgumentException.class);
        }
        assertThatThrownBy(
                        () -> SystemScope.call(tenantA, () -> store.put("media", "x.jpg", new byte[0], "image/jpeg")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(bucket.calls()).isEmpty();
    }

    @Test
    void P10_withoutATenantScopeNothingIsStoredOrRead() {
        String path = tenantA + "/media/" + UUID.randomUUID() + ".jpg";
        assertThatThrownBy(() -> store.put("media", "x.jpg", FILE, "image/jpeg"))
                .isInstanceOf(MissingTenantContextException.class);
        assertThatThrownBy(() -> store.read(path)).isInstanceOf(MissingTenantContextException.class);
        assertThat(bucket.calls()).isEmpty();
    }

    @Test
    void onlyTheSystemActorStoresOrReadsFiles() {
        String path = tenantA + "/media/" + UUID.randomUUID() + ".jpg";
        for (Role role : new Role[] {Role.ADMIN, Role.STAFF}) {
            TenantContext member = new TenantContext(tenantA, UUID.randomUUID(), role);
            assertThatThrownBy(() -> TenantScope.call(member, () -> store.put("media", "x.jpg", FILE, "image/jpeg")))
                    .as(role.name())
                    .isInstanceOf(IllegalStateException.class);
            assertThatThrownBy(() -> TenantScope.call(member, () -> store.read(path)))
                    .as(role.name())
                    .isInstanceOf(IllegalStateException.class);
        }
        assertThat(bucket.calls()).isEmpty();
    }

    @Test
    void theBucketsFailuresComeBackAsTheyAre() {
        String name = UUID.randomUUID() + ".jpg";
        String path = tenantA + "/media/" + name;
        bucket.fail(path, new MediaStore.Failed(true, "media_store_http_503"));

        assertThat(SystemScope.call(tenantA, () -> store.put("media", name, FILE, "image/jpeg")))
                .isEqualTo(new MediaStore.Failed(true, "media_store_http_503"));
        assertThat(SystemScope.call(tenantA, () -> store.read(path)))
                .isEqualTo(new MediaStore.Failed(false, ObjectStore.NOT_FOUND));
    }

    @Test
    void withNoStoreConfiguredEveryCallFailsPermanentlyAndVisibly() {
        MediaStore none = new TenantMediaStore(new NoObjectStore());
        String path = tenantA + "/media/" + UUID.randomUUID() + ".jpg";

        assertThat(SystemScope.call(tenantA, () -> none.put("media", "x.jpg", FILE, "image/jpeg")))
                .isEqualTo(new MediaStore.Failed(false, "media_store_not_configured"));
        assertThat(SystemScope.call(tenantA, () -> none.read(path)))
                .isEqualTo(new MediaStore.Failed(false, "media_store_not_configured"));
        // The tenant check still comes first.
        assertThatThrownBy(() -> SystemScope.call(tenantA, () -> none.read(tenantB + "/media/x.jpg")))
                .isInstanceOf(MediaPathRefusedException.class);
    }
}
