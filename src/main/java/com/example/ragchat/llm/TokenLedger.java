package com.example.ragchat.llm;

import java.time.LocalDate;

/** Where the day's token spend is kept when more than one instance shares a budget. */
public interface TokenLedger {

    /** Adds to the day's total and returns the new total. */
    long add(LocalDate day, long tokens);

    /** The day's total; 0 when nothing was spent. */
    long total(LocalDate day);
}
