package com.replysis.backend.service;

import com.google.cloud.firestore.FieldValue;

import com.google.cloud.firestore.DocumentReference;
import com.google.cloud.firestore.DocumentSnapshot;
import com.google.cloud.firestore.Firestore;
import com.google.firebase.cloud.FirestoreClient;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.temporal.ChronoUnit;
import java.util.Map;

@Service
public class FirestoreCreditsService {

    // Every charge in the product goes through this class, which makes it the
    // one place a usage row can be written without a caller being able to
    // forget. The controllers pass what was bought; the price is already here.
    private final UsageEventService usageEvents;

    public FirestoreCreditsService(UsageEventService usageEvents) {
        this.usageEvents = usageEvents;
    }

    // Public so a caller can name the same price rather than repeating the
    // literal. The website advertises this as realtime_per_minute in
    // productFacts.ts and the two must stay equal.
    public static final int INTERVIEW_QUESTION_COST = 5;

    // The free trial: five answers, once. It is 25 credits at 5 an answer.
    //
    // Decided with the owner on 2026-09-29. It used to be 100 credits a month (twenty
    // answers, refilled every month), which cost a real amount per free user for as long as
    // they stayed. It is a taste now, and the taste has to be enough to see it work: three
    // answers was rejected because one bad first attempt (a setup problem, Auto answering
    // small talk) would use most of them and the person would leave thinking it does not
    // work. Five costs about two cents once; a single extra paying customer in a thousand
    // signups pays for it many times over.
    //
    // A guest, who has not signed in, gets the same. Both are ONE TIME: see creditsAfterReset.
    static final int FREE_TRIAL_CREDITS = 25;
    static final int TRIAL_DAYS = 1;
    static final int TRIAL_CREDITS = 250;          // 50 answers
    static final int TRIAL_AUDIO_MINUTES = 120;
    // The Practice plan's month: the website's data/mayaAddon.ts MOCK_PLAN.
    static final int PRACTICE_CREDITS = 500;
    static final int PRACTICE_CREDITS_INDIA = 250;
    static final int PRACTICE_AUDIO_MINUTES_INDIA = 60;
    private static final int GUEST_FREE_CREDITS = FREE_TRIAL_CREDITS;
    private static final String ANON_COLLECTION = "anon_devices";

    // Must match PLAN_MONTHLY_CREDITS in the website's app/api/stt/tokens/route.ts.
    // A plan missing here is normalised to "free", so an unlisted paid tier is
    // silently downgraded to the free allowance. "max" was missing, which meant a
    // Max subscriber was metered as a free user.
    //
    // Pro is 500 answers a month and Max 1,500 (2,500 and 7,500 credits at 5 an answer). Free
    // is the five-answer trial above and is not refilled. Packs are bought separately and are
    // unchanged (500, 1,500 and 5,000 credits).
    private static final Map<String, Integer> PLAN_MONTHLY_CREDITS = Map.of(
            "free", FREE_TRIAL_CREDITS,
            "pro", 2_500,
            "max", 7_500,
            // Retired plans, kept so an existing subscriber keeps their allowance.
            "lifetime", 7_500,
            "teams", 10_000
    );

    /**
     * What a balance becomes when the month rolls over.
     *
     * A paid plan is topped up to its monthly amount, plus any credit packs the customer
     * bought, which must survive the refill. Free is NOT topped up: it is a one-time trial,
     * and a person who has not used their five answers by the end of the month must still
     * have them the next time they open the app, or they never got the trial at all.
     *
     * Every place that resets a balance goes through this, because this rule used to be
     * copied into each of them and the copies drift.
     */
    /**
     * Of a charge, how much came out of purchased packs rather than the plan's own monthly allowance.
     * Packs are spent after the plan: it is the part of this month's use that goes beyond the plan size.
     * Same arithmetic as the website (app/api/credits/deduct/route.ts), which keeps the two sides agreeing.
     */
    static long purchasedPortionOfCharge(long usedBefore, long cost, long planCap) {
        return Math.min(cost, Math.max(0, usedBefore + cost - planCap));
    }

    /** Of a refund, how much goes back to the pack balance: the part of this month's use beyond the plan size. */
    static long purchasedPortionOfRefund(long usedBefore, long cost, long planCap) {
        return Math.min(cost, Math.max(0, usedBefore - planCap));
    }

    /**
     * The balance after a refund. It may never fall below what is held, and the ceiling is the plan PLUS the packs.
     * It used to be the plan alone, so refunding one answer to someone holding a pack cut their balance back to the
     * plan size and the pack they paid for disappeared.
     */
    static long balanceAfterRefund(long credits, long cost, long planCap, long purchased, long purchasedRefund) {
        long ceiling = planCap + Math.max(0, purchased) + purchasedRefund;
        return Math.max(Math.max(0, credits), Math.min(ceiling, Math.max(0, credits) + cost));
    }

    static long creditsAfterReset(String plan, long currentCredits, long purchasedCredits) {
        String p = normalizePlan(plan);
        if ("free".equals(p)) return Math.max(0, currentCredits);
        return monthlyCredits(p) + Math.max(0, purchasedCredits);
    }

