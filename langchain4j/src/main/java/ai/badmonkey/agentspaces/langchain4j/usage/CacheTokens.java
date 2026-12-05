/*
 * Copyright 2026 Bad Monkey, Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package ai.badmonkey.agentspaces.langchain4j.usage;

import dev.langchain4j.model.output.TokenUsage;

import java.lang.reflect.Method;

/**
 * Prompt-cache token counts from a LangChain4j {@link TokenUsage}. The core class carries none; the provider modules'
 * subclasses do, and this library does not depend on them, so the counts are read by accessor name (srad/agentspaces-
 * springai-agent.md §10.5): Anthropic's {@code cacheReadInputTokens()} and {@code cacheCreationInputTokens()}, and
 * OpenAI's {@code inputTokensDetails().cachedTokens()} and {@code inputTokensDetails().cacheWriteTokens()}. Any other
 * usage, or an accessor that is missing or fails, counts 0.
 */
final class CacheTokens {

    private CacheTokens() {
    }

    /** Input tokens read from the provider's prompt cache. */
    static long read(TokenUsage usage) {
        long anthropic = count(usage, "cacheReadInputTokens");
        return anthropic > 0 ? anthropic : count(details(usage), "cachedTokens");
    }

    /** Input tokens written to the provider's prompt cache. */
    static long written(TokenUsage usage) {
        long anthropic = count(usage, "cacheCreationInputTokens");
        return anthropic > 0 ? anthropic : count(details(usage), "cacheWriteTokens");
    }

    private static Object details(TokenUsage usage) {
        return invoke(usage, "inputTokensDetails");
    }

    private static long count(Object target, String accessor) {
        return invoke(target, accessor) instanceof Number n ? n.longValue() : 0;
    }

    private static Object invoke(Object target, String accessor) {
        if (target == null) {
            return null;
        }
        try {
            Method method = target.getClass().getMethod(accessor);
            return method.getParameterCount() == 0 ? method.invoke(target) : null;
        } catch (ReflectiveOperationException | RuntimeException e) {
            return null;
        }
    }
}
