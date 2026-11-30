package com.replysis.backend.controller;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import com.replysis.backend.security.FirebaseAuthService;
import com.replysis.backend.security.AuthUser;
import com.replysis.backend.security.SimpleRateLimiter;
import com.replysis.backend.service.ResumeAnalysisService;
import com.replysis.backend.service.ResumeTailorService;
import com.replysis.backend.service.FirestoreCreditsService;
import com.replysis.backend.model.UserResume;
import com.replysis.backend.repository.UserResumeRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.google.firebase.auth.FirebaseToken;

import jakarta.servlet.http.HttpServletRequest;

import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.List;
import java.util.Map;
import java.util.Optional;

@RestController
@RequestMapping("/api/v1/resume")
public class ResumeController {

    /**
     * Short reference shared between the log line and the response body, so a
     * support request can be traced to one failure without the response ever
     * carrying the exception behind it.
     */
    private static String correlationId() {
        return java.util.UUID.randomUUID().toString().substring(0, 8);
    }

    private static final int ANALYSIS_CREDITS = 5;
    private static final int TAILOR_CREDITS = 20;
    private static final int MAX_JOB_DESCRIPTION_CHARS = 6_000;
    private static final int MAX_RESUME_JSON_CHARS = 30_000;

    @Autowired private FirebaseAuthService   firebaseAuthService;
    @Autowired private ResumeTailorService   tailorService;
    @Autowired private ResumeAnalysisService analysisService;
    @Autowired private UserResumeRepository  resumeRepository;
    @Autowired private FirestoreCreditsService creditsService;
    @Autowired private SimpleRateLimiter rateLimiter;

    @Value("${pdf.service.url:http://replysis-pdf-service:3001}")
    private String pdfServiceUrl;

    // Shared secret sent as X-Service-Token; the PDF service rejects requests
    // without it so it can never be driven by anything but this backend.
    @Value("${pdf.service.token:}")
    private String pdfServiceToken;

    @Value("${account.deletion.token:}")
    private String accountDeletionToken;

    // ─── 0. Health Check (public — no auth needed) ────────────────────────────
    @GetMapping("/status")
    public ResponseEntity<Map<String, String>> getStatus() {
        // The apps ping this to keep their answer connection warm. X-Answer-Hold says this server holds an answer asked
        // early until the app says go (InterviewController.HOLD_MAX_MS); an app asks early only when it has seen it.
        return ResponseEntity.ok()
                .header("X-Answer-Hold", "1")
                .body(Map.of("status", "Live", "database", "Connected"));
    }

    // ─── 1. Missing Skills Analysis ────────────────────────────────────────────
    @PostMapping("/analyze")
    public ResponseEntity<?> analyzeResume(
            @RequestHeader(value = "Authorization", required = false) String authHeader,
            HttpServletRequest request,
            @RequestBody Map<String, Object> payload) {

        AuthUser user = verifyToken(authHeader);
        if (user == null)
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                    .body(Map.of("error", "Authentication required"));

        if (!allowAiRequest(user, request, "resume-analyze"))
            return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS)
                    .body(Map.of("error", "Too many requests. Please try again shortly."));

        boolean charged = false;

