package com.northstar.integrations.internal;

import com.northstar.contacts.TemplateNames;
import com.northstar.workflow.MessageTemplateNames;
import java.util.Set;
import java.util.stream.Collectors;
import org.springframework.stereotype.Component;

/**
 * Workflow's {@link MessageTemplateNames} port (step 3.5b), answered by the contacts module's templates. It lives here
 * because integrations is the module above both (ModuleDependencyTests).
 */
@Component
class MessageTemplateNamesAdapter implements MessageTemplateNames {

    private final TemplateNames templates;

    MessageTemplateNamesAdapter(TemplateNames templates) {
        this.templates = templates;
    }

    @Override
    public Set<Name> available() {
        return templates.available().stream()
                .map(template -> new Name(template.name(), template.language()))
                .collect(Collectors.toUnmodifiableSet());
    }
}
