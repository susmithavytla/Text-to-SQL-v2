package com.example.texttosql.ai;

import com.example.texttosql.dto.ai.DraftInput;
import com.example.texttosql.dto.ai.QueryIntent;
import com.example.texttosql.mcp.MetadataMcp;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.messages.*;
import org.springframework.ai.chat.model.*;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;
import tools.jackson.databind.json.JsonMapper;

import java.util.*;

/** Independent prompts prevent replay of arbitrary assistant text or provider-specific tool state. */
public record NativeIntentModel(NativeProvider provider, MetadataMcp server) implements IntentModel {
    private static final JsonMapper JSON = JsonMapper.builder().build();

    @Override
    public QueryIntent interpret(DraftInput input) {
        var session = server.open(input.contextJson());
        var turn = new MetadataTurn(session);
        ChatModel finalModel = prompt -> {
            var response = provider.model().call(new Prompt(prompt.getInstructions(), provider.answer()));
            if (!checked(response).getToolCalls().isEmpty()) throw invalid();
            return response;
        };
        var client = new StructuredModelClient<>(ChatClient.builder(finalModel),
                "Metadata discovery is complete. Use only the supplied evidence. Return JSON only.\n"
                        + SpringAiIntentModel.rules(), QueryIntent.class, SpringAiIntentModel.FORMAT);
        var context = new LinkedHashMap<String,Object>();
        context.put("catalog", JSON.readTree(session.header()));
        var offered = session.tools().stream().map(NativeIntentModel::description).toList();
        while (turn.discovering()) {
            String question = "Question: " + input.question() + "\nCatalog: " + JSON.writeValueAsString(context);
            var prompt = new Prompt(List.of(new SystemMessage(MetadataTurn.DISCOVER), new UserMessage(question)),
                    provider.discovery().apply(offered));
            var message = checked(provider.model().call(prompt));
            var calls = message.getToolCalls();
            if (calls.isEmpty()) {
                QueryIntent refusal = client.convert(message.getText());
                turn.verify(refusal);
                return refusal;
            }
            if (calls.size() != 1 || (message.getText() != null && !message.getText().isBlank())) throw invalid();
            var call = calls.get(0);
            if (!"function".equals(call.type()) || call.arguments() == null
                    || offered.stream().noneMatch(t -> t.getToolDefinition().name().equals(call.name()))) throw invalid();
            String id = call.id() == null || call.id().isBlank() ? UUID.randomUUID().toString() : call.id();
            var result = JSON.readTree(turn.invoke(id, call.name(), call.arguments()));
            if (turn.discovering()) {
                context.put("searchResults", result);
                offered = offered.stream().filter(t -> t.getToolDefinition().name().equals("getMetadata")).toList();
            } else {
                context.remove("searchResults");
                context.put("evidence", result);
            }
        }
        var intent = client.request(new DraftInput(input.question(), JSON.writeValueAsString(context), input.attempt()));
        turn.verify(intent);
        return intent;
    }

    private static AssistantMessage checked(ChatResponse response) {
        if (response == null || response.getResults().size() != 1) throw invalid();
        var generation = response.getResult();
        var message = generation.getOutput();
        String finish = generation.getMetadata().getFinishReason();
        if (finish == null || !("stop".equalsIgnoreCase(finish)
                || ("tool_calls".equalsIgnoreCase(finish) && !message.getToolCalls().isEmpty()))) throw invalid();
        return message;
    }

    private static ToolCallback description(Map<String,Object> tool) {
        var fn = (Map<?,?>) tool.get("function");
        var definition = ToolDefinition.builder().name((String) fn.get("name"))
                .description((String) fn.get("description"))
                .inputSchema(JSON.writeValueAsString(fn.get("parameters"))).build();
        return new ToolCallback() {
            public ToolDefinition getToolDefinition() { return definition; }
            // Only the request-scoped, validated MCP dispatch above may invoke a tool.
            public String call(String input) { throw invalid(); }
        };
    }

    private static IllegalStateException invalid() {
        return new IllegalStateException("Invalid model turn.");
    }
}