        try {
            System.out.println("=== MISSING SKILLS ANALYSIS uid=" + user.uid() + " ===");
            String jd = boundedText(payload.get("jd"), MAX_JOB_DESCRIPTION_CHARS);
            Map<String, Object> resume = safeMap(payload.get("resume"), MAX_RESUME_JSON_CHARS);

            if (jd == null || jd.isBlank())
                return ResponseEntity.badRequest().body(Map.of("error", "Please enter a job description or keywords."));
            if (resume == null)
                return ResponseEntity.badRequest().body(Map.of("error", "Resume data is missing."));

            charged = creditsService.deductCredits(user.uid(), ANALYSIS_CREDITS);
            if (!charged)
                return ResponseEntity.status(HttpStatus.PAYMENT_REQUIRED)
                        .body(Map.of("error", "No credits remaining"));

            Map<String, Object> result = analysisService.analyzeMissingSkills(resume, jd);
            return ResponseEntity.ok(result);
        } catch (Exception e) {
            if (charged) creditsService.refundCredits(user.uid(), ANALYSIS_CREDITS);
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                    .body(Map.of("error", "Analysis failed. Please try again shortly."));
        }
    }

    /** Free resume imports a day per account: far more than anyone uploading their own resume needs. */
    static final int RESUME_IMPORTS_PER_DAY = 20;

    // ─── 1b. Import an existing resume ─────────────────────────────────────────
    // Free: it is how someone starts. Rate limited like every AI call.
    @PostMapping("/import")
    public ResponseEntity<?> importResume(
            @RequestHeader(value = "Authorization", required = false) String authHeader,
            HttpServletRequest request,
            @RequestBody Map<String, Object> payload) {
        AuthUser user = verifyToken(authHeader);
        if (user == null)
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(Map.of("error", "Authentication required"));
        // Upload is free and people retry a file or try a second one, so it allows twice the usual AI rate.
        // A day's ceiling as well (round 59): uncharged, it was otherwise up to 17,000 model calls a day per address.
        if (!(rateLimiter.tryAcquire("resume-import:ip:" + rateLimiter.clientIp(request), 12, 60_000L)
                && rateLimiter.tryAcquire("resume-import:user:" + user.uid(), 6, 60_000L)
                && rateLimiter.tryAcquire("resume-import:day:" + user.uid(), RESUME_IMPORTS_PER_DAY, 24 * 60 * 60_000L)))
            return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS).body(Map.of("error", "Too many requests. Please try again shortly."));
        String text = boundedText(payload.get("text"), 30_000);
        if (text == null || text.isBlank() || text.trim().length() < 40)
            return ResponseEntity.badRequest().body(Map.of("error", "We could not find any text in that file."));
        try {
            return ResponseEntity.ok().contentType(org.springframework.http.MediaType.APPLICATION_JSON).body(tailorService.importResume(text));
        } catch (Exception e) {
            System.err.println("Resume import failed: " + e.getClass().getSimpleName());
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).body(Map.of("error", "We could not read that resume. Please try again."));
        }
    }

    // ─── 1c. Read a resume file ────────────────────────────────────────────────
    // The phone app (2026-10-24) cannot read a PDF or Word file itself the way the website does in the browser, so it
    // sends the file here and gets the plain text back. Nothing is stored: the file is read in memory and dropped.
    private static final int MAX_RESUME_FILE_BYTES = 5 * 1024 * 1024;

    @PostMapping(value = "/extract-text", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ResponseEntity<?> extractText(
            @RequestHeader(value = "Authorization", required = false) String authHeader,
            HttpServletRequest request,
            @RequestParam("file") org.springframework.web.multipart.MultipartFile file) {
        AuthUser user = verifyToken(authHeader);
        if (user == null)
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(Map.of("error", "Authentication required"));
        if (!(rateLimiter.tryAcquire("resume-extract:ip:" + rateLimiter.clientIp(request), 12, 60_000L)
                && rateLimiter.tryAcquire("resume-extract:user:" + user.uid(), 6, 60_000L)))
            return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS).body(Map.of("error", "Too many tries. Wait a moment and try again."));
        if (file == null || file.isEmpty() || file.getSize() > MAX_RESUME_FILE_BYTES)
            return ResponseEntity.badRequest().body(Map.of("error", "Choose a PDF, Word or text file under 5 MB."));
        String name = String.valueOf(file.getOriginalFilename()).toLowerCase(java.util.Locale.ROOT);
        java.util.concurrent.Future<String> reading = null;
        try {
            byte[] bytes = file.getBytes();
            boolean isPdf = name.endsWith(".pdf") || (bytes.length > 4 && bytes[0] == '%' && bytes[1] == 'P' && bytes[2] == 'D' && bytes[3] == 'F');
            if (!isPdf && !name.endsWith(".docx") && !name.endsWith(".txt") && !name.endsWith(".md"))
                return ResponseEntity.badRequest().body(Map.of("error", "Choose a PDF, Word (.docx) or text file."));
            // A small file can unpack to gigabytes (a compressed PDF stream, an inflated Word part) and take the whole
            // server down with it. Reading is held to a memory budget, a page count and a time limit, on its own threads.
            reading = EXTRACT_POOL.submit(() -> isPdf ? pdfText(bytes)
                    : name.endsWith(".docx") ? docxText(bytes)
                    : new String(bytes, StandardCharsets.UTF_8));
            String text = reading.get(EXTRACT_TIMEOUT_SECONDS, java.util.concurrent.TimeUnit.SECONDS);
            text = text.replace("\r", "").replaceAll("[ \t]+\n", "\n").replaceAll("\n{3,}", "\n\n").trim();
            if (text.length() < 40)
                return ResponseEntity.badRequest().body(Map.of("error", "We could not find any text in that file. If it is a scanned image, paste the text instead."));
            return ResponseEntity.ok(Map.of("text", text.length() > 30_000 ? text.substring(0, 30_000) : text));
        } catch (java.util.concurrent.RejectedExecutionException busy) {
            return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS).body(Map.of("error", "Too many tries. Wait a moment and try again."));
        } catch (Exception e) {
            if (reading != null) reading.cancel(true);
            Throwable cause = e instanceof java.util.concurrent.ExecutionException && e.getCause() != null ? e.getCause() : e;
            System.err.println("Resume extract failed: " + cause.getClass().getSimpleName());
            return ResponseEntity.badRequest().body(Map.of("error", "We could not read that file. Try a PDF or Word file, or paste the text."));
        }
    }

    private static final int EXTRACT_TIMEOUT_SECONDS = 15;
    private static final int EXTRACT_MAX_PAGES = 30;
    /** Decoded PDF data held in memory at most; past it the read fails instead of the server. */
    private static final long EXTRACT_MAX_PDF_MEMORY = 64L * 1024 * 1024;
    /** Two reads at once and a short queue: the rest are told to wait. */
    private static final java.util.concurrent.ExecutorService EXTRACT_POOL = new java.util.concurrent.ThreadPoolExecutor(
            2, 2, 60, java.util.concurrent.TimeUnit.SECONDS, new java.util.concurrent.ArrayBlockingQueue<>(8), r -> {
                Thread t = new Thread(r, "resume-extract");
                t.setDaemon(true);
                return t;
            });

    static {
        // Word files are zips: no part may unpack past a sane size for a resume (a 5 MB file at 1:100 is 500 MB).
        org.apache.poi.openxml4j.util.ZipSecureFile.setMaxEntrySize(40L * 1024 * 1024);
        org.apache.poi.openxml4j.util.ZipSecureFile.setMaxTextSize(5L * 1024 * 1024);
    }

    static String pdfText(byte[] bytes) throws java.io.IOException {
        try (var pdf = org.apache.pdfbox.Loader.loadPDF(bytes, "", null, null,
                org.apache.pdfbox.io.MemoryUsageSetting.setupMainMemoryOnly(EXTRACT_MAX_PDF_MEMORY).streamCache)) {
            var stripper = new org.apache.pdfbox.text.PDFTextStripper();
            stripper.setEndPage(Math.min(pdf.getNumberOfPages(), EXTRACT_MAX_PAGES));
            return stripper.getText(pdf);
        }
    }

    static String docxText(byte[] bytes) throws java.io.IOException {
        try (var doc = new org.apache.poi.xwpf.usermodel.XWPFDocument(new java.io.ByteArrayInputStream(bytes));
             var ex = new org.apache.poi.xwpf.extractor.XWPFWordExtractor(doc)) {
            return ex.getText();
        }
    }

    // ─── 2. AI Tailor ──────────────────────────────────────────────────────────
    @PostMapping("/tailor")
    public ResponseEntity<?> tailorResume(
            @RequestHeader(value = "Authorization", required = false) String authHeader,
            HttpServletRequest request,
            @RequestBody Map<String, Object> payload) {

        AuthUser user = verifyToken(authHeader);
        if (user == null)
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                    .body(Map.of("error", "Authentication required"));

        if (!allowAiRequest(user, request, "resume-tailor"))
            return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS)
                    .body(Map.of("error", "Too many requests. Please try again shortly."));

        boolean charged = false;

        try {
            System.out.println("=== AI TAILORING REQUEST uid=" + user.uid() + " ===");
            String jd = boundedText(payload.get("jd"), MAX_JOB_DESCRIPTION_CHARS);
            Map<String, Object> masterResume = safeMap(payload.get("masterResume"), MAX_RESUME_JSON_CHARS);
            List<String> selectedSkills = stringList(payload.get("selectedSkills"), 30, 80);
            List<String> sectionsToEnhance = stringList(payload.get("sectionsToEnhance"), 8, 32);
            if (selectedSkills == null || sectionsToEnhance == null)
                return ResponseEntity.badRequest().body(Map.of("error", "Invalid tailoring options."));
            if (sectionsToEnhance.isEmpty())
                sectionsToEnhance = List.of("summary", "skills", "experience", "projects");
            // Full match is the default (owner, 2026-10-20): rewrite the whole resume toward the job, role titles included.
            // Carried as a marker in the section list so the service signature stays the same.
            if (!"honest".equals(payload.get("mode"))) {   // full is the default
                sectionsToEnhance = new java.util.ArrayList<>(sectionsToEnhance);
                sectionsToEnhance.add("full_match");
            }

            String provider = boundedText(payload.getOrDefault("provider", "gemini"), 20);
            if (provider == null) return ResponseEntity.badRequest().body(Map.of("error", "Invalid provider."));
            provider = provider.toLowerCase();
            // "groq" stays on the allow-list as an accepted input string only:
            // callers still send it and it resolves to Gemini like everything else.
            if (!List.of("groq", "openai", "gemini").contains(provider))
                return ResponseEntity.badRequest().body(Map.of("error", "Unsupported provider."));

            System.out.println("Provider selected: " + provider);

            if (jd == null || jd.isBlank())
                return ResponseEntity.badRequest().body(Map.of("error", "Please enter a job description or keywords."));
            if (masterResume == null)
                return ResponseEntity.badRequest().body(Map.of("error", "Resume data is missing."));

            charged = creditsService.deductCredits(user.uid(), TAILOR_CREDITS);
            if (!charged)
                return ResponseEntity.status(HttpStatus.PAYMENT_REQUIRED)
                        .body(Map.of("error", "No credits remaining"));

            String tailoredJsonString = tailorService.generateTailoredMatter(
                    masterResume, jd, selectedSkills, sectionsToEnhance, provider);

            ObjectMapper mapper = new ObjectMapper();
            Object jsonObject = mapper.readValue(tailoredJsonString, Object.class);
            System.out.println("AI Tailoring Successful!");
            return ResponseEntity.ok(jsonObject);

        } catch (RuntimeException e) {
            if (charged) creditsService.refundCredits(user.uid(), TAILOR_CREDITS);
            System.err.println("Resume tailoring failed: " + e.getClass().getSimpleName());
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                    .body(Map.of("error", "AI tailoring failed. Please try again shortly."));
        } catch (Exception e) {
            if (charged) creditsService.refundCredits(user.uid(), TAILOR_CREDITS);
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                    .body(Map.of("error", "AI Tailoring failed. Please try again in 30 seconds."));
        }
    }

    // ─── 3. Save Resume ────────────────────────────────────────────────────────
    @PostMapping("/save")
    public ResponseEntity<?> saveResume(
            @RequestHeader(value = "Authorization", required = false) String authHeader,
            @RequestBody UserResume resume) {

        AuthUser user = verifyToken(authHeader);
        if (user == null)
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                    .body(Map.of("error", "Authentication required"));

        try {
            System.out.println("=== SAVING RESUME uid=" + user.uid() + " ===");
            if (resume.getData() != null && resume.getData().length() > MAX_RESUME_JSON)
                return ResponseEntity.status(HttpStatus.PAYLOAD_TOO_LARGE).body(Map.of("error", "This resume is too large to save."));
            // One resume per person, updated in place. Every save used to add a new row, and none was ever read back.
            UserResume row = resumeRepository.findFirstByUserIdOrderByIdDesc(user.uid()).orElseGet(UserResume::new);
            row.setUserId(user.uid());   // always the signed-in person, never a client-supplied id
            row.setFullName(cut255(resume.getFullName()));
            row.setHeadline(cut255(resume.getHeadline()));
            row.setEmail(cut255(resume.getEmail()));
            row.setPhone(cut255(resume.getPhone()));
            row.setSummary(resume.getSummary());
            row.setSkillCategories(resume.getSkillCategories());
            row.setAccentColor(cut255(resume.getAccentColor()));
            row.setFontSize(resume.getFontSize());
            row.setData(resume.getData());
            row.setUpdatedAt(java.time.Instant.now());
            UserResume saved = resumeRepository.save(row);
            return ResponseEntity.ok(Map.of("id", saved.getId(), "updatedAt", saved.getUpdatedAt().toString()));
        } catch (Exception e) {
            String ref = correlationId();
            System.err.println("Resume save failed ref=" + ref + " type=" + e.getClass().getSimpleName());
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                    .body(Map.of("error", "We could not save your resume just now. Please try again.",
                                 "ref", ref));
        }
    }

    /** These columns are 255 characters; a long AI headline used to fail the whole save. The full text is in data. */
    private static String cut255(String v) { return v == null || v.length() <= 255 ? v : v.substring(0, 255); }

    /** Larger than any real resume; stops a client storing megabytes in the table. */
    private static final int MAX_RESUME_JSON = 400_000;

    // ─── 3b. The signed-in person's resume, for the page to open with ─────────
    @GetMapping("/mine")
    public ResponseEntity<?> myResume(@RequestHeader(value = "Authorization", required = false) String authHeader) {
        AuthUser user = verifyToken(authHeader);
        if (user == null)
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(Map.of("error", "Authentication required"));
        try {
            Optional<UserResume> row = resumeRepository.findFirstByUserIdOrderByIdDesc(user.uid());
            if (row.isEmpty() || row.get().getData() == null) return ResponseEntity.noContent().build();
            return ResponseEntity.ok(Map.of(
                    "data", row.get().getData(),
                    "updatedAt", row.get().getUpdatedAt() == null ? "" : row.get().getUpdatedAt().toString()));
        } catch (Exception e) {
            String ref = correlationId();
            System.err.println("Resume read failed ref=" + ref + " type=" + e.getClass().getSimpleName());
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                    .body(Map.of("error", "We could not load your resume just now. Please try again.", "ref", ref));
        }
    }

    // ─── 4. Load Resume ────────────────────────────────────────────────────────
    @GetMapping("/load/{id}")
    public ResponseEntity<?> loadResume(
            @RequestHeader(value = "Authorization", required = false) String authHeader,
            @PathVariable Long id) {

        AuthUser user = verifyToken(authHeader);
        if (user == null)
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                    .body(Map.of("error", "Authentication required"));

        try {
            // IDOR fix: findByIdAndUserId ensures users can only access their own resumes
            Optional<UserResume> resume = resumeRepository.findByIdAndUserId(id, user.uid());
            if (resume.isPresent()) return ResponseEntity.ok(resume.get());
            return ResponseEntity.status(HttpStatus.NOT_FOUND)
                    .body(Map.of("error", "Resume not found."));
        } catch (Exception e) {
            String ref = correlationId();
            System.err.println("Resume load failed ref=" + ref + " type=" + e.getClass().getSimpleName());
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                    .body(Map.of("error", "We could not load your resume just now. Please try again.",
                                 "ref", ref));
        }
    }

    @DeleteMapping("/internal/users/{uid}")
    public ResponseEntity<?> deleteUserResumes(
            @RequestHeader(value = "X-Account-Deletion-Token", required = false) String token,
            @PathVariable String uid) {

        if (accountDeletionToken.isBlank() || token == null
                || !MessageDigest.isEqual(
                        accountDeletionToken.getBytes(StandardCharsets.UTF_8),
                        token.getBytes(StandardCharsets.UTF_8))) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND).build();
        }
        if (uid == null || !uid.matches("[^/\\u0000]{1,128}")) {
            return ResponseEntity.badRequest().body(Map.of("error", "Invalid user"));
        }

        try {
            long deleted = resumeRepository.deleteAllByUserId(uid);
            return ResponseEntity.ok(Map.of("deleted", deleted));
        } catch (Exception e) {
            System.err.println("Account resume deletion failed: " + e.getClass().getSimpleName());
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                    .body(Map.of("error", "Resume deletion failed"));
        }
    }

    // ─── 5. Export PDF ─────────────────────────────────────────────────────────
    @PostMapping("/export-pdf")
    public ResponseEntity<?> exportPdf(
            @RequestHeader(value = "Authorization", required = false) String authHeader,
            @RequestBody Map<String, Object> payload) {

        AuthUser user = verifyToken(authHeader);
        if (user == null)
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                    .body(Map.of("error", "Authentication required"));

        try {
            System.out.println("=== EXPORT PDF uid=" + user.uid() + " ===");
            String html      = (String) payload.get("html");
            String paperSize = (String) payload.getOrDefault("paperSize", "a4");

            if (html == null || html.trim().isEmpty())
                return ResponseEntity.badRequest().body(Map.of("error", "HTML content is required."));

            // Sanitize HTML: strip scripts, iframes, objects, and event handlers
            // to prevent SSRF and XSS via the PDF renderer
            String cleanHtml = sanitizeHtml(html);

            ObjectMapper mapper = new ObjectMapper();
            String body = mapper.writeValueAsString(Map.of("html", cleanHtml, "paperSize", paperSize));

            HttpClient client = HttpClient.newBuilder()
                    .connectTimeout(java.time.Duration.ofSeconds(30))
                    .build();

            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(pdfServiceUrl + "/generate-pdf"))
                    .header("Content-Type", "application/json")
                    .header("X-Service-Token", pdfServiceToken)
                    .timeout(java.time.Duration.ofSeconds(60))
                    .POST(HttpRequest.BodyPublishers.ofString(body))
                    .build();

            HttpResponse<byte[]> response = client.send(request, HttpResponse.BodyHandlers.ofByteArray());

            if (response.statusCode() != 200) {
                System.err.println("PDF service returned HTTP " + response.statusCode());
                return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                        .body(Map.of("error", "PDF service error"));
            }

            System.out.println("PDF generated successfully, size: " + response.body().length + " bytes");

            return ResponseEntity.ok()
                    .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=resume.pdf")
                    .contentType(MediaType.APPLICATION_PDF)
                    .body(response.body());

        } catch (Exception e) {
            String ref = correlationId();
            System.err.println("PDF export failed ref=" + ref + " type=" + e.getClass().getSimpleName());
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                    .body(Map.of("error", "We could not build your PDF just now. Please try again.",
                                 "ref", ref));
        }
    }

    // ─── 6. Export Word ────────────────────────────────────────────────────────
    @PostMapping("/export-word")
    public ResponseEntity<?> exportWord(
            @RequestHeader(value = "Authorization", required = false) String authHeader,
            @RequestBody Map<String, Object> payload) {

        AuthUser user = verifyToken(authHeader);
        if (user == null)
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                    .body(Map.of("error", "Authentication required"));

        try {
            System.out.println("=== EXPORT WORD uid=" + user.uid() + " ===");

            ObjectMapper mapper = new ObjectMapper();
            String body = mapper.writeValueAsString(payload);

            HttpClient client = HttpClient.newBuilder()
                    .connectTimeout(java.time.Duration.ofSeconds(30))
                    .build();

            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(pdfServiceUrl + "/generate-word"))
                    .header("Content-Type", "application/json")
                    .header("X-Service-Token", pdfServiceToken)
                    .timeout(java.time.Duration.ofSeconds(60))
                    .POST(HttpRequest.BodyPublishers.ofString(body))
                    .build();

            HttpResponse<byte[]> response = client.send(request, HttpResponse.BodyHandlers.ofByteArray());

            if (response.statusCode() != 200) {
                System.err.println("Word service returned HTTP " + response.statusCode());
                return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                        .body(Map.of("error", "Word service error"));
            }

            System.out.println("Word doc generated successfully, size: " + response.body().length + " bytes");

            return ResponseEntity.ok()
                    .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=resume.docx")
                    .contentType(MediaType.parseMediaType(
                            "application/vnd.openxmlformats-officedocument.wordprocessingml.document"))
                    .body(response.body());

        } catch (Exception e) {
            String ref = correlationId();
            System.err.println("Word export failed ref=" + ref + " type=" + e.getClass().getSimpleName());
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                    .body(Map.of("error", "We could not build your Word document just now. Please try again.",
                                 "ref", ref));
        }
    }

    // ── Helper: verify Firebase Bearer token ────────────────────────────────
    private AuthUser verifyToken(String authHeader) {
        if (authHeader == null || !authHeader.startsWith("Bearer ")) return null;
        try {
            String token = authHeader.substring("Bearer ".length()).trim();
            FirebaseToken decoded = firebaseAuthService.verify(token);
            return new AuthUser(decoded.getUid(), decoded.getEmail(), decoded.getName());
        } catch (Exception e) {
            System.err.println("Token verification failed: " + e.getClass().getSimpleName());
            return null;
        }
    }

    // ── Helper: sanitize HTML to strip scripts/iframes/event-handlers ────────
    // Preserves all styling and layout elements — only removes dangerous content.
    private boolean allowAiRequest(AuthUser user, HttpServletRequest request, String action) {
        return rateLimiter.tryAcquire(action + ":ip:" + rateLimiter.clientIp(request), 6, 60_000L)
                && rateLimiter.tryAcquire(action + ":user:" + user.uid(), 3, 60_000L);
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> safeMap(Object value, int maximumJsonChars) {
        if (!(value instanceof Map<?, ?> map)) return null;
        try {
            String json = new ObjectMapper().writeValueAsString(map);
            if (json.length() > maximumJsonChars) return null;
            return (Map<String, Object>) map;
        } catch (Exception e) {
            return null;
        }
    }

    private String boundedText(Object value, int maximumLength) {
        if (!(value instanceof String text)) return null;
        String trimmed = text.trim();
        return trimmed.length() <= maximumLength ? trimmed : null;
    }

    private List<String> stringList(Object value, int maximumItems, int maximumItemLength) {
        if (value == null) return List.of();
        if (!(value instanceof List<?> raw) || raw.size() > maximumItems) return null;
        java.util.ArrayList<String> values = new java.util.ArrayList<>();
        for (Object item : raw) {
            if (!(item instanceof String text)) return null;
            String trimmed = text.trim();
            if (trimmed.isEmpty() || trimmed.length() > maximumItemLength) return null;
            values.add(trimmed);
        }
        return values;
    }

    private String sanitizeHtml(String html) {
        Document doc = Jsoup.parse(html);
        // Remove tags that can load external resources or execute code
        doc.select("script, iframe, object, embed, applet, base").remove();
        // Remove event handler attributes (onclick, onerror, onload, etc.)
        doc.getAllElements().forEach(el ->
            el.attributes().asList().stream()
                .filter(a -> a.getKey().toLowerCase().startsWith("on"))
                .map(org.jsoup.nodes.Attribute::getKey)
                .toList()
                .forEach(el::removeAttr)
        );
        // Remove javascript: and data: URIs from href/src/action attributes
        doc.select("[href],[src],[action]").forEach(el -> {
            for (String attr : List.of("href", "src", "action")) {
                String val = el.attr(attr).trim().toLowerCase();
                if (val.startsWith("javascript:") || val.startsWith("data:text/html")) {
                    el.removeAttr(attr);
                }
            }
        });
        return doc.outerHtml();
    }
}
