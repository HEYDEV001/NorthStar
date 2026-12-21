package com.northstar.tenancy.internal;

import jakarta.validation.constraints.NotNull;

/** Whether the business replies in the client's language (step 4.5c); required, so a body without it changes nothing. */
record ReplyLanguageRequest(@NotNull Boolean replyInClientLanguage) {}
