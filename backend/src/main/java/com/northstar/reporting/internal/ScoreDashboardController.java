package com.northstar.reporting.internal;

import jakarta.validation.constraints.Size;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * The lead score dashboard (step 4.8, build-document.md section 11, Lead score; workflow-spec.md section 11, The score
 * dashboard), for admins and staff: an admin's figures are the business's, a staff member's those of the leads assigned
 * to them (P11, by RLS). {@code from} and {@code to} are dates in the business's timezone, both included; the last
 * {@value ScoreDashboard#DEFAULT_DAYS} days by default. Read only.
 */
@RestController
class ScoreDashboardController {

    private final ScoreDashboard dashboard;

    ScoreDashboardController(ScoreDashboard dashboard) {
        this.dashboard = dashboard;
    }

    @GetMapping("/dashboards/lead-score")
    ScoreDashboardResponse leadScore(
            @RequestParam(required = false) @Size(min = 1, max = 10) String from,
            @RequestParam(required = false) @Size(min = 1, max = 10) String to) {
        return dashboard.read(from, to);
    }
}
