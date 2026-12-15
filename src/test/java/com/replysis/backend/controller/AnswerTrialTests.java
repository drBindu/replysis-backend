package com.replysis.backend.controller;

import com.replysis.backend.security.IdentityResolverService;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.io.ByteArrayOutputStream;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Flow;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/** The owner's answer voice trial (2026-12-15): qwen only for the owner's account and only when the trial copy asks. */
class AnswerTrialTests {

    @Test void onlyTheOwnerAskingForTheTrialGetsQwen() {
        AtomicInteger ownerChecks = new AtomicInteger();
        assertEquals("qwen-3.8-27b", InterviewController.chooseAnswerModel(true, "spoken", () -> { ownerChecks.incrementAndGet(); return true; }));
        assertEquals("gpt-oss-120b", InterviewController.chooseAnswerModel(true, "spoken", () -> { ownerChecks.incrementAndGet(); return false; }));
        assertEquals(2, ownerChecks.get());
    }

    @Test void everyoneElseStaysOnTodaysModelWithoutAnOwnerCheck() {
        AtomicInteger ownerChecks = new AtomicInteger();
        java.util.function.BooleanSupplier owner = () -> { ownerChecks.incrementAndGet(); return true; };
        assertEquals("gpt-oss-120b", InterviewController.chooseAnswerModel(true, null, owner));
        assertEquals("gpt-oss-120b", InterviewController.chooseAnswerModel(true, "qwen", owner));
        assertEquals("gpt-oss-120b", InterviewController.chooseAnswerModel(true, true, owner));
        assertEquals("gpt-oss-120b", InterviewController.chooseAnswerModel(true, "Spoken ", owner));
        String withoutCerebras = InterviewController.chooseAnswerModel(false, "spoken", owner);
        assertNotEquals("qwen-3.8-27b", withoutCerebras);
        assertNotEquals("gpt-oss-120b", withoutCerebras);
        assertEquals(0, ownerChecks.get(), "nobody but a trial request pays for a second token check");
    }

    @Test void noOwnerSetOrNoSignInIsNeverTheOwner() {
        var resolver = new IdentityResolverService();
        ReflectionTestUtils.setField(resolver, "adminEmail", "");
        assertFalse(resolver.isOwner("Bearer something"));
        ReflectionTestUtils.setField(resolver, "adminEmail", "owner@example.com");
        assertFalse(resolver.isOwner(null));
        assertFalse(resolver.isOwner("Basic abc"));
    }

    @Test void qwenIsAskedNotToThinkAndGptOssKeepsItsSettings() throws Exception {
        assertTrue(bodySentFor("qwen-3.8-27b").contains("\"disable_reasoning\":true"));
        assertFalse(bodySentFor("qwen-3.8-27b").contains("reasoning_effort"));
        String gptOss = bodySentFor("gpt-oss-120b");
        assertTrue(gptOss.contains("\"reasoning_effort\":\"low\""));
        assertFalse(gptOss.contains("disable_reasoning"));
    }

    @SuppressWarnings("unchecked")
    private static String bodySentFor(String model) throws Exception {
        var controller = new InterviewController();
        var http = mock(HttpClient.class);
        AtomicReference<HttpRequest> sent = new AtomicReference<>();
        when(http.send(any(HttpRequest.class), any(HttpResponse.BodyHandler.class))).thenAnswer(call -> {
            sent.set(call.getArgument(0));
            return mock(HttpResponse.class);
        });
        ReflectionTestUtils.setField(controller, "httpClient", http);
        ReflectionTestUtils.invokeMethod(controller, "callAiProvider", "https://api.cerebras.ai/v1/chat/completions", "k", model,
                List.of(Map.of("role", "user", "content", "What is Java?")));
        return read(sent.get().bodyPublisher().orElseThrow());
    }

    private static String read(HttpRequest.BodyPublisher publisher) throws Exception {
        var out = new ByteArrayOutputStream();
        var done = new java.util.concurrent.CountDownLatch(1);
        publisher.subscribe(new Flow.Subscriber<>() {
            public void onSubscribe(Flow.Subscription s) { s.request(Long.MAX_VALUE); }
            public void onNext(ByteBuffer b) { byte[] a = new byte[b.remaining()]; b.get(a); out.write(a, 0, a.length); }
            public void onError(Throwable t) { done.countDown(); }
            public void onComplete() { done.countDown(); }
        });
        done.await(5, java.util.concurrent.TimeUnit.SECONDS);
        return out.toString(java.nio.charset.StandardCharsets.UTF_8);
    }
}
