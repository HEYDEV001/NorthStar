package com.northstar.tenancy.internal;

import com.northstar.tenancy.QuietHours;
import com.northstar.tenancy.TenantScope;
import com.northstar.tenancy.TenantSettings;
import java.sql.Array;
import java.sql.SQLException;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * {@link TenantSettings}. Native SQL with the tenant bound from the scope (RLS shows each tenant only its own row).
 * MANDATORY: it reads inside the caller's transaction, such as the inbound job's (step 2.5).
 */
@Service
@Transactional(propagation = Propagation.MANDATORY)
class TenantSettingsService implements TenantSettings {

    private static final String OPT_OUT_KEYWORDS = "select opt_out_keywords from northstar.tenants where id = ?";
    private static final String TIMEZONE = "select timezone from northstar.tenants where id = ?";
    private static final String APPROVAL_MODE = "select approval_mode from northstar.tenants where id = ?";

    private static final String VOICE = "select name, brand_tone, locale from northstar.tenants where id = ?";

    private static final String LOCALE = "select locale from northstar.tenants where id = ?";

    // tenants_quiet_hours_shape: null, or a start and an end in HH:MM.
    private static final String QUIET_HOURS =
            "select quiet_hours ->> 'start' as start, quiet_hours ->> 'end' as \"end\" from northstar.tenants where id = ?";

    private final JdbcClient jdbc;

    TenantSettingsService(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public List<String> optOutKeywords() {
        return jdbc.sql(OPT_OUT_KEYWORDS)
                .param(TenantScope.require().tenantId())
                .query((row, index) -> keywords(row.getArray(1)))
                .optional()
                .orElse(List.of());
    }

    @Override
    public ZoneId timezone() {
        String zone = jdbc.sql(TIMEZONE)
                .param(TenantScope.require().tenantId())
                .query(String.class)
                .optional()
                .orElseThrow(() -> new IllegalStateException("The tenant of the scope has no row"));
        return ZoneId.of(zone);
    }

    @Override
    public QuietHours quietHours() {
        return jdbc.sql(QUIET_HOURS)
                .param(TenantScope.require().tenantId())
                .query((row, index) -> {
                    String start = row.getString("start");
                    String end = row.getString("end");
                    if (start == null || end == null) return QuietHours.DEFAULT;
                    return new QuietHours(LocalTime.parse(start), LocalTime.parse(end));
                })
                .optional()
                .orElseThrow(() -> new IllegalStateException("The tenant of the scope has no row"));
    }

    @Override
    public boolean approvalMode() {
        return jdbc.sql(APPROVAL_MODE)
                .param(TenantScope.require().tenantId())
                .query(Boolean.class)
                .optional()
                .orElseThrow(() -> new IllegalStateException("The tenant of the scope has no row"));
    }

    @Override
    public BusinessVoice voice() {
        return jdbc.sql(VOICE)
                .param(TenantScope.require().tenantId())
                .query((row, index) ->
                        new BusinessVoice(row.getString("name"), row.getString("brand_tone"), row.getString("locale")))
                .optional()
                .orElseThrow(() -> new IllegalStateException("The tenant of the scope has no row"));
    }

    @Override
    public String locale() {
        return jdbc.sql(LOCALE)
                .param(TenantScope.require().tenantId())
                .query((row, index) -> Optional.ofNullable(row.getString("locale")))
                .optional()
                .orElseThrow(() -> new IllegalStateException("The tenant of the scope has no row"))
                .orElse(null);
    }

    private static List<String> keywords(Array array) throws SQLException {
        if (array == null) return List.of();
        return List.copyOf(Arrays.asList((String[]) array.getArray()));
    }
}
