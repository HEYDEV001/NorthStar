package com.northstar.scheduling.internal;

import com.northstar.scheduling.internal.StaffLeave.LeaveView;
import com.northstar.scheduling.internal.StaffLeave.Written;
import com.northstar.tenancy.IdempotencyKeyHeader;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.util.List;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Members' leave (step 6.1b; workflow-spec.md section 5, Skills, leave and working hours). Every member lists their own
 * at {@code /me/leave}; only admins list everyone's, mark a member on leave or cancel a leave (403 {@code admin_only}
 * for staff, before the key). A membership that is not an active member of the business, and another business's leave,
 * is a 404 (P9). Both writes need an {@value IdempotencyKeyHeader#NAME} header (P21). {@code from} is a date in the
 * business's timezone, today when absent: a list holds the leave ending on or after it, cancelled included.
 */
@RestController
class StaffLeaveController {

    /** <pre>{"startsOn": "2027-01-10", "endsOn": "2027-01-12", "reason": "..."}</pre> The reason is optional. */
    record CreateLeaveRequest(
            @NotNull @Size(max = 10) String startsOn,
            @NotNull @Size(max = 10) String endsOn,

            @Size(max = 2 * StaffLeave.MAX_REASON) @Pattern(regexp = "[^\\x00]*")
            String reason) {

        @Override
        public String toString() {
            return "CreateLeaveRequest[startsOn=" + startsOn + ", endsOn=" + endsOn + "]";
        }
    }

    record LeaveList(List<LeaveView> items) {}

    private final StaffLeave leave;

    StaffLeaveController(StaffLeave leave) {
        this.leave = leave;
    }

    @GetMapping("/me/leave")
    LeaveList own(@RequestParam(required = false) @Size(min = 1, max = 10) String from) {
        return new LeaveList(leave.own(from));
    }

    @GetMapping("/staff-leave")
    LeaveList all(
            @RequestParam(required = false) UUID membershipId,
            @RequestParam(required = false) @Size(min = 1, max = 10) String from) {
        return new LeaveList(leave.all(membershipId, from));
    }

    /** 201 the new leave; 200 the same leave when the same request comes again. */
    @PostMapping("/members/{membershipId}/leave")
    ResponseEntity<LeaveView> create(
            @PathVariable UUID membershipId,
            @RequestHeader(name = IdempotencyKeyHeader.NAME, required = false) String idempotencyKey,
            @Valid @RequestBody CreateLeaveRequest request) {
        StaffSkills.requireAdmin();
        String key = IdempotencyKeyHeader.require(idempotencyKey, "Marking a member on leave");
        Written written = leave.create(membershipId, request.startsOn(), request.endsOn(), request.reason(), key);
        return ResponseEntity.status(written.first() ? HttpStatus.CREATED : HttpStatus.OK)
                .body(written.leave());
    }

    @PostMapping("/staff-leave/{leaveId}/cancel")
    LeaveView cancel(
            @PathVariable UUID leaveId,
            @RequestHeader(name = IdempotencyKeyHeader.NAME, required = false) String idempotencyKey) {
        StaffSkills.requireAdmin();
        String key = IdempotencyKeyHeader.require(idempotencyKey, "Cancelling a leave");
        return leave.cancel(leaveId, key);
    }
}
