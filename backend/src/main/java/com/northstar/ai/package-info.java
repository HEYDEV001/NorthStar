/**
 * AI orchestration behind {@link com.northstar.ai.AiService} (step 4.1a). The only module that may use an LLM provider
 * SDK; tenancy, contacts, workflow and integrations never depend on it. The AI's messages to a lead's client name the
 * lead: they go through {@code WhatsAppMessages.queueForLead} or workflow's {@code ClientMessages} port, never the
 * lead-less sends (ModuleDependencyTests).
 *
 * <p>Other modules use this module only through its public service interfaces, never its repositories or tables.
 */
package com.northstar.ai;