    // ══════════════════════════════════════════════════════════════════════
    // LISTENING TIME
    //
    // Credits meter questions. Speechmatics bills by the hour of audio, and
    // nothing measured that, so the two costs that matter were disconnected:
    // somebody could hold the microphone open all afternoon, ask five
    // questions, spend twenty-five credits, and cost real money.
    //
    // Worse, the ordinary case was already thin. A Max plan is five thousand
    // credits, which is a thousand questions, which at the usual twenty
    // questions an hour is about fifty hours of audio: roughly the price of
    // the plan, before Stripe's cut. It survived only because most people
    // never finish what they bought.
    //
    // An hourly allowance sits beside the credits and is checked in the same
    // places. It is deliberately generous, because it exists to stop the
    // extreme case and not to be felt by anyone real: thirty hours is more
    // interviewing than almost anyone does in a month.
    // ══════════════════════════════════════════════════════════════════════
    //
    // The free hour was the one number here that was not generous but expensive.
    // Listening is the only part of this product that costs real money: an hour
    // of Deepgram nova-3 with keyterm prompting is about $0.54, and a free user
    // pays nothing for it. Worked through at the September 2026 rates: ten
    // thousand free users spending a fifth of their allowance cost about
    // Rs 110,000 a month, which takes roughly a five percent conversion rate
    // just to break even before any profit exists.
    //
    // Fifteen minutes is still long enough to sit in a real call and watch it
    // answer, which is the whole job of a free tier, and it costs a quarter as
    // much. The paid allowances are untouched.
    private static final Map<String, Integer> PLAN_MONTHLY_AUDIO_MINUTES = Map.of(
            "free",       10,      //  10 minutes
            "pro",       900,      // 15 hours
            "max",     1_800,      // 30 hours
            "lifetime",1_800,
            "teams",   6_000       // 100 hours, shared across the team
    );

    // A guest has not signed in, so this is the free tier without an account
    // behind it, and a new device identifier resets it. It was twice what a
    // registered free user got, which is backwards: the harder allowance to
    // police was the larger one. It matches the free tier now.
    private static final int GUEST_FREE_AUDIO_MINUTES = 10;

    public static int monthlyAudioMinutes(String plan) {
        return PLAN_MONTHLY_AUDIO_MINUTES.getOrDefault(normalizePlan(plan),
               PLAN_MONTHLY_AUDIO_MINUTES.get("free"));
    }

    /**
     * The allowance for one particular user, which is not always their plan's.
     *
     * India buys the same plans at a price set for that market rather than
     * converted from dollars - Pro is Rs 699 against $29.99 - and a price a
     * quarter of the other cannot carry the same fifteen hours of speech. At
     * Rs 699 the full allowance would lose money on every heavy subscriber.
     *
     * So the hours are written onto the user when the subscription is created,
     * from the Stripe price they actually bought, and read back here. Doing it
     * this way rather than inventing "pro_in" and "max_in" plan names keeps
     * every feature check in both codebases working unchanged: the plan is
     * still "pro", only the size of the allowance differs.
     *
     * Absent or nonsense values fall back to the plan default, so an older user
     * document, or one written before this existed, behaves exactly as before.
     */
    private static int allowanceFor(DocumentSnapshot snap, String plan) {
        Long override = readNullableLong(snap, "audioMinutesAllowance");
        if (override != null && override > 0 && override <= 100_000) return override.intValue();
        return monthlyAudioMinutes(plan);
    }

    private static Long readNullableLong(DocumentSnapshot snap, String field) {
        try {
            Object value = snap.get(field);
            if (value instanceof Number number) return number.longValue();
        } catch (Exception ignored) {
            // A field of the wrong type is the same as no field at all.
        }
        return null;
    }

    /**
     * Adds listening time to this month's total and says whether the caller is
     * still inside their allowance.
     *
     * Clients report minutes as they listen rather than at the end, so a
     * crashed app, a closed laptop or a dropped connection still leaves the
     * time accounted for. Reporting late and reporting nothing look identical
     * from here, and the second one is what a bill is made of.
     */
    public AudioUsage addListeningMinutes(String uid, int minutes) {
        return addListeningMinutes(uid, minutes, true);
    }

    /**
     * live: listening for a real interview, which bought minutes pay for. A mock interview passes false, so its listening
     * counts toward the month and never uses bought minutes (owner, 2026-10-18: minutes are for live interviews only).
     */
    public AudioUsage addListeningMinutes(String uid, int minutes, boolean live) {
        if (minutes < 0) minutes = 0;
        // A single report cannot be worth more than a long interview. Guards
        // against a client with a broken clock donating someone else's month.
        if (minutes > 120) minutes = 120;

        final int add = minutes;
        try {
            Firestore db = FirestoreClient.getFirestore();
            DocumentReference ref = db.collection("users").document(uid);

            return db.runTransaction(tx -> {
                DocumentSnapshot snap = tx.get(ref).get();
                if (!snap.exists()) return new AudioUsage(0, monthlyAudioMinutes("free"), false, "free");

                String plan = normalizePlan(snap.getString("plan"));
                int allowance = allowanceFor(snap, plan);

                // Shares the credits reset date, so a user's month is one month
                // rather than two that drift apart and confuse everybody.
                Instant resetAt = readResetDate(snap);
                Long period = listeningPeriod(resetAt, snap.get(AUDIO_PERIOD_FIELD), Instant.now());
                long used = period == null ? readLong(snap, "audioMinutesUsed") : 0;

                // Bought interview minutes (India, Rs 5 a minute) are spent first; only what is left over
                // counts toward the monthly guard, so paid minutes never eat a plan's allowance.
                // A live report only charges the part of its time that answers have not already charged.
                long[] uncovered = live
                        ? minutesForReport(readLong(snap, MINUTES_THROUGH_FIELD), System.currentTimeMillis(), add)
                        : new long[] { add, readLong(snap, MINUTES_THROUGH_FIELD) };
                long[] split = spendMinutes(live ? readLong(snap, "minutesBalance") : 0, uncovered[0]);
                if (!live) split[0] = Math.max(0, readLong(snap, "minutesBalance"));
                long balance = split[0];
                used += split[1];
                // Reports arrive once a minute while a microphone is live, so a recent
                // lastListeningAt means listening now. The admin portal counts these
                // against the speech providers' limits on sessions running at once.
                // Zero-minute reads are balance checks, not listening, and must not
                // stamp. One write per document: a transaction may not write it twice.
                Map<String, Object> listened = new java.util.HashMap<>();
                listened.put("audioMinutesUsed", used);
                if (add > 0) {
                    listened.put("minutesBalance", balance);
                    listened.put("lastListeningAt", FieldValue.serverTimestamp());
                    if (live) listened.put(MINUTES_THROUGH_FIELD, uncovered[1]);
                }
                if (period != null) listened.put(AUDIO_PERIOD_FIELD, period);
                tx.update(ref, listened);

                boolean unlimited = isUnlimitedPlan(plan);
                return new AudioUsage(safeInt(used), allowance, unlimited, plan, safeInt(balance));
            }).get();
        } catch (Exception e) {
            System.err.println("Firestore addListeningMinutes error: " + describe(e));
            // Never block someone mid-interview because Firestore hiccuped.
            return new AudioUsage(0, monthlyAudioMinutes("free"), false, "free");
        }
    }

