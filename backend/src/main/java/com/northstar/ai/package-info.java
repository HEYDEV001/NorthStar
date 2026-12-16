/**
 * AI orchestration behind {@link com.northstar.ai.AiService} (step 4.1a), and the checks around every turn in
 * {@link com.northstar.ai.AiTurns} (step 4.2): the tools by stage, the guard before a call, the check of its answer. The only module that may use an LLM provider
 * SDK; tenancy, contacts, workflow and integrations never depend on it. The AI's messages to a lead's client name the
 * lead: they go through {@code WhatsAppMessages.queueForLead} or workflow's {@code ClientMessages} port, never the
 * lead-less sends (ModuleDependencyTests).
 *
 * <p>The business's FAQ, the only source the AI may answer from, is this module's too, with its admin API (step 4.3a).
 *
 * <p>What a turn is sent is put together here too (step 4.3b): the reviewed instruction files in {@code ai-prompts}, sent
 * as written, and everything else as one JSON object of data, the client's words included (W7).
 *
 * <p>Other modules use this module only through its public service interfaces, never its repositories or tables.
 */
package com.northstar.ai;
