/**
 * File storage (step 4.5a; data-model.md section 12, Storage; integration-specs.md section 2, Media storage): the one way
 * to the files Northstar keeps in Supabase Storage. Shared infrastructure, not a business module: it owns no tables and
 * depends only on tenancy's public API.
 *
 * <p>{@link com.northstar.storage.MediaStore} builds every path from the current tenant scope and refuses any path
 * outside the current tenant's folder ({@link com.northstar.storage.MediaPathRefusedException}), as Storage's own
 * policies do not apply to the worker's S3 keys. Its adapter, its configuration and the request signing are in
 * {@code internal}, which no other module may use.
 */
package com.northstar.storage;
