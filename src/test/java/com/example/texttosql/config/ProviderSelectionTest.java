package com.example.texttosql.config;

import com.example.texttosql.ai.*;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.google.genai.GoogleGenAiChatModel;
import org.springframework.ai.openai.OpenAiChatModel;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.assertThat;

class ProviderSelectionTest {
    private final ApplicationContextRunner context = new ApplicationContextRunner()
            .withUserConfiguration(LiveModelConfig.class)
            .withBean(JsonMapper.class, () -> JsonMapper.builder().build());

    @Test void acceptsOneMinuteAndRejectsOutOfRangeTimeouts() {
        var gemini = context.withPropertyValues("app.llm.provider=gemini",
                "app.model-key=synthetic", "app.model-name=unit");
        gemini.withPropertyValues("app.resilience.timeout-ms=60000")
                .run(ctx -> assertThat(ctx).hasSingleBean(GoogleGenAiChatModel.class));
        for (int value : new int[]{0, 60001}) {
            gemini.withPropertyValues("app.resilience.timeout-ms=" + value)
                    .run(ctx -> assertThat(ctx).hasFailed());
        }
    }

    @Test void fallbackIsValidatedOnlyForGemini() {
        var configured = context.withPropertyValues("app.model-name=gemini-flash-latest",
                "app.model-key=synthetic","app.gemini.fallback-model=gemini-flash-latest");
        configured.withPropertyValues("app.llm.provider=gemini").run(ctx -> assertThat(ctx).hasFailed());
        configured.withPropertyValues("app.llm.provider=openai")
                .run(ctx -> assertThat(ctx).hasSingleBean(OpenAiChatModel.class));
    }

    @Test void selectsOnlyTheConfiguredModel() {
        for (String kind : new String[]{"openai","gemini"}) {
            context.withPropertyValues("app.model=live","app.llm.provider="+kind,
                    "app.model-key=synthetic","app.model-name=unit").run(ctx -> {
                assertThat(ctx).hasSingleBean(ChatModel.class).hasSingleBean(IntentModel.class);
                assertThat(ctx.getBean(ChatModel.class)).isInstanceOf(
                        kind.equals("openai") ? OpenAiChatModel.class : GoogleGenAiChatModel.class);
                assertThat(ctx.getBean(IntentModel.class)).isInstanceOf(NativeIntentModel.class);
            });
        }
    }

    @Test void disabledAndLegacyModesDoNotInitializeNativeClients() {
        context.withPropertyValues("app.model=offline","app.llm.provider=gemini")
                .run(ctx -> assertThat(ctx).doesNotHaveBean(ChatModel.class));
        context.run(ctx -> assertThat(ctx).hasSingleBean(SpringAiIntentModel.class));
    }

    @Test void invalidSelectionOrMissingCredentialsFailsClosed() {
        for (String kind : new String[]{"unknown","openai","gemini"}) {
            context.withPropertyValues("app.llm.provider="+kind,"app.model-name=unit")
                    .run(ctx -> assertThat(ctx).hasFailed());
        }
    }
}
