package com.northstar.scheduling.internal;

import com.northstar.api.BadRequestException;
import com.northstar.api.ForbiddenException;
import com.northstar.api.NotFoundException;
import com.northstar.api.UnprocessableException;
import com.northstar.tenancy.AuditTrail;
import com.northstar.tenancy.RequestKeys;
import com.northstar.tenancy.Role;
import com.northstar.tenancy.TenantDirectory;
import com.northstar.tenancy.TenantScope;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * A member's skills ({@code staff_skills}, step 6.1b; workflow-spec.md section 5, Skills, leave and working hours): what
 * assignment matches a seat's skill against. Admins read and set any active member's; every member reads their own.
 * A skill is free text of 1 to {@value #MAX_LENGTH} characters, kept as typed after trimming, compared ignoring case;
 * a member has at most {@value #MAX_SKILLS}. Setting them replaces the whole list, with the request's Idempotency-Key
 * (P21), under a lock per member, and audits {@code member.skills_changed} when the list changed.
 *
 * <p>A membership that is not an active member of this business (missing, another business's, invited or deactivated)
 * is the same 404 (P9). Native SQL with bind parameters and an explicit tenant filter on top of RLS (D7). Logs carry
 * IDs only, never a skill.
 */
@Service
class StaffSkills {

    private static final Logger log = LoggerFactory.getLogger(StaffSkills.class);

    static final int MAX_SKILLS = 20;
    static final int MAX_LENGTH = 50;
    static final String AUDIT = "member.skills_changed";

    private static final Pattern CONTROL = Pattern.compile("\\p{Cntrl}");

    private static final String LOCK = """
            select pg_catalog.pg_advisory_xact_lock(
              pg_catalog.hashtext('northstar.staff_skills'), pg_catalog.hashtext(cast(? as text)))""";

    private static final String READ = """
            select id, skill from northstar.staff_skills
            where tenant_id = ? and membership_id = ?
            order by lower(skill), skill""";

    private static final String INSERT = """
            insert into northstar.staff_skills (tenant_id, membership_id, skill) values (?, ?, ?)""";

    private static final String DELETE = "delete from northstar.staff_skills where tenant_id = ? and id = ?";

    /** A member's skills as the API answers them, ordered ignoring case. */
    record SkillsView(UUID membershipId, List<String> skills) {}

    private record Row(UUID id, String skill) {}

    private final JdbcClient jdbc;
    private final TenantDirectory directory;
    private final RequestKeys requestKeys;
    private final AuditTrail audit;
    private final TransactionTemplate transactions;

    StaffSkills(
            JdbcClient jdbc,
            TenantDirectory directory,
            RequestKeys requestKeys,
            AuditTrail audit,
            PlatformTransactionManager transactionManager) {
        this.jdbc = jdbc;
        this.directory = directory;
        this.requestKeys = requestKeys;
        this.audit = audit;
        this.transactions = new TransactionTemplate(transactionManager);
    }

    static void requireAdmin() {
        if (TenantScope.require().role() != Role.ADMIN) {
            throw new ForbiddenException("admin_only", "Only an admin can do this");
        }
    }

    /** The caller's own skills. */
    SkillsView own() {
        TenantScope.require();
        UUID member = directory
                .currentMembershipId()
                .orElseThrow(() -> new ForbiddenException("no_active_membership", "This account has no membership"));
        return transactions.execute(status -> view(member));
    }

    /** A member's skills, for an admin. */
    SkillsView of(UUID member) {
        requireAdmin();
        return transactions.execute(status -> {
            requireActive(member);
            return view(member);
        });
    }

    /**
     * Replaces the member's skills with these (null or blank ones, duplicates ignoring case, or more than
     * {@value #MAX_SKILLS} are a 400 {@code validation_failed}).
     */
    SkillsView set(UUID member, List<String> requested, String idempotencyKey) {
        requireAdmin();
        List<String> skills = checked(requested);
        List<String> sorted = new ArrayList<>(skills);
        sorted.sort(String.CASE_INSENSITIVE_ORDER.thenComparing(String::compareTo));
        List<String> fields = new ArrayList<>();
        fields.add(member.toString());
        fields.addAll(sorted);
        String hash = RequestHashes.of(RequestKeys.MEMBER_SKILLS_SET, fields.toArray(String[]::new));
        return transactions.execute(status -> {
            switch (requestKeys.claim(RequestKeys.MEMBER_SKILLS_SET, idempotencyKey, hash, member)) {
                case RequestKeys.Reused reused ->
                    throw new UnprocessableException(
                            "idempotency_key_reused", "This Idempotency-Key was already used for a different request");
                case RequestKeys.Repeat repeat -> log.info("member.skills_set_repeated membership_id={}", member);
                case RequestKeys.Claimed claimed -> replace(member, skills);
            }
            return view(member);
        });
    }

    private void replace(UUID member, List<String> skills) {
        requireActive(member);
        UUID tenant = tenant();
        jdbc.sql(LOCK).param(member).query((rs, row) -> true).single();
        List<Row> current = rows(member);
        Set<String> wanted = new HashSet<>(skills);
        Set<String> kept = new HashSet<>();
        int changes = 0;
        for (Row row : current) {
            if (wanted.contains(row.skill())) {
                kept.add(row.skill());
            } else {
                jdbc.sql(DELETE).param(tenant).param(row.id()).update();
                changes++;
            }
        }
        for (String skill : skills) {
            if (kept.contains(skill)) continue;
            jdbc.sql(INSERT).param(tenant).param(member).param(skill).update();
            changes++;
        }
        if (changes == 0) return;
        audit.record(AUDIT, "memberships", member);
        log.info("member.skills_changed membership_id={} count={}", member, skills.size());
    }

    private void requireActive(UUID member) {
        if (!directory.lockActiveMembership(member)) throw new NotFoundException("membership", member);
    }

    private SkillsView view(UUID member) {
        return new SkillsView(member, rows(member).stream().map(Row::skill).toList());
    }

    private List<Row> rows(UUID member) {
        return jdbc.sql(READ)
                .param(tenant())
                .param(member)
                .query((rs, row) -> new Row(rs.getObject("id", UUID.class), rs.getString("skill")))
                .list();
    }

    /** The skills trimmed, each checked, in the order sent. */
    static List<String> checked(List<String> requested) {
        if (requested.size() > MAX_SKILLS) throw invalid("A member has at most " + MAX_SKILLS + " skills");
        List<String> skills = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (String each : requested) {
            if (each == null) throw invalid("A skill is text");
            String skill = each.strip();
            if (skill.isEmpty()) throw invalid("A skill has text");
            if (skill.codePointCount(0, skill.length()) > MAX_LENGTH) {
                throw invalid("A skill is at most " + MAX_LENGTH + " characters");
            }
            if (CONTROL.matcher(skill).find()) throw invalid("A skill has no control characters");
            if (!seen.add(skill.toLowerCase(Locale.ROOT))) {
                throw invalid("Each skill is named once, ignoring case");
            }
            skills.add(skill);
        }
        return skills;
    }

    private static BadRequestException invalid(String message) {
        return new BadRequestException("validation_failed", message);
    }

    private static UUID tenant() {
        return TenantScope.require().tenantId();
    }
}