    /**
     * The same meter for a device that has not signed in. Guests get half an
     * hour, which is enough to try the product properly and not enough to be
     * worth farming with fresh device ids.
     */
    public AudioUsage addGuestListeningMinutes(String deviceId, int minutes) {
        if (minutes < 0) minutes = 0;
        if (minutes > 120) minutes = 120;

        final int add = minutes;
        try {
            Firestore db = FirestoreClient.getFirestore();
            DocumentReference ref = db.collection(ANON_COLLECTION).document(deviceId);

            return db.runTransaction(tx -> {
                DocumentSnapshot snap = tx.get(ref).get();
                Instant resetAt = snap.exists() ? readResetDate(snap) : null;
                Long period = snap.exists() ? listeningPeriod(resetAt, snap.get(AUDIO_PERIOD_FIELD), Instant.now()) : null;
                long used = snap.exists() && period == null ? readLong(snap, "audioMinutesUsed") : 0;

                used += add;
                Map<String, Object> fields = new java.util.HashMap<>();
                fields.put("audioMinutesUsed", used);
                if (period != null) fields.put(AUDIO_PERIOD_FIELD, period);
                if (add > 0) fields.put("lastListeningAt", FieldValue.serverTimestamp());
                if (snap.exists()) tx.update(ref, fields);
                else {
                    fields.put("creditsResetDate", nextResetDate());
                    tx.set(ref, fields);
                }

                return new AudioUsage(safeInt(used), GUEST_FREE_AUDIO_MINUTES, false, "guest");
            }).get();
        } catch (Exception e) {
            System.err.println("Firestore addGuestListeningMinutes error: " + describe(e));
            return new AudioUsage(0, GUEST_FREE_AUDIO_MINUTES, false, "guest");
        }
    }

    public boolean hasGuestAudioTimeLeft(String deviceId) {
        AudioUsage usage = addGuestListeningMinutes(deviceId, 0);
        return usage.usedMinutes < usage.allowanceMinutes;
    }

    /** True while the caller still has listening time left this month, or bought minutes left. */
    public boolean hasAudioTimeLeft(String uid) {
        return hasAudioTimeLeft(uid, true);
    }

    /** live false (mock interview): bought minutes do not count, only the month's listening. */
    public boolean hasAudioTimeLeft(String uid, boolean live) {
        AudioUsage usage = addListeningMinutes(uid, 0);
        return usage.isUnlimited || (live && usage.minutesBalance > 0) || usage.usedMinutes < usage.allowanceMinutes;
    }

    /**
     * Bought interview minutes pay for live interview answers and screen reads only. Resume tools, mock interview
     * questions and feedback are always charged in answers, even with minutes left (owner, 2026-10-18: a Rs 60 pack
     * that is never spent on listening must not unlock every paid tool for ever).
     */
    static boolean minutesCover(UsageEventService.Context context) {
        return context != null && (UsageEventService.ACTION_ANSWER.equals(context.action())
                || UsageEventService.ACTION_SCREEN.equals(context.action()));
    }

    /**
     * Spends reported listening from the bought minutes first. Returns {balance left, minutes that count toward the
     * monthly allowance}. A balance below zero is treated as none.
     */
    static long[] spendMinutes(long balance, long add) {
        balance = Math.max(0, balance);
        add = Math.max(0, add);
        long fromBalance = Math.min(balance, add);
        return new long[] { balance - fromBalance, add - fromBalance };
    }

    /**
     * Bought minutes are charged by the server, not only by the app's reports (security audit, 2026-12-07). Before,
     * the balance only went down when the app reported listening, so an app that never reported, or reported every
     * session as a mock, got answers free for ever from the smallest pack.
     *
     * One timeline per account, MINUTES_THROUGH_FIELD: the moment the bought minutes are paid up to. An answer
     * charges the whole minutes from there to now; a report charges only the part of its time the timeline has not
     * already covered, so the same minute is never charged twice. A pause longer than MINUTES_SESSION_GAP_MS is a new
     * session, which starts with one minute.
     */
    static final String MINUTES_THROUGH_FIELD = "minutesChargedThrough";
    static final long MINUTES_SESSION_GAP_MS = 10 * 60_000L;

    /** For an answer at now: {minutes to charge, new charged-through}. */
    static long[] minutesForAnswer(long chargedThrough, long now) {
        if (chargedThrough <= 0 || now - chargedThrough > MINUTES_SESSION_GAP_MS) {
            return new long[] { 1, now + 60_000L };
        }
        if (now <= chargedThrough) return new long[] { 0, chargedThrough };
        long minutes = (now - chargedThrough + 59_999L) / 60_000L;
        return new long[] { minutes, chargedThrough + minutes * 60_000L };
    }

    /**
     * For a report of add minutes ending at now: {minutes not yet charged, new charged-through}. The report covers
     * now minus add minutes up to now; whatever of it lies before chargedThrough was already paid by answers.
     */
    static long[] minutesForReport(long chargedThrough, long now, long add) {
        add = Math.max(0, add);
        if (add == 0) return new long[] { 0, chargedThrough };
        long start = now - add * 60_000L;
        long from = Math.max(start, chargedThrough);
        if (from >= now) return new long[] { 0, chargedThrough };
        long minutes = Math.min(add, (now - from + 59_999L) / 60_000L);
        return new long[] { minutes, Math.max(chargedThrough, now) };
    }

    public static class AudioUsage {
        public final int usedMinutes;
        public final int allowanceMinutes;
        public final boolean isUnlimited;
        public final String plan;
        /** Bought interview minutes left (India); 0 for everyone else. */
        public final int minutesBalance;

