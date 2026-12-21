package com.northstar.integrations.internal;

import com.northstar.integrations.internal.GoogleConnect.AttemptView;
import com.northstar.integrations.internal.GoogleConnect.CompletedView;
import com.northstar.integrations.internal.GoogleConnect.ConnectionView;
import com.northstar.integrations.internal.GoogleConnect.StartView;
import com.northstar.integrations.internal.GoogleConnect.Target;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/**
 * Connecting a Google calendar (step 6.2a; integration-specs.md section 4). {@code /me} is the signed-in member's own
 * calendar, {@code /business} the business's (admins only: 403 {@code admin_only}). Starting answers 201 with Google's
 * URL; completing takes the state and the code the frontend received at the configured redirect URL, and answers 202,
 * as the worker exchanges the code. Without Google configured, starting and completing answer 503 {@code
 * google_not_configured}.
 */
@RestController
class GoogleConnectController {

    /**
     * <pre>{"state": "...", "code": "..."}</pre>
     *
     * The state as Northstar made it (43 base64url characters) and the code as Google sent it (printable, no spaces).
     * Neither is ever printed: a validation error names the field, never its value.
     */
    record CompleteRequest(
            @NotNull @Pattern(regexp = "[A-Za-z0-9_-]{43}") String state,

            @NotNull @Size(min = 1, max = 2048) @Pattern(regexp = "[\\x21-\\x7e]+")
            String code) {

        @Override
        public String toString() {
            return "CompleteRequest[redacted]";
        }
    }

    private final GoogleConnect connect;

    GoogleConnectController(GoogleConnect connect) {
        this.connect = connect;
    }

    @PostMapping("/calendar-connections/me/connect")
    ResponseEntity<StartView> startOwn() {
        return ResponseEntity.status(HttpStatus.CREATED).body(connect.start(Target.MEMBER));
    }

    @PostMapping("/calendar-connections/business/connect")
    ResponseEntity<StartView> startBusiness() {
        return ResponseEntity.status(HttpStatus.CREATED).body(connect.start(Target.BUSINESS));
    }

    @PostMapping("/calendar-connections/connect/complete")
    ResponseEntity<CompletedView> complete(@Valid @RequestBody CompleteRequest request) {
        return ResponseEntity.status(HttpStatus.ACCEPTED).body(connect.complete(request.state(), request.code()));
    }

    @GetMapping("/calendar-connections/connect-attempts/{attemptId}")
    AttemptView attempt(@PathVariable UUID attemptId) {
        return connect.attempt(attemptId);
    }

    @GetMapping("/calendar-connections/me")
    ConnectionView own() {
        return connect.connection(Target.MEMBER);
    }

    @GetMapping("/calendar-connections/business")
    ConnectionView business() {
        return connect.connection(Target.BUSINESS);
    }
}
