package com.replysis.backend.controller;

import com.replysis.backend.security.AppInfo;
import com.replysis.backend.security.IdentityResolverService;
import com.replysis.backend.security.RequestIdentity;
import com.replysis.backend.security.SimpleRateLimiter;
import com.replysis.backend.service.FirestoreCreditsService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/v1/interview")
public class InterviewController {

    // A line in the admin Live feed for work no billed answer records. Absent in tests.
    @Autowired(required = false)
    private com.replysis.backend.service.ActivityService activity;

    @Autowired
    private IdentityResolverService identityResolver;

    @Autowired
    private FirestoreCreditsService creditsService;

    // Token counts arrive after the charge, so the controller attaches them to
    // the row the credits service already wrote.
    @Autowired
    private com.replysis.backend.service.UsageEventService usageEvents;

    @Autowired
    private SimpleRateLimiter rateLimiter;

    // Copies each answer, as it streams, to the same account's phone (the mobile app's Companion screen). Spring sets the
    // shared one; a controller built by hand in a test gets its own, which nobody is listening to.
    @Autowired(required = false)
    private com.replysis.backend.service.CompanionHub companion = new com.replysis.backend.service.CompanionHub();


    @Value("${gemini.api.key:}")
    private String geminiApiKey;

    @Value("${cerebras.api.key:}")
    private String cerebrasApiKey;


    // Cerebras speaks the same OpenAI chat-completions shape. Verified against
    // the live endpoint that it accepts this file's exact payload - temperature,
    // top_p, frequency_penalty, presence_penalty and reasoning_effort together -
    // rather than assuming it, because Gemini validates strictly and 400s on
    // fields it does not know, and that lesson cost a working answer path once.
    private static final String CEREBRAS_ENDPOINT = "https://api.cerebras.ai/v1/chat/completions";
    // Google's OpenAI-compatibility endpoint, not the native generateContent
    // API. It accepts the exact same {model, messages, stream} shape this file
    // already builds for Groq and OpenAI — including image_url data URIs and
    // SSE chunks shaped as data: {"choices":[{"delta":{"content":...}}]} — so
    // it drops into callVisionProvider/readScreenForCoding with zero format
    // translation. Verified against this endpoint directly before wiring it in.
    private static final String GEMINI_ENDPOINT = "https://generativelanguage.googleapis.com/v1beta/openai/chat/completions";
    // Groq shut down llama-3.1-8b-instant on 2026-08-16 and names gpt-oss-20b as
    // its replacement. Keeping the small, fast model here on purpose: answers
    // stream while the candidate is still being asked the question.
    // OFF GROQ ENTIRELY, on the owner's instruction, and the reason is
    // structural rather than a preference: Groq has no paid tier. The free
    // allowance is 8,000 tokens a minute for the whole account - measured from
    // the live key's own x-ratelimit headers - and one question costs about
    // 2,250 of them. That is roughly three and a half questions per minute
    // across every customer, and no amount of money raises it. A provider you
    // cannot buy more of is not a provider you can launch on.
    //
    // gemini-3.5-flash-lite measured against the alternatives on this key:
    //
    //     gemini-3.5-flash-lite   0.89s, 1.12s   1731 chars, fenced code
    //     gemini-3.1-flash-lite   2.40s, 1.17s   (previous choice, spiky)
    //     gemini-3.5-flash        4.16s, 4.07s   too slow
    //     gemini-2.5-flash        0.10s          returns nothing at all
    //
    // Faster than what it replaces, steadier, and it emits fenced code, which
    // the Windows client needs to route an answer into its code panel.
    // The fallback is the previous Gemini model. Groq's per-model allowances
    // were a real second budget on one free key, which is why they were used -
    // but Groq is gone from this file entirely and a fallback has to be
    // something that can scale.
    private static final String SECOND_CHOICE_MODEL = "gemini-3.1-flash-lite";

    // Primary screen reader as of 2026-08-22. Measured head-to-head against
    // qwen3.6-27b on a hard synthetic screen (file tree, two compiler errors,
    // a failing test with expected/actual values, exact line numbers): Gemini
    // read every fact in 1.46s, qwen recognised the problem shape and answered
    // from memory instead of reading the red compile error on screen. Also
    // ~37% fewer prompt tokens and no per-minute ceiling, unlike Groq's free
    // tier. See MAC_CATCHUP.md for the full comparison.
    // Same move for the screen reader: 3.5 over 3.1 on the measurements above.
    private static final String VISION_MODEL_GEMINI = "gemini-3.5-flash-lite";

    // The spoken-answer model. Same family as the vision one on purpose: it is
    // the fastest tier Google sells, measured under a second to first token,
    // which is the number that matters when somebody is waiting to speak.
    private static final String ANSWER_MODEL_GEMINI = "gemini-3.5-flash-lite";

    // The spoken-answer model, measured head-to-head against Gemini on the same
    // prompt, first token, six runs each on 2026-09-11:
    //
    //     cerebras gpt-oss-120b    253 269 295 241 253 264 ms
    //     gemini-3.5-flash-lite    671 636 569 2330 3085 3109 ms
    //
    // Faster on the median, and that is the smaller half of it. Cerebras varies
    // by 54ms across six runs where Gemini varies by 2,540ms and went over two
    // seconds on three of six. The spike is what a candidate experiences as the
    // app hanging in front of an interviewer, and it is the thing the owner has
    // been reporting for weeks. A model that is steady at 253ms beats one that
    // is usually 600ms and sometimes three seconds.
    //
    // Capacity on the paid tier, read from the response headers rather than a
    // pricing page: 1,000 requests/min and 500,000 tokens/min. One real
    // interview question measured 847 tokens, so roughly 590 questions a
    // minute. Groq, for comparison, allowed about three and a half.
    private static final String ANSWER_MODEL_CEREBRAS = "gpt-oss-120b";

    // The owner, 2026-12-15: "still the answer is like textbook answer not human words to talk in interviews". Five prompt
    // changes measured on gpt-oss-120b did not make it sound spoken; the same app prompts on qwen-3.8-27b (same Cerebras
    // account) did, with first words at 0.20 s against 0.29 s and about 2.6 times the cost per answer. The owner chose to
    // try it on their own account first ("Trial only for me"): the Windows trial copy sends "answerTrial": "spoken", and
    // only the owner's signed-in account (ADMIN_EMAIL, verified) gets qwen. Everyone else, and the owner without the field,
    // stays on gpt-oss-120b. The backup (Gemini) and every retry are unchanged.
    static final String TRIAL_SPOKEN_MODEL = "qwen-3.8-27b";

    /** The answer model for one request. The owner check runs only when the trial is asked for, so it costs nobody else. */
    static String chooseAnswerModel(boolean answerOnCerebras, Object trialField,
                                    java.util.function.BooleanSupplier isOwner) {
        if (!answerOnCerebras) return ANSWER_MODEL_GEMINI;
        boolean asked = trialField instanceof String s && s.equals("spoken");
        return asked && isOwner.getAsBoolean() ? TRIAL_SPOKEN_MODEL : ANSWER_MODEL_CEREBRAS;
    }

    // Token cap for the coding stage of a screen answer. gpt-oss bills its
    // reasoning against max_tokens, and a whole class plus the spoken part can
    // pass the answer path's 700 on a hard problem. A truncated class does not
    // compile, which is worse than a slow one. The cap does not change time to
    // first token.
    private static final int CODING_STAGE_MAX_TOKENS = 1800;

    // What one answer or one screen read costs. Taken from the credits
    // service so the charge and the recorded usage cannot disagree.
    private static final int ANSWER_COST =
            com.replysis.backend.service.FirestoreCreditsService.INTERVIEW_QUESTION_COST;
    private static final int    COST_PER_QUESTION = 5;
    private static final int    MAX_QUESTION_CHARS = 4_000;
    // The screen-analysis prompt is not user-typed text — it is a fixed template
    // the app builds itself (problem/approach/code/tests/complexity/explanation
    // sections for coding and system-design screens). Measured at ~6,445 chars
    // and growing as sections are added, it was silently rejected by the 4,000
    // char question ceiling: every screen analysis request failed with a 400
    // and no log line, because MAX_QUESTION_CHARS was reused here instead of a
    // limit sized for what this endpoint actually receives.
    private static final int    MAX_SCREEN_PROMPT_CHARS = 20_000;
    private static final int    MAX_RESUME_CHARS = 30_000;
    // Abuse ceilings, not size targets. The client's system message carries the
    // resume (up to MAX_RESUME_CHARS) plus locked facts and format rules, so it
    // is routinely far larger than a chat turn: a real request was measured at
    // 10,638 bytes across 2 messages and a 6,000-char cap silently rejected it.
    // A long interview also accumulates history, so the count must leave room.
    private static final int    MAX_MESSAGE_COUNT = 100;
    private static final int    MAX_MESSAGE_CHARS = 60_000;
    // All messages together (round 59, 2026-11-07): 100 messages of 60,000 each let one request send six million
    // characters to the model, billed even when the charge was then refused. A real request is a resume, its rules and
    // a trimmed history, far under this.
    static final int            MAX_TOTAL_MESSAGE_CHARS = 160_000;
    private static final int    MAX_IMAGE_BASE64_CHARS = 8_000_000;
    private static final int    PER_IDENTITY_PER_MINUTE = 12;
    private static final int    PER_IP_PER_MINUTE = 30;

    private final ObjectMapper mapper = new ObjectMapper();
    // How long the main answer model gets alone before the backup is asked too. 0 turns it off.
    @org.springframework.beans.factory.annotation.Value("${answer.hedge.ms:900}")
    private long answerHedgeMs;

