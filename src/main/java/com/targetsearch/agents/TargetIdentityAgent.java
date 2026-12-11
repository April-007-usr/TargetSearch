package com.targetsearch.agents;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.Resource;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.charset.StandardCharsets;

@Component
public class TargetIdentityAgent {
    private final ChatClient chatClient;
    private final String userPrompt;

    public TargetIdentityAgent(ChatClient.Builder builder,
            @Value("classpath:prompts/first_targetIndentity/system.txt") Resource system,
            @Value("classpath:prompts/first_targetIndentity/user.txt") Resource user) throws IOException {
        this.chatClient = builder.defaultSystem(system.getContentAsString(StandardCharsets.UTF_8)).build();
        this.userPrompt = user.getContentAsString(StandardCharsets.UTF_8);
    }

    public String run(String target) {
        String answer = chatClient.prompt()
                .user(spec -> spec.text(userPrompt).param("target", target))
                .call()
                .content();
        if (answer == null || answer.isBlank()) {
            throw new IllegalStateException("模型未返回文本回答");
        }
        return answer;
    }
}
