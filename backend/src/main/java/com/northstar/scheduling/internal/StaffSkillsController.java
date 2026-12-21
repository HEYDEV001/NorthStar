package com.northstar.scheduling.internal;

import com.northstar.scheduling.internal.StaffSkills.SkillsView;
import com.northstar.tenancy.IdempotencyKeyHeader;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.util.List;
import java.util.UUID;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

/**
 * Members' skills (step 6.1b; workflow-spec.md section 5, Skills, leave and working hours). Every member reads their own
 * at {@code /me/skills}; only admins read or set another's (403 {@code admin_only} for staff, before the key), and a
 * membership that is not an active member of the business is a 404 (P9). Setting them needs an
 * {@value IdempotencyKeyHeader#NAME} header (P21) and answers 200 with the list as it is after the request.
 */
@RestController
class StaffSkillsController {

    /** <pre>{"skills": ["Drone", "Editing"]}</pre> The whole list, as it is to be; empty removes every skill. */
    record SetSkillsRequest(
            @NotNull @Size(max = 2 * StaffSkills.MAX_SKILLS) List<@Size(max = 200) String> skills) {

        @Override
        public String toString() {
            return "SetSkillsRequest[]";
        }
    }

    private final StaffSkills skills;

    StaffSkillsController(StaffSkills skills) {
        this.skills = skills;
    }

    @GetMapping("/me/skills")
    SkillsView own() {
        return skills.own();
    }

    @GetMapping("/members/{membershipId}/skills")
    SkillsView of(@PathVariable UUID membershipId) {
        return skills.of(membershipId);
    }

    @PutMapping("/members/{membershipId}/skills")
    SkillsView set(
            @PathVariable UUID membershipId,
            @RequestHeader(name = IdempotencyKeyHeader.NAME, required = false) String idempotencyKey,
            @Valid @RequestBody SetSkillsRequest request) {
        StaffSkills.requireAdmin();
        String key = IdempotencyKeyHeader.require(idempotencyKey, "Setting a member's skills");
        return skills.set(membershipId, request.skills(), key);
    }
}
