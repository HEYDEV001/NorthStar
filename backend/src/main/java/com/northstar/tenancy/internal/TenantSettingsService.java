package com.northstar.tenancy.internal;

import com.northstar.tenancy.QuietHours;
import com.northstar.tenancy.TenantScope;
import com.northstar.tenancy.TenantSettings;
import com.northstar.tenancy.WorkingHours;
import java.sql.Array;
import java.sql.SQLException;
import java.time.DayOfWeek;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.EnumMap;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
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

    private static final String VOICE =
            "select name, brand_tone, locale, reply_in_client_language from northstar.tenants where id = ?";

    // tenants_quiet_hours_shape: null, or a start and an end in HH:MM.
    private static final String QUIET_HOURS =
            "select quiet_hours ->> 'start' as start, quiet_hours ->> 'end' as \"end\" from northstar.tenants where id = ?";

    private static final String WORKING_HOURS_SET =
            "select working_hours is not null from northstar.tenants where id = ?";

    // tenants_working_hours_valid: every day present, its ranges in order. A closed day has no rows here.
    private static final String WORKING_HOURS = """
            select d.key as day, r.value ->> 'start' as start, r.value ->> 'end' as "end"
            from northstar.tenants t
            cross join lateral pg_catalog.jsonb_each(t.working_hours) d
            cross join lateral pg_catalog.jsonb_array_elements(d.value) with ordinality r
            where t.id = ?
            order by d.key, r.ordinality""";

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
    public WorkingHours workingHours() {
        UUID tenant = TenantScope.require().tenantId();
        boolean set = jdbc.sql(WORKING_HOURS_SET)
                .param(tenant)
                .query(Boolean.class)
                .optional()
                .orElseThrow(() -> new IllegalStateException("The tenant of the scope has no row"));
        if (!set) return WorkingHours.DEFAULT;
        EnumMap<DayOfWeek, List<WorkingHours.Range>> days = new EnumMap<>(DayOfWeek.class);
        for (DayOfWeek day : DayOfWeek.values()) days.put(day, new ArrayList<>());
        jdbc.sql(WORKING_HOURS)
                .param(tenant)
                .query((row, index) -> days.get(
                                DayOfWeek.valueOf(row.getString("day").toUpperCase(Locale.ROOT)))
                        .add(WorkingHours.Range.of(row.getString("start"), row.getString("end"))))
                .list();
        return new WorkingHours(days);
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
                .query((row, index) -> new BusinessVoice(
                        row.getString("name"),
                        row.getString("brand_tone"),
                        row.getString("locale"),
                        row.getBoolean("reply_in_client_language")))
                .optional()
                .orElseThrow(() -> new IllegalStateException("The tenant of the scope has no row"));
    }

    private static List<String> keywords(Array array) throws SQLException {
        if (array == null) return List.of();
        return List.copyOf(Arrays.asList((String[]) array.getArray()));
    }
}
