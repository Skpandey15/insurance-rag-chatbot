package com.example.ragchat.chat;

/** A source the answer actually cites via [n]. */
public record Citation(int n, String docId, String title, String section, String state, String snippet) {}
