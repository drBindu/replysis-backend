package com.replysis.backend;

import com.replysis.backend.controller.InterviewController;
import com.replysis.backend.security.*;
import com.replysis.backend.service.*;
import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.util.ReflectionTestUtils;
import java.io.*;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;

/**
 * An answer asked early (X-Answer-Hold) is made at once but nothing of it is written until the app says go. Never
 * confirmed, it is refunded and nothing reaches the connection; confirmed, it is sent whole and charged once.
 */
class EarlyAnswerHoldTests {
    private static final String ANSWER =
            "data: {\"choices\":[{\"delta\":{\"content\":\"Kafka is a log that many services can read from, each at its own pace, and it keeps the order within a partition.\"}}]}\n\n"
          + "data: [DONE]\n\n";

    private InterviewController controller;
    private FirestoreCreditsService credits;

    private ResponseEntity<org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody> ask(String holdId) throws Exception {
        controller = new InterviewController();
        var identity = mock(IdentityResolverService.class);
        credits = mock(FirestoreCreditsService.class);
        var http = mock(HttpClient.class);
        when(identity.resolve(eq("Bearer t"), any())).thenReturn(new RequestIdentity("uid-early", null));
        when(credits.deductCredits(eq("uid-early"), anyInt(), any())).thenReturn(true);
        when(http.send(any(HttpRequest.class), any(HttpResponse.BodyHandler.class))).thenAnswer(call -> {
            HttpResponse<InputStream> response = mock(HttpResponse.class);
            when(response.statusCode()).thenReturn(200);
            when(response.body()).thenReturn(new ByteArrayInputStream(ANSWER.getBytes(StandardCharsets.UTF_8)));
            return response;
        });
        ReflectionTestUtils.setField(controller, "identityResolver", identity);
        ReflectionTestUtils.setField(controller, "creditsService", credits);
        ReflectionTestUtils.setField(controller, "usageEvents", mock(UsageEventService.class));
        ReflectionTestUtils.setField(controller, "rateLimiter", new SimpleRateLimiter());
        ReflectionTestUtils.setField(controller, "geminiApiKey", "synthetic-test-key");
        ReflectionTestUtils.setField(controller, "httpClient", http);
        var request = new MockHttpServletRequest();
        request.setRemoteAddr("127.0.0.1");
        if (holdId != null) request.addHeader("X-Answer-Hold", holdId);
        return controller.askQuestion("Bearer t", null, request, Map.of("question", "What is Kafka?"));
    }

    private static final String HOLD = "0123456789abcdef0123456789abcdef";

    @Test void aHeldAnswerThatIsNeverConfirmedWritesNothingAndIsRefunded() throws Exception {
        var reply = ask(HOLD);
        assertEquals("1", reply.getHeaders().getFirst("X-Answer-Held"));
        var out = new ByteArrayOutputStream();
        long started = System.currentTimeMillis();
        reply.getBody().writeTo(out);   // runs until the hold gives up
        assertTrue(System.currentTimeMillis() - started >= InterviewController.HOLD_MAX_MS - 200, "it waited for the go-ahead");
        assertFalse(out.toString(StandardCharsets.UTF_8).contains("Kafka"), "no word of the answer left");
        verify(credits, timeout(1000).times(1)).refundCredits(eq("uid-early"), anyInt(), any(), eq(false));
    }

    @Test void aConfirmedHeldAnswerIsSentWholeAndChargedOnce() throws Exception {
        var reply = ask(HOLD);
        var out = new ByteArrayOutputStream();
        var writing = CompletableFuture.runAsync(() -> { try { reply.getBody().writeTo(out); } catch (IOException e) { throw new UncheckedIOException(e); } });
        Thread.sleep(150);
        assertFalse(out.toString(StandardCharsets.UTF_8).contains("Kafka"), "held until go");
        var go = controller.goAhead("Bearer t", null, HOLD);
        assertEquals(204, go.getStatusCode().value());
        writing.get(2, TimeUnit.SECONDS);
        assertTrue(out.toString(StandardCharsets.UTF_8).contains("Kafka is a log"), "sent once confirmed");
        verify(credits, times(1)).deductCredits(eq("uid-early"), anyInt(), any());
        verify(credits, never()).refundCredits(anyString(), anyInt(), any(), anyBoolean());
        assertEquals(404, controller.goAhead("Bearer t", null, HOLD).getStatusCode().value(), "a second go finds nothing");
    }

    @Test void anOrdinaryQuestionIsNotHeld() throws Exception {
        var reply = ask(null);
        assertNull(reply.getHeaders().getFirst("X-Answer-Held"));
        var out = new ByteArrayOutputStream();
        reply.getBody().writeTo(out);
        assertTrue(out.toString(StandardCharsets.UTF_8).contains("Kafka is a log"));
    }

    @Test void holdIdsAreChecked() {
        assertTrue(InterviewController.validHoldId(HOLD));
        assertFalse(InterviewController.validHoldId("short"));
        assertFalse(InterviewController.validHoldId("0123456789abcdef0123456789abcdef; drop"));
        assertFalse(InterviewController.validHoldId(null));
    }
}