        public AudioUsage(int usedMinutes, int allowanceMinutes, boolean isUnlimited, String plan) {
            this(usedMinutes, allowanceMinutes, isUnlimited, plan, 0);
        }

        public AudioUsage(int usedMinutes, int allowanceMinutes, boolean isUnlimited, String plan, int minutesBalance) {
            this.usedMinutes = usedMinutes;
            this.allowanceMinutes = allowanceMinutes;
            this.isUnlimited = isUnlimited;
            this.plan = plan;
            this.minutesBalance = minutesBalance;
        }

        public int remainingMinutes() {
            return isUnlimited ? Integer.MAX_VALUE : Math.max(0, allowanceMinutes - usedMinutes);
        }
    }

    public UserCredits getCredits(String uid) {
        try {
            Firestore db = FirestoreClient.getFirestore();
            DocumentReference ref = db.collection("users").document(uid);

            return db.runTransaction(tx -> {
                DocumentSnapshot snap = tx.get(ref).get();
                if (!snap.exists()) {
                    // A brand-new account asks for its first speech key about a second after it signs in,
                    // which is before the website has written its record. This used to answer 0, so every
                    // new person was told "No credits remaining" with their five answers sitting unused
                    // (2026-10-01). The caller is a verified account, so the record is made here, exactly
                    // as the website would have made it; the website then only updates it.
                    tx.create(ref, newAccountFields(uid, isEmailVerified(uid)));
                    return new UserCredits(FREE_TRIAL_CREDITS, "free", false);
                }

                // An email sign-up waits on Free until its address is proved, then starts the trial here or on the
                // website, whichever sees it first.
                if (TRIAL_PENDING.equals(snap.getString("planSource")) && isEmailVerified(uid)) {
                    Map<String, Object> trial = trialFields();
                    tx.update(ref, trial);
                    return new UserCredits(TRIAL_CREDITS, "pro", false, safeInt(readLong(snap, "minutesBalance")));
                }

                String plan = normalizePlan(snap.getString("plan"));
                long credits = readCredits(snap);
                int minutes = safeInt(readLong(snap, "minutesBalance"));
                if (isUnlimitedPlan(plan)) {
                    return new UserCredits(safeInt(credits), plan, true, minutes);
                }
                Instant resetAt = readResetDate(snap);

                if (resetAt == null) {
                    tx.update(ref, "creditsResetDate", nextResetDate());
                } else if (!Instant.now().isBefore(resetAt)) {
                    // Top-up packs are bought outright and must survive the monthly
                    // refill. Resetting to the plan cap alone silently destroyed
                    // credits the customer had already paid for. Free is not refilled.
                    credits = creditsAfterReset(plan, credits, readLong(snap, "purchasedCredits"));
                    // The listening month ends with it. addListeningMinutes clears the total only while the old date is
                    // still there, and this runs first, so a paying customer's minutes never came back.
                    tx.update(ref,
                            "credits", credits,
                            "creditsUsed", 0,
                            "audioMinutesUsed", 0,
                            "creditsResetDate", nextResetDate());
                    resetAt = Instant.parse(nextResetDate());
                }

                // Read loosely: a field of an unexpected type must never fail the balance itself.
                Object rawEnd = snap.get("stripeCurrentPeriodEnd");
                Long periodEnd = rawEnd instanceof Number n ? n.longValue() : null;
                Object rawSub = snap.get("stripeSubscriptionId"), rawInterval = snap.get("stripeBillingInterval");
                String shown = refreshShown(rawSub instanceof String v ? v : null, rawInterval instanceof String v ? v : null,
                        periodEnd, resetAt == null ? null : resetAt.toString(), Instant.now());
                return new UserCredits(safeInt(credits), plan, false, minutes, shown);
            }).get();
        } catch (Exception e) {
            System.err.println("Firestore getCredits error: " + describe(e));
            return UserCredits.failedLookup();
        }
    }

    /** The door to a live interview: bought minutes count. */
    public boolean canAfford(String uid) {
        UserCredits current = getCredits(uid);
        return current.isUnlimited || current.minutesBalance > 0 || current.credits >= INTERVIEW_QUESTION_COST;
    }

    /** Anything else (mock interview, resume tools): answers only, bought minutes do not count. */
    public boolean canAfford(String uid, int cost) {
        UserCredits current = getCredits(uid);
        return cost >= 0 && (current.isUnlimited || current.credits >= cost);
    }

    public boolean deductCredits(String uid) {
        return deductCredits(uid, INTERVIEW_QUESTION_COST, null);
    }

    public boolean deductCredits(String uid, int cost) {
        return deductCredits(uid, cost, null);
    }

