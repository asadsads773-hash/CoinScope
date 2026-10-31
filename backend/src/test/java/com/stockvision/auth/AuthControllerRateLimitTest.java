package com.stockvision.auth;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.ArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.authentication.AuthenticationManager;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.security.web.context.SecurityContextRepository;
import org.springframework.security.web.csrf.CsrfTokenRepository;
import org.springframework.web.server.ResponseStatusException;

class AuthControllerRateLimitTest {
    @Test void simultaneousAttemptsShareFiveAttemptLimit() throws Exception {
        var manager = mock(AuthenticationManager.class);
        var entered = new CountDownLatch(5); var release = new CountDownLatch(1);
        when(manager.authenticate(any())).thenAnswer(call -> {
            entered.countDown(); release.await(5, TimeUnit.SECONDS);
            throw new BadCredentialsException("test invalid credentials");
        });
        var controller = new AuthController(mock(AuthStore.class), manager, mock(SecurityContextRepository.class),
                mock(CsrfTokenRepository.class), new TradingAuthorization("admin"));
        var input = new ObjectMapper().readTree("{\"username\":\"admin\",\"password\":\"wrong-password\"}");
        var futures = new ArrayList<Future<Integer>>();
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int i = 0; i < 10; i++) futures.add(executor.submit(() -> {
                var request = new MockHttpServletRequest(); request.setRemoteAddr("198.51.100.9");
                try { controller.login(input, request, new MockHttpServletResponse()); return 200; }
                catch (ResponseStatusException error) { return error.getStatusCode().value(); }
            }));
            try { assertTrue(entered.await(5, TimeUnit.SECONDS)); } finally { release.countDown(); }
            int rejected = 0; int failed = 0;
            for (var future : futures) {
                int code = future.get(5, TimeUnit.SECONDS);
                if (code == 429) rejected++; else if (code == 401) failed++; else fail("Unexpected status " + code);
            }
            assertEquals(5, rejected); assertEquals(5, failed);
            verify(manager, times(5)).authenticate(any());
        }
    }
}