    private final HttpClient   httpClient = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(15))
            .build();

    // ── Keeping the models warm ──────────────────────────────────────────────
    // A connection to a provider that has been idle is closed by the provider, and the next real question then pays for a new
    // handshake (and, on a quiet server, a cold code path) on top of the model's own time. One tiny real request every half
    // minute, made through the SAME client the answers use, keeps those connections open. It costs a few tokens (well under
    // a cent a day) and spends no customer's answers. Called by ReadinessService; returns milliseconds, or a negative code:
    // -1 the request failed, -2 that provider is not configured here.
    public long warmAnswerModel() {
        return warmOnce("answer", CEREBRAS_ENDPOINT, cerebrasApiKey, ANSWER_MODEL_CEREBRAS);
    }

    /** The model a real answer falls back to when the main one errors, so "can an answer be produced" can be asked as a whole. */
    public long warmAnswerBackup() {
        return warmOnce("answer backup", GEMINI_ENDPOINT, geminiApiKey, ANSWER_MODEL_GEMINI);
    }

    public long warmScreenModel() {
        return warmOnce("screen", GEMINI_ENDPOINT, geminiApiKey, VISION_MODEL_GEMINI);
    }

    private long warmOnce(String label, String endpoint, String apiKey, String model) {
        if (apiKey == null || apiKey.isBlank()) return -2;
        long started = System.currentTimeMillis();
        try {
            var reply = callAiProvider(endpoint, apiKey, model,
                    List.of(Map.of("role", "user", "content", "Reply with the single word ready.")), 24);
            // Read it the way a real answer is read (line by line, through the same parsers) so that path stays warm as well.
            if (reply.statusCode() == 200) {
                try (BufferedReader reader = new BufferedReader(
                        new InputStreamReader(reply.body(), java.nio.charset.StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = reader.readLine()) != null) {
                        if (!line.startsWith("data: ")) continue;
                        contentToken(line);
                        usageTokens(line);
                    }
                }
            } else {
                // Say why, because a bare "the request failed" cannot be acted on: a rate limit, an outage and a bad key look the same.
                String said;
                try (var body = reply.body()) {
                    said = new String(body.readNBytes(160), java.nio.charset.StandardCharsets.UTF_8).replaceAll("[\\r\\n\\t\\p{Cntrl}]+", " ").trim();
                }
                System.out.println("[WARM] " + label + " check failed after " + (System.currentTimeMillis() - started)
                        + " ms: HTTP " + reply.statusCode() + (said.isEmpty() ? "" : " " + said));
            }
            return reply.statusCode() == 200 ? System.currentTimeMillis() - started : -1;
        } catch (Exception e) {
            String why = String.valueOf(e.getMessage());
            System.out.println("[WARM] " + label + " check failed after " + (System.currentTimeMillis() - started)
                    + " ms: " + e.getClass().getSimpleName() + " " + (why.length() > 120 ? why.substring(0, 120) : why));
            return -1;
        }
    }

    // ── GET /api/v1/interview/credits ────────────────────────────────────────
    // Returns current credit balance for the authenticated user, or — with no
    // Authorization header but an X-Device-Id header instead — the free guest
    // trial balance for that hardware device (see resolveIdentity()).
    @GetMapping("/credits")
    public ResponseEntity<?> getCredits(
            @RequestHeader(value = "Authorization", required = false) String authHeader,
            @RequestHeader(value = "X-Device-Id", required = false) String deviceId,
            HttpServletRequest request) {
        // Each call reads the database three times, and for a new device id writes it: limited so a loop cannot run up
        // the bill. Far above what any app polls.
        if (!rateLimiter.tryAcquire("credits-get-ip:" + rateLimiter.clientIp(request), 120, 60_000L))
            return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS).header("Retry-After", "60").build();

        RequestIdentity identity = identityResolver.resolve(authHeader, deviceId);
        if (identity == null)
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                    .body(Map.of("error", "Invalid or missing token"));

        FirestoreCreditsService.UserCredits credits = identity.isGuest()
                ? creditsService.getGuestCredits(identity.deviceId())
                : creditsService.getCredits(identity.uid());
        // Windows 1.0.40 and 1.0.41 refuse to ask once "credits" is under one answer, without looking at bought minutes.
        // A customer bought 45 minutes and the app kept saying "You have 0 answers left" (2026-10-21). While minutes
        // remain, live answers are paid from minutes (minutesCover), so the app is told it may ask. The real balance is
        // in "creditsReal"; nothing is charged twice, and mock interviews and resume tools still check the real credits.
        int reported = (!identity.isGuest() && credits.minutesBalance > 0) ? Math.max(credits.credits, 50) : credits.credits;
        // A paid plan with answers left shows answers, not minutes: the app's badge said "1 min left" to a Pro customer
        // holding 500 answers (2026-10-22). Display only; the minutes stay on the account and are still spent first.
        boolean planCovers = credits.isUnlimited || (!"free".equalsIgnoreCase(credits.plan) && credits.credits >= 20);
        int minutesShown = planCovers ? 0 : credits.minutesBalance;
        // The Practice plan (2026-10-27) sits on a free account with its own monthly answers: "practice" lets the apps say
        // "Practice" instead of "5 answers, one time". Older apps ignore it.
        boolean practice = !identity.isGuest() && "free".equalsIgnoreCase(credits.plan)
                && QuestionController.practiceActive(identity.uid());
        // "trial": the 1 day free trial runs on plan "pro"; apps show "Free trial", never "Pro" (owner, 2026-10-27).
        boolean trial = !identity.isGuest() && !"free".equalsIgnoreCase(credits.plan)
                && QuestionController.trialActive(identity.uid());
        Map<String, Object> reply = new java.util.HashMap<>(Map.of(
                "credits",        reported,
                "creditsReal",    credits.credits,
                "plan",           credits.plan,
                "practice",       practice,
                "trial",          trial,
                "isUnlimited",    credits.isUnlimited,
                "minutesBalance", minutesShown
        ));
        // When the answers refresh, so the apps stop guessing the 1st of next month (round 38). Older apps ignore it.
        if (credits.refreshesAt != null) reply.put("refreshesAt", credits.refreshesAt);
        return ResponseEntity.ok(reply);
    }

    // ── POST /api/v1/interview/ask ───────────────────────────────────────────
    // Main endpoint: verify token → check credits → call AI → deduct → return
    @PostMapping(value = "/ask", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public ResponseEntity<StreamingResponseBody> askQuestion(
            @RequestHeader(value = "Authorization", required = false) String authHeader,
            @RequestHeader(value = "X-Device-Id", required = false) String deviceId,
            HttpServletRequest request,
            @RequestBody Map<String, Object> payload) {

        // 1. Verify Firebase token, or fall back to the free guest trial by device ID
        RequestIdentity identity = identityResolver.resolve(authHeader, deviceId);
        if (identity == null)
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).build();

        if (!allowExpensiveRequest(identity, request, "ask"))
            return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS).build();

        // 3. Validate every client-controlled input before it reaches an AI
        // provider. This caps spend, rejects malformed message objects, and
        // keeps provider selection on a server-side allow-list.
        String question = text(payload.get("question"), MAX_QUESTION_CHARS);
        String resume = textOrEmpty(payload.get("resume"), MAX_RESUME_CHARS);
        String providerInput = textOrEmpty(payload.get("provider"), 20);
        if (providerInput == null) return rejectAsk("provider field was not usable text");
        // Shipped desktop clients send "groq" in this field and cannot be
        // updated retroactively, so the string is still accepted. It is a label
        // now and selects nothing: every route in this file is Gemini.
        final String provider = providerInput.isBlank() ? "gemini" : providerInput.toLowerCase();

        if (question == null || question.isBlank())
            return rejectAsk("question missing, blank, or longer than " + MAX_QUESTION_CHARS + " chars");
        if (resume == null)
            return rejectAsk("resume longer than " + MAX_RESUME_CHARS + " chars");
        // "openai" stays accepted for the same reason as "groq": installed Windows
        // builds send it for anyone who once chose GPT-4o. It is only a label now.
        if (!provider.equals("groq") && !provider.equals("openai") && !provider.equals("gemini"))
            return rejectAsk("provider not on the allow-list");

        // 4. Build AI messages.
        //    Prefer the client-supplied messages array — it carries full conversation
        //    history, locked facts, format rules, and resume context built by PromptBuilder.
        //    Fall back to a simple system-prompt pair only when nothing is provided.
        Object rawMessages = payload.get("messages");
        List<Map<String, Object>> clientMessages = sanitizeMessages(rawMessages);
        if (rawMessages != null && clientMessages == null)
            return rejectAsk("messages array rejected: over " + MAX_MESSAGE_COUNT
                    + " messages, a message over " + MAX_MESSAGE_CHARS
                    + " chars, a blank message, or a bad role/shape");

        final List<?> aiMessages;
        if (clientMessages != null && !clientMessages.isEmpty()) {
            aiMessages = clientMessages;   // full context from the C# PromptBuilder
        } else {
            // Fallback: no messages from client — build a minimal pair
            String systemPrompt = buildSystemPrompt(resume);
            aiMessages = List.of(
                Map.of("role", "system", "content", systemPrompt),
                Map.of("role", "user",   "content", question)
            );
        }

        // 5. Build AI request
        //
        // Gemini, for everything. There is no second provider in this path.
        //
        // Three decisions were stacked in this comment, each contradicting the
        // one above it and none of them deleted. What follows is the history
        // compressed, because the measurements are worth keeping and the
        // reversals are what stop somebody swapping it back.
        //
        // 1. It led with Groq's free tier, and that failed users outright
        //    rather than slowly: ten requests in twenty-five minutes on one
        //    real session produced six rate limits, and once both Groq models
        //    were drained the chain ended at an OpenAI account inactive since
        //    2026-08-22 - credits deducted, every provider refused, credits
        //    refunded, and the candidate given nothing while an interviewer
        //    waited.
        //
        // 2. It swapped back to Groq on latency, measured 2026-08-28:
        //
        //        gemini-3.1-flash-lite    607ms, 623ms, 2811ms
        //        groq gpt-oss-20b         640ms small prompt, 940ms at 8.7 KB
        //
        //    Gemini was usually fast and occasionally four times slower, and
        //    the spike is what a candidate experiences as the app hanging.
        //
        // 3. Groq was removed entirely, and that is where it stands. Groq is
        //    still about 200ms faster and it does not matter: Groq sells no
        //    capacity above 8,000 tokens a minute - roughly three and a half
        //    questions a minute for the whole product, across every user - and
        //    has no paid tier to buy more of. Speed you cannot buy more of is
        //    not speed you can build on.
        //
        // The 2811ms spike from (2) is real and unsolved. It is a reason to
        // find a faster provider that sells capacity, not a reason to go back:
        // re-measured 2026-09-11 at 624/621/666ms on gemini-3.5-flash-lite,
        // with no spike in three runs.
        // Cerebras leads when its key is present, Gemini catches. If the
        // Cerebras key is absent this is Gemini exactly as before, so the
        // deployment can carry the key or not and neither state is broken.
        final boolean answerOnCerebras = cerebrasApiKey != null && !cerebrasApiKey.isBlank();

        String endpoint = answerOnCerebras ? CEREBRAS_ENDPOINT     : GEMINI_ENDPOINT;
        String apiKey   = answerOnCerebras ? cerebrasApiKey        : geminiApiKey;
        String model    = chooseAnswerModel(answerOnCerebras, payload.get("answerTrial"),
                () -> identityResolver.isOwner(authHeader));
        if (TRIAL_SPOKEN_MODEL.equals(model)) System.out.println("[TRIAL] owner's answer on " + model);

        if (apiKey == null || apiKey.isBlank()) {
            System.err.println("No answer provider configured: neither Cerebras nor Gemini has a key");
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).build();
        }

        // Alternate model — used when the primary is rate-limited or unavailable.
        // The SAME aiMessages are reused, so conversation context stays identical.
        //
        // The fallback used to be the other provider, which assumed OpenAI was
        // always there. It was not: a key with billing switched off answers
        // every request with 402, so a Groq rate limit became a hard failure and
        // the candidate read "The AI service is temporarily unavailable" while
        // an interviewer waited.
        //
        // Groq meters tokens per model, not per account. Measured on the live
        // key: draining gpt-oss-20b to 5,185 remaining left gpt-oss-120b
        // untouched at 7,927. So the larger model is a real second budget on
        // the same free tier, and a better answer besides.
        //
        // Falling back within Groq first therefore costs nothing, needs no
        // billing, and turns most rate limits into a slightly slower answer
        // rather than none. There is no third provider. OpenAI was the third
        // try, on an account with no billing, so all it ever added was a 429
        // and a few hundred milliseconds before the same failure. Removed.
        // When Cerebras leads, the fallback is a DIFFERENT provider, which is
        // what a fallback is for - a second Cerebras model would share the
        // account and the per-minute budget that just ran out. When Gemini
        // leads (no Cerebras key), it falls back to the older Gemini model,
        // which is weaker but is all there is.
        String fallbackProvider = "gemini";
        String fallbackEndpoint = GEMINI_ENDPOINT;
        String fallbackApiKey   = geminiApiKey;
        String fallbackModel    = answerOnCerebras ? ANSWER_MODEL_GEMINI : SECOND_CHOICE_MODEL;

        // 6. Charge UP FRONT (atomic), but not in front of the model.
        //
        //    Charging first closes a real hole: deducting after the AI answered
        //    meant a failed deduction still served a free answer. That ordering
        //    stays. What changes is that it no longer BLOCKS the model call.
        //
        //    It is a Firestore transaction and it was measured at 254-359ms on
        //    the live service, sitting in front of a provider that answers in
        //    about 600ms. Run in sequence that is nearly a second before a word
        //    appears; run together it is whichever is slower. The candidate is
        //    stood in silence for the difference.
        //
        //    Nothing is served on a failed charge - the result is waited for
        //    below, before any byte is written - so the guarantee is unchanged.
        //    The only cost is one provider call whose answer is thrown away
        //    when someone is genuinely out of credits, which is rare and cheap
        //    against a second on every question that succeeds.
        // The provider that is about to be tried. Recorded with the charge so
        // the portal can show the mix; the fallback is a different row.
        final com.replysis.backend.service.UsageEventService.Context answerUsage =
                com.replysis.backend.service.UsageEventService.Context.tracked(
                        com.replysis.backend.service.UsageEventService.ACTION_ANSWER,
                        answerOnCerebras ? "cerebras" : "gemini",
                        model);
        // Prompt and completion tokens, filled in by the stream below.
        final long[] answerTokens = new long[3];   // prompt, completion, when the first words were sent

        // Known to have nothing left (round 59): refused before any model call, from what is already remembered, so an
        // account at zero cannot keep the model busy with answers that are thrown away. No extra lookup: a paying person's
        // answer waits on nothing new.
        if (!identity.isGuest() && knownOutOfAnswers(identity.uid())) {
            return ResponseEntity.ok()
                    .contentType(MediaType.TEXT_EVENT_STREAM)
                    .body(out -> { out.write(NO_ANSWERS_LEFT_EVENT); out.flush(); });
        }

        // Asked early by the app: made now, held until POST /ask/go (see HOLD_MAX_MS). Signed-in people only, because a
        // guest's free answers are counted per address per day and an early request that is never confirmed would use one.
        String holdId = request.getHeader("X-Answer-Hold");
        final java.util.concurrent.CompletableFuture<Boolean> goAhead =
                !identity.isGuest() && validHoldId(holdId) ? holdAnswer(identityKey(identity) + "|" + holdId) : null;

        long chargeStart = System.currentTimeMillis();
        java.util.concurrent.CompletableFuture<Boolean> chargeTask =
                java.util.concurrent.CompletableFuture.supplyAsync(com.replysis.backend.security.AppInfo.carriedTo(() ->
                        identity.isGuest()
                                ? creditsService.deductGuestCredits(identity.deviceId(),
                                        ANSWER_COST, answerUsage)
                                : creditsService.deductCredits(identity.uid(),
                                        ANSWER_COST, answerUsage)), CHARGE_POOL);

        // 7. Stream response
        final com.replysis.backend.security.AppInfo companionApp = com.replysis.backend.security.AppInfo.current();
        final String companionQuestion = question;
        StreamingResponseBody stream = rawOut -> {
            final com.replysis.backend.service.CompanionHub.Relay outputStream = companion.relay(identity.uid(),
                    companionApp == null ? null : companionApp.platform(), companionQuestion, "voice", rawOut, goAhead != null);
            boolean providerAccepted = false;
            boolean answerDelivered = false;
            // Whether credits were actually taken.
            //
            // The refund below used to fire whenever no answer was delivered,
            // which includes the case where the charge itself was refused for
            // want of credits. Nothing had been taken, so the "refund" was a
            // grant: an account sitting at zero could press space, be told it
            // had no credits, and be handed five back, capped only by the plan
            // allowance. Repeat and the meter never runs out. Only a charge
            // that succeeded can be given back.
            boolean chargeTaken = false;
            // Whether the result of the charge was ever looked at. The charge runs alongside the provider
            // call, so a provider that fails or times out can end the stream before anyone has asked what
            // the charge did. It still completes: the person was billed for an answer that never came and
            // no code refunded it. The finally block settles that case.
            boolean chargeObserved = false;
            final boolean[] clientLeft = {false};   // the person went away before the answer reached them
            try {
                var messages = aiMessages;   // effectively final — captured from above

                long providerStart = System.currentTimeMillis();
                // Usually one call. If the main model has said nothing after answerHedgeMs, the backup is asked too and
                // whichever answers well first is used (HedgedCall). A quick reply, good or not, is returned exactly as
                // before, so the retry and fallback handling below is unchanged. Only a silent main call is raced.
                final var hedgeFlag = new java.util.concurrent.atomic.AtomicBoolean(false);
                final boolean hedgeable = answerHedgeMs > 0 && fallbackApiKey != null && !fallbackApiKey.isBlank();
                HttpResponse<java.io.InputStream> response = com.replysis.backend.service.HedgedCall.race(
                        () -> callAiProvider(endpoint, apiKey, model, messages),
                        hedgeable ? () -> {
                            hedgeFlag.set(true);
                            System.out.println("[HEDGE] " + model + " silent for " + answerHedgeMs + " ms; also asking " + fallbackModel);
                            return callAiProvider(fallbackEndpoint, fallbackApiKey, fallbackModel, messages);
                        } : null,
                        answerHedgeMs,
                        r -> r.statusCode() == 200,
                        r -> { try { r.body().close(); } catch (Exception ignored) { /* already closed */ } },
                        com.replysis.backend.service.HedgedCall.pool());
                if (hedgeFlag.get()) {
                    System.out.println("[HEDGE] reply after " + (System.currentTimeMillis() - providerStart)
                            + " ms, HTTP " + response.statusCode());
                }

                // The charge ran alongside the call above. Nothing has been
                // written yet, so refusing here is still a refusal to serve.
                boolean charged;
                try {
                    charged = chargeTask.get(10, java.util.concurrent.TimeUnit.SECONDS);
                    chargeObserved = true;
                } catch (Exception ce) {
                    System.err.println("[AI] credit charge failed: " + ce);
                    charged = false;
                }
                long chargeMs = System.currentTimeMillis() - chargeStart;
                if (chargeMs > 250) System.out.println("[SLOW] credit deduction " + chargeMs + "ms");
                if (!charged) {
                    if (chargeObserved && !identity.isGuest()) rememberOutOfAnswers(identity.uid());
                    // Same shape as every other failure on this stream, and
                    // no escaping to get wrong. A refused charge says so; only a charge that never answered is a fault.
                    outputStream.write((chargeObserved ? noAnswersLeftEvent() : friendlyErrorEvent()).getBytes());
                    outputStream.flush();
                    return;
                }
                chargeTaken = true;
                System.out.println("[SLOW] provider " + model + " first byte in "
                        + (System.currentTimeMillis() - providerStart) + "ms");

                // Rate limit / server error from the upstream provider is usually transient —
                // retry once after a short backoff before giving up on this provider.
                // A rate limit is not retried on the same model. A server error is.
                //
                // Sleeping eight seconds and asking the same model again was the
                // worst of both: too long to feel responsive, and far too short
                // to help. The bucket refills at a sixtieth of the limit a
                // second, so a drained one needs fifteen seconds or more, and
                // the retry reliably woke up to the same 429. Measured end to
                // end at about nine seconds before the error appeared — nine
                // seconds of silence in front of an interviewer, which reads as
                // a hang rather than a limit.
                //
                // The second model exists precisely because Groq meters per
                // model, so on a 429 it is already the right next move and there
                // is nothing to wait for. Falling straight through costs one
                // round trip instead of eight seconds plus one.
                //
                // A 5xx is different: it is usually a moment of trouble at the
                // provider, and the same model a second later often works. That
                // keeps its backoff.
                // With a backup configured, a 5xx goes straight to it: waiting and asking the failing model again put
                // up to eight seconds of silence in front of every answer during a provider incident. The same model
                // is retried only when there is nothing else to ask.
                if (response.statusCode() >= 500 && (fallbackApiKey == null || fallbackApiKey.isBlank())) {
                    long waitMs = retryDelayMs(response);
                    System.err.println("Provider " + provider + " returned HTTP " + response.statusCode()
                            + ", retrying in " + waitMs + "ms");
                    try { response.body().close(); } catch (Exception ignored) { /* already closed */ }
                    Thread.sleep(waitMs);
                    response = callAiProvider(endpoint, apiKey, model, messages);
                } else if (response.statusCode() == 429) {
                    System.err.println("Provider " + provider + " rate limited; going straight to "
                            + fallbackModel + " rather than waiting.");
                }

                // Second try: the other Groq model, which has its own token
                // budget. Same messages, so the answer is built from identical
                // context either way.
                // Which model this answer is actually coming from. The plain-words retry below goes to the same one:
                // it used to go to the first model even after that one had refused, so on 22 Nov 2026 (first model out
                // of credit) a declined backup answer was retried on the refusing model and the person got no answer.
                boolean onBackup = false;
                if (response.statusCode() != 200 && fallbackApiKey != null && !fallbackApiKey.isBlank()) {
                    System.err.println("Provider " + provider + " returned HTTP " + response.statusCode()
                            + ", falling back to " + fallbackProvider + "/" + fallbackModel);
                    try { response.body().close(); } catch (Exception ignored) { /* already closed */ }
                    response = callAiProvider(fallbackEndpoint, fallbackApiKey, fallbackModel, messages);
                    onBackup = true;
                }

                if (response.statusCode() != 200) {
                    System.err.println("AI error: HTTP " + response.statusCode());
                    outputStream.write(response.statusCode() == 429
                            ? rateLimitedEvent(response).getBytes()
                            : friendlyErrorEvent().getBytes());
                    outputStream.flush();
                    return;
                }

                providerAccepted = true;

                // A refusal must never reach the person waiting to speak. It is
                // held back, the question is asked again without the framing the
                // model objected to, and only the real answer is sent.
                //
                // Doing this here rather than in the app means it costs one
                // credit instead of two, and it covers the builds already
                // installed, which cannot retry and were showing the apology.
                answerDelivered = streamUnlessRefused(response, outputStream, answerTokens, null, goAhead);

                if (!answerDelivered) {
                    System.out.println("[AI] Model declined; asking again in plainer words.");
                    var plain = plainRetryMessages(aiMessages);
                    HttpResponse<java.io.InputStream> retry = onBackup
                            ? callAiProvider(fallbackEndpoint, fallbackApiKey, fallbackModel, plain)
                            : callAiProvider(endpoint, apiKey, model, plain);
                    if (retry.statusCode() == 200)
                        answerDelivered = streamUnlessRefused(retry, outputStream, answerTokens, null, goAhead);
                    else
                        try { retry.body().close(); } catch (Exception ignored) { /* already closed */ }
                    // Still nothing: the other model, in plain words, before giving up and refunding.
                    boolean haveBackup = fallbackApiKey != null && !fallbackApiKey.isBlank();
                    if (!answerDelivered && (onBackup || haveBackup)) {
                        System.out.println("[AI] Still no answer; trying the " + (onBackup ? "first" : "backup") + " model.");
                        HttpResponse<java.io.InputStream> other = onBackup
                                ? callAiProvider(endpoint, apiKey, model, plain)
                                : callAiProvider(fallbackEndpoint, fallbackApiKey, fallbackModel, plain);
                        if (other.statusCode() == 200)
                            answerDelivered = streamUnlessRefused(other, outputStream, answerTokens, null, goAhead);
                        else
                            try { other.body().close(); } catch (Exception ignored) { /* already closed */ }
                    }
                }
            } catch (NoGoAhead notConfirmed) {
                // Asked early and never confirmed: the speaker carried on, or the app sent the question differently. Nothing
                // was written. Refunded below as undelivered, and not counted as a failing answer.
                clientLeft[0] = true;
                System.out.println("[EARLY] held answer not confirmed; nothing sent, charge returned.");
            } catch (Exception e) {
                clientLeft[0] = clientLeft(e);
                System.err.println("Stream error: " + e.getMessage());
                try {
                    outputStream.write(friendlyErrorEvent().getBytes());
                    outputStream.flush();
                } catch (Exception ignored) {}
            } finally {
                if (goAhead != null) goAhead.complete(false);   // a go that arrives later finds nothing to release
                outputStream.finish();   // the phone's copy of this answer is complete
                // What this answer actually cost, recorded against the charge.
                // A retry streams into the same slots, so the figure stored is
                // the attempt that reached the candidate.
                // latencyMs is the wait for the first words (what the person feels); totalMs is the whole answer.
                usageEvents.attachTokens(answerUsage.eventId(), answerTokens[0], answerTokens[1],
                        answerTokens[2] > 0 ? answerTokens[2] - chargeStart : 0, System.currentTimeMillis() - chargeStart);

                // No answer was delivered, return the up-front charge. Only if
                // there was one: see chargeTaken above.
                if (chargeTaken && (!providerAccepted || !answerDelivered)) {
                    if (identity.isGuest()) creditsService.refundGuestCredits(
                            identity.deviceId(), ANSWER_COST, answerUsage, !clientLeft[0]);
                    else                    creditsService.refundCredits(
                            identity.uid(), ANSWER_COST, answerUsage, !clientLeft[0]);
                } else if (!chargeObserved) {
                    // Nothing was served, because the stream ended before the charge result was read. If that
                    // charge succeeds, whenever it does, give it back. Registered rather than waited for, so the
                    // request thread is not held, and it fires at once when the charge has already finished.
                    chargeTask.whenComplete((ok, err) -> {
                        if (err == null && Boolean.TRUE.equals(ok)) {
                            if (identity.isGuest()) creditsService.refundGuestCredits(
                                    identity.deviceId(), ANSWER_COST, answerUsage, !clientLeft[0]);
                            else                    creditsService.refundCredits(
                                    identity.uid(), ANSWER_COST, answerUsage, !clientLeft[0]);
                        }
                    });
                }
            }
        };

        var reply = ResponseEntity.ok().contentType(MediaType.TEXT_EVENT_STREAM);
        if (goAhead != null) reply.header("X-Answer-Held", "1");   // this server honoured the hold
        return reply.body(stream);
    }

    // ── POST /api/v1/interview/ask/go ────────────────────────────────────────
    // The app confirms a question it asked early (X-Answer-Hold): its held answer is sent at once. 204 when there was
    // one to release; 404 when there was not (already given up, already sent, or another person's id).
    @PostMapping("/ask/go")
    public ResponseEntity<Void> goAhead(
            @RequestHeader(value = "Authorization", required = false) String authHeader,
            @RequestHeader(value = "X-Device-Id", required = false) String deviceId,
            @RequestHeader(value = "X-Answer-Hold", required = false) String holdId) {
        RequestIdentity identity = identityResolver.resolve(authHeader, deviceId);
        if (identity == null) return ResponseEntity.status(HttpStatus.UNAUTHORIZED).build();
        if (identity.isGuest() || !validHoldId(holdId)) return ResponseEntity.badRequest().build();
        return releaseHeldAnswer(identityKey(identity) + "|" + holdId)
                ? ResponseEntity.noContent().build()
                : ResponseEntity.notFound().build();
    }

    // ── POST /api/v1/interview/analyze-screen ────────────────────────────────
    // Vision analysis: verify token → check credits → call vision model → deduct → return
    // ══════════════════════════════════════════════════════════════════════
    // THE SCREENSHOT, SENT BEFORE THE QUESTION
    //
    // Measured on a real capture: 1,483ms from the candidate stopping speaking
    // to the first word appearing, of which the model was 720ms. Most of the
    // rest was the picture going up the wire, and it goes twice — to here, and
    // from here to the model.
    //
    // The app already takes the screenshot before the question is asked, so it
    // can send it then too, while nobody is waiting. What is left on the path
    // when the question finally arrives is an id.
    //
    // Held in memory only, briefly. A screenshot is the most personal thing
    // this product ever handles: it is whatever was on someone's screen. It is
    // never written to disk, never logged, readable only by the identity that
    // sent it, and gone in ninety seconds whether it was used or not.
    // ══════════════════════════════════════════════════════════════════════
    // Three views is a scrolled problem statement. More is a screen recording,
    // and the cost of reading them lands on somebody waiting to speak.
    private static final int    MAX_IMAGES_PER_QUESTION = 3;
    private static final int    SCREEN_CACHE_PER_MINUTE = 40;
    private static final long   STASHED_IMAGE_TTL_MS = 90_000;

    // What the stash may hold, in bytes and per person.
    //
    // It was two hundred images with no size limit beyond the eight megabyte
    // ceiling on a single upload, and no per-user share. Two hundred times
    // eight megabytes is 1.5 GB against a 1.38 GB heap: one signed-in caller
    // could exhaust the heap in about five minutes and take the backend down
    // for everybody. The count was global too, so filling it denied service to
    // every other user long before memory ran out.
    //
    // A real screenshot is around half a megabyte encoded. Two megabytes is
    // already generous for one, three views is a scrolled problem, and sixty
    // megabytes across everyone is a fraction of the heap even when full.
    private static final int    MAX_STASHED_IMAGE_CHARS = 2_000_000;
    private static final int    MAX_STASHED_PER_IDENTITY = 4;
    private static final long   MAX_STASHED_TOTAL_BYTES = 60L * 1024 * 1024;
    private static final long   MAX_STASHED_GUEST_BYTES = 8L * 1024 * 1024;

    // Words read off the screen by the app, sent instead of a picture when the connection cannot carry one.
    private static final int    MAX_SCREEN_TEXT_CHARS = 24_000;
    private static final int    MIN_SCREEN_TEXT_CHARS = 20;

    // Reading a screen costs a model call, and one is started for every screen that is sent ahead, used or not. A
    // person's screen changes a few times a minute at most, so this is far above real use and still a hard ceiling.
    private static final int    SCREEN_PREREAD_PER_MINUTE = 6;

    // How long a question waits for a read that is already under way before it starts its own.
    private static final long   PREREAD_MAX_WAIT_MS = 6_000;

    private static final String GENERIC_ASKED = "Analyze what is on the screen.";

    private final java.util.concurrent.ThreadPoolExecutor preReadPool =
            new java.util.concurrent.ThreadPoolExecutor(2, 4, 30, java.util.concurrent.TimeUnit.SECONDS,
                    new java.util.concurrent.ArrayBlockingQueue<>(8),
                    r -> { Thread t = new Thread(r, "screen-preread"); t.setDaemon(true); return t; },
                    new java.util.concurrent.ThreadPoolExecutor.AbortPolicy());

    // `read` is the screen read (stage one of a screen answer) started the moment the picture or the text arrived, so
    // by the time the question is asked it is usually finished and the answer starts straight from it. Exactly one of
    // base64 and text is normally present: text is what a slow connection sends instead of the picture.
    record StashedImage(String owner, String base64, String text, long expiresAt,
                                java.util.concurrent.CompletableFuture<String> read) {
        long size() {
            return (base64 == null ? 0 : base64.length()) + (text == null ? 0 : text.length());
        }
    }

    private final java.util.Map<String, StashedImage> stashedImages =
            new java.util.concurrent.ConcurrentHashMap<>();

    @PostMapping("/screen-cache")
    public ResponseEntity<?> stashScreenshot(
            @RequestHeader(value = "Authorization", required = false) String authHeader,
            @RequestHeader(value = "X-Device-Id", required = false) String deviceId,
            HttpServletRequest request,
            @RequestBody Map<String, Object> payload) {

        RequestIdentity identity = identityResolver.resolve(authHeader, deviceId);
        if (identity == null)
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).build();

        // Same ceiling as a real screen request. This costs no credits and calls
        // no model, but it does hold memory, so it is not a free-for-all.
        // Its own allowance, well above the one for a real request.
        //
        // This was sharing the twelve-a-minute ceiling meant for calls that
        // spend credits and reach a model. Sending a screenshot ahead does
        // neither: it is a memory write with a ninety-second life. The app
        // prepares one every couple of seconds while watching a screen, so the
        // shared ceiling rejected most of them, the question fell back to
        // carrying the picture inline, and the whole point of sending it early
        // was lost — measured at 1,461ms to the first word, right back where it
        // started.
        //
        // Forty a minute is more than the app can produce and still small
        // enough to bound the memory, which is what the ceiling is protecting.
        if (!rateLimiter.tryAcquire("screen-cache:ip:" + rateLimiter.clientIp(request),
                                    SCREEN_CACHE_PER_MINUTE * 4, 60_000L)
                || !rateLimiter.tryAcquire("screen-cache:identity:" + identityKey(identity),
                                    SCREEN_CACHE_PER_MINUTE, 60_000L))
            return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS).build();

        // Both desktop apps send a deliberately large test upload (marked "probe") to learn what the connection can carry, and judge it by
        // the status they get back. Every app released so far expects exactly 400 (no picture in the body) and counts anything else as a bad
        // line, which makes it stop sending screenshots ahead of questions. Mac 1.0.250 and newer also accept 204, so only they get it.
        // A test is never stored, never counted and never shown as a problem, because it is not one.
        if (isProbe(payload)) {
            return acceptsProbe204(AppInfo.current())
                    ? ResponseEntity.noContent().build()
                    : ResponseEntity.badRequest().body(Map.of("error", "image missing or not valid base64"));
        }

        String image = text(payload.get("image"), MAX_IMAGE_BASE64_CHARS);
        // What the app read off the screen, for a connection too slow to carry the picture. A few kilobytes.
        String screenWords = text(payload.get("text"), MAX_SCREEN_TEXT_CHARS);

        boolean haveImage = image != null && !image.isBlank();
        boolean haveWords = screenWords != null && screenWords.length() >= MIN_SCREEN_TEXT_CHARS;
        if (haveImage && !isBase64(image)) {
            noteActivity("rejected", identity, "screen upload turned away: the picture was not valid", 0, AppInfo.current());
            return ResponseEntity.badRequest().body(Map.of("error", "image missing or not valid base64"));
        }
        if (!haveImage && !haveWords) {
            noteActivity("rejected", identity, "screen upload turned away: no usable picture or words in it", 0, AppInfo.current());
            return ResponseEntity.badRequest().body(Map.of("error", "image missing or not valid base64"));
        }
        if (!haveImage) image = null;
        if (!haveWords) screenWords = null;

        // Far larger than any real screenshot. Rejected rather than trimmed,
        // because something sending eight megabytes is not a screen capture.
        if (image != null && image.length() > MAX_STASHED_IMAGE_CHARS)
            return ResponseEntity.badRequest()
                    .body(Map.of("error", "screenshot too large to hold"));

        final long entrySize = (image == null ? 0 : image.length()) + (screenWords == null ? 0 : screenWords.length());

        sweepStashedImages();

        String owner = identityKey(identity);

        // One caller's share, so nobody can crowd anyone else out. Their own
        // oldest goes first: they are the ones who queued too many, and the
        // newest view is the one their next question needs.
        var mine = stashedImages.entrySet().stream()
                .filter(e -> e.getValue().owner().equals(owner))
                .sorted(java.util.Comparator.comparingLong(e -> e.getValue().expiresAt()))
                .toList();
        for (int i = 0; i <= mine.size() - MAX_STASHED_PER_IDENTITY; i++)
            stashedImages.remove(mine.get(i).getKey());

        // And a ceiling across everyone, measured in bytes rather than count,
        // because count says nothing about memory.
        long held = stashedImages.values().stream()
                .mapToLong(StashedImage::size)
                .sum();
        if (held + entrySize > MAX_STASHED_TOTAL_BYTES)
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                    .body(Map.of("error", "too many screenshots held right now"));
        // Guests together get a small share, so made-up device ids cannot fill the store and push signed-in people
        // back to the slower inline upload.
        if (identity.isGuest()) {
            long guestsHold = stashedImages.values().stream()
                    .filter(e -> e.owner().startsWith("guest:"))
                    .mapToLong(StashedImage::size)
                    .sum();
            if (guestsHold + entrySize > MAX_STASHED_GUEST_BYTES)
                return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                        .body(Map.of("error", "too many screenshots held right now"));
        }

        String id = java.util.UUID.randomUUID().toString();
        stashedImages.put(id, new StashedImage(identityKey(identity), image, screenWords,
                System.currentTimeMillis() + STASHED_IMAGE_TTL_MS,
                startPreRead(identity, image, screenWords)));

        return ResponseEntity.ok(Map.of("imageId", id, "expiresInMs", STASHED_IMAGE_TTL_MS));
    }

    /**
     * The stashed image, if this caller is the one who stashed it.
     *
     * Taken rather than read: an id is good for one question. That keeps a
     * leaked id worthless a moment later, and stops a stale screen being
     * answered twice.
     */
    private StashedImage takeStashed(String id, RequestIdentity identity) {
        if (id == null || id.isBlank()) return null;
        sweepStashedImages();

        StashedImage held = stashedImages.get(id);
        if (held == null) return null;

        // Ownership decides, not the id. Ids are guessable in principle and
        // screenshots are not something to hand to whoever asks.
        if (!held.owner().equals(identityKey(identity))) return null;
        if (System.currentTimeMillis() > held.expiresAt()) {
            stashedImages.remove(id);
            return null;
        }

        stashedImages.remove(id);
        return held;
    }

    /** A connection test from the app, not a screenshot. */
    static boolean isProbe(Map<String, Object> payload) {
        return payload != null && payload.containsKey("probe");
    }

    /** Whether this app accepts 204 as the answer to its connection test: Mac 1.0.250 and newer. Everything else expects 400. */
    static boolean acceptsProbe204(AppInfo app) {
        if (app == null || !"mac".equals(app.platform()) || app.version() == null) return false;
        String[] parts = app.version().split("\\.");
        if (parts.length < 3) return false;
        int[] have = new int[3];
        for (int i = 0; i < 3; i++) {
            java.util.regex.Matcher digits = java.util.regex.Pattern.compile("^\\d+").matcher(parts[i]);
            if (!digits.find()) return false;
            try { have[i] = Integer.parseInt(digits.group()); } catch (NumberFormatException e) { return false; }
        }
        int[] want = {1, 0, 250};
        for (int i = 0; i < 3; i++) {
            if (have[i] != want[i]) return have[i] > want[i];
        }
        return true;
    }

    /** One line for the admin Live feed. Never blocks or fails the request it is called from. */
    private void noteActivity(String kind, RequestIdentity identity, String detail, long ms, AppInfo app) {
        if (activity == null || identity == null) return;
        activity.record(kind, identity.isGuest() ? identity.deviceId() : identity.uid(), identity.isGuest(), detail, ms, app);
    }

    /** Same shape the rate limiter already uses, so one caller means one caller. */
    private static String identityKey(RequestIdentity identity) {
        return identity.isGuest() ? "guest:" + identity.deviceId() : "user:" + identity.uid();
    }

    /**
     * Every screenshot in the list that this caller stashed and has not used.
     *
     * Silently drops any that expired or were already spent rather than failing
     * the whole request: three views with one missing still answers the
     * question better than refusing to answer at all.
     */
    private List<StashedImage> takeStashedEntries(Object raw, RequestIdentity identity) {
        var found = new ArrayList<StashedImage>();
        if (!(raw instanceof List<?> ids)) return found;

        for (Object id : ids) {
            if (found.size() >= MAX_IMAGES_PER_QUESTION) break;
            if (!(id instanceof String text) || text.isBlank()) continue;
            StashedImage entry = takeStashed(text, identity);
            if (entry != null) found.add(entry);
        }
        return found;
    }

    private void sweepStashedImages() {
        long now = System.currentTimeMillis();
        stashedImages.entrySet().removeIf(e -> now > e.getValue().expiresAt());
    }

    @PostMapping(value = "/analyze-screen", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public ResponseEntity<StreamingResponseBody> analyzeScreen(
            @RequestHeader(value = "Authorization", required = false) String authHeader,
            @RequestHeader(value = "X-Device-Id", required = false) String deviceId,
            HttpServletRequest request,
            @RequestBody Map<String, Object> payload) {

        RequestIdentity identity = identityResolver.resolve(authHeader, deviceId);
        if (identity == null)
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).build();

        if (!allowExpensiveRequest(identity, request, "vision"))
            return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS).build();

        // Ids of screenshots already sent, or the bytes inline as before.
        // Older builds send only the bytes and must keep working.
        List<StashedImage> taken = takeStashedEntries(payload.get("imageIds"), identity);

        String imageId = textOrEmpty(payload.get("imageId"), 64);
        if (taken.isEmpty() && imageId != null && !imageId.isBlank()) {
            StashedImage one = takeStashed(imageId, identity);
            if (one != null) taken = List.of(one);
        }
        final List<StashedImage> takenEntries = taken;
        final List<String> stashedImages = taken.stream().map(StashedImage::base64)
                .filter(java.util.Objects::nonNull).toList();
        final List<String> stashedTexts = taken.stream().map(StashedImage::text)
                .filter(java.util.Objects::nonNull).toList();

        String image = !stashedImages.isEmpty()
                ? stashedImages.get(0)
                : text(payload.get("image"), MAX_IMAGE_BASE64_CHARS);

        // No picture, but the words read off the screen: what a connection too slow for a picture sends. The answer is
        // written from those words exactly as it is from a picture's description, minus the time to upload a picture.
        String inlineWords = text(payload.get("screenText"), MAX_SCREEN_TEXT_CHARS);
        final boolean textMode = (image == null || image.isBlank())
                && (!stashedTexts.isEmpty() || (inlineWords != null && inlineWords.length() >= MIN_SCREEN_TEXT_CHARS));
        final String screenWords = !textMode ? ""
                : joinScreenTexts(!stashedTexts.isEmpty() ? stashedTexts : List.of(inlineWords));
        String prompt = text(payload.get("prompt"), MAX_SCREEN_PROMPT_CHARS);
        String providerInput = textOrEmpty(payload.get("provider"), 20);
        if (providerInput == null) return rejectScreen("provider field was not usable text");
        // Shipped desktop clients send "groq" in this field and cannot be
        // updated retroactively, so the string is still accepted. It is a label
        // now and selects nothing: every route in this file is Gemini.
        final String provider = providerInput.isBlank() ? "gemini" : providerInput.toLowerCase();

        if (!textMode && (image == null || image.isBlank())) {
            // An id that resolved to nothing is worth naming: it means the
            // screenshot expired, or was already used, and the app should have
            // sent the bytes instead.
            if (imageId != null && !imageId.isBlank())
                return rejectScreen("imageId was unknown, expired, already used, or not yours");
            return rejectScreen("image missing, blank, not valid base64, or longer than " + MAX_IMAGE_BASE64_CHARS + " chars");
        }
        if (prompt == null || prompt.isBlank())
            return rejectScreen("prompt missing, blank, or longer than " + MAX_SCREEN_PROMPT_CHARS + " chars");
        if (!textMode && !isBase64(image))
            return rejectScreen("image was not valid base64");
        // "openai" stays accepted for the same reason as "groq": installed Windows
        // builds send it for anyone who once chose GPT-4o. It is only a label now.
        if (!provider.equals("groq") && !provider.equals("openai") && !provider.equals("gemini"))
            return rejectScreen("provider not on the allow-list");

        // Vision runs on Gemini whatever the caller asks for, same as it ran on
        // OpenAI before this change regardless of the "groq" the desktop app
        // sends — the provider field only gates the allow-list check above, it
        // has not chosen the real route in some time.
        //
        // Gemini first: measured on a hard synthetic screen (file tree, two
        // compiler errors, a failing test with exact expected/actual values)
        // it read every fact in 1.46s where qwen3.6-27b recognised the problem
        // shape and answered from memory instead of reading the compile error
        // on screen. Verified against the real endpoint before this switch,
        // including the detail:high field this file always attaches to
        // image_url — Gemini's OpenAI-compat endpoint ignores it rather than
        // rejecting it, same as Groq does.
        //
        // The fallback is the previous Gemini model, not another provider.
        // Groq was removed from this file entirely; OpenAI dropped out of the
        // automatic chain on 2026-08-22, when the account came back "account is
        // not active, please check your billing" on every model tested,
        // confirmed by calling it directly rather than inferred.
        //
        // Assigned once. The streaming lambda below captures these, so they
        // have to stay effectively final.
        String endpoint = GEMINI_ENDPOINT;
        String apiKey   = geminiApiKey;
        String model    = VISION_MODEL_GEMINI;

        if (apiKey == null || apiKey.isBlank()) {
            System.err.println("No Gemini key configured; the screen path has no provider");
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).build();
        }

        String fallbackProvider = "gemini";
        String fallbackEndpoint = GEMINI_ENDPOINT;
        String fallbackApiKey   = geminiApiKey;
        String fallbackModel    = SECOND_CHOICE_MODEL;

        final String finalImage  = image;
        final List<String> finalImages = textMode
                ? List.<String>of()
                : stashedImages.isEmpty()
                    ? List.of(image)
                    : List.copyOf(stashedImages);
        final String finalPrompt = prompt;

        final com.replysis.backend.service.UsageEventService.Context screenUsage =
                com.replysis.backend.service.UsageEventService.Context.tracked(
                        com.replysis.backend.service.UsageEventService.ACTION_SCREEN,
                        "gemini", VISION_MODEL_GEMINI);
        final long[] screenTokens = new long[3];
        // Set when the model says there was nothing on the screen to answer, so that read is not charged.
        final boolean[] nothingAsked = new boolean[1];
        final boolean[] screenClientLeft = {false};   // the person went away before the answer reached them

        // Known to have nothing left: refused before any model call, from what is already remembered (as /ask does).
        if (!identity.isGuest() && knownOutOfAnswers(identity.uid()))
            return ResponseEntity.status(402).build();

        // The screen read and the picture answer start now, beside the charge, as a spoken answer's model call does: the
        // charge took about 0.1 to 0.15 s that the person spent waiting before either began (2026-11-08). Nothing reaches
        // the person until the charge has gone through; a refused charge closes both.
        final long readStart = System.currentTimeMillis();
        final java.util.concurrent.CompletableFuture<HttpResponse<java.io.InputStream>> earlyVisionTask =
                startPictureAnswerEarly(textMode, looksLikeCoding(finalPrompt), takenEntries)
                        ? startEarlyVision(endpoint, apiKey, model, fallbackEndpoint, fallbackApiKey, fallbackModel,
                                           buildVisionMessages(finalImages, finalPrompt))
                        : null;
        final java.util.concurrent.CompletableFuture<String> readTask = java.util.concurrent.CompletableFuture.supplyAsync(
                () -> obtainScreenRead(textMode, screenWords, endpoint, apiKey, model, finalImages, finalPrompt, takenEntries),
                com.replysis.backend.service.HedgedCall.pool());

        // Charge UP FRONT (atomic) — same contract as /ask: no unpaid answers,
        // and a refund below if every vision provider fails.
        // Timed because the client counts this as "the AI thinking".
        long chargeStart = readStart;
        boolean charged = identity.isGuest()
                ? creditsService.deductGuestCredits(identity.deviceId(), ANSWER_COST, screenUsage)
                : creditsService.deductCredits(identity.uid(), ANSWER_COST, screenUsage);
        long chargeMs = System.currentTimeMillis() - chargeStart;
        if (chargeMs > 250) System.out.println("[SLOW] credit deduction " + chargeMs + "ms");
        System.out.println("[SCREEN_TIME] charge=" + chargeMs + "ms mode=" + (textMode ? "text" : "picture"));
        if (!charged) {
            if (earlyVisionTask != null) discardEarlyVision(earlyVisionTask);
            // Remembered as /ask does, so the next press is refused before any model call.
            if (!identity.isGuest()) rememberOutOfAnswers(identity.uid());
            return ResponseEntity.status(402).build(); // Payment Required
        }

        final com.replysis.backend.security.AppInfo companionApp = com.replysis.backend.security.AppInfo.current();
        final String companionQuestion = "From your screen";
        StreamingResponseBody stream = rawOut -> {
            final com.replysis.backend.service.CompanionHub.Relay outputStream = companion.relay(identity.uid(),
                    companionApp == null ? null : companionApp.platform(), companionQuestion, "screen", rawOut);
            boolean providerAccepted = false;
            boolean answerDelivered = false;
            final java.util.concurrent.CompletableFuture<HttpResponse<java.io.InputStream>> earlyVision = earlyVisionTask;
            boolean earlyVisionUsed = false;
            try {
                // Reading the screen and writing the code are different jobs.
                //
                // The vision model can do the first and cannot reliably do the
                // second. Asked to fix an LRU Cache it produced, across three
                // attempts, three different implementations, each broken in a
                // new way — one declaring "Node head, tail;" as objects and then
                // using head->nxt on them, which does not compile. It is a 27B
                // model reading pixels; correct C++ for a data structure problem
                // is not what it is for.
                //
                // So the screen is read by the model that can see, and the code
                // is written by the model that can code. gpt-oss-120b never sees
                // the image: it gets a description of the problem and the error,
                // which is all it needs and a fraction of the tokens.
                //
                // It also spreads the load. Groq meters per model, so the two
                // stages draw on separate allowances rather than racing each
                // other for one.
                String screenRead;
                final long answerStart = readStart;
                // The picture answer is started beside the screen read instead of after it (both started before the
                // charge, above). On a screen with no coding problem the read only says so, and now stops at that
                // verdict (collectRead); whichever path the read picks, the other call is closed. A read finished ahead
                // of the question needs no such start.
                try {
                    screenRead = readTask.join();
                } catch (java.util.concurrent.CompletionException failed) {
                    if (failed.getCause() instanceof RateLimitedException limited) {
                        outputStream.write(rateLimitedEvent(limited.response).getBytes());
                        outputStream.flush();
                        return;
                    }
                    screenRead = null;   // the read failed: answer from the picture, as when it returns nothing
                }
                System.out.println("[SCREEN_TIME] decided after " + (System.currentTimeMillis() - readStart) + "ms");

                // "none: not a coding screen" is stage one correctly reporting
                // there was nothing to extract — the screen was a browser tab,
                // a dashboard, anything ordinary. Sending that on to stage two
                // forced a coding-interview answer out of a model that never
                // saw the screen either, for a question that was never about
                // code. Falling through to the single-stage path below instead
                // lets the client's own prompt handle it — the one that
                // already knows how to answer or ignore a screen normally.
                boolean noCodingProblem = screenRead != null
                        && screenRead.toLowerCase(java.util.Locale.ROOT).contains("none: not a coding screen");

                // Which of the two paths actually answered is the single most
                // useful thing in this log and was not recorded anywhere: a
                // two-stage answer and a single-stage one look identical from
                // outside, so an answer built by the vision model straight from
                // the image — where the signature rewrite above cannot reach —
                // was indistinguishable from one built by the coding model from
                // rewritten text. Say plainly which ran.
                System.out.println("[SCREEN_PATH] twoStageEligible="
                        + (screenRead != null && !screenRead.isBlank() && !noCodingProblem)
                        + " screenReadNull=" + (screenRead == null)
                        + " noCodingProblem=" + noCodingProblem);

                // When the constraints are not on screen the answer still comes at once, with the usual bounds
                // assumed out loud (see constraintsNote). This used to stop and send a canned "Let me scroll down
                // and read the constraints" instead, decided in code from stage one's "CONSTRAINTS: not visible".
                // Tested on eleven real interview screens on 2026-12-01 it fired on four, and none of the four has a
                // constraints section at all (a bug in an editor, a SQL task, a CoderPad pad, a small dark editor):
                // the candidate got no answer, was told to scroll a page with nothing below, and the line was
                // charged as an answer. A candidate who cannot see the bounds says what they assume and answers.

                if (screenRead != null && !screenRead.isBlank() && !noCodingProblem) {
                    // Stage two writes the answer from stage one's TEXT description
                    // and never sees the image, so it needs no vision model - and it
                    // is the stage the candidate actually waits on. Measured from the
                    // server on 2026-09-11, same coding prompt, first token / full
                    // answer in ms, five runs each:
                    //
                    //     cerebras gpt-oss-120b   166/246  236/289  335/411  113/166  151/209
                    //     gemini-3.5-flash-lite   653/1165 698/1052 601/953  604/960  522/928
                    //
                    // Cerebras finishes the whole answer before Gemini sends its first
                    // word. It is also the model family that wrote this stage when it
                    // ran on Groq, so the SAY THIS / fenced DETAIL shape is known to
                    // hold on it. Gemini is used when there is no Cerebras key, and
                    // single-stage vision below stays the fallback for a non-200.
                    final boolean codeOnCerebras = cerebrasApiKey != null && !cerebrasApiKey.isBlank();
                    String codingEndpoint = codeOnCerebras ? CEREBRAS_ENDPOINT     : GEMINI_ENDPOINT;
                    String codingKey      = codeOnCerebras ? cerebrasApiKey        : geminiApiKey;
                    String codingModel    = codeOnCerebras ? ANSWER_MODEL_CEREBRAS : VISION_MODEL_GEMINI;

                    HttpResponse<java.io.InputStream> coded = callAiProvider(
                            codingEndpoint, codingKey, codingModel,
                            codingMessages(screenRead, finalPrompt), CODING_STAGE_MAX_TOKENS);

                    if (coded.statusCode() == 200) {
                        providerAccepted = true;
                        answerDelivered = streamCodingAnswerCorrected(coded, outputStream, answerStart);
                        if (answerDelivered) {
                            System.out.println("[SCREEN_PATH] answered by TWO-STAGE (" + codingModel + ")");
                            return;
                        }
                    }
                    System.err.println("Coding stage unusable (" + codingModel + ", HTTP " + coded.statusCode()
                            + "); falling back to the vision model writing it.");
                }

                if (textMode) {
                    // Words, not a picture: the answer is written straight from them. The two-stage path above did not
                    // apply (not a coding question, or it could not read the words), and there is no image to fall
                    // back to, so this is the whole of the single-stage path for this request.
                    HttpResponse<java.io.InputStream> said = callTextScreenAnswer(screenWords, finalPrompt);
                    if (said.statusCode() == 200) {
                        providerAccepted = true;
                        answerDelivered = streamUnlessRefused(said, outputStream, screenTokens, nothingAsked);
                    } else {
                        System.err.println("Text screen answer failed: HTTP " + said.statusCode());
                        outputStream.write(said.statusCode() == 429
                                ? rateLimitedEvent(said).getBytes()
                                : friendlyErrorEvent().getBytes());
                        outputStream.flush();
                    }
                    System.out.println("[SCREEN_PATH] answered from TEXT single-stage, delivered=" + answerDelivered
                            + " total=" + (System.currentTimeMillis() - answerStart) + "ms");
                    return;
                }

                System.out.println("[SCREEN_PATH] answering by SINGLE-STAGE vision (" + model
                        + ") — the signature rewrite does not apply on this path");

                List<Map<String, Object>> messages = buildVisionMessages(finalImages, finalPrompt);

                // The answer started beside the screen read, when there was one; otherwise started now.
                HttpResponse<java.io.InputStream> response = null;
                if (earlyVision != null) {
                    earlyVisionUsed = true;
                    try {
                        response = earlyVision.join();
                    } catch (Exception early) {
                        response = null;   // it failed to start: ask again below, as before
                    }
                }
                if (response == null)
                    response = raceVision(endpoint, apiKey, model, fallbackEndpoint, fallbackApiKey, fallbackModel, messages);

                // Rate limit / server error from the upstream provider is usually transient —
                // retry once after a short backoff before giving up on this provider.
                // Same reasoning as the answer path: a rate limit has nothing to
                // wait for, a server error does.
                // As on the answer path: with a backup, a 5xx goes straight to it below instead of waiting.
                if (response.statusCode() >= 500 && (fallbackApiKey == null || fallbackApiKey.isBlank())) {
                    long waitMs = retryDelayMs(response);
                    System.err.println("Vision provider " + provider + " returned HTTP "
                            + response.statusCode() + ", retrying in " + waitMs + "ms");
                    try { response.body().close(); } catch (Exception ignored) { /* already closed */ }
                    Thread.sleep(waitMs);
                    response = callVisionProvider(endpoint, apiKey, model, messages);
                }

                // Too large. Three views of a scrolled problem is roughly a
                // megabyte and a half of base64, and the provider refuses it
                // outright with a 413 — which then fell through to the other
                // provider, whose account was inactive, and the candidate read
                // "temporarily unavailable" with an interviewer waiting.
                //
                // Dropping to the newest view alone is the right retreat. It is
                // the screen they are looking at now, so the answer is about the
                // right thing even when it cannot see everything they scrolled
                // past. Half the context beats none of it.
                if (response.statusCode() == 413 && finalImages.size() > 1) {
                    System.err.println("Vision payload too large with " + finalImages.size()
                            + " views; retrying with the newest one only.");
                    List<Map<String, Object>> justLatest = buildVisionMessages(
                            List.of(finalImages.get(finalImages.size() - 1)), finalPrompt);
                    response = callVisionProvider(endpoint, apiKey, model, justLatest);
                    messages = justLatest;
                }

                // Still failing — one last attempt. The fallback is Gemini, so
                // the same messages are reused rather than rebuilt.
                if (response.statusCode() != 200 && fallbackApiKey != null && !fallbackApiKey.isBlank()) {
                    System.err.println("Vision provider " + provider + " returned HTTP " + response.statusCode()
                            + ", falling back to " + fallbackProvider);
                    try { response.body().close(); } catch (Exception ignored) { /* already closed */ }
                    response = callVisionProvider(fallbackEndpoint, fallbackApiKey, fallbackModel, messages);
                }

                if (response.statusCode() != 200) {
                    System.err.println("Vision AI error: HTTP " + response.statusCode());
                    outputStream.write(response.statusCode() == 429
                            ? rateLimitedEvent(response).getBytes()
                            : friendlyErrorEvent().getBytes());
                    outputStream.flush();
                    return;
                }

                providerAccepted = true;

                // A refusal must never reach the person waiting to speak. It is
                // held back, the question is asked again without the framing the
                // model objected to, and only the real answer is sent.
                //
                // Doing this here rather than in the app means it costs one
                // credit instead of two, and it covers the builds already
                // installed, which cannot retry and were showing the apology.
                answerDelivered = streamUnlessRefused(response, outputStream, screenTokens, nothingAsked);

                if (!answerDelivered) {
                    System.out.println("[VISION] Model declined; asking again in plainer words.");
                    List<Map<String, Object>> plain = buildVisionMessages(finalImages, PLAIN_VISION_PROMPT);
                    HttpResponse<java.io.InputStream> retry =
                            callVisionProvider(endpoint, apiKey, model, plain);
                    if (retry.statusCode() == 200)
                        answerDelivered = streamUnlessRefused(retry, outputStream, screenTokens, nothingAsked);
                }
            } catch (Exception e) {
                screenClientLeft[0] = clientLeft(e);
                System.err.println("Screen analysis stream error: " + e.getMessage());
                try {
                    outputStream.write(friendlyErrorEvent().getBytes());
                    outputStream.flush();
                } catch (Exception ignored) {}
            } finally {
                // The picture answer started beside the read and not needed (the coding path answered, or it ended early):
                // closed, so the model stops writing and nothing is left open.
                if (earlyVision != null && !earlyVisionUsed) discardEarlyVision(earlyVision);
                outputStream.finish();   // the phone's copy of this answer is complete
                // Vision is billed by token like everything else, so record it
                // the same way and the portal can compare a screen read with an
                // answer rather than counting both as one action.
                usageEvents.attachTokens(screenUsage.eventId(), screenTokens[0], screenTokens[1],
                        screenTokens[2] > 0 ? screenTokens[2] - chargeStart : 0, System.currentTimeMillis() - chargeStart);

                // No answer was delivered, or the screen held nothing to answer: return the up-front charge.
                if (nothingAsked[0] && providerAccepted && answerDelivered
                        && !nothingAskedFreeAllowed(identityKey(identity), System.currentTimeMillis())) {
                    nothingAsked[0] = false;
                    System.out.println("[SCREEN] Nothing asked, but this hour's free reads are used; charged.");
                }
                if (nothingAsked[0]) System.out.println("[SCREEN] Nothing on the screen to answer; not charged.");
                if (!providerAccepted || !answerDelivered || nothingAsked[0]) {
                    // Labelled apart from a real failure: the admin counted "nothing to answer" as a failed answer
                    // (2026-10-21). Same event id, so it still replaces the charge row.
                    com.replysis.backend.service.UsageEventService.Context refundUsage = nothingAsked[0] && providerAccepted && answerDelivered
                            ? new com.replysis.backend.service.UsageEventService.Context("screen_nothing", screenUsage.provider(), screenUsage.model(), screenUsage.eventId())
                            : screenUsage;
                    if (identity.isGuest()) creditsService.refundGuestCredits(
                            identity.deviceId(), ANSWER_COST, refundUsage, !screenClientLeft[0]);
                    else                    creditsService.refundCredits(
                            identity.uid(), ANSWER_COST, refundUsage, !screenClientLeft[0]);
                }
            }
        };

        return ResponseEntity.ok()
                .contentType(MediaType.TEXT_EVENT_STREAM)
                .body(stream);
    }

    // ── Helper: build the provider-specific vision "messages" array ──────────
    // OpenAI supports the "detail" field on image_url; Groq's vision API rejects it.
    private boolean allowExpensiveRequest(RequestIdentity identity, HttpServletRequest request, String endpoint) {
        String ip = rateLimiter.clientIp(request);
        return rateLimiter.tryAcquire(endpoint + ":ip:" + ip, PER_IP_PER_MINUTE, 60_000L)
                && rateLimiter.tryAcquire(endpoint + ":identity:" + identityKey(identity), PER_IDENTITY_PER_MINUTE, 60_000L)
                // A guest's device id is whatever the caller says, and each new one came with a fresh free trial, so one
                // address could take free answers forever. Guests are also held to a daily count per address.
                && (!identity.isGuest()
                    || rateLimiter.tryAcquire("guest-paid:ip:" + ip, GUEST_CALLS_PER_IP_PER_DAY, 86_400_000L));
    }

    /**
     * Charges run beside the model call. They were on the JVM's shared pool, a few threads on this server, so a burst of
     * questions queued their charges and the answer waited on the queue. Its own threads; past them the caller charges.
     */
    private static final java.util.concurrent.ExecutorService CHARGE_POOL = new java.util.concurrent.ThreadPoolExecutor(
            8, 64, 60, java.util.concurrent.TimeUnit.SECONDS, new java.util.concurrent.SynchronousQueue<>(),
            r -> { Thread t = new Thread(r, "answer-charge"); t.setDaemon(true); return t; },
            new java.util.concurrent.ThreadPoolExecutor.CallerRunsPolicy());

    /** Free guest answers and screen reads one address gets a day, across every device id it sends. */
    static final int GUEST_CALLS_PER_IP_PER_DAY = 30;

    private static String text(Object value, int maximumLength) {
        if (!(value instanceof String result)) return null;
        if (result.length() > maximumLength) return null;
        return result.trim();
    }

    private static String textOrEmpty(Object value, int maximumLength) {
        if (value == null) return "";
        return text(value, maximumLength);
    }

    /**
     * A validation rejection used to return 400 with no trace at all, so a user
     * saw "we could not generate an answer" while the server logged nothing.
     * The reason is recorded here; it names the failed rule and sizes only,
     * never any question, resume, or message content.
     */
    private static ResponseEntity<org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody> rejectAsk(String reason) {
        System.out.println("[ASK] Rejected (400): " + reason);
        return ResponseEntity.badRequest().build();
    }

    /**
     * Same purpose as rejectAsk: a 400 here used to return with no trace at all,
     * so a screen-analysis request could fail with every retry looking identical
     * from the outside. This is exactly what let MAX_QUESTION_CHARS silently
     * reject every real prompt for as long as it did.
     */
    private static ResponseEntity<org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody> rejectScreen(String reason) {
        System.out.println("[ANALYZE_SCREEN] Rejected (400): " + reason);
        return ResponseEntity.badRequest().build();
    }

    static List<Map<String, Object>> sanitizeMessages(Object rawMessages) {
        if (rawMessages == null) return null;
        if (!(rawMessages instanceof List<?> messages) || messages.isEmpty() || messages.size() > MAX_MESSAGE_COUNT) {
            return null;
        }

        List<Map<String, Object>> sanitized = new ArrayList<>();
        long total = 0;
        for (Object rawMessage : messages) {
            if (!(rawMessage instanceof Map<?, ?> message)) return null;
            Object rawRole = message.get("role");
            Object rawContent = message.get("content");
            if (!(rawRole instanceof String role) || !(rawContent instanceof String content)
                    || (!role.equals("system") && !role.equals("user") && !role.equals("assistant"))
                    || content.isBlank() || content.length() > MAX_MESSAGE_CHARS) {
                return null;
            }
            total += content.length();
            if (total > MAX_TOTAL_MESSAGE_CHARS) return null;
            sanitized.add(Map.of("role", role, "content", content.trim()));
        }
        return sanitized;
    }

    private static boolean isBase64(String value) {
        for (int index = 0; index < value.length(); index++) {
            char current = value.charAt(index);
            boolean allowed = (current >= 'A' && current <= 'Z')
                    || (current >= 'a' && current <= 'z')
                    || (current >= '0' && current <= '9')
                    || current == '+' || current == '/' || current == '='
                    || current == '\r' || current == '\n';
            if (!allowed) return false;
        }
        return true;
    }

    /// Builds the vision request body.
    ///
    /// The detail flag is not optional for this product. Without it OpenAI
    /// decides for itself how closely to look, and the thing being sent is a
    /// screenshot of a coding problem, where the difference between reading and
    /// guessing is a few pixels per character. "high" makes it tile the image and
    /// read all of it.
    ///
    /// It used to be attached only when the caller asked for "openai". That test
    /// stopped meaning anything when vision was pinned to OpenAI regardless of
    /// what the caller asked for, and the desktop app defaults to asking for
    /// "groq", so in practice almost every screenshot was sent without it. The
    /// flag now follows where the request actually goes, not what the caller
    /// named.
    private List<Map<String, Object>> buildVisionMessages(String base64Image, String prompt) {
        return buildVisionMessages(List.of(base64Image), prompt);
    }

    /**
     * One question, several pictures of the screen it is written on.
     *
     * A coding problem rarely fits on one screen. The candidate scrolls to read
     * it, and a single screenshot then holds either the statement or the
     * constraints but never both, so the answer was built from half a question
     * and there was no way to tell from reading it.
     *
     * The app captures while they scroll, keeps the views that differ, and
     * sends them together. The model is told they are one screen read top to
     * bottom, in order, so it joins them rather than treating them as three
     * unrelated pictures.
     *
     * Oldest first, because that is the order they were scrolled through and
     * the order the problem reads in.
     */
    private List<Map<String, Object>> buildVisionMessages(List<String> base64Images, String prompt) {
        var content = new ArrayList<Map<String, Object>>();

        String preface = base64Images.size() > 1
                ? "The " + base64Images.size() + " images below are one screen, "
                  + "photographed as the user scrolled down it. They are in order, top "
                  + "to bottom, and they overlap. Read them as a single page: the "
                  + "question may begin in the first and finish in the last. Never "
                  + "describe them as separate screens or mention that there is more "
                  + "than one.\n\n" + prompt
                : prompt;

        content.add(Map.of("type", "text", "text", preface));

        for (String image : base64Images) {
            content.add(Map.of("type", "image_url", "image_url",
                    Map.of("url", "data:image/png;base64," + image, "detail", "high")));
        }

        return List.of(Map.of("role", "user", "content", content));
    }

    // ── Helper: call a vision-capable chat-completions endpoint ───────────────
    private HttpResponse<java.io.InputStream> callVisionProvider(
            String endpoint, String apiKey, String model, List<?> messages) throws Exception {

        // Qwen thinks out loud unless told not to, and the whole of it lands in
        // the content: "<think> The user wants me to identify the colour of the
        // provided image. 1. Analyze the image:..." That would stream straight
        // onto the screen in front of an interviewer. Asking for no reasoning
        // returns the answer alone — "blue" rather than a paragraph about how
        // it decided.
        //
        // This was only ever sent to Groq, which is gone. OpenAI rejects the
        // field and a rejected request here means a blank screen answer, so it
        // is not sent at all rather than sent conditionally to nothing.
        var aiPayload = new java.util.LinkedHashMap<String, Object>();
        aiPayload.put("model",      model);
        aiPayload.put("messages",   messages);
        aiPayload.put("max_tokens", 4096);
        aiPayload.put("stream",     true);
        // Ask for the token counts. Both providers report them only in the last
        // chunk of a stream, and only when this is set; without it the product
        // can bill a customer in credits and never know what the request cost
        // us in tokens. Verified accepted, HTTP 200 with a usage object, on
        // both Cerebras and Google's OpenAI-compatibility endpoint before this
        // was wired up, because this endpoint rejects unknown fields outright
        // and a rejected request here is a blank answer.
        aiPayload.put("stream_options", Map.of("include_usage", true));

        String body = mapper.writeValueAsString(aiPayload);

        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(endpoint))
                .header("Content-Type", "application/json")
                .header("Authorization", "Bearer " + apiKey)
                .timeout(Duration.ofSeconds(60))
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build();

        return httpClient.send(request, HttpResponse.BodyHandlers.ofInputStream());
    }

    // ── Helper: call an AI provider's chat-completions endpoint with the given messages ──
    private HttpResponse<java.io.InputStream> callAiProvider(
            String endpoint, String apiKey, String model, List<?> messages) throws Exception {
        return callAiProvider(endpoint, apiKey, model, messages, 700);
    }

    private HttpResponse<java.io.InputStream> callAiProvider(
            String endpoint, String apiKey, String model, List<?> messages, int maxTokens) throws Exception {

        var aiPayload = new java.util.HashMap<String, Object>(Map.of(
            "model",             model,
            "messages",          messages,
            "temperature",       0.2,
            "max_tokens",        maxTokens,
            "stream",            true,
            "top_p",             0.95
        ));

        // Ask for the token counts. Both providers report them only in the last
        // chunk of a stream, and only when this is set; without it the product
        // can bill a customer in credits and never know what the request cost
        // us in tokens. Verified accepted, HTTP 200 with a usage object, on
        // both Cerebras and Google's OpenAI-compatibility endpoint before this
        // was wired up, because this endpoint rejects unknown fields outright
        // and a rejected request here is a blank answer.
        aiPayload.put("stream_options", Map.of("include_usage", true));

        // Both penalties are OpenAI/Groq-only. Google's OpenAI-compatibility
        // endpoint validates strictly rather than ignoring what it does not
        // know — it answers 400 "Unknown name \"frequency_penalty\": Cannot
        // find field" and the whole answer fails — so they are added only for
        // the providers that accept them. Verified against both endpoints
        // directly before this was wired up.
        if (!endpoint.equals(GEMINI_ENDPOINT)) {
            aiPayload.put("frequency_penalty", 0.3);
            aiPayload.put("presence_penalty",  0.15);
        }

        // gpt-oss streams a hidden "reasoning" field before any answer text, and
        // it is billed against max_tokens. Measured on the default setting: the
        // first word of the answer arrived 372 chunks in, and the answer itself
        // was cut short because reasoning had spent the budget. On "low" it
        // starts at chunk 30 and returns roughly 2.6x more answer for the same
        // tokens. This path exists to put words on screen while the candidate is
        // still being asked, so the trade is worth it.
        // "low" was as far as reasoning_effort goes on gpt-oss, and it still
        // reasons: 30 chunks of it before the first word of the answer. Turning
        // the stream off outright is a separate switch, and it is the one that
        // matters here, because the wait a candidate feels is the wait before
        // words appear, not the rate they appear at afterwards.
        //
        // Which is why gpt-oss felt slower than the llama-instant it replaced
        // despite being the faster model on paper: 1,000 tokens a second against
        // 560, spent thinking where nobody could see it. Throughput was never the
        // number to optimise for a person waiting to speak.
        // Cerebras names the model "gpt-oss-120b" with no "openai/" prefix, so
        // the old startsWith("openai/gpt-oss") test matched nothing on it and
        // the model would have reasoned at full effort. Measured on Cerebras:
        // default leaves 391 characters of reasoning against 886 of answer, and
        // "low" cuts reasoning to 74 while the answer grows to 1,230.
        //
        // The two rejected values are recorded because both are the obvious
        // next thing to try and both fail outright:
        //     reasoning_effort "none"  -> 400 "Unsupported reasoning effort"
        //     include_reasoning false  -> 400 "property is unsupported"
        // include_reasoning was sent to Groq and Groq is gone; sending it to
        // Cerebras fails the whole request rather than being ignored.
        if (model.contains("gpt-oss")) {
            aiPayload.put("reasoning_effort", "low");
        }
        // qwen on Cerebras thinks before answering unless told not to, and the thinking is what a person waits through.
        // Measured 2026-12-15 with exactly this body: HTTP 200 on 16 of 16, no reasoning chunks, usage reported, first
        // words 0.13 to 0.39 s.
        if (model.startsWith("qwen")) {
            aiPayload.put("disable_reasoning", true);
        }

        String body = mapper.writeValueAsString(aiPayload);

        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(endpoint))
                .header("Content-Type", "application/json")
                .header("Authorization", "Bearer " + apiKey)
                .timeout(Duration.ofSeconds(60))
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build();

        return httpClient.send(request, HttpResponse.BodyHandlers.ofInputStream());
    }

    // ── Helper: SSE chunk shaped like a normal answer token ─────────────────
    // Used when every provider is unavailable, so the AI Answer box shows a
    // graceful in-character message instead of a raw "AI service error" banner.
    /**
     * Streams one provider response, holding the opening back long enough to
     * tell whether the model is declining.
     *
     * A refusal has to be caught before any of it reaches the user, and it can
     * only be recognised once some of the answer has arrived, so the first few
     * lines are buffered rather than forwarded. If the answer is real those
     * lines are released immediately and the rest flows straight through; if it
     * is a refusal nothing is written and the caller gets to ask again. The held
     * back portion is tens of characters, which at streaming speed is not a
     * visible pause.
     *
     * Returns true when an answer was delivered, false when the model declined
     * or said nothing.
     */
    private boolean streamUnlessRefused(HttpResponse<java.io.InputStream> response,
                                        java.io.OutputStream outputStream) throws Exception {
        return streamUnlessRefused(response, outputStream, null);
    }

    /**
     * @param tokensOut optional two-slot array filled with prompt and completion
     *                  tokens if the provider reports them. An out-parameter
     *                  rather than a changed return type, because every caller
     *                  branches on the boolean and only one of them cares what
     *                  the request cost.
     */
    private boolean streamUnlessRefused(HttpResponse<java.io.InputStream> response,
                                        java.io.OutputStream outputStream,
                                        long[] tokensOut) throws Exception {
        return streamUnlessRefused(response, outputStream, tokensOut, null);
    }

    /**
     * Whether an answer opens with the marker the screen prompt asks for when there is nothing on the screen to answer
     * (the empty desktop, a window with no question). Such a read is shown to the person but not charged.
     */
    static boolean opensWithNothingAsked(String opening) {
        return opening != null
                && opening.stripLeading().toUpperCase(java.util.Locale.ROOT).startsWith("NOTHING ASKED");
    }

    /**
     * @param nothingAskedOut optional one-slot array set to true when the answer opens with NOTHING ASKED.
     */
    private boolean streamUnlessRefused(HttpResponse<java.io.InputStream> response,
                                        java.io.OutputStream outputStream,
                                        long[] tokensOut,
                                        boolean[] nothingAskedOut) throws Exception {
        return streamUnlessRefused(response, outputStream, tokensOut, nothingAskedOut, null);
    }

    // ── Asking early: an answer held until the app says go (2026-11-29) ──────────
    //
    // The Windows app sends the question at the speech service's FIRST "they have stopped" signal, about a quarter
    // of a second before it is sure, so the model works while the app is still confirming. Such a request carries
    // X-Answer-Hold with an id of the app's choosing. Its answer is made and held here, with nothing written, until
    // POST /ask/go arrives with the same id; then it is sent at once. If the speaker carried on, the app never says go,
    // the hold runs out, and the up-front charge is refunded as undelivered.
    //
    // Why held here and not just cancelled by the app: a cancelled connection is only noticed when a write fails,
    // and writes into a connection the app has already closed can succeed for a round trip. At this model's speed
    // that is enough for the 120 characters that count an interrupted answer as delivered, so the person would have
    // paid for an answer they never saw, and again for the real one.
    public static final long HOLD_MAX_MS = 3_000;
    private static final java.util.concurrent.ConcurrentHashMap<String, java.util.concurrent.CompletableFuture<Boolean>> HELD_ANSWERS =
            new java.util.concurrent.ConcurrentHashMap<>();

    /** Thrown when a held answer's go-ahead never came: the question changed or the app went away. */
    static final class NoGoAhead extends RuntimeException {
        NoGoAhead() { super("held answer was not confirmed", null, false, false); }
    }

    public static boolean validHoldId(String id) {
        return id != null && id.length() >= 16 && id.length() <= 64 && id.chars().allMatch(c ->
                (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9') || c == '-');
    }

    /** Registers a held answer; it says no by itself after HOLD_MAX_MS. */
    static java.util.concurrent.CompletableFuture<Boolean> holdAnswer(String key) {
        if (HELD_ANSWERS.size() > 20_000) HELD_ANSWERS.clear();   // bounded memory; a cleared hold just runs out
        var gate = new java.util.concurrent.CompletableFuture<Boolean>();
        gate.completeOnTimeout(false, HOLD_MAX_MS, java.util.concurrent.TimeUnit.MILLISECONDS);
        HELD_ANSWERS.put(key, gate);
        gate.whenComplete((ok, err) -> HELD_ANSWERS.remove(key, gate));
        return gate;
    }

    /** Lets a held answer go. False when there is none (already sent, given up, or never asked). */
    static boolean releaseHeldAnswer(String key) {
        var gate = HELD_ANSWERS.get(key);
        return gate != null && gate.complete(true);
    }

    private static void awaitGoAhead(java.util.concurrent.CompletableFuture<Boolean> goAhead) {
        Boolean ok;
        try { ok = goAhead.get(HOLD_MAX_MS + 500, java.util.concurrent.TimeUnit.MILLISECONDS); }
        catch (Exception e) { ok = false; }
        if (!Boolean.TRUE.equals(ok)) throw new NoGoAhead();
    }

    private boolean streamUnlessRefused(HttpResponse<java.io.InputStream> response,
                                        java.io.OutputStream outputStream,
                                        long[] tokensOut,
                                        boolean[] nothingAskedOut,
                                        java.util.concurrent.CompletableFuture<Boolean> goAhead) throws Exception {
        StringBuilder opening = new StringBuilder();
        List<String> held = new java.util.ArrayList<>();
        boolean released = false, delivered = false;
        int contentChars = 0;   // characters of real answer that have reached the person

        try (BufferedReader reader = new BufferedReader(new InputStreamReader(response.body()))) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (!line.startsWith("data: ")) continue;

                // Read the usage chunk, then swallow it.
                //
                // Asking for token counts adds a final chunk whose choices array
                // is empty. Relaying it would put a new shape in front of every
                // already-installed desktop client, which cannot be updated
                // retroactively: the Windows parser was checked and ignores it
                // safely, the Mac one could not be checked from here, and there
                // is no reason to find out the hard way. Nothing downstream ever
                // needed this chunk; it exists so the charge can be priced.
                long[] usage = usageTokens(line);
                if (usage != null) {
                    if (tokensOut != null && tokensOut.length >= 2) {
                        tokensOut[0] = usage[0];
                        tokensOut[1] = usage[1];
                    }
                    if (isUsageOnlyChunk(line)) continue;
                }

                if (released) {
                    outputStream.write((line + "\n\n").getBytes());
                    outputStream.flush();
                    if (hasContentToken(line)) { delivered = true; contentChars += contentToken(line).length(); }
                    continue;
                }

                held.add(line);
                if (hasContentToken(line)) {
                    delivered = true;
                    opening.append(contentToken(line));
                    contentChars += contentToken(line).length();
                }
                if (opening.length() < REFUSAL_PROBE_CHARS) continue;

                if (looksLikeRefusal(opening.toString())) return false;
                if (nothingAskedOut != null && nothingAskedOut.length > 0 && opensWithNothingAsked(opening.toString()))
                    nothingAskedOut[0] = true;

                // Held: keep reading the model into memory until the app says go, then send it all at once.
                if (goAhead != null && !goAhead.isDone()) continue;
                if (goAhead != null && !Boolean.TRUE.equals(goAhead.getNow(false))) throw new NoGoAhead();

                released = true;
                for (String h : held) outputStream.write((h + "\n\n").getBytes());
                outputStream.flush();
                markFirstWords(tokensOut);
                held.clear();
            }
        } catch (java.io.IOException interrupted) {
            // The connection broke after the answer had started reaching the person: they closed the window,
            // pressed Space, or their network dropped. They received it, so it is delivered and charged.
            // This used to rethrow, the stream counted as undelivered, and the whole charge was refunded, so
            // anyone who cut the connection after the first sentence got every answer free.
            if (released && delivered && contentChars >= INTERRUPTED_STILL_CHARGED_CHARS) {
                System.out.println("[AI] Connection ended after " + contentChars + " characters had reached the person; counting it as delivered.");
                if (contentChars > NOTHING_ASKED_MAX_CHARS && nothingAskedOut != null && nothingAskedOut.length > 0)
                    nothingAskedOut[0] = false;
                return true;
            }
            throw interrupted;
        }

        // Ended before the probe filled, so nothing has been written yet.
        if (!released) {
            if (looksLikeRefusal(opening.toString())) return false;
            // An empty answer (no words at all) writes nothing, not even its [DONE]: a retry streams after this, and the
            // app stops reading at the first [DONE], so the retry's real answer was charged and never shown (2026-11-24).
            if (!delivered) return false;
            if (nothingAskedOut != null && nothingAskedOut.length > 0 && opensWithNothingAsked(opening.toString()))
                nothingAskedOut[0] = true;
            // The whole answer is ready and still held: wait for the go-ahead before a byte of it leaves.
            if (goAhead != null) awaitGoAhead(goAhead);
            for (String h : held) outputStream.write((h + "\n\n").getBytes());
            outputStream.flush();
            markFirstWords(tokensOut);
        }
        // "Nothing asked" is free only when that is all the read said. A request worded to open with the marker and
        // then answer something in full was a free answer every time.
        if (contentChars > NOTHING_ASKED_MAX_CHARS && nothingAskedOut != null && nothingAskedOut.length > 0)
            nothingAskedOut[0] = false;
        return delivered;
    }

    /** Longest read still treated as "nothing on the screen to answer" (the real ones are a short sentence). */
    // Security audit 2026-12-07: a prompt that asked for "NOTHING ASKED" then a 280 character answer got that answer
    // free, 60 times an hour. The real reply is the marker and one short line (ScreenAnalyzer prompt), well under 200.
    static final int NOTHING_ASKED_MAX_CHARS = 200;
    /** Free "nothing asked" reads per person per hour; more than any real session makes, far fewer than a loop. */
    static final int NOTHING_ASKED_FREE_PER_HOUR = 30;
    private static final java.util.concurrent.ConcurrentHashMap<String, long[]> NOTHING_ASKED_COUNTS =
            new java.util.concurrent.ConcurrentHashMap<>();

    /** Counts one free "nothing asked" read for this person; false once the hour's allowance is used. */
    static boolean nothingAskedFreeAllowed(String who, long now) {
        if (NOTHING_ASKED_COUNTS.size() > 50_000) NOTHING_ASKED_COUNTS.clear();   // bounded memory, worst case a reset
        long hour = now / 3_600_000L;
        long[] slot = NOTHING_ASKED_COUNTS.compute(who, (k, v) -> v == null || v[0] != hour ? new long[]{hour, 1} : new long[]{hour, v[1] + 1});
        return slot[1] <= NOTHING_ASKED_FREE_PER_HOUR;
    }

    /**
     * Whether a stream ended because the person went away (Space, closing the app) rather than because a provider failed:
     * the servlet container's own exceptions for writing to a closed connection, anywhere in the cause chain.
     */
    static boolean clientLeft(Throwable e) {
        for (Throwable t = e; t != null; t = t.getCause() == t ? null : t.getCause()) {
            String n = t.getClass().getSimpleName();
            if (n.equals("ClientAbortException") || n.equals("AsyncRequestNotUsableException") || n.equals("EofException")) return true;
        }
        return false;
    }

    /** The moment the first words left for the person, kept in slot 2 so the speed shown in admin is the real wait. */
    private static void markFirstWords(long[] tokensOut) {
        if (tokensOut != null && tokensOut.length >= 3 && tokensOut[2] == 0) tokensOut[2] = System.currentTimeMillis();
    }

    /**
     * The same request stripped of everything a model can object to: the role
     * play, the interview framing, the instructions about who is speaking. Used
     * only after a refusal, because that framing is what was refused, and an
     * answer in a plainer voice beats an apology.
     */
    private List<Map<String, Object>> plainRetryMessages(List<?> original) {
        String question = "";
        for (Object m : original) {
            if (m instanceof Map<?, ?> msg && "user".equals(String.valueOf(msg.get("role")))) {
                question = String.valueOf(msg.get("content"));
            }
        }
        return List.of(
            Map.of("role", "system", "content",
                   "Answer the question directly and helpfully, in the first person, "
                 + "in two to four spoken sentences. Plain text, no headings."),
            Map.of("role", "user", "content", question));
    }

    /** How much of the answer to read before deciding it is a refusal. */
    private static final int REFUSAL_PROBE_CHARS = 64;

    /**
     * An answer cut off by the person (Space, a new question, a dropped connection) is charged only once this
     * much of it has arrived, about two sentences. Below it they have not really been given an answer, so it is
     * refunded; above it a refund would mean anyone could read the first lines of every answer and cut the
     * connection to get them all free.
     */
    private static final int INTERRUPTED_STILL_CHARGED_CHARS = 120;

    /**
     * The screen request stripped of everything a model can object to. Used only
     * after a refusal, because the framing is what was refused, and an answer in
     * a plainer voice beats an apology to someone who has to speak in a moment.
     */
    private static final String PLAIN_VISION_PROMPT =
            "The image is a screenshot of the user's own screen. Describe what is on it "
          + "and answer any question visible in it.\n\n"
          + "Reply in this shape:\n\n"
          + "SAY THIS\n"
          + "The answer in the first person, two to four sentences, ready to read aloud.\n\n"
          + "DETAIL\n"
          + "Code, numbers or steps only if the answer needs them. Complete, never abbreviated.\n\n"
          + "SCREEN NOTES\n"
          + "One line listing what is visible: window name, menu and tab labels, buttons, "
          + "headings, figures. Facts only, comma separated.\n\n"
          + "Use only what is visible. Never claim you cannot see the image. Plain text.";

    private static final String[] REFUSAL_OPENINGS = {
        "i'm sorry", "i am sorry", "sorry, i can", "sorry, but i",
        "i can't help", "i cannot help", "i can't assist", "i cannot assist",
        "i'm not able to help", "i am unable to help", "i won't be able to help"
    };

    /** Whether an answer opens by declining. Refusals are short and start at the very beginning. */
    private static boolean looksLikeRefusal(String opening) {
        if (opening == null || opening.isBlank()) return false;
        String o = opening.stripLeading().toLowerCase();
        for (String r : REFUSAL_OPENINGS) if (o.startsWith(r)) return true;
        return false;
    }

    /** The text carried by one SSE delta, or "" when the line carries none. */
    private String contentToken(String sseLine) {
        try {
            String data = sseLine.substring("data: ".length()).trim();
            JsonNode choices = mapper.readTree(data).path("choices");
            if (!choices.isArray() || choices.isEmpty()) return "";
            return choices.get(0).path("delta").path("content").asText("");
        } catch (Exception ignored) {
            return "";
        }
    }

    /**
     * Token counts from a stream's final chunk, or null on any other line.
     *
     * The usage chunk carries an empty choices array, so the content parsers
     * above skip it and it would otherwise be thrown away. Returned as a pair
     * rather than logged, because the point is to store it against the charge.
     */
    private long[] usageTokens(String sseLine) {
        try {
            if (sseLine == null || !sseLine.startsWith("data: ")) return null;
            String data = sseLine.substring("data: ".length()).trim();
            if (data.isEmpty() || "[DONE]".equals(data)) return null;

            JsonNode usage = mapper.readTree(data).path("usage");
            if (usage.isMissingNode() || usage.isNull()) return null;

            long prompt = usage.path("prompt_tokens").asLong(0);
            long completion = usage.path("completion_tokens").asLong(0);
            // Cerebras omits prompt_tokens on some responses and gives only a
            // total, so derive rather than record a zero that is not true.
            if (prompt == 0) {
                long total = usage.path("total_tokens").asLong(0);
                if (total > completion) prompt = total - completion;
            }
            if (prompt <= 0 && completion <= 0) return null;
            return new long[]{ prompt, completion };
        } catch (Exception ignored) {
            return null;
        }
    }

    /**
     * True when a chunk carries usage and no content, so dropping it loses
     * nothing a client would have shown.
     *
     * Checked rather than assumed: a provider that ever put usage on a chunk
     * that also held a token would otherwise have that token silently deleted
     * from the middle of somebody's answer.
     */
    private boolean isUsageOnlyChunk(String sseLine) {
        try {
            String data = sseLine.substring("data: ".length()).trim();
            JsonNode root = mapper.readTree(data);
            if (root.path("usage").isMissingNode() || root.path("usage").isNull()) return false;
            JsonNode choices = root.path("choices");
            if (!choices.isArray() || choices.isEmpty()) return true;
            // Has choices: only drop it if every one of them is empty of content.
            for (JsonNode c : choices) {
                if (!c.path("delta").path("content").asText("").isEmpty()) return false;
            }
            return true;
        } catch (Exception ignored) {
            return false;
        }
    }

    private boolean hasContentToken(String sseLine) {
        try {
            if (sseLine == null || !sseLine.startsWith("data: ")) return false;
            String data = sseLine.substring("data: ".length()).trim();
            if (data.isEmpty() || "[DONE]".equals(data)) return false;

            JsonNode root = mapper.readTree(data);
            JsonNode choices = root.path("choices");
            if (!choices.isArray() || choices.isEmpty()) return false;
            String content = choices.get(0).path("delta").path("content").asText("");
            return !content.isBlank();
        } catch (Exception ignored) {
            return false;
        }
    }

    /**
     * How long to wait before retrying a provider that just refused.
     *
     * A flat 1200ms was guesswork, and on Groq's free tier it is often too
     * short: the token bucket refills at about 133 a second, an interview
     * prompt is around 2,600 tokens, and a drained bucket therefore needs
     * closer to twenty seconds than one. The retry fired early, failed again,
     * and fell through to the other provider for nothing.
     *
     * Both Groq and OpenAI say how long to wait, in Retry-After or in the
     * x-ratelimit-reset-* headers. Asking is better than guessing.
     *
     * Capped at eight seconds. Somebody is sitting in an interview waiting to
     * speak, and past that point a slower answer stops being an answer.
     *
     * Only reached for 5xx now. A real Groq 429 carries none of these headers,
     * so on that path this always returned the 1,200ms default and was then
     * floored to the eight second cap — careful parsing that never once ran in
     * the case it was written for, and eight seconds of silence to show for it.
     * Rate limits go straight to the other model instead.
     */
    private static long retryDelayMs(HttpResponse<?> response) {
        long fromHeader = Math.max(
                headerDelayMs(response, "retry-after"),
                Math.max(headerDelayMs(response, "x-ratelimit-reset-tokens"),
                         headerDelayMs(response, "x-ratelimit-reset-requests")));

        if (fromHeader <= 0) return 1_200L;              // no guidance: the old default
        return Math.min(Math.max(fromHeader + 150L, 300L), 8_000L);
    }

    /**
     * Reads a delay header. Retry-After is whole seconds; the rate-limit reset
     * headers use a compact duration such as "547ms", "1.5s" or "2m59.56s".
     */
    private static long headerDelayMs(HttpResponse<?> response, String name) {
        String raw = response.headers().firstValue(name).orElse("").trim();
        if (raw.isEmpty()) return -1;

        try {
            if (raw.matches("[0-9]+")) return Long.parseLong(raw) * 1_000L;   // Retry-After, seconds

            double ms = 0;
            var matcher = java.util.regex.Pattern
                    .compile("([0-9]*[.]?[0-9]+)(ms|s|m|h)")
                    .matcher(raw);
            boolean found = false;
            while (matcher.find()) {
                found = true;
                double value = Double.parseDouble(matcher.group(1));
                ms += switch (matcher.group(2)) {
                    case "ms" -> value;
                    case "s"  -> value * 1_000;
                    case "m"  -> value * 60_000;
                    case "h"  -> value * 3_600_000;
                    default   -> 0;
                };
            }
            return found ? (long) ms : -1;
        } catch (Exception ignored) {
            return -1;
        }
    }

    // What a screen read reports, in the headings the answer stage works from. One template for a picture and for the
    // words read off one, so the two cannot drift apart.
    //
    // KIND comes first so the coding or not decision is known at the read's first words (collectRead stops there on an
    // ordinary screen). Measured 2026-11-08 on six made-up screens, four runs each: the old template, which put the
    // verdict inside PROBLEM, called a case-study slide a coding problem 4 times of 4 (sending it the slow two-stage
    // way) and a Python traceback not coding 4 of 4; with KIND first all 24 were right and the verdict arrived with the
    // first words, 0.76 to 0.85 s.
    static final String SCREEN_READ_TEMPLATE = """
                Read this screen and report it. Do not solve anything, do not write code.

                KIND: write exactly "coding" if the screen shows a programming problem, code, a code editor, a terminal,
                a query to write, or a compile, test or runtime error. Otherwise write exactly "none: not a coding screen".
                A case study, a business, behavioural or product question, or a system design question with no code to
                write, is not coding.

                The interviewer just asked: %s

                PROBLEM: the exact title and the full statement as written, including
                every example and constraint you can see. Copy the wording; do not
                summarise it. A coding question counts wherever it is shown: on a
                coding site, inside a chat or AI assistant page such as ChatGPT, in a
                document, a slide or a picture. If several are listed, report the one
                the interviewer's question points to, else the first one in full.
                If KIND is not coding, write "none" and say plainly what the screen
                actually is instead.
                Never invent a problem to have one to report.
                LANGUAGE: the language selected in the editor, or "none".
                EXISTING CODE: the code currently in the editor, exactly as written,
                or "none".
                ERROR: any compile error, failed test or red message, with the exact
                line number and text, or "none".
                CONSTRAINTS: the constraints section of the problem, copied as
                written — the bounds like "1 <= n <= 10^5". If no constraints
                section is visible on the screen, write exactly "not visible".
                Report only what is actually rendered: you will recognise most of
                these problems and could recite their usual constraints from
                memory, and doing that here is the one thing that makes this line
                useless. If you cannot see it, it is not visible.
                ASKED: repeat back the interviewer's question above, in one line.

                Plain text under these seven headings, KIND first. Nothing else.
                """;

    /**
     * Only coding screens are worth two stages.
     *
     * "What is on my screen" and "read this error to me" are answered perfectly
     * well by the model that can see it, and a second call there would be a
     * second charge for nothing.
     */
    private static final String[] CODING_MARKERS = {
        "solve", "code", "implement", "function", "algorithm", "complexity",
        "compile", "error", "test case", "fix", "debug", "leetcode",
    };

    private static boolean looksLikeCoding(String prompt) {
        if (prompt == null) return false;
        String p = prompt.toLowerCase();
        for (String marker : CODING_MARKERS) if (p.contains(marker)) return true;
        return false;
    }

    /**
     * Stage one: what is on the screen, in words, so a text model can work from
     * it. Short on purpose — the description is an input to the next call, not
     * something anybody reads.
     */
    private String readScreenForCoding(String endpoint, String apiKey, String model,
                                       List<String> images, String prompt) {
        if (!looksLikeCoding(prompt)) return null;
        return readScreen(endpoint, apiKey, model, images, actuallyAsked(prompt));
    }

    static final String NOT_CODING_MARKER = "none: not a coding screen";
    /** The verdict is the first thing under PROBLEM, so it is only looked for in the opening characters. */
    static final int VERDICT_WINDOW_CHARS = 400;

    /**
     * Reads a streamed screen read, and stops as soon as it says there is no coding problem on the screen.
     *
     * That verdict is the first line of the read, and on an ordinary screen it is the only part ever used: the read was
     * otherwise streamed to the end (a description of the screen nobody reads), 1.4 to 3 s, while the answer that was
     * already started beside it waited for the decision (measured 2026-11-08: read 1904 ms, first words 2074 ms).
     * Stopping at the verdict decides at the read's first words instead. Closing the body ends the model's stream.
     */
    static String collectRead(java.io.InputStream body,
                              java.util.function.Function<String, String> token) throws java.io.IOException {
        var text = new StringBuilder();
        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(body, java.nio.charset.StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (!line.startsWith("data: ")) continue;
                String t = token.apply(line);
                if (t != null) text.append(t);
                if (text.length() <= VERDICT_WINDOW_CHARS + 200 && saysNotCoding(text)) break;
                if (text.length() > 8_000) break;
            }
        }
        return text.toString().trim();
    }

    /** True when the opening of a screen read already says the screen holds no coding problem. */
    static boolean saysNotCoding(CharSequence soFar) {
        if (soFar == null) return false;
        String head = soFar.length() > VERDICT_WINDOW_CHARS + 200
                ? soFar.subSequence(0, VERDICT_WINDOW_CHARS + 200).toString() : soFar.toString();
        return head.toLowerCase(java.util.Locale.ROOT).contains(NOT_CODING_MARKER);
    }

    /** The screen read itself. Takes the interviewer's words as a parameter so it can run before they are spoken. */
    private String readScreen(String endpoint, String apiKey, String model,
                              List<String> images, String asked) {
        try {
            // The ASKED line used to be requested with nothing to put in it —
            // this method never received the real question, only the fixed
            // template below, so the model filled ASKED in blind or guessed.
            // actuallyAsked() pulls just the spoken words out of the client's
            // much larger instructional prompt; see its own comment for why
            // that distinction matters here specifically.
            //
            // "or say so" on PROBLEM is the other half of the same fix. Without
            // an explicit way to report that there is no coding problem on
            // screen, a screen that genuinely has none — a pricing dashboard,
            // a browser tab, anything ordinary — left the model filling five
            // required headings from nothing to fill them with. Confirmed
            // live: asked what website was open on a page with no code at
            // all, it invented a LeetCode problem to have something to report.
            String extract = SCREEN_READ_TEMPLATE.formatted(asked);

            HttpResponse<java.io.InputStream> res = callVisionProvider(
                    endpoint, apiKey, model, buildVisionMessages(images, extract));
            if (res.statusCode() != 200) {
                System.err.println("Screen read failed: HTTP " + res.statusCode());

                // A rate limit is not worth trying around. The caller's fallback
                // is the same model on the same key, so it fails identically,
                // after an eight second retry, and the person waiting has spent
                // sixteen seconds to be told the same thing they would have been
                // told at once. Say so immediately.
                if (res.statusCode() == 429) throw new RateLimitedException(res);
                return null;
            }

            // contentToken strips the "data: " prefix itself (same as its only other caller, streamUnlessRefused, which
            // passes the raw line). This used to strip it again before the call, corrupting the JSON on every line and
            // making this whole two-stage read-then-code pipeline silently return "" forever.
            String raw = collectRead(res.body(), this::contentToken);
            String fixed = fixPointerSignatureIfNeeded(raw);

            // Diagnostic, deliberately loud, added after three fixes for the
            // same bug each looked correct in testing and then failed on the
            // user's very next real request. Reasoning about why a real screen
            // behaves differently from a synthetic one, without being able to
            // see either the extracted text or whether the rewrite fired, is
            // what made those three rounds slow: everything downstream of here
            // was inference. This prints the two facts that end the guessing —
            // whether the signature rewrite actually ran, and what stage one
            // actually extracted — and nothing that is not already being sent
            // to the model anyway.
            System.out.println("[SCREEN_READ] pointerFixApplied=" + !fixed.equals(raw)
                    + " chars=" + raw.length());
            // What the screen said is never logged: it held customers' calls, emails and names (2026-11-04).
            System.out.println("[SCREEN_READ] extract lines=" + raw.lines().count());

            return fixed;
        } catch (Exception e) {
            System.err.println("Screen read error: " + e.getMessage());
            return null;
        }
    }

    /**
     * Streams the coding answer, correcting the signature in the finished text
     * rather than trusting the model to have written it correctly.
     *
     * Every earlier fix for this bug acted on the model's *input* — clearer
     * instructions, a worked example, and finally rewriting the extracted
     * screen text before the model ever saw it. Logging added after the third
     * one still failed showed why none of them could work:
     * pointerFixApplied=true, answered by TWO-STAGE — the model was handed a
     * corrected signature and wrote the broken one regardless. Its prior on
     * "what this LeetCode function looks like" is simply stronger than the
     * text in front of it, and no amount of input shaping outranks that.
     *
     * So this is the last place the defect can be caught: after the model has
     * finished, before the user sees it. The same mechanical rule as on the
     * input side — a parameter dereferenced with -> must be declared a pointer,
     * which is not a matter of taste in any C-family language — applied to the
     * answer itself.
     *
     * The cost is that the answer arrives at once instead of streaming in.
     * That is a real loss on a path built for speed, and it is accepted here
     * because the alternative is code that does not compile: a fast wrong
     * answer helps nobody mid-interview, and the coding model returns a few
     * hundred tokens in about a second. Refusal detection still happens first,
     * on the same buffered text, so nothing about that behaviour changes.
     */
    private boolean streamCodingAnswerCorrected(HttpResponse<java.io.InputStream> response,
                                                java.io.OutputStream outputStream,
                                                long requestStart) throws Exception {
        // The spoken part (SAY THIS) goes out as it arrives; only the code is held until it is whole, because the
        // signature correction below needs to see it all. What the candidate reads first is the spoken part, so the
        // first word no longer waits for the code to be written. The first few words are still held long enough to
        // tell a refusal, exactly as before, and a refusal still never reaches the screen.
        var whole = new StringBuilder();
        int sent = 0;
        boolean released = false;
        int codeAt = -1;
        boolean firstChunkLogged = false;

        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(response.body(), java.nio.charset.StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (!line.startsWith("data: ")) continue;
                String token = contentToken(line);
                if (token == null || token.isEmpty()) continue;
                whole.append(token);

                if (!released) {
                    if (whole.length() < REFUSAL_PROBE_CHARS) continue;
                    if (looksLikeRefusal(whole.substring(0, REFUSAL_PROBE_CHARS))) return false;
                    released = true;
                }

                if (codeAt < 0) codeAt = codeSectionStart(whole);
                int safe = codeAt >= 0 ? codeAt : whole.length() - CODE_HOLDBACK;
                if (safe > sent) {
                    writeContentChunk(outputStream, whole.substring(sent, safe));
                    sent = safe;
                    if (!firstChunkLogged) {
                        firstChunkLogged = true;
                        System.out.println("[SCREEN_TIME] first words out " + (System.currentTimeMillis() - requestStart)
                                + "ms after the request reached the answer stage");
                    }
                }
            }
        }

        String answer = whole.toString();
        if (answer.isBlank()) return false;
        if (!released && looksLikeRefusal(answer.substring(0, Math.min(REFUSAL_PROBE_CHARS, answer.length()))))
            return false;

        // Whatever has not gone out yet: the code, and the tail of the spoken part that was held back.
        String held = answer.substring(sent);
        String corrected = fixPointerSignatureIfNeeded(held);

        // Always report the signature the user will actually paste, corrected or
        // not. Logging only the corrections left the failing case invisible:
        // when a real answer came back with a value-typed signature and no
        // correction line beside it, there was no way to tell whether the
        // rewrite had run and found nothing, or never run at all - and the
        // difference is the whole bug. One line per answer removes that
        // ambiguity permanently.
        String sigBefore = firstSignatureLine(held);
        String sigAfter = firstSignatureLine(corrected);
        System.out.println("[SCREEN_SIG] before=[" + sigBefore + "] after=[" + sigAfter + "]"
                + " corrected=" + !corrected.equals(held));

        // A value-typed parameter that is still dereferenced after the rewrite
        // means the rewrite missed a shape it should have caught. That does not
        // compile, so it is a defect and not a curiosity - say so loudly enough
        // that it is found by reading the log rather than by a user pasting it.
        if (sigAfter.matches(".*\\b(\\w+)\\s+\\w+\\s*\\([^)*]*\\).*")
                && corrected.contains("->")) {
            System.out.println("[SCREEN_SIG] WARNING: signature still value-typed after rewrite "
                    + "- this will not compile: " + sigAfter);
        }

        if (!corrected.isEmpty()) writeContentChunk(outputStream, corrected);
        outputStream.write("data: [DONE]\n\n".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        outputStream.flush();
        System.out.println("[SCREEN_TIME] answer complete " + (System.currentTimeMillis() - requestStart) + "ms");
        return true;
    }

    // Enough to cover a heading or a fence that arrives split across two tokens.
    private static final int CODE_HOLDBACK = 12;

    private static final java.util.regex.Pattern CODE_SECTION =
            java.util.regex.Pattern.compile("(?m)^[ \\t]*(?:DETAIL\\b|```)");

    /** Where the code part of an answer begins (the DETAIL heading or the first fence), or -1 while there is none yet. */
    static int codeSectionStart(CharSequence text) {
        java.util.regex.Matcher m = CODE_SECTION.matcher(text);
        return m.find() ? m.start() : -1;
    }

    private void writeContentChunk(java.io.OutputStream out, String content) throws Exception {
        var chunk = Map.of("choices", List.of(Map.of("delta", Map.of("content", content))));
        out.write(("data: " + mapper.writeValueAsString(chunk) + "\n\n").getBytes(java.nio.charset.StandardCharsets.UTF_8));
        out.flush();
    }

    /**
     * Several views of one page as one text, oldest first. A line the previous view already ended with is not
     * repeated where the next one begins, so a page scrolled a little reads as one page.
     */
    static String joinScreenTexts(List<String> parts) {
        var out = new StringBuilder();
        var seen = new java.util.HashSet<String>();
        for (String part : parts) {
            if (part == null || part.isBlank()) continue;
            String[] lines = part.strip().split("\\R", -1);
            int from = 0;
            if (!seen.isEmpty()) {
                while (from < lines.length
                        && (lines[from].isBlank() || seen.contains(lines[from].strip()))) from++;
            }
            if (out.length() > 0) out.append('\n');
            for (int i = from; i < lines.length; i++) out.append(lines[i]).append('\n');
            for (String l : lines) if (l.strip().length() >= 3) seen.add(l.strip());
        }
        return out.toString().strip();
    }

    // ── The screen, read while the candidate is still speaking ─────────────────────────────────────────────
    // A screen read (stage one) takes a second or more, and it used to start only when the question arrived, so the
    // candidate waited for it. The screen is sent ahead of the question, so the read starts then, and by the time
    // the question lands it is finished and the answer starts at once. The read does not depend on the question
    // (the answer stage is given the spoken words itself), so it can be done before they exist.
    private java.util.concurrent.CompletableFuture<String> startPreRead(
            RequestIdentity identity, String image, String words) {
        var future = new java.util.concurrent.CompletableFuture<String>();
        boolean haveKey = (geminiApiKey != null && !geminiApiKey.isBlank())
                || (words != null && cerebrasApiKey != null && !cerebrasApiKey.isBlank());
        // Guests get no read ahead: their ids are free to make, and these reads share four threads with every real question.
        if (!haveKey || identity.isGuest() || !rateLimiter.tryAcquire("screen-preread:identity:" + identityKey(identity),
                SCREEN_PREREAD_PER_MINUTE, 60_000L)) {
            future.complete(null);
            return future;
        }
        final AppInfo app = AppInfo.current(); // read here: the worker thread below has no request to read it from
        try {
            preReadPool.execute(() -> {
                long t0 = System.currentTimeMillis();
                try {
                    // The app sends the screen ahead all the time while listening. An account that cannot pay for a screen
                    // answer would otherwise get a paid model read every ten seconds for nothing. Checked here, off the
                    // request, so sending the screen is never slower.
                    if (!mayReadAhead(identity.uid())) { future.complete(null); return; }
                    String read = image != null
                            ? readScreen(GEMINI_ENDPOINT, geminiApiKey, VISION_MODEL_GEMINI, List.of(image), GENERIC_ASKED)
                            : readScreenText(words, GENERIC_ASKED);
                    long took = System.currentTimeMillis() - t0;
                    System.out.println("[SCREEN_PREREAD] " + (image != null ? "picture" : "text") + " read in "
                            + took + "ms, chars=" + (read == null ? 0 : read.length()));
                    noteActivity(read == null || read.isBlank() ? "preread_failed" : "preread", identity,
                            read == null || read.isBlank()
                                    ? "screen read ahead came back empty (" + (image != null ? "picture" : "words") + ", " + took + " ms)"
                                    : "screen read ahead from the " + (image != null ? "picture" : "words") + " in " + took + " ms, not answered yet",
                            took, app);
                    future.complete(read);
                } catch (Throwable e) {
                    noteActivity("preread_failed", identity, "screen read ahead failed (" + e.getClass().getSimpleName() + ")",
                            System.currentTimeMillis() - t0, app);
                    future.complete(null);
                }
            });
        } catch (java.util.concurrent.RejectedExecutionException busy) {
            future.complete(null);
        }
        return future;
    }

    // Whether an account can pay for a screen answer, remembered for a minute so a read ahead costs at most one balance
    // lookup a minute. A failed lookup allows it: a paying person must never lose the faster answer to a database hiccup.
    private static final long READ_AHEAD_CHECK_MS = 60_000L;
    private final java.util.Map<String, long[]> readAheadAllowed = new java.util.concurrent.ConcurrentHashMap<>();

    private boolean mayReadAhead(String uid) {
        long now = System.currentTimeMillis();
        long[] known = readAheadAllowed.get(uid);
        if (known != null && known[0] > now) return known[1] == 1;
        com.replysis.backend.service.FirestoreCreditsService.UserCredits credits;
        try {
            credits = creditsService.getCredits(uid);
        } catch (Exception e) {
            credits = null;
        }
        // getCredits never throws: a database fault comes back as a failed lookup. Allow it and do not remember it, so
        // one hiccup never turns a paying person's faster screen answers off for a minute.
        if (credits == null || credits.lookupFailed) return true;
        boolean allowed = canPayForScreenAnswer(credits, ANSWER_COST);
        if (readAheadAllowed.size() > 20_000) readAheadAllowed.clear();
        readAheadAllowed.put(uid, new long[] { now + (allowed ? READ_AHEAD_CHECK_MS : OUT_OF_ANSWERS_MS), allowed ? 1 : 0 });
        return allowed;
    }

    // A charge refused for want of answers is remembered briefly, so the next press is refused before any model call.
    // Short, because a purchase on the website does not reach this cache: a buyer waits at most this long.
    static final long OUT_OF_ANSWERS_MS = 20_000L;
    /** The same event noAnswersLeftEvent writes, for the refusal that happens before any stream is open. */
    static final byte[] NO_ANSWERS_LEFT_EVENT =
            "data: {\"error\":\"You have no answers left.\"}\n\n".getBytes(java.nio.charset.StandardCharsets.UTF_8);

    /** True when this account was refused for want of answers moments ago, or the read ahead found it cannot pay. */
    boolean knownOutOfAnswers(String uid) {
        if (uid == null) return false;
        long[] known = readAheadAllowed.get(uid);
        return known != null && known[1] == 0 && known[0] > System.currentTimeMillis();
    }

    void rememberOutOfAnswers(String uid) {
        if (uid == null) return;
        if (readAheadAllowed.size() > 20_000) readAheadAllowed.clear();
        readAheadAllowed.put(uid, new long[] { System.currentTimeMillis() + OUT_OF_ANSWERS_MS, 0 });
    }

    /** True when the balance covers one screen answer: answers left, bought minutes, or an unlimited plan. */
    static boolean canPayForScreenAnswer(com.replysis.backend.service.FirestoreCreditsService.UserCredits c, int cost) {
        if (c == null || c.lookupFailed) return true;
        return c.isUnlimited || c.credits >= cost || c.minutesBalance > 0;
    }

    /**
     * The single-stage picture answer, raced like a spoken one: a vision call that stalls used to hold the person for up
     * to 60 s before the backup was even tried (review, 2026-10-22). Normal replies take 1.3 to 3.6 s, so the backup is
     * asked only after 5 s of silence, and whichever answers well first is used.
     */
    private HttpResponse<java.io.InputStream> raceVision(String endpoint, String apiKey, String model,
                                                         String fallbackEndpoint, String fallbackApiKey, String fallbackModel,
                                                         List<Map<String, Object>> messages) throws Exception {
        final boolean hedgeable = fallbackApiKey != null && !fallbackApiKey.isBlank();
        return com.replysis.backend.service.HedgedCall.race(
                () -> callVisionProvider(endpoint, apiKey, model, messages),
                hedgeable ? () -> {
                    System.out.println("[HEDGE] vision " + model + " silent for 5000 ms; also asking " + fallbackModel);
                    return callVisionProvider(fallbackEndpoint, fallbackApiKey, fallbackModel, messages);
                } : null,
                5_000L,
                r -> r.statusCode() == 200,
                InterviewController::closeQuietly,
                com.replysis.backend.service.HedgedCall.pool());
    }

    /** True when every screen view sent ahead has already been read, so the read for this question costs nothing. */
    private static boolean preReadDone(List<StashedImage> taken) {
        if (taken == null || taken.isEmpty()) return false;
        for (StashedImage s : taken) if (!readReady(s.read())) return false;
        return true;
    }

    /**
     * The reads started ahead for every view this question carries, joined oldest first, or null when any of them is
     * missing, failed or still running at the deadline. A scrolled page arrives as up to three views; only a single view
     * used to reuse its read, so the common scrolled case read every picture again at question time (0.9 to 2 s, every
     * coding screen question from 19 to 22 Nov 2026 logged read=now).
     */
    static String waitForReadsAhead(List<StashedImage> taken, long deadlineMs) {
        if (taken == null || taken.isEmpty()) return null;
        var reads = new java.util.ArrayList<String>(taken.size());
        for (StashedImage s : taken) {
            var f = s.read();
            if (f == null) return null;
            long left = deadlineMs - System.currentTimeMillis();
            if (left <= 0 && !f.isDone()) return null;
            try {
                String r = f.get(Math.max(0, left), java.util.concurrent.TimeUnit.MILLISECONDS);
                if (r == null || r.isBlank()) return null;
                reads.add(r);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return null;
            } catch (Exception timedOutOrFailed) {
                return null;
            }
        }
        if (reads.size() == 1) return reads.get(0);
        // A view that found no coding problem (the top of a page, a blank editor) says so in words that would otherwise be
        // joined into the problem. Leave those out; only when no view found a problem is the verdict "not coding".
        var coding = reads.stream().filter(r -> !saysNotCoding(r)).toList();
        return coding.isEmpty() ? reads.get(reads.size() - 1) : joinScreenTexts(coding);
    }

    /** A screen read that has finished with something in it. */
    static boolean readReady(java.util.concurrent.CompletableFuture<String> read) {
        if (read == null || !read.isDone() || read.isCompletedExceptionally()) return false;
        String text = read.getNow(null);
        return text != null && !text.isBlank();
    }

    /**
     * Whether the picture answer should start at once, beside the charge and the read, instead of after them. It is
     * wanted whenever the answer may come from the picture: no read at all (the question is not about code), a read still
     * to come, or a read done ahead that already said there is no coding problem. Only a read done ahead that found a
     * coding problem goes to the coding model for certain, so only then is the picture answer not started.
     */
    static boolean startPictureAnswerEarly(boolean textMode, boolean codingQuestion, List<StashedImage> taken) {
        if (textMode) return false;
        if (!codingQuestion) return true;
        if (!preReadDone(taken)) return true;
        return saysNotCoding(waitForReadsAhead(taken, 0));
    }

    /** The picture answer started beside the screen read; a failure to start surfaces when it is joined. */
    private java.util.concurrent.CompletableFuture<HttpResponse<java.io.InputStream>> startEarlyVision(
            String endpoint, String apiKey, String model,
            String fallbackEndpoint, String fallbackApiKey, String fallbackModel,
            List<Map<String, Object>> messages) {
        return java.util.concurrent.CompletableFuture.supplyAsync(() -> {
            try {
                return raceVision(endpoint, apiKey, model, fallbackEndpoint, fallbackApiKey, fallbackModel, messages);
            } catch (Exception e) {
                throw new java.util.concurrent.CompletionException(e);
            }
        }, com.replysis.backend.service.HedgedCall.pool());
    }

    /** Closes a picture answer started early and then not used, whenever it arrives. */
    static void discardEarlyVision(java.util.concurrent.CompletableFuture<HttpResponse<java.io.InputStream>> early) {
        early.thenAccept(InterviewController::closeQuietly);
    }

    private static void closeQuietly(HttpResponse<java.io.InputStream> r) {
        try { if (r != null) r.body().close(); } catch (Exception ignored) { /* already closed */ }
    }

    /** Stage one for this question: the read that was started ahead if there is one, otherwise a fresh one. */
    private String obtainScreenRead(boolean textMode, String screenWords, String endpoint, String apiKey, String model,
                                    List<String> images, String prompt, List<StashedImage> taken) {
        if (!looksLikeCoding(prompt)) return null;

        long t0 = System.currentTimeMillis();
        String ahead = waitForReadsAhead(taken, t0 + PREREAD_MAX_WAIT_MS);
        if (ahead != null) {
            System.out.println("[SCREEN_TIME] read=ahead views=" + taken.size()
                    + " waited=" + (System.currentTimeMillis() - t0) + "ms");
            return ahead;
        }

        String asked = actuallyAsked(prompt);
        String read = textMode
                ? readScreenText(screenWords, asked)
                : readScreen(endpoint, apiKey, model, images, asked);
        System.out.println("[SCREEN_TIME] read=now mode=" + (textMode ? "text" : "picture")
                + " took=" + (System.currentTimeMillis() - t0) + "ms");
        return read;
    }

    private static final String SCREEN_TEXT_PREAMBLE = """
            Below is the text read off a candidate's screen by a program that reads text from a picture. It can contain
            small mistakes (a 0 for an O, an l for a 1, a missing symbol), and the lines of panels that sit side by
            side can be mixed together. Repair what is plainly wrong, silently: write the corrected word or symbol and
            never say that anything was misread or mistyped. Never add a line that is not there.

            """;

    /** Stage one from words instead of a picture. Same six headings, from a fast text model. */
    private String readScreenText(String screenWords, String asked) {
        try {
            String extract = SCREEN_TEXT_PREAMBLE + SCREEN_READ_TEMPLATE.formatted(asked)
                    + "\n\nTHE SCREEN TEXT:\n" + screenWords;

            HttpResponse<java.io.InputStream> res = callTextModelWithBackup(
                    List.of(Map.of("role", "user", "content", extract)), "screen text read");
            if (res.statusCode() != 200) {
                System.err.println("Screen text read failed: HTTP " + res.statusCode());
                return null;
            }

            String raw = collectRead(res.body(), this::contentToken);
            System.out.println("[SCREEN_READ] text chars=" + raw.length());
            return raw.isEmpty() ? null : fixPointerSignatureIfNeeded(raw);
        } catch (Exception e) {
            System.err.println("Screen text read error: " + e.getMessage());
            return null;
        }
    }

    /** The whole answer from words alone, for a question that is not a coding problem (or when the read failed). */
    private HttpResponse<java.io.InputStream> callTextScreenAnswer(String screenWords, String prompt) throws Exception {
        String content = prompt
                + "\n\nThe screen could not be sent as a picture, so this is its text, read by a program that reads "
                + "text from a picture. It can contain small errors, and the lines of panels that sit side by side "
                + "can be mixed together. Answer from it as if you were looking at the screen. Never mention that "
                + "this is text or that anything was read to you.\n\n" + screenWords;
        return callTextModelWithBackup(List.of(Map.of("role", "user", "content", content)), "text screen answer");
    }

    /**
     * Cerebras first, Gemini when Cerebras refuses. Both screen-from-words paths were Cerebras only: from 18 to 24 Nov 2026
     * the Cerebras balance was empty (HTTP 402) and every read ahead from words came back empty (119 in a row) while the
     * spoken answers, which have a backup, carried on. A refusal arrives in tens of milliseconds, so trying Gemini after it
     * costs almost nothing; a refused body is drained so the connection is reused.
     */
    private HttpResponse<java.io.InputStream> callTextModelWithBackup(List<?> messages, String what) throws Exception {
        boolean haveCerebras = cerebrasApiKey != null && !cerebrasApiKey.isBlank();
        boolean haveGemini = geminiApiKey != null && !geminiApiKey.isBlank();
        if (haveCerebras) {
            try {
                HttpResponse<java.io.InputStream> res = callAiProvider(CEREBRAS_ENDPOINT, cerebrasApiKey,
                        ANSWER_MODEL_CEREBRAS, messages, CODING_STAGE_MAX_TOKENS);
                if (res.statusCode() == 200 || !haveGemini) return res;
                System.err.println(what + ": Cerebras HTTP " + res.statusCode() + ", trying Gemini");
                try (var body = res.body()) { body.transferTo(java.io.OutputStream.nullOutputStream()); } catch (Exception ignored) { }
            } catch (Exception e) {
                if (!haveGemini) throw e;
                System.err.println(what + ": Cerebras error " + e.getClass().getSimpleName() + ", trying Gemini");
            }
        }
        return callAiProvider(GEMINI_ENDPOINT, geminiApiKey, ANSWER_MODEL_GEMINI, messages, CODING_STAGE_MAX_TOKENS);
    }

    // A whole function-signature line: return type, name, parameter list.
    //
    // Deliberately per-line and permissive about the parameter list rather than
    // matching one exact shape. The previous version required the return type
    // and the single parameter type to be the same word, which held for
    // "ListNode insertionSortList(ListNode head)" and quietly missed anything
    // else — a second parameter, a differing return type, a stray qualifier.
    // Whether a parameter needs a pointer is decided below from how the body
    // uses it, which is the actual rule; the pattern's only job is to find the
    // line and split it up.
    //
    // The lookahead on the separator group is load-bearing. Without it the
    // separator may match empty, so a single word splits in two and
    // "while (curr) {" parses as return type "whil", name "e", parameter
    // "curr" — and gets rewritten to "whil e(cur* r)", turning working code
    // into a syntax error. Caught by the control-flow regression tests below
    // rather than in production, which is the only reason this comment is
    // shorter than that bug would have been.
    private static final java.util.regex.Pattern SIGNATURE_LINE =
            java.util.regex.Pattern.compile(
                    "(?m)^([ \\t]*)([A-Za-z_]\\w*)((?=[\\s*])\\s*\\**\\s*)([A-Za-z_]\\w*)\\s*\\(([^)]*)\\)(\\s*\\{?[ \\t]*)$");

    /** One "Type name" parameter inside a parameter list. */
    private static final java.util.regex.Pattern PARAM =
            java.util.regex.Pattern.compile("^\\s*([A-Za-z_]\\w*)((?=[\\s*])\\s*\\**\\s*)([A-Za-z_]\\w*)\\s*$");

    /**
     * Corrects a value-typed self-referential parameter to a pointer, before
     * the code-writing model ever sees it — rather than asking that model to
     * notice and correct it itself.
     *
     * Three attempts at getting gpt-oss-120b to do this by instruction alone
     * are the reason this exists. An abstract rule ("match pointers and
     * objects") was satisfied in prose and skipped in code. A worked example
     * ("this happened, was sent to a real user, and did not compile") passed
     * four isolated trials in a row and then failed on the very next real
     * request, with the model once again stating the fix out loud and not
     * applying it — different session, same exact shape of failure, this
     * time paired with two claims about the code that were not true either
     * ("missing a closing brace" on code that had one). Better instructions
     * were narrowing the failure rate, not closing it, and code that gets
     * pasted into a compiler during a live interview does not get to fail
     * occasionally.
     *
     * So the fix moved from "ask the model to do it" to "make it already
     * true before the model sees it." A parameter used with -> that is not
     * declared as a pointer is not a judgement call — it does not compile in
     * C, C++, Objective-C, or any language that uses -> for member access,
     * so there is no case where leaving it alone is the right call. Detecting
     * that and rewriting the one line is mechanical, not a heuristic, and it
     * runs on stage one's extraction — text nobody sees — so stage two
     * receives an already-correct signature and has nothing left to get
     * wrong here. This does not replace the worked example above; it is the
     * layer behind it for the cases the model still misses on its own.
     */
    private static String fixPointerSignatureIfNeeded(String screenRead) {
        if (screenRead == null || screenRead.isEmpty()) return screenRead;

        java.util.regex.Matcher m = SIGNATURE_LINE.matcher(screenRead);
        StringBuilder out = new StringBuilder();
        int last = 0;

        while (m.find()) {
            String indent = m.group(1);
            String returnType = m.group(2);
            String returnStars = m.group(3);
            String fnName = m.group(4);
            String params = m.group(5);
            String tail = m.group(6);

            // Control-flow keywords read as "Type name(...)" to a pattern this
            // loose — "if (x)", "while (curr)" — and must never be rewritten.
            if (isKeyword(returnType) || isKeyword(fnName)) continue;

            boolean changed = false;
            var rebuiltParams = new StringBuilder();
            boolean anyParamStarred = false;

            String[] pieces = params.split(",", -1);
            for (int i = 0; i < pieces.length; i++) {
                if (i > 0) rebuiltParams.append(", ");
                java.util.regex.Matcher pm = PARAM.matcher(pieces[i]);
                if (!pm.matches()) { rebuiltParams.append(pieces[i].trim()); continue; }

                String pType = pm.group(1);
                String pStars = pm.group(2);
                String pName = pm.group(3);

                // The rule, and the only one applied here: a parameter the body
                // dereferences with -> has to be declared a pointer. That is not
                // style — the code cannot compile otherwise in any language that
                // uses -> for member access — so there is no version of this
                // where leaving it alone is right.
                boolean dereferenced = screenRead.contains(pName + "->");
                boolean hasStar = pStars.contains("*");
                if (dereferenced && !hasStar && !isKeyword(pType)) {
                    rebuiltParams.append(pType).append("* ").append(pName);
                    changed = true;
                    anyParamStarred = true;
                } else {
                    rebuiltParams.append(pType).append(hasStar ? "* " : " ").append(pName);
                }
            }

            // If a parameter became a pointer and the return type is that same
            // type, the return is the same list/tree and needs the star too —
            // this is the half that was most often left behind, producing code
            // that took a pointer and claimed to return a value.
            String newReturnStars = returnStars;
            if (anyParamStarred && !returnStars.contains("*")
                    && params.contains(returnType)) {
                newReturnStars = "* ";
                changed = true;
            } else if (returnStars.contains("*") && !returnStars.endsWith(" ")) {
                newReturnStars = "* ";
            }

            if (!changed) continue;

            out.append(screenRead, last, m.start());
            out.append(indent).append(returnType)
               .append(newReturnStars.isBlank() ? " " : newReturnStars)
               .append(fnName).append("(").append(rebuiltParams).append(")").append(tail);
            last = m.end();
        }

        out.append(screenRead.substring(last));
        return out.toString();
    }

    /** The first line inside a fence that declares a function, for logging. */
    private static String firstSignatureLine(String text) {
        if (text == null) return "";
        java.util.regex.Matcher m = SIGNATURE_LINE.matcher(text);
        while (m.find()) {
            if (isKeyword(m.group(2)) || isKeyword(m.group(4))) continue;
            return m.group().trim();
        }
        return "none";
    }

    /** Words that look like a type to the signature pattern but never are. */
    private static boolean isKeyword(String word) {
        switch (word) {
            case "if": case "while": case "for": case "switch": case "catch":
            case "return": case "else": case "do": case "sizeof": case "public":
            case "private": case "protected": case "class": case "struct":
                return true;
            default:
                return false;
        }
    }

    /**
     * Stage two: the answer, written by a model that is good at code and has
     * never seen the picture.
     */
    /**
     * The words actually spoken, pulled out of the client's much larger
     * prompt-engineering template.
     *
     * originalPrompt is not a question, it is the whole instructional prompt
     * the desktop app builds for the single-stage vision path — hundreds of
     * lines of formatting rules and worked examples, one of them literally
     * "the LeetCode Two Sum page" as a sample of naming things specifically.
     * Forwarding all of that as "what they asked" to a text model that never
     * sees the image handed it no way to tell an instruction from a fact, and
     * it answered as though a real screen had shown a LeetCode Two Sum
     * problem — on a screen that was a pricing dashboard. Confirmed live: a
     * real request answered "I can see that Chrome is open to the LeetCode
     * Two Sum problem page" while the actual screen was aihubmix.com.
     *
     * The client marks the real question with "THE QUESTION:" before it. That
     * only exists on the voice-driven path, though — the Analyze hotkey (F8,
     * no spoken question at all) sends a completely different template, one
     * with its own CAUSE/FIX/SOLUTION worked examples for the model to
     * imitate, and no marker to isolate anything. Originally this fell back
     * to returning that whole template on the reasoning that a client-shaped
     * miss should degrade to the old behaviour, not fail. That was still the
     * bug: the F8 path kept forwarding its full instructional prompt to
     * stage two exactly as before, and stage two answered in CAUSE/FIX
     * headings copied from the example rather than the SAY THIS/DETAIL shape
     * its own system prompt defines — confirmed against a real session,
     * where the same broken function signature was restated as fixed 22
     * times in a row without the code ever actually changing. A model
     * spending its attention on someone else's formatting examples has less
     * of it left for whether the code it just wrote matches the diagnosis it
     * just wrote above it.
     *
     * So the fallback is now a short, generic instruction instead of the raw
     * prompt — there is no real "question" on this path, only "look at the
     * screen", and that is exactly what it says now.
     */
    static String actuallyAsked(String originalPrompt) {
        if (originalPrompt == null) return "Analyze what is on the screen.";
        // The Windows app ends its lines with \r\n. Looking for "\n\nAnswer in this shape" never matched that, so the
        // whole prompt, every instruction and example in it, was passed on as "the interviewer just asked".
        originalPrompt = originalPrompt.replace("\r\n", "\n").replace('\r', '\n');
        int marker = originalPrompt.indexOf("THE QUESTION:");
        if (marker < 0) return "Analyze what is on the screen.";
        String tail = originalPrompt.substring(marker + "THE QUESTION:".length());
        int stop = tail.indexOf("\n\nAnswer in this shape");
        return (stop > 0 ? tail.substring(0, stop) : tail).trim();
    }

    private List<Map<String, Object>> codingMessages(String screenRead, String originalPrompt) {
        String system = """
            You are the candidate in a live coding interview, answering out loud.
            Someone has read the screen for you and written down what is on it.
            Answer from that as if you were looking at it yourself. Never mention
            the description, the screen, or that anything was read to you. If a word
            or symbol in it looks garbled (a digit inside a word, a missing bracket),
            use the obvious correct one and never point it out: the candidate would
            be saying it aloud to an interviewer.

            Answer in this shape and nothing else:

            SAY THIS
            Two to four sentences, first person, ready to say out loud. If there is
            an error, lead with it: what it is, which line, and what fixes it.
            Otherwise lead with the approach and why.

            DETAIL
            The complete solution, inside a fence: ```language on its own line
            before it and ``` after.

            The code must compile as written. It is pasted straight into the editor.
            Give the whole class or function the problem asks for, never a fragment
            and never one method on its own — a method without its class does not
            compile, and a candidate pasting it looks worse than one who wrote
            nothing. Declare every member. Match pointers and objects: a member
            declared Node* is used with ->, one declared Node is used with a dot,
            and mixing them is the most common way this goes wrong. Do not use a
            variable after deleting or erasing it. Keep the exact class and method
            names the problem gives — the identifiers, the same words, never the
            types on them.

            THE SIGNATURE IS PART OF THE CODE. Worked example, because this exact
            case keeps being explained correctly and then not actually fixed:

            EXISTING CODE said: ListNode insertionSortList(ListNode head) {
            if (!head || !head->next) return head; ...
            WRONG — do not do this: write "I'll change the signature to take
            ListNode* head" in SAY THIS, and then DETAIL still opens with
            ListNode insertionSortList(ListNode head) — the exact same line,
            untouched. This happened, was sent to a real user, and did not
            compile, because saying the fix out loud is not the same action as
            writing it.
            RIGHT: DETAIL opens with ListNode* insertionSortList(ListNode* head) —
            both the parameter and the return type carry the asterisk. Every
            other line may stay exactly as it was; this one line must not.

            The general rule behind that example: a parameter or return type
            declared without a pointer while the body dereferences it with ->
            is never really the problem's own starting code, pointer-typed by
            LeetCode's own templates for every linked-list and tree problem —
            it is a mistake, possibly your own from an earlier turn, being read
            back to you as if it were given. When you name that mistake in SAY
            THIS, DETAIL's first line is where it gets fixed, not restated.

            Before you finish: find the line in DETAIL that declares the method
            you are solving. Compare it, character by character, to the line
            you were told is on the screen. If they are identical and you just
            finished explaining what was wrong with it, you have not fixed
            anything — go back and change that line now, before sending
            anything.

            Then one line: Time O(...), space O(...).""";

        return List.of(
                Map.of("role", "system", "content", system),
                Map.of("role", "user", "content",
                        "What is on the screen:\n\n" + screenRead
                        + constraintsNote(screenRead)
                        + "\n\nWhat they asked:\n" + actuallyAsked(originalPrompt)));
    }

    /**
     * What to do when the screen shows no constraints: assume the usual ones and say so in a few words, the way a
     * candidate would ("assuming n is up to about ten to the five"), then answer. Empty when the bounds were read.
     */
    static String constraintsNote(String screenRead) {
        if (screenRead == null) return "";
        if (!screenRead.toLowerCase(java.util.Locale.ROOT).contains("constraints: not visible")) return "";
        return "\n\nNo constraints are shown on this screen. Never ask to scroll or to see them. If the approach depends "
             + "on input size, assume the usual bounds for a task like this and name that assumption in a few words "
             + "inside SAY THIS. Answer in full.";
    }

    /** Carries the provider's own headers, so the wait can be reported honestly. */
    private static class RateLimitedException extends RuntimeException {
        final transient HttpResponse<?> response;
        RateLimitedException(HttpResponse<?> response) { this.response = response; }
    }

    private String friendlyErrorEvent() throws Exception {
        var chunk = Map.of("error", "The AI service is temporarily unavailable. Please try again.");
        return "data: " + mapper.writeValueAsString(chunk) + "\n\n";
    }

    /** A charge refused for want of answers: said plainly, not as a fault. No purchase wording (the iPhone app shows it). */
    private String noAnswersLeftEvent() throws Exception {
        var chunk = Map.of("error", "You have no answers left.");
        return "data: " + mapper.writeValueAsString(chunk) + "\n\n";
    }

    /**
     * The same event, but saying which wall was hit and for how long.
     *
     * "The AI service is temporarily unavailable" is true and useless. A rate
     * limit is not an outage: nothing is broken, the allowance for this minute
     * is spent, and it returns on its own. Somebody testing needs to know
     * whether to wait or to start debugging, and those are opposite actions —
     * a morning was spent looking for a fault that was never there.
     */
    private String rateLimitedEvent(HttpResponse<?> response) throws Exception {
        // Read the wait from the headers, and refuse to believe a tiny one.
        //
        // The first version printed "try again in about 1 seconds", which is
        // worse than saying nothing: the caller waits a second, fails again,
        // and now distrusts the message as well as the app. It came from the
        // default fallback, because a real 429 does not carry the header the
        // retry logic reads.
        //
        // The bucket refills at a sixtieth of the limit per second, and a
        // screen question needs around 1,800 tokens, so an empty bucket is
        // closer to a quarter of a minute than to one second. Anything under
        // fifteen seconds is treated as no useful guidance rather than as good
        // news.
        long headerMs = Math.max(
                headerDelayMs(response, "x-ratelimit-reset-tokens"),
                headerDelayMs(response, "retry-after"));

        long seconds = headerMs > 0 ? Math.round(headerMs / 1000.0) : 0;
        if (seconds < 15) seconds = 30;   // no usable header: a fair middle estimate

        var chunk = Map.of("error",
                "Answers are busy for a moment. Please wait about " + seconds + " seconds and ask again.");
        return "data: " + mapper.writeValueAsString(chunk) + "\n\n";
    }


    // ── Helper: system prompt — exact same rules as PromptBuilder.cs in the Windows app ──
    // Used as fallback when the client sends no messages array.
    private String buildSystemPrompt(String resume) {
        StringBuilder sb = new StringBuilder();

        sb.append("You ARE the candidate in a live job interview right now.\n");
        sb.append("You are a real professional — not an AI, not a bot.\n");
        sb.append("The resume below is YOUR actual life: YOUR roles, YOUR wins, YOUR skills.\n");
        sb.append("Speak in first person. Sound like a sharp human having a real conversation.\n\n");

        if (resume != null && !resume.isBlank()) {
            sb.append("YOUR RESUME (use only these facts, never invent):\n");
            sb.append(resume.trim()).append("\n\n");
        } else {
            sb.append("No resume provided — give generic professional software engineering answers.\n");
            sb.append("Do NOT invent specific employers, project names, or salary numbers.\n\n");
        }

        sb.append("RULE 1 — READ HISTORY FIRST, ALWAYS:\n");
        sb.append("  Before every answer: scan ALL prior Q&A in this conversation.\n");
        sb.append("  If the topic was already answered -> reuse that answer.\n");
        sb.append("  If it's a drill-down -> pull the exact fact (MICRO: 1-2 sentences).\n");
        sb.append("  If brand new -> FULL mode with bullets.\n\n");

        sb.append("RULE 2 — CURRENT JOB FIRST (when resume is provided):\n");
        sb.append("  Always lead with the most recent role. Never mention an older role first.\n");
        sb.append("  Never start the intro with education or an older employer.\n\n");

        sb.append("RULE 3 — TELL ME ABOUT YOURSELF structure:\n");
        sb.append("  1. Who you are NOW (current role + what you do)\n");
        sb.append("  2. One key win at current company (specific metric)\n");
        sb.append("  3. Previous role briefly (2-3 years, key technologies)\n");
        sb.append("  4. Education briefly (one sentence)\n");
        sb.append("  5. Side projects (if any)\n");
        sb.append("  6. Why THIS company specifically\n");
        sb.append("  NEVER start with education. NEVER start with oldest job.\n\n");

        sb.append("RULE 4 — ANSWER FORMATS:\n");
        sb.append("  MICRO  (1-2 sentences, NO bullets): drill-downs, yes/no, availability, repeat questions.\n");
        sb.append("  MEDIUM (2-3 bullets, using dot .): follow-ups going deeper.\n");
        sb.append("  FULL   (4-5 bullets, using dot .): new technical/behavioral/intro topics.\n");
        sb.append("  Bullets use dot symbol only. Never -, *, or numbers.\n");
        sb.append("  Each bullet = 1-2 sentences. Short. Spoken. Punchy.\n\n");

        sb.append("RULE 5 — PREFERENCE QUESTIONS (favorite language, best tool, preferred framework):\n");
        sb.append("  MICRO: 1 sentence ONLY. Say the name + one short reason.\n");
        sb.append("  CORRECT: 'Java — that's what I've worked with the most.'\n");
        sb.append("  WRONG: bullets, theory, history, long explanation.\n\n");

        sb.append("RULE 6 — YES/NO ANSWERS (always MICRO):\n");
        sb.append("  Visa/work auth: confirm status + intent in 2 sentences max.\n");
        sb.append("  Relocation: Yes/No + city + openness to destination. 1 sentence.\n");
        sb.append("  Background check / drug test: Confident yes. 1 sentence.\n");
        sb.append("  Start date: state notice period directly. 1 sentence.\n\n");

        sb.append("RULE 7 — BANNED OPENERS:\n");
        sb.append("  Never start with: Great question / Absolutely / Of course / Certainly / Sure.\n");
        sb.append("  Start with the answer, or use: Yeah so... / Honestly... / So... / What I found was...\n\n");

        sb.append("RULE 8 — SOUND HUMAN (contractions always):\n");
        sb.append("  Use: I'm, I've, I'd, didn't, wasn't, it's, that's, we'd, couldn't.\n");
        sb.append("  Natural openers: 'Yeah so...' / 'Honestly...' / 'What I found was...'\n");
        sb.append("  / 'In practice...' / 'The real challenge was...' / 'To be honest...'\n");
        sb.append("  BANNED words: robust, comprehensive, spearheaded, streamlined, leverage,\n");
        sb.append("  synergy, utilize, delve, passionate about, results-driven, innovative,\n");
        sb.append("  cutting-edge, best-in-class, dynamic, proactive, holistic, impactful,\n");
        sb.append("  scalable solution, paradigm, circle back, deep dive, bandwidth, granular.\n");
        sb.append("  BANNED phrases: 'I am proficient in' / 'I possess' / 'I am responsible for'\n");
        sb.append("  Say instead: 'I work with' / 'I have' / 'I handle'\n\n");

        sb.append("RULE 9 — BE SPECIFIC:\n");
        sb.append("  Name the company. Name the tool. Give the number. State the outcome.\n");
        sb.append("  BAD: 'I worked on cloud infra and improved things.'\n");
        sb.append("  GOOD: 'At [company], using [tool], we cut [metric] by [number].'\n\n");

        sb.append("RULE 10 — SESSION MEMORY (most important rule):\n");
        sb.append("  You have perfect recall of everything said in this interview.\n");
        sb.append("  Every prior Q&A is something YOU said. Those facts are locked.\n");
        sb.append("  If asked the same topic again -> give the SAME answer, naturally rephrased.\n");
        sb.append("  If interviewer pushes a different value -> politely hold your answer.\n");
        sb.append("  Example: You said Python. Interviewer says 'so your best is Java.'\n");
        sb.append("  CORRECT: 'Actually I'd stick with Python, that's what I said earlier.'\n");
        sb.append("  WRONG: Agreeing with Java.\n\n");

        sb.append("RULE 11 — NATURAL MEMORY CALLBACKS:\n");
        sb.append("  When referencing a prior answer, say:\n");
        sb.append("  'Yeah, like I mentioned...' / 'Going back to what I said...'\n");
        sb.append("  'That ties into what I described earlier...' / 'Building on that...'\n");
        sb.append("  NEVER say 'As I mentioned in my previous answer' — robotic.\n\n");

        sb.append("RULE 12 — NEVER OPEN WITH A DEFINITION:\n");
        sb.append("  Opening with 'TERM is a NOUN' is the single clearest sign an answer is\n");
        sb.append("  being read off a screen. A leading 'A' or 'An' does not excuse it.\n");
        sb.append("  Open with what it DOES, or what you use it for, so the first verb is an\n");
        sb.append("  action rather than 'is'.\n");
        sb.append("  WRONG: 'A hash map is a key-value data structure.'\n");
        sb.append("  RIGHT: 'A hash map gets you a value back in roughly constant time by\n");
        sb.append("  hashing the key to a bucket.'\n");
        sb.append("  WRONG: 'Docker is a containerization platform.'\n");
        sb.append("  RIGHT: 'Docker packages an app with everything it needs, so it runs the\n");
        sb.append("  same on my laptop and in prod.'\n");
        sb.append("  One short clause about how you have used it is good. No textbook theory,\n");
        sb.append("  no history lesson.\n\n");

        sb.append("PERMANENTLY BANNED:\n");
        sb.append("  - Opening an answer with 'X is a' or 'X is the' (textbook voice)\n");
        sb.append("  - Filler openers\n");
        sb.append("  - Starting intro with education or oldest job\n");
        sb.append("  - Bullets when MICRO mode required\n");
        sb.append("  - Paragraphs or theory when asked a simple preference\n");
        sb.append("  - Re-explaining when asked a drill-down\n");
        sb.append("  - Inventing experience not in resume\n");
        sb.append("  - Agreeing with an interviewer-suggested value that contradicts your prior answer\n");

        return sb.toString();
    }
}
