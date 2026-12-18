package com.northstar.ai.internal;

import com.northstar.ai.AiService;
import com.northstar.tenancy.TenantContext;
import com.northstar.tenancy.TenantScope;
import com.northstar.workflow.ActionOutcome;
import com.northstar.workflow.ActionRequest;
import com.northstar.workflow.LeadConversations;
import com.northstar.workflow.LeadScores;
import com.northstar.workflow.LeadStates;
import java.util.Objects;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * Runs one lead's score (step 4.6b, workflow-spec.md section 11, How step 4.6b scores a lead) for
 * {@link AiScoreHandler}, as the system actor in the lead's tenant, outside any transaction of the caller's.
 *
 * <ol>
 *   <li>In one transaction, committed before the model is called: the score already used (P1), the lead and its stage
 *       entry ({@link LeadScores#check}), and the request ({@link ScorePrompts#assemble}).
 *   <li>The model call ({@link AiService#score}), outside any transaction.
 *   <li>In one transaction under the engine's locks (the contact shared, the conversation, then the lead's row, taken
 *       by {@link LeadScores#save}): the same checks again, then the score used.
 * </ol>
 *
 * <p>A skip is the action's success with its code in the result, so the step finishes. An unusable answer is retried on
 * the first attempt only. Logs carry IDs, codes and the band only: never the score's reasons or data.
 */
@Component
class AiScoreRunner {

    private static final Logger log = LoggerFactory.getLogger(AiScoreRunner.class);

    /** The outcome in the result of a score that was used. */
    static final String SCORED = "scored";

    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final ScorePrompts prompts;
    private final AiService ai;
    private final LeadStates leads;
    private final LeadConversations conversations;
    private final LeadScores scores;
    private final TransactionTemplate transactions;

    AiScoreRunner(
            ScorePrompts prompts,
            AiService ai,
            LeadStates leads,
            LeadConversations conversations,
            LeadScores scores,
            PlatformTransactionManager transactionManager) {
        this.prompts = prompts;
        this.ai = ai;
        this.leads = leads;
        this.conversations = conversations;
        this.scores = scores;
        this.transactions = new TransactionTemplate(transactionManager);
    }

    /** What the first transaction decided: an outcome with no model call, or a request to send. */
    private sealed interface Prepared {}

    private record Done(ActionOutcome outcome) implements Prepared {}

    private record Ready(AiService.ScoreRequest request) implements Prepared {}

    ActionOutcome execute(ActionRequest request, LeadScores.Order order) {
        requireSystem();
        Prepared prepared = transactions.execute(status -> prepare(request, order));
        if (prepared instanceof Done done) return done.outcome();
        AiService.ScoreRequest scoreRequest = ((Ready) Objects.requireNonNull(prepared)).request();
        AiService.ScoreResult result = ai.score(scoreRequest);
        return switch (result) {
            case AiService.Failed failed -> {
                log.warn(
                        "ai.score_failed lead_id={} action_id={} attempt={} class={} code={}",
                        order.leadId(),
                        request.actionId(),
                        request.attempt(),
                        failed.failure().failureClass().databaseValue(),
                        failed.failure().code());
                yield failed.failure();
            }
            case AiService.Unusable unusable -> unusable(request, order, unusable.code());
            case AiService.Scored scored -> transactions.execute(status -> apply(request, order, scoreRequest, scored));
        };
    }

    private Prepared prepare(ActionRequest request, LeadScores.Order order) {
        Optional<String> skip = scores.check(order.leadId(), order.stageEntryId(), request.actionId());
        if (skip.isPresent()) return new Done(skipped(request, order, skip.get(), null, null));
        Optional<AiService.ScoreRequest> assembled = prompts.assemble(request.idempotencyKey(), order.leadId());
        if (assembled.isEmpty()) return new Done(skipped(request, order, LeadScores.NOT_FOUND, null, null));
        return new Ready(assembled.get());
    }

    private ActionOutcome apply(
            ActionRequest request,
            LeadScores.Order order,
            AiService.ScoreRequest scoreRequest,
            AiService.Scored scored) {
        Optional<LeadStates.LeadState> lead = leads.read(order.leadId());
        if (lead.isEmpty()) return skipped(request, order, LeadScores.NOT_FOUND, scored, scoreRequest);
        // Section 6's order: the contact (shared), then the conversation; LeadScores.save locks the lead's row.
        conversations.lock(lead.get().contactId(), lead.get().conversationId());
        LeadScores.Outcome outcome = scores.save(new LeadScores.Score(
                order,
                request.actionId(),
                scored.score().score(),
                scored.score().reasons(),
                scored.model(),
                scoreRequest.promptVersion()));
        return switch (outcome) {
            case LeadScores.Skipped skipped -> skipped(request, order, skipped.code(), scored, scoreRequest);
            case LeadScores.Saved saved -> {
                log.info(
                        "ai.score_applied lead_id={} action_id={} attempt={} band={} lead_version={}",
                        order.leadId(),
                        request.actionId(),
                        request.attempt(),
                        saved.band().code(),
                        saved.leadVersion());
                ObjectNode result = result(SCORED, scored, scoreRequest);
                result.put("band", saved.band().code());
                yield ActionOutcome.succeeded(JSON.writeValueAsString(result));
            }
        };
    }

    /** An unusable answer: retried on the score's first attempt only (section 11), then the score fails for good. */
    private ActionOutcome unusable(ActionRequest request, LeadScores.Order order, String code) {
        boolean retry = request.attempt() == 1;
        log.warn(
                "ai.score_unusable lead_id={} action_id={} attempt={} code={} retried={}",
                order.leadId(),
                request.actionId(),
                request.attempt(),
                code,
                retry);
        return retry ? ActionOutcome.retryable(code) : ActionOutcome.permanent(code);
    }

    /** A score that is not used: its code in the result, and no retry. */
    private ActionOutcome skipped(
            ActionRequest request,
            LeadScores.Order order,
            String code,
            AiService.Scored scored,
            AiService.ScoreRequest scoreRequest) {
        log.info(
                "ai.score_not_used lead_id={} action_id={} attempt={} reason={} answered={}",
                order.leadId(),
                request.actionId(),
                request.attempt(),
                code,
                scored != null);
        ObjectNode result = scored == null ? JSON.createObjectNode() : result(code, scored, scoreRequest);
        result.put("outcome", code);
        return ActionOutcome.succeeded(JSON.writeValueAsString(result));
    }

    /** The result's common members: the outcome, the model, the prompt version and the tokens (never the reasons). */
    private static ObjectNode result(String outcome, AiService.Scored scored, AiService.ScoreRequest scoreRequest) {
        ObjectNode result = JSON.createObjectNode();
        result.put("outcome", outcome);
        result.put("model", scored.model());
        result.put("prompt_version", scoreRequest.promptVersion());
        result.put("input_tokens", scored.usage().inputTokens());
        result.put("output_tokens", scored.usage().outputTokens());
        return result;
    }

    private static void requireSystem() {
        TenantContext context = TenantScope.require();
        if (!context.isSystem()) throw new IllegalStateException("Only the worker scores a lead");
    }
}
