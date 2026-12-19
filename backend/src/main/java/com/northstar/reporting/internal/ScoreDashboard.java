package com.northstar.reporting.internal;

import com.northstar.api.BadRequestException;
import com.northstar.contacts.ContactMessages;
import com.northstar.reporting.internal.ScoreDashboardResponse.BandsResponse;
import com.northstar.reporting.internal.ScoreDashboardResponse.NotContactedResponse;
import com.northstar.reporting.internal.ScoreDashboardResponse.SourceResponse;
import com.northstar.tenancy.TenantSettings;
import com.northstar.workflow.LeadScoreReads;
import com.northstar.workflow.LeadScoreReads.HotLead;
import com.northstar.workflow.LeadScoreReads.Summary;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * The score dashboard (step 4.8, workflow-spec.md section 11, The score dashboard), read in one read-only transaction:
 * Postgres refuses any write in it. The range is in the business's timezone; the figures are those the caller's RLS lets
 * them see (a staff member: their assigned leads, P11), as nothing here names an assignee.
 */
@Service
class ScoreDashboard {

    /** The default range's length in days, today included. */
    static final int DEFAULT_DAYS = 30;

    /** The longest range, in days. */
    static final int MAX_DAYS = 366;

    /** How many of the Hot leads not contacted are named. */
    static final int NOT_CONTACTED_IDS = 50;

    private static final Pattern DATE = Pattern.compile("\\d{4}-\\d{2}-\\d{2}");

    private final LeadScoreReads leads;
    private final ContactMessages messages;
    private final TenantSettings settings;
    private final Clock clock;
    private final TransactionTemplate readOnly;

    @Autowired
    ScoreDashboard(
            LeadScoreReads leads,
            ContactMessages messages,
            TenantSettings settings,
            PlatformTransactionManager transactionManager) {
        this(leads, messages, settings, transactionManager, Clock.systemUTC());
    }

    /** With the clock today's date is read from: for tests. */
    ScoreDashboard(
            LeadScoreReads leads,
            ContactMessages messages,
            TenantSettings settings,
            PlatformTransactionManager transactionManager,
            Clock clock) {
        this.leads = leads;
        this.messages = messages;
        this.settings = settings;
        this.clock = clock;
        this.readOnly = new TransactionTemplate(transactionManager);
        this.readOnly.setReadOnly(true);
    }

    /**
     * The dashboard for the dates given ({@code yyyy-MM-dd}, either may be null for its default).
     *
     * @throws BadRequestException {@code validation_failed} for a date in another form or one that does not exist,
     *     {@code from} after {@code to}, or a range longer than {@value #MAX_DAYS} days
     */
    ScoreDashboardResponse read(String from, String to) {
        LocalDate fromDate = date(from, "from");
        LocalDate toDate = date(to, "to");
        return inReadOnly(() -> {
            ZoneId zone = settings.timezone();
            LocalDate last = toDate != null ? toDate : LocalDate.now(clock.withZone(zone));
            LocalDate first = fromDate != null ? fromDate : last.minusDays(DEFAULT_DAYS - 1);
            if (first.isAfter(last)) throw invalid("from is after to");
            if (ChronoUnit.DAYS.between(first, last) + 1 > MAX_DAYS)
                throw invalid("A range is at most " + MAX_DAYS + " days");
            Summary summary = leads.summary(
                    first.atStartOfDay(zone).toInstant(),
                    last.plusDays(1).atStartOfDay(zone).toInstant());
            List<UUID> notContacted = notContacted();
            return new ScoreDashboardResponse(
                    first.toString(),
                    last.toString(),
                    zone.getId(),
                    summary.leads(),
                    new BandsResponse(
                            summary.hot(), summary.warm(), summary.cold(), summary.junk(), summary.unscored()),
                    summary.sources().stream()
                            .map(source -> new SourceResponse(
                                    source.source(), source.leads(), source.scored(), source.averageScore()))
                            .toList(),
                    new NotContactedResponse(
                            notContacted.size(),
                            notContacted.subList(0, Math.min(NOT_CONTACTED_IDS, notContacted.size()))));
        });
    }

    /** Runs the work in this dashboard's read-only transaction. */
    <T> T inReadOnly(Supplier<T> work) {
        return readOnly.execute(status -> work.get());
    }

    /** The open Hot leads with no logged call and no member message in their conversation since they were created. */
    private List<UUID> notContacted() {
        List<HotLead> hot = leads.hotLeadsWithoutCall();
        Map<UUID, Instant> since = new LinkedHashMap<>();
        for (HotLead lead : hot) {
            if (lead.conversationId() != null)
                since.merge(lead.conversationId(), lead.createdAt(), (a, b) -> a.isAfter(b) ? a : b);
        }
        Set<UUID> written = messages.withMemberMessageSince(since);
        return hot.stream()
                .filter(lead -> lead.conversationId() == null || !written.contains(lead.conversationId()))
                .map(HotLead::leadId)
                .toList();
    }

    private static LocalDate date(String value, String name) {
        if (value == null) return null;
        if (!DATE.matcher(value).matches()) throw invalid(name + " is a date as yyyy-MM-dd");
        try {
            return LocalDate.parse(value);
        } catch (DateTimeParseException e) {
            throw invalid(name + " is not a date that exists");
        }
    }

    private static BadRequestException invalid(String message) {
        return new BadRequestException("validation_failed", message);
    }
}