    public boolean deductCredits(String uid, int cost, UsageEventService.Context context) {
        // Set inside the transaction, read after it. A transaction body can run
        // more than once on contention, so this records what the last attempt did.
        final java.util.concurrent.atomic.AtomicBoolean charged =
                new java.util.concurrent.atomic.AtomicBoolean(true);
        // Read from the same snapshot the charge is decided on, so the usage row
        // carries an address for the account without a second lookup.
        final java.util.concurrent.atomic.AtomicReference<String> email =
                new java.util.concurrent.atomic.AtomicReference<>(null);
        if (cost < 0) return false;
        try {
            Firestore db = FirestoreClient.getFirestore();
            DocumentReference ref = db.collection("users").document(uid);

            boolean deducted = db.runTransaction(tx -> {
                DocumentSnapshot snap = tx.get(ref).get();
                if (!snap.exists()) return false;

                email.set(snap.getString("email"));
                String plan = normalizePlan(snap.getString("plan"));
                if (isUnlimitedPlan(plan)) { charged.set(false); return true; }
                // Bought interview minutes pay for the time, so answers inside it are not charged credits. The minutes
                // since the last charge come off the balance here, whatever the app reports.
                long minutesBalance = readLong(snap, "minutesBalance");
                if (minutesCover(context) && minutesBalance > 0) {
                    long[] due = minutesForAnswer(readLong(snap, MINUTES_THROUGH_FIELD), System.currentTimeMillis());
                    if (due[0] > 0) {
                        tx.update(ref, Map.of(
                                "minutesBalance", Math.max(0, minutesBalance - due[0]),
                                MINUTES_THROUGH_FIELD, due[1],
                                "lastListeningAt", FieldValue.serverTimestamp()));
                    }
                    charged.set(false);
                    return true;
                }
                long credits = readCredits(snap);
                long creditsUsed = readLong(snap, "creditsUsed");
                Instant resetAt = readResetDate(snap);
                boolean resetNeeded = resetAt != null && !Instant.now().isBefore(resetAt);

                if (resetNeeded) {
                    // Same as getCredits: purchased top-ups survive the refill, and Free is
                    // not refilled at all.
                    credits = creditsAfterReset(plan, credits, readLong(snap, "purchasedCredits"));
                    creditsUsed = 0;
                }

                if (credits < cost) {
                    if (resetAt == null || resetNeeded) {
                        Map<String, Object> refill = new java.util.HashMap<>(Map.of(
                                "credits", credits,
                                "creditsUsed", creditsUsed,
                                "creditsResetDate", nextResetDate()));
                        if (resetNeeded) refill.put("audioMinutesUsed", 0);
                        tx.update(ref, refill);
                    }
                    return false;
                }

                // The pack balance goes down when the packs are what is being spent. It was never reduced
                // here, so the next monthly refill (plan plus purchased) handed back a pack that had already
                // been used, every month, to anyone who had ever bought one.
                long purchasedBefore = readLong(snap, "purchasedCredits");
                long purchasedAfter = Math.max(0,
                        purchasedBefore - purchasedPortionOfCharge(creditsUsed, cost, chargeCap(plan, snap)));

                Map<String, Object> spent = new java.util.HashMap<>(Map.of(
                        "credits", credits - cost,
                        "creditsUsed", creditsUsed + cost,
                        "purchasedCredits", purchasedAfter,
                        "creditsResetDate", resetAt == null || resetNeeded
                                ? nextResetDate() : resetAt.toString()));
                if (resetNeeded) spent.put("audioMinutesUsed", 0);
                tx.update(ref, spent);
                return true;
            }).get();

            // "Allowed to proceed" and "credits were taken" are different facts,
            // and the log reported the first as though it were the second. An
            // unlimited plan is allowed and charged nothing, so every request on
            // one printed "Credits deducted: cost=5" against an account whose
            // balance never moved, which makes the log useless for the one
            // question worth asking it: was this user actually charged.
            if (deducted) {
                System.out.println(charged.get()
                        ? "Credits deducted: uid=" + uid + " cost=" + cost
                        : "Allowed with no charge (unlimited plan or bought minutes): uid=" + uid);
                // Zero for an unlimited plan, on purpose. The action still
                // happened and still cost us a provider call, so it belongs in
                // the portal; it simply was not billed to this account.
                usageEvents.record(uid, email.get(), false,
                        charged.get() ? cost : 0, context);
            }
            return deducted;
        } catch (Exception e) {
            System.err.println("Firestore deductCredits error: " + describe(e));
            return false;
        }
    }

    /**
     * A failure description that actually identifies the failure.
     *
     * Every catch here logged e.getMessage() alone, and a good number of
     * exceptions carry no message: an ExecutionException wrapping a cause, a
     * NullPointerException from a field that was absent. The first refund
     * failure this service ever recorded printed "Firestore refundCredits
     * error: null", which says a refund was lost and nothing about why.
     *
     * A refund failing means a user was charged for something they did not
     * get, so it is the last place to be economical with detail.
     */
    private static String describe(Throwable e) {
        StringBuilder sb = new StringBuilder();
        for (Throwable t = e; t != null && sb.length() < 600; t = t.getCause()) {
            if (sb.length() > 0) sb.append("  <- ");
            sb.append(t.getClass().getSimpleName());
            if (t.getMessage() != null) sb.append(": ").append(t.getMessage());
            if (t.getCause() == t) break;
        }
        return sb.toString();
    }

    // An answer that was charged for and then not delivered is the clearest sign something is failing for customers.
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private AlertService alerts;

    private void noteRefund(UsageEventService.Context context) {
        // "Nothing on the screen to answer" is returned on purpose, not a failure: three of those from one guest emailed
        // the owner "answers are failing" (2026-10-27).
        if (alerts == null || (context != null && "screen_nothing".equals(context.action()))) return;
        alerts.noteFailure("refunds", 3, 10 * 60_000L, "Replysis: answers are failing",
                "Answers were charged and then could not be delivered, so the credits were given back.\n\n"
                        + "Customers are seeing an error or no answer. Look: https://replysis.com/admin (Live panel, Problems).");
    }

    public void refundCredits(String uid) {
        refundCredits(uid, INTERVIEW_QUESTION_COST, null);
    }

    public void refundCredits(String uid, int cost) {
        refundCredits(uid, cost, null);
    }

    public void refundCredits(String uid, int cost, UsageEventService.Context context) {
        refundCredits(uid, cost, context, true);
    }

