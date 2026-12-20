package com.example.ragchat.llm;

/** One message in the conversation history. {@code role} is "user" or "assistant". */
public record Turn(String role, String content) {}
