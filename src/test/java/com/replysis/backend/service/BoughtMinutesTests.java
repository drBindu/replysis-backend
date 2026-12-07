package com.replysis.backend.service;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * India buys interview minutes at Rs 5 a minute (owner, 2026-10-16). Reported listening is taken from those
 * minutes first, and only the rest counts toward the monthly allowance.
 */
class BoughtMinutesTests {

    @Test
    void listeningComesOutOfBoughtMinutesFirst() {
        assertArrayEquals(new long[] { 59, 0 }, FirestoreCreditsService.spendMinutes(60, 1));
    }

    @Test
    void theLastMinuteEmptiesTheBalanceAndTheRestCountsTowardTheMonth() {
        assertArrayEquals(new long[] { 0, 1 }, FirestoreCreditsService.spendMinutes(1, 2));
    }

    @Test
    void withoutBoughtMinutesEverythingCountsTowardTheMonth() {
        assertArrayEquals(new long[] { 0, 3 }, FirestoreCreditsService.spendMinutes(0, 3));
        assertArrayEquals(new long[] { 0, 3 }, FirestoreCreditsService.spendMinutes(-5, 3), "a broken negative balance is none");
    }

    @Test
    void aBalanceCheckSpendsNothing() {
        assertArrayEquals(new long[] { 30, 0 }, FirestoreCreditsService.spendMinutes(30, 0));
    }

    @Test
    void boughtMinutesPayForLiveAnswersAndScreenReadsOnly() {
        assertTrue(FirestoreCreditsService.minutesCover(UsageEventService.Context.tracked(UsageEventService.ACTION_ANSWER, "cerebras", "m")));
        assertTrue(FirestoreCreditsService.minutesCover(UsageEventService.Context.tracked(UsageEventService.ACTION_SCREEN, "gemini", "m")));
    }

    @Test
    void resumeToolsAndMockInterviewsAreAlwaysChargedInAnswers() {
        assertFalse(FirestoreCreditsService.minutesCover(null), "resume tools charge without a context");
        assertFalse(FirestoreCreditsService.minutesCover(UsageEventService.Context.tracked("questions", "gemini", "m")));
    }

    // Security audit 2026-12-07: the server charges bought minutes itself, so an app that never reports still pays.
    private static final long T = 1_800_000_000_000L;
    private static final long MIN = 60_000L;

    @Test
    void theFirstAnswerOfASessionCostsOneMinute() {
        assertArrayEquals(new long[] { 1, T + MIN }, FirestoreCreditsService.minutesForAnswer(0, T));
    }

    @Test
    void answersInsideAPaidMinuteCostNothingMore() {
        assertArrayEquals(new long[] { 0, T + MIN }, FirestoreCreditsService.minutesForAnswer(T + MIN, T + 30_000));
    }

    @Test
    void answersChargeEveryMinuteSinceTheLastCharge() {
        // Paid up to T, next answer 4.5 minutes later: 5 whole minutes.
        assertArrayEquals(new long[] { 5, T + 5 * MIN }, FirestoreCreditsService.minutesForAnswer(T, T + 4 * MIN + 30_000));
    }

    @Test
    void aLongPauseStartsANewSessionInsteadOfChargingTheGap() {
        assertArrayEquals(new long[] { 1, T + 60 * MIN + MIN },
                FirestoreCreditsService.minutesForAnswer(T, T + 60 * MIN));
    }

    @Test
    void aReportNeverChargesTimeAnAnswerAlreadyPaid() {
        // Answers paid up to T; the app reports 3 minutes ending 1 minute later: only that last minute is new.
        assertArrayEquals(new long[] { 1, T + MIN }, FirestoreCreditsService.minutesForReport(T, T + MIN, 3));
        // Reporting time that is entirely paid already charges nothing.
        assertArrayEquals(new long[] { 0, T + 2 * MIN }, FirestoreCreditsService.minutesForReport(T + 2 * MIN, T + MIN, 1));
    }

    @Test
    void aReportWithNoAnswersChargesAllOfIt() {
        assertArrayEquals(new long[] { 2, T }, FirestoreCreditsService.minutesForReport(0, T, 2));
        assertArrayEquals(new long[] { 0, 0 }, FirestoreCreditsService.minutesForReport(0, T, 0), "a balance check charges nothing");
    }

    @Test
    void reportsOnceAMinuteChargeOneMinuteEach() {
        long[] first = FirestoreCreditsService.minutesForReport(0, T, 1);
        long[] second = FirestoreCreditsService.minutesForReport(first[1], T + MIN, 1);
        assertArrayEquals(new long[] { 1, T }, first);
        assertArrayEquals(new long[] { 1, T + MIN }, second);
    }
}