    /**
     * @param countsAsFailure false when the person left before the answer reached them (pressed Space, closed the app):
     *                        still refunded, but not counted toward the "answers are failing" email, which three ordinary
     *                        cancels in ten minutes used to send.
     */
    public void refundCredits(String uid, int cost, UsageEventService.Context context, boolean countsAsFailure) {
        if (cost <= 0) return;
        if (countsAsFailure) noteRefund(context);
        try {
            Firestore db = FirestoreClient.getFirestore();
            DocumentReference ref = db.collection("users").document(uid);
            db.runTransaction(tx -> {
                DocumentSnapshot snap = tx.get(ref).get();
                if (!snap.exists()) return false;

                String plan = normalizePlan(snap.getString("plan"));
                if (isUnlimitedPlan(plan)) return false;
                // Answered inside bought minutes, so nothing was taken and nothing is given back.
                if (minutesCover(context) && readLong(snap, "minutesBalance") > 0) return false;
                long cap = chargeCap(plan, snap);
                long credits = readCredits(snap);
                long creditsUsed = readLong(snap, "creditsUsed");
                Instant resetAt = readResetDate(snap);
                boolean resetNeeded = resetAt != null && !Instant.now().isBefore(resetAt);

                long purchased = readLong(snap, "purchasedCredits");
                long purchasedRefund = 0;

                if (resetNeeded) {
                    // The month rolled over between the charge and the refund. A paid plan is
                    // simply refilled (plan plus packs); Free is not, so the refund itself is
                    // what gives the credits back.
                    credits = "free".equals(normalizePlan(plan))
                            ? balanceAfterRefund(credits, cost, cap, purchased, 0)
                            : creditsAfterReset(plan, credits, purchased);
                    creditsUsed = 0;
                } else {
                    purchasedRefund = purchasedPortionOfRefund(creditsUsed, cost, cap);
                    credits = balanceAfterRefund(credits, cost, cap, purchased, purchasedRefund);
                    creditsUsed = Math.max(0, creditsUsed - cost);
                }

                Map<String, Object> refunded = new java.util.HashMap<>(Map.of(
                        "credits", credits,
                        "creditsUsed", creditsUsed,
                        "purchasedCredits", purchased + purchasedRefund,
                        "creditsResetDate", resetAt == null || resetNeeded
                                ? nextResetDate() : resetAt.toString()));
                if (resetNeeded) refunded.put("audioMinutesUsed", 0);
                tx.update(ref, refunded);
                return true;
            }).get();
            System.out.println("Credits refunded: uid=" + uid + " amount=" + cost);
            // Negative, so a sum over the collection is what was actually kept.
            // A separate row rather than editing the charge: the attempt and the
            // refund are both facts, and the portal shows the failure rate.
            usageEvents.record(uid, null, false, -cost, context);
        } catch (Exception e) {
            System.err.println("Firestore refundCredits error: " + describe(e));
        }
    }

    public UserCredits getGuestCredits(String deviceId) {
        try {
            Firestore db = FirestoreClient.getFirestore();
            DocumentReference ref = db.collection(ANON_COLLECTION).document(deviceId);

            return db.runTransaction(tx -> {
                DocumentSnapshot snap = tx.get(ref).get();
                if (!snap.exists()) {
                    tx.set(ref, newGuestDocument(GUEST_FREE_CREDITS));
                    return new UserCredits(GUEST_FREE_CREDITS, "guest", false);
                }

                long credits = readCredits(snap);
                Instant resetAt = readResetDate(snap);
                if (resetAt == null || !Instant.now().isBefore(resetAt)) {
                    // One-time trial: the month rolling over moves the date and does not refill.
                    tx.update(ref,
                            "credits", credits,
                            "creditsUsed", 0,
                            "creditsResetDate", nextResetDate(),
                            "plan", "guest");
                }
                return new UserCredits(safeInt(credits), "guest", false);
            }).get();
        } catch (Exception e) {
            System.err.println("Firestore getGuestCredits error: " + describe(e));
            return new UserCredits(0, "guest", false);
        }
    }

    public boolean canAffordGuest(String deviceId) {
        return canAffordGuest(deviceId, INTERVIEW_QUESTION_COST);
    }

    public boolean canAffordGuest(String deviceId, int cost) {
        return cost >= 0 && getGuestCredits(deviceId).credits >= cost;
    }

    public boolean deductGuestCredits(String deviceId) {
        return deductGuestCredits(deviceId, INTERVIEW_QUESTION_COST, null);
    }

    public boolean deductGuestCredits(String deviceId, int cost) {
        return deductGuestCredits(deviceId, cost, null);
    }

    public boolean deductGuestCredits(String deviceId, int cost, UsageEventService.Context context) {
        if (cost < 0) return false;
        try {
            Firestore db = FirestoreClient.getFirestore();
            DocumentReference ref = db.collection(ANON_COLLECTION).document(deviceId);

            boolean deducted = db.runTransaction(tx -> {
                DocumentSnapshot snap = tx.get(ref).get();
                long credits;
                long creditsUsed;
                Instant resetAt;

                if (!snap.exists()) {
                    credits = GUEST_FREE_CREDITS;
                    creditsUsed = 0;
                    resetAt = null;
                } else {
                    credits = readCredits(snap);
                    creditsUsed = readLong(snap, "creditsUsed");
                    resetAt = readResetDate(snap);
                    if (resetAt == null || !Instant.now().isBefore(resetAt)) {
                        // One-time trial: not refilled when the month rolls over.
                        creditsUsed = 0;
                    }
                }

                boolean resetNeeded = resetAt != null && !Instant.now().isBefore(resetAt);
                if (credits < cost) {
                    if (!snap.exists()) {
                        tx.set(ref, newGuestDocument(credits));
                    } else if (resetAt == null || resetNeeded) {
                        tx.update(ref,
                                "credits", credits,
                                "creditsUsed", creditsUsed,
                                "creditsResetDate", nextResetDate(),
                                "plan", "guest");
                    }
                    return false;
                }

                Map<String, Object> updated = Map.of(
                        "credits", credits - cost,
                        "creditsUsed", creditsUsed + cost,
                        "creditsResetDate", resetAt == null || resetNeeded
                                ? nextResetDate() : resetAt.toString(),
                        "plan", "guest"
                );
                if (snap.exists()) tx.update(ref, updated);
                else tx.set(ref, updated);
                return true;
            }).get();

            if (deducted) {
                System.out.println("Guest credits deducted: device=" + deviceId + " cost=" + cost);
                usageEvents.record(deviceId, null, true, cost, context);
            }
            return deducted;
        } catch (Exception e) {
            System.err.println("Firestore deductGuestCredits error: " + describe(e));
            return false;
        }
    }

    public void refundGuestCredits(String deviceId) {
        refundGuestCredits(deviceId, INTERVIEW_QUESTION_COST, null);
    }

