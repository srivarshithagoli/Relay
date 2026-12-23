package com.example.notionagent.llm;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.List;

/** An OpenAI-style chat completion model. Lets tests replace Groq with a scripted fake. */
public interface ChatModel {

    /**
     * Sends one chat completion request.
     *
     * @param systemPrompt the system message
     * @param history      user / assistant / tool messages in OpenAI format
     * @param tools        function tools in OpenAI format (may be empty)
     * @return the full response JSON ({@code choices[0].message}, {@code choices[0].finish_reason}, ...)
     */
    JsonNode complete(String systemPrompt, List<ObjectNode> history, ArrayNode tools);
}
