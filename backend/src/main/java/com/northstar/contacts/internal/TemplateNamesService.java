package com.northstar.contacts.internal;

import com.northstar.contacts.TemplateNames;
import com.northstar.contacts.TemplateParameters;
import com.northstar.tenancy.Role;
import com.northstar.tenancy.TenantContext;
import com.northstar.tenancy.TenantScope;
import java.util.HashSet;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.json.JsonMapper;

/**
 * {@link TemplateNames} (step 3.5b). Native SQL with bind parameters and an explicit tenant filter on top of RLS (D7),
 * joining the caller's transaction (MANDATORY). Plain reads with no lock: a send reads its template's status again when
 * it runs (W34), and a template's body does not change between this check and the queueing in the engine's transaction
 * unless Meta changes it in that moment, when queueing refuses the values as it always has.
 *
 * <p>Nothing here throws for a business's mistake: a value problem is an answer, because an exception thrown inside the
 * engine's transaction would roll it back.
 */
@Service
@Transactional(propagation = Propagation.MANDATORY)
class TemplateNamesService implements TemplateNames {

    private static final String AVAILABLE = """
            select name, language from northstar.message_templates
            where tenant_id = ? and status <> 'deleted'""";

    private static final String FOR_SEND = """
            select id, body, variables::text as variables from northstar.message_templates
            where tenant_id = ? and name = ? and language = ? and status <> 'deleted'""";

    private record Found(UUID id, String body, String variables) {}

    private final JdbcClient jdbc;
    private final JsonMapper json;

    TemplateNamesService(JdbcClient jdbc, JsonMapper json) {
        this.jdbc = jdbc;
        this.json = json;
    }

    @Override
    public Set<Name> available() {
        TenantContext context = TenantScope.require();
        if (!context.isSystem() && context.role() != Role.ADMIN) {
            throw new IllegalStateException("A workflow's templates are checked by admins and the system actor");
        }
        Set<Name> names = new HashSet<>();
        jdbc.sql(AVAILABLE).param(context.tenantId()).query(row -> {
            names.add(new Name(row.getString("name"), row.getString("language")));
        });
        return Set.copyOf(names);
    }

    @Override
    public ForSend forSend(Name name, TemplateParameters values) {
        Objects.requireNonNull(name, "name");
        Objects.requireNonNull(values, "values");
        TenantContext context = TenantScope.require();
        // The engine's, or since step 3.8b an admin's or a staff member's Retry of a step's send.
        if (!context.isSystem() && context.role() != Role.ADMIN && context.role() != Role.STAFF) {
            throw new IllegalStateException("A step's message is queued by the system actor, admins and staff");
        }
        Found found = jdbc.sql(FOR_SEND)
                .param(context.tenantId())
                .param(name.name())
                .param(name.language())
                .query((row, n) ->
                        new Found(row.getObject("id", UUID.class), row.getString("body"), row.getString("variables")))
                .optional()
                .orElse(null);
        if (found == null) return new Refused(MESSAGE_TEMPLATE_UNKNOWN);
        try {
            OutboundMessagesService.parametersJson(values, json);
        } catch (IllegalArgumentException tooLarge) {
            return new Refused(TEMPLATE_VALUES_TOO_LARGE);
        }
        try {
            TemplateText.render(found.body(), found.variables(), values, json);
        } catch (IllegalArgumentException mismatch) {
            return new Refused(TEMPLATE_VALUES_MISMATCH);
        }
        return new Usable(found.id());
    }
}