    public void refundGuestCredits(String deviceId, int cost) {
        refundGuestCredits(deviceId, cost, null);
    }

    public void refundGuestCredits(String deviceId, int cost, UsageEventService.Context context) {
        refundGuestCredits(deviceId, cost, context, true);
    }

    /** As refundCredits with countsAsFailure. */
    public void refundGuestCredits(String deviceId, int cost, UsageEventService.Context context, boolean countsAsFailure) {
        if (cost <= 0) return;
        if (countsAsFailure) noteRefund(context);
        try {
            Firestore db = FirestoreClient.getFirestore();
            DocumentReference ref = db.collection(ANON_COLLECTION).document(deviceId);
            db.runTransaction(tx -> {
                DocumentSnapshot snap = tx.get(ref).get();
                if (!snap.exists()) return false;

                long credits = readCredits(snap);
                long creditsUsed = readLong(snap, "creditsUsed");
                Instant resetAt = readResetDate(snap);
                boolean resetNeeded = resetAt != null && !Instant.now().isBefore(resetAt);

                // The trial is never refilled, so a refund is just the credits coming back,
                // whether or not the month rolled over in between.
                credits = Math.min(GUEST_FREE_CREDITS, credits + cost);
                creditsUsed = (resetAt == null || resetNeeded) ? 0 : Math.max(0, creditsUsed - cost);

                tx.update(ref,
                        "credits", credits,
                        "creditsUsed", creditsUsed,
                        "creditsResetDate", resetAt == null || resetNeeded
                                ? nextResetDate() : resetAt.toString(),
                        "plan", "guest");
                return true;
            }).get();
            System.out.println("Guest credits refunded: device=" + deviceId + " amount=" + cost);
            usageEvents.record(deviceId, null, true, -cost, context);
        } catch (Exception e) {
            System.err.println("Firestore refundGuestCredits error: " + describe(e));
        }
    }

    private static Map<String, Object> newGuestDocument(long credits) {
        return Map.of(
                "credits", credits,
                "creditsUsed", GUEST_FREE_CREDITS - credits,
                "creditsResetDate", nextResetDate(),
                "plan", "guest"
        );
    }

    private static String normalizePlan(String plan) {
        if (plan == null) return "free";
        String normalized = plan.trim().toLowerCase();
        return PLAN_MONTHLY_CREDITS.containsKey(normalized) ? normalized : "free";
    }

    /**
     * The month's own answers before packs start being spent. A Practice account stays on plan "free", whose 25 credits
     * would count everything after the first five answers as pack spending while Practice answers were still left.
     * Same rule as the website's productFacts chargeCap.
     */
    static long chargeCap(String plan, boolean practiceActive, Long audioAllowance) {
        if (practiceActive && "free".equals(normalizePlan(plan))) {
            return audioAllowance != null && audioAllowance == PRACTICE_AUDIO_MINUTES_INDIA ? PRACTICE_CREDITS_INDIA : PRACTICE_CREDITS;
        }
        return monthlyCredits(plan);
    }

    private static long chargeCap(String plan, DocumentSnapshot snap) {
        return chargeCap(plan, practiceActive(snap.getBoolean("mockPlan"), snap.getString("mockPlanUntil"), Instant.now()),
                readNullableLong(snap, "audioMinutesAllowance"));
    }

    /** Whether the Practice plan runs: its subscription, or an India month paid once that has not ended. */
    static boolean practiceActive(Boolean mockPlan, String mockPlanUntil, Instant now) {
        if (Boolean.TRUE.equals(mockPlan)) return true;
        if (mockPlanUntil == null || mockPlanUntil.isBlank()) return false;
        try {
            return Instant.parse(mockPlanUntil).isAfter(now);
        } catch (Exception ignored) {
            return false;
        }
    }

    private static int monthlyCredits(String plan) {
        return PLAN_MONTHLY_CREDITS.getOrDefault(normalizePlan(plan), FREE_TRIAL_CREDITS);
    }

    /**
     * Whether a plan is exempt from metering. Nothing is, any more.
     *
     * Every paid tier used to be unlimited on the desktop path, decided before
     * there were customers and before the website committed to numbers. The
     * website has since sold Pro as 2,000 credits a month and Max as 5,000, and
     * enforces exactly that, while the desktop app handed the same subscriber an
     * unlimited allowance and showed an infinity symbol where the balance goes.
     *
     * Two prices for the same plan depending on which of your own apps someone
     * opens is not a generosity worth keeping. It makes the pricing page untrue,
     * it hides usage from the person paying for it, and it leaves no honest way
     * to tell a heavy user they have reached a limit that was never applied.
     *
     * The plan caps here already matched the website exactly. Only this bypass
     * disagreed.
     */
    private static boolean isUnlimitedPlan(String plan) {
        return false;
    }

    private static long readCredits(DocumentSnapshot snap) {
        return readLong(snap, "credits");
    }

    private static long readLong(DocumentSnapshot snap, String field) {
        Long value = snap.getLong(field);
        return value != null ? Math.max(0, value) : 0;
    }

    /**
     * Which reset the listening counter was last zeroed for, as the reset date in epoch milliseconds. The website's
     * app/api/usage/listening/route.ts writes the same field.
     */
    static final String AUDIO_PERIOD_FIELD = "audioMinutesPeriodMs";

    /**
     * When the month's reset date has passed but nothing has moved it yet (only an answer moves it), the counter is zeroed
     * once for that date and then counts up again. Zeroing it on every report instead (bug round 50) let a person who only
     * listens, and never asks for an answer, keep the counter at one report's minutes for as long as they liked, so the
     * fair use guard never applied. Returns the reset date to record when the counter must be zeroed now, otherwise null.
     */
    static Long listeningPeriod(Instant resetAt, Object storedPeriod, Instant now) {
        if (resetAt == null || now.isBefore(resetAt)) return null;
        long period = resetAt.toEpochMilli();
        if (storedPeriod instanceof Number n && n.longValue() == period) return null;
        return period;
    }

