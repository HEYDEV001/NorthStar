package com.northstar.crm.internal;

import com.northstar.crm.internal.BusinessAutomation.AutomationResponse;
import com.northstar.tenancy.IdempotencyKeyHeader;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

/**
 * The business's automation switch, the per-business kill switch (step 3.8c, workflow-spec.md section 13; build-document
 * section 15). {@code GET} answers it for admins and staff: whether it is paused, since when and by whom (a membership
 * ID), and how many sends are held. Pause and resume are an admin's (403 {@code admin_only} for staff) and need an
 * {@value IdempotencyKeyHeader#NAME} header (P21): 200 with the switch as it is after the change; neither takes a body,
 * so the key sent again with the same operation is a repeat, which changes nothing again and answers with the switch as
 * it is then. Pausing a paused business, or resuming a running one, changes nothing.
 */
@RestController
class AutomationController {

    private final BusinessAutomation automation;

    AutomationController(BusinessAutomation automation) {
        this.automation = automation;
    }

    @GetMapping("/business/automation")
    AutomationResponse state() {
        return automation.state();
    }

    @PostMapping("/business/automation/pause")
    AutomationResponse pause(@RequestHeader(name = IdempotencyKeyHeader.NAME, required = false) String idempotencyKey) {
        return automation.pause(idempotencyKey);
    }

    @PostMapping("/business/automation/resume")
    AutomationResponse resume(
            @RequestHeader(name = IdempotencyKeyHeader.NAME, required = false) String idempotencyKey) {
        return automation.resume(idempotencyKey);
    }
}
