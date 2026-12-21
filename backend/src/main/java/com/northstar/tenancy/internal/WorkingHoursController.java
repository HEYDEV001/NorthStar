package com.northstar.tenancy.internal;

import com.northstar.tenancy.IdempotencyKeyHeader;
import com.northstar.tenancy.internal.WorkingHoursSetting.WorkingHoursResponse;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

/**
 * The business's working hours (step 6.1b; workflow-spec.md section 5), for admins only: staff get 403
 * {@code admin_only} before the key is looked at. Setting them needs an {@value IdempotencyKeyHeader#NAME} header (P21)
 * and answers 200 with the hours as they are after the request. The business is the caller's own: the request names
 * none.
 */
@RestController
class WorkingHoursController {

    /** <pre>{"days": {"monday": [{"start": "09:00", "end": "13:00"}, ...], ..., "sunday": []}}</pre> */
    record WorkingHoursRequest(@NotNull @Valid WorkingHoursBody days) {}

    private final WorkingHoursSetting setting;

    WorkingHoursController(WorkingHoursSetting setting) {
        this.setting = setting;
    }

    @GetMapping("/business/working-hours")
    WorkingHoursResponse get() {
        return setting.get();
    }

    @PutMapping("/business/working-hours")
    WorkingHoursResponse set(
            @RequestHeader(name = IdempotencyKeyHeader.NAME, required = false) String idempotencyKey,
            @Valid @RequestBody WorkingHoursRequest request) {
        WorkingHoursSetting.requireAdmin();
        return setting.set(request.days(), idempotencyKey);
    }
}