    private static Instant readResetDate(DocumentSnapshot snap) {
        Object raw = snap.get("creditsResetDate");
        if (raw instanceof String value && !value.isBlank()) {
            try {
                return Instant.parse(value);
            } catch (Exception ignored) {
                return null;
            }
        }
        return null;
    }

    /**
     * The record of a brand-new Free account: the same fields the website writes in
     * app/api/auth/session/route.ts (ensureUserProfile). Whichever of the two runs first creates it, and
     * the other only updates it, so the email and display name are filled in by the website afterwards.
     */
    static Map<String, Object> newAccountFields(String uid) {
        return newAccountFields(uid, true);
    }

    /**
     * Security audit 2026-12-07: an email sign-up whose address is not proved yet starts on Free ("trial-pending") and
     * gets the trial once verified, the same as the website's session route. Google sign-ins are verified already.
     */
    static final String TRIAL_PENDING = "trial-pending";

    static Map<String, Object> newAccountFields(String uid, boolean emailVerified) {
        Map<String, Object> fields = new java.util.HashMap<>();
        fields.put("uid", uid);
        if (emailVerified) {
            fields.putAll(trialFields());
        } else {
            fields.put("plan", "free");
            fields.put("planSource", TRIAL_PENDING);
            fields.put("credits", FREE_TRIAL_CREDITS);
            fields.put("creditsUsed", 0);
            fields.put("creditsResetDate", Instant.now().plus(30, ChronoUnit.DAYS).toString());
        }
        fields.put("purchasedCredits", 0);
        fields.put("stripeCustomerId", null);
        fields.put("stripeSubscriptionId", null);
        fields.put("stripeSubscriptionStatus", null);
        fields.put("stripeCancelAtPeriodEnd", false);
        fields.put("stripeCurrentPeriodEnd", null);
        fields.put("stripeBillingInterval", null);
        fields.put("createdAt", FieldValue.serverTimestamp());
        fields.put("lastLogin", FieldValue.serverTimestamp());
        return fields;
    }

    /**
     * The 1 day Pro trial every new account starts on (owner, 2026-11-02, was 3 days), the same numbers as the website's
     * productFacts TRIAL_*. PassExpiryService moves it to Free at passExpiresAt; the refill date sits a day later.
     */
    static Map<String, Object> trialFields() {
        Instant trialEnd = Instant.now().plus(TRIAL_DAYS, ChronoUnit.DAYS);
        Map<String, Object> fields = new java.util.HashMap<>();
        fields.put("plan", "pro");
        fields.put("planSource", "trial");
        fields.put("passExpiresAt", trialEnd.toString());
        fields.put("trialStartedAt", FieldValue.serverTimestamp());
        fields.put("audioMinutesAllowance", TRIAL_AUDIO_MINUTES);
        fields.put("credits", TRIAL_CREDITS);
        fields.put("creditsUsed", 0);
        fields.put("creditsResetDate", trialEnd.plus(1, ChronoUnit.DAYS).toString());
        return fields;
    }

    /** Whether Firebase says this account's email is proved. A failed lookup counts as no; the next call asks again. */
    private static boolean isEmailVerified(String uid) {
        try {
            return com.google.firebase.auth.FirebaseAuth.getInstance().getUser(uid).isEmailVerified();
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * The date a paid account's answers refresh, as shown to the customer (bug round 38, 2026-11-07). The same rule as the
     * website's app/lib/refresh-date.ts: a monthly subscription refills on its renewal day (stripeCurrentPeriodEnd, in
     * seconds), while creditsResetDate sits three days later as a safety margin; everything else refills on creditsResetDate.
     */
    static String refreshShown(String subscriptionId, String interval, Long periodEndSeconds, String resetDate, Instant now) {
        if (subscriptionId != null && !subscriptionId.isBlank() && "monthly".equals(interval)
                && periodEndSeconds != null && Instant.ofEpochSecond(periodEndSeconds).isAfter(now)) {
            return Instant.ofEpochSecond(periodEndSeconds).toString();
        }
        return resetDate;
    }

    private static String nextResetDate() {
        return ZonedDateTime.now(ZoneOffset.UTC)
                .plusMonths(1)
                .withDayOfMonth(1)
                .truncatedTo(ChronoUnit.DAYS)
                .toInstant()
                .toString();
    }

    private static int safeInt(long value) {
        return (int) Math.min(Integer.MAX_VALUE, Math.max(0, value));
    }

    public static class UserCredits {
        public final int credits;
        public final String plan;
        public final boolean isUnlimited;
        /** Bought interview minutes left (India); 0 for everyone else. */
        public final int minutesBalance;

        public UserCredits(int credits, String plan, boolean isUnlimited) {
            this(credits, plan, isUnlimited, 0);
        }

        /** When the answers refresh, as the customer should be told (refreshShown), or null when unknown. */
        public final String refreshesAt;

        public UserCredits(int credits, String plan, boolean isUnlimited, int minutesBalance) {
            this(credits, plan, isUnlimited, minutesBalance, null);
        }

        public UserCredits(int credits, String plan, boolean isUnlimited, int minutesBalance, String refreshesAt) {
            this(credits, plan, isUnlimited, minutesBalance, refreshesAt, false);
        }

        /**
         * True when the balance could not be read and this is the safe stand-in (0 answers, free). Callers that must not
         * punish a paying person for a database fault, such as the screen read ahead, check it.
         */
        public final boolean lookupFailed;

        private UserCredits(int credits, String plan, boolean isUnlimited, int minutesBalance, String refreshesAt, boolean lookupFailed) {
            this.credits = credits;
            this.plan = plan;
            this.isUnlimited = isUnlimited;
            this.minutesBalance = minutesBalance;
            this.refreshesAt = refreshesAt;
            this.lookupFailed = lookupFailed;
        }

        /** The stand-in when the balance could not be read. */
        public static UserCredits failedLookup() {
            return new UserCredits(0, "free", false, 0, null, true);
        }
    }
}
