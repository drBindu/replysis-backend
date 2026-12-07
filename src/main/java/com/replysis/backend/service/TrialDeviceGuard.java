package com.replysis.backend.service;

import com.google.cloud.firestore.DocumentReference;
import com.google.cloud.firestore.DocumentSnapshot;
import com.google.cloud.firestore.FieldValue;
import com.google.cloud.firestore.Firestore;
import com.google.firebase.cloud.FirestoreClient;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/**
 * One free trial per computer (owner, security audit 2026-12-07). Every new account starts on a one day Pro trial, and
 * nothing linked accounts, so one customer made three Google accounts on one laptop for three trials.
 *
 * The apps send X-Device-Id with every signed in call (Windows: the MachineGuid, which a reinstall does not change). The
 * first account seen on a computer claims it in trial_devices/{sha256 of the id}. A later account still on its trial
 * that shows up on a computer another account claimed has its trial ended exactly as PassExpiryService ends one, so it
 * sees the normal "your free answers are used" path and nothing alarming.
 *
 * Computers first claimed by an internal account (the owner's and the testers' laptops) never end a trial, so testing as
 * a new user keeps working. Paid plans are never touched. The check runs once per account and computer per server
 * process, off the request thread, so it adds nothing to the time an answer takes.
 */
@Service
public class TrialDeviceGuard {

    static final String COLLECTION = "trial_devices";

    enum Outcome { CLAIM, KEEP, END_TRIAL }

    @Value("${firebase.enabled:false}") private boolean firebaseEnabled;

    private final Set<String> settled = ConcurrentHashMap.newKeySet();
    private final ExecutorService worker = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "trial-device-guard");
        t.setDaemon(true);
        return t;
    });

    /** Called for every signed in request that carries a device id. Returns at once. */
    public void note(String uid, String deviceId) {
        if (!firebaseEnabled || uid == null || deviceId == null || deviceId.isBlank()) return;
        String hash = hash(deviceId);
        if (settled.size() > 100_000) settled.clear();      // bounded memory; worst case one more check each
        if (!settled.add(uid + ":" + hash)) return;
        try {
            worker.execute(() -> check(uid, hash));
        } catch (Exception e) {
            settled.remove(uid + ":" + hash);
        }
    }

    /**
     * What to do, from the facts read in one transaction. claimedBy is the account that claimed the computer, or null
     * when no account has yet.
     */
    static Outcome decide(String uid, boolean selfInternal, boolean onActiveTrial,
                          String claimedBy, boolean claimerInternal) {
        if (claimedBy == null) return Outcome.CLAIM;
        if (claimedBy.equals(uid) || selfInternal || claimerInternal) return Outcome.KEEP;
        return onActiveTrial ? Outcome.END_TRIAL : Outcome.KEEP;
    }

    /** A running trial, or one waiting for the email to be verified (it would start later, after this check). */
    static boolean onActiveTrial(String planSource, String passExpiresAt, Instant now) {
        if (FirestoreCreditsService.TRIAL_PENDING.equals(planSource)) return true;
        return "trial".equals(planSource) && passExpiresAt != null && passExpiresAt.compareTo(now.toString()) > 0;
    }

    static String hash(String deviceId) {
        try {
            byte[] d = MessageDigest.getInstance("SHA-256")
                    .digest(deviceId.trim().toLowerCase(Locale.ROOT).getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(d);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private void check(String uid, String hash) {
        try {
            Firestore db = FirestoreClient.getFirestore();
            DocumentReference userRef = db.collection("users").document(uid);
            DocumentReference deviceRef = db.collection(COLLECTION).document(hash);
            Outcome outcome = db.runTransaction(tx -> {
                DocumentSnapshot device = tx.get(deviceRef).get();
                DocumentSnapshot user = tx.get(userRef).get();
                if (!user.exists()) return Outcome.KEEP;     // the record is made a moment later; next process start looks again
                String claimedBy = device.exists() ? device.getString("uid") : null;
                boolean claimerInternal = false;
                if (claimedBy != null && !claimedBy.equals(uid)) {
                    DocumentSnapshot claimer = tx.get(db.collection("users").document(claimedBy)).get();
                    claimerInternal = Boolean.TRUE.equals(claimer.getBoolean("internal"));
                }
                Instant now = Instant.now();
                Outcome o = decide(uid, Boolean.TRUE.equals(user.getBoolean("internal")),
                        onActiveTrial(user.getString("planSource"), user.getString("passExpiresAt"), now),
                        claimedBy, claimerInternal);
                if (o == Outcome.CLAIM) {
                    tx.create(deviceRef, Map.of("uid", uid, "claimedAt", FieldValue.serverTimestamp()));
                } else if (o == Outcome.END_TRIAL) {
                    Long purchased = user.getLong("purchasedCredits");
                    boolean practice = FirestoreCreditsService.practiceActive(user.getBoolean("mockPlan"),
                            user.getString("mockPlanUntil"), now);
                    Map<String, Object> u = new HashMap<>();
                    u.put("plan", "free");
                    u.put("planSource", "trial-ended");
                    u.put("passExpiresAt", FieldValue.delete());
                    u.putAll(PassExpiryService.balanceAfterEnd("trial", purchased == null ? 0 : Math.max(0, purchased), practice));
                    u.put("creditsResetDate", LocalDate.now(ZoneId.of("UTC")).withDayOfMonth(1).plusMonths(1)
                            .atStartOfDay(ZoneId.of("UTC")).toInstant().toString());
                    u.put("passEndedAt", FieldValue.serverTimestamp());
                    u.put("trialEndedReason", "device-had-a-trial");
                    u.put("updatedAt", FieldValue.serverTimestamp());
                    tx.update(userRef, u);
                }
                return o;
            }).get(15, TimeUnit.SECONDS);
            if (outcome == Outcome.END_TRIAL) {
                System.out.println("[TRIAL] this computer already had a trial on another account; trial ended: " + uid);
            }
        } catch (Exception e) {
            // Let the next request try again rather than never checking this account.
            settled.removeIf(k -> k.startsWith(uid + ":"));
            System.err.println("[TRIAL] device check failed: " + e.getClass().getSimpleName());
        }
    }
}
