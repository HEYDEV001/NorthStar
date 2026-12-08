package com.northstar.crm.internal;

import com.northstar.api.ForbiddenException;
import com.northstar.api.UnprocessableException;
import com.northstar.crm.internal.NoteTaskResponses.TaskResponse;
import com.northstar.tenancy.IdempotencyKeyHeader;
import com.northstar.tenancy.RequestKeys;
import com.northstar.tenancy.Role;
import com.northstar.tenancy.TenantContext;
import com.northstar.tenancy.TenantDirectory;
import com.northstar.tenancy.TenantScope;
import com.northstar.workflow.LeadTasks;
import java.util.Objects;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * A member's tasks through the API (step 3.9b, workflow-spec.md section 3): {@link LeadTasks} with the request's
 * Idempotency-Key (P21). Opening one checks the body (400), then a staff member naming another owner (403
 * {@code owner_not_allowed}, before the key), then the key, then, in one transaction, the key claimed and the task; a
 * refusal rolls back, keeping no key. Opening answers 201 with the task; completing and cancelling 200. A repeat
 * answers 200 with the task as it is now (422 {@code idempotency_key_reused} when the caller can no longer see it), and
 * the same key with another request is 422 {@code idempotency_key_reused}.
 *
 * <p>Logs carry IDs and codes only, never the key or a title.
 */
@Service
class LeadTaskRequests {

    private static final Logger log = LoggerFactory.getLogger(LeadTaskRequests.class);

    private final RequestKeys requestKeys;
    private final LeadTasks tasks;
    private final TenantDirectory tenants;
    private final TransactionTemplate transactions;

    LeadTaskRequests(
            RequestKeys requestKeys,
            LeadTasks tasks,
            TenantDirectory tenants,
            PlatformTransactionManager transactionManager) {
        this.requestKeys = requestKeys;
        this.tasks = tasks;
        this.tenants = tenants;
        this.transactions = new TransactionTemplate(transactionManager);
    }

    /** The task, and whether this request opened it (false: a repeat). */
    record Opened(TaskResponse task, boolean created) {}

    Opened open(UUID leadId, CreateTaskRequest request, String idempotencyKey) {
        Objects.requireNonNull(leadId, "leadId");
        String title = request.checkedTitle();
        UUID owner = request.ownerMembershipId();
        TenantContext context = TenantScope.require();
        if (context.role() == Role.STAFF && owner != null && !owner.equals(me())) {
            log.info("task.open_refused id={} reason=owner_not_allowed", leadId);
            throw new ForbiddenException("owner_not_allowed", "A staff member opens tasks for themselves only");
        }
        String key = IdempotencyKeyHeader.require(idempotencyKey, "Opening a task");
        String hash = RequestHash.of(
                RequestKeys.TASK_CREATE,
                leadId.toString(),
                title,
                request.dueAt() == null ? null : request.dueAt().toString(),
                owner == null ? null : owner.toString());
        return transactions.execute(status -> {
            switch (requestKeys.claim(RequestKeys.TASK_CREATE, key, hash, UUID.randomUUID())) {
                case RequestKeys.Reused reused -> throw keyReused(leadId, "open");
                case RequestKeys.Repeat repeat -> {
                    log.info("task.open_repeated task_id={}", repeat.targetId());
                    return tasks.task(repeat.targetId())
                            .map(task -> new Opened(TaskResponse.of(task), false))
                            .orElseThrow(() -> keyReused(leadId, "open"));
                }
                case RequestKeys.Claimed claimed -> {
                    LeadTasks.Task task = tasks.open(leadId, title, request.dueAt(), owner, claimed.targetId());
                    return new Opened(TaskResponse.of(task), true);
                }
            }
        });
    }

    TaskResponse complete(UUID taskId, String idempotencyKey) {
        return close(taskId, idempotencyKey, RequestKeys.TASK_COMPLETE);
    }

    TaskResponse cancel(UUID taskId, String idempotencyKey) {
        return close(taskId, idempotencyKey, RequestKeys.TASK_CANCEL);
    }

    private TaskResponse close(UUID taskId, String idempotencyKey, String operation) {
        Objects.requireNonNull(taskId, "taskId");
        String key = IdempotencyKeyHeader.require(idempotencyKey, "Changing a task");
        String hash = RequestHash.of(operation, taskId.toString());
        return transactions.execute(status -> {
            switch (requestKeys.claim(operation, key, hash, taskId)) {
                case RequestKeys.Reused reused -> throw keyReused(taskId, operation);
                case RequestKeys.Repeat repeat -> {
                    log.info("{}_repeated task_id={}", operation, taskId);
                    return tasks.task(taskId).map(TaskResponse::of).orElseThrow(() -> keyReused(taskId, operation));
                }
                case RequestKeys.Claimed claimed -> {
                    LeadTasks.Task task =
                            operation.equals(RequestKeys.TASK_COMPLETE) ? tasks.complete(taskId) : tasks.cancel(taskId);
                    return TaskResponse.of(task);
                }
            }
        });
    }

    private UUID me() {
        return tenants.currentMembershipId()
                .orElseThrow(() -> new ForbiddenException("no_active_membership", "This account has no membership"));
    }

    private static UnprocessableException keyReused(UUID id, String operation) {
        log.info("task.{}_refused id={} reason=idempotency_key_reused", operation, id);
        return new UnprocessableException(
                "idempotency_key_reused", "This Idempotency-Key was already used for a different request");
    }
}
