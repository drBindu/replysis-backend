package com.replysis.backend.service;

import org.junit.jupiter.api.Test;

import java.time.Instant;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** One free trial per computer (security audit 2026-12-07: three Google accounts on one laptop, three trials). */
class TrialDeviceGuardTests {

    @Test
    void theFirstAccountOnAComputerClaimsIt() {
        assertEquals(TrialDeviceGuard.Outcome.CLAIM, TrialDeviceGuard.decide("a", false, true, null, false));
    }

    @Test
    void aSecondAccountStillOnItsTrialLosesTheTrial() {
        assertEquals(TrialDeviceGuard.Outcome.END_TRIAL, TrialDeviceGuard.decide("b", false, true, "a", false));
    }

    @Test
    void theAccountThatClaimedTheComputerKeepsItsTrial() {
        assertEquals(TrialDeviceGuard.Outcome.KEEP, TrialDeviceGuard.decide("a", false, true, "a", false));
    }

    @Test
    void paidAndEndedAccountsAreNeverTouched() {
        assertEquals(TrialDeviceGuard.Outcome.KEEP, TrialDeviceGuard.decide("b", false, false, "a", false));
    }

    @Test
    void theOwnersAndTestersComputersNeverEndATrial() {
        assertEquals(TrialDeviceGuard.Outcome.KEEP, TrialDeviceGuard.decide("b", false, true, "owner", true),
                "a computer first claimed by an internal account");
        assertEquals(TrialDeviceGuard.Outcome.KEEP, TrialDeviceGuard.decide("tester", true, true, "a", false),
                "an internal account itself");
    }

    @Test
    void onlyARunningTrialCountsAsOnATrial() {
        Instant now = Instant.parse("2026-12-07T10:00:00Z");
        assertTrue(TrialDeviceGuard.onActiveTrial("trial", "2026-12-08T09:00:00Z", now));
        assertFalse(TrialDeviceGuard.onActiveTrial("trial", "2026-12-07T09:00:00Z", now), "already over");
        assertFalse(TrialDeviceGuard.onActiveTrial("pass", "2026-12-30T00:00:00Z", now), "a paid India month");
        assertFalse(TrialDeviceGuard.onActiveTrial("stripe", null, now), "a subscription");
        assertFalse(TrialDeviceGuard.onActiveTrial("trial-ended", null, now));
        assertTrue(TrialDeviceGuard.onActiveTrial("trial-pending", null, now),
                "a trial waiting for email verification would otherwise start after this check");
    }

    @Test
    void anUnverifiedEmailSignUpStartsOnFreeAndAVerifiedOneOnTheTrial() {
        var pending = FirestoreCreditsService.newAccountFields("u", false);
        assertEquals("free", pending.get("plan"));
        assertEquals("trial-pending", pending.get("planSource"));
        assertFalse(pending.containsKey("passExpiresAt"));
        var trial = FirestoreCreditsService.newAccountFields("u", true);
        assertEquals("pro", trial.get("plan"));
        assertEquals("trial", trial.get("planSource"));
        assertTrue(trial.containsKey("passExpiresAt"));
    }

    @Test
    void theStoredKeyIsAHashThatIgnoresCaseAndSpaces() {
        String h = TrialDeviceGuard.hash("4C4C4544-0042-3510-8051-B4C04F4D4E32");
        assertEquals(64, h.length());
        assertEquals(h, TrialDeviceGuard.hash(" 4c4c4544-0042-3510-8051-b4c04f4d4e32 "));
        assertFalse(h.contains("4C4C4544"), "the raw machine id is never stored");
    }
}
