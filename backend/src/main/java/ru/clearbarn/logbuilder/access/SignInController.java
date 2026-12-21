package ru.clearbarn.logbuilder.access;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;
import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.util.WebUtils;

import static ru.clearbarn.logbuilder.access.SignInFailure.*;

@RestController
@ConditionalOnProperty(name = "clearbarn.oidc.enabled", havingValue = "true")
class SignInController {
    private static final String PENDING = ClearBarnClient.Attempt.class.getName();
    private final ClearBarnClient client;
    private final OidcSettings settings;
    private final JdbcTemplate sql;

    SignInController(ClearBarnClient client, OidcSettings settings, JdbcTemplate sql) {
        this.client = client;
        this.settings = settings;
        this.sql = sql;
    }

    @GetMapping("/auth/clearbarn/login")
    ResponseEntity<Void> login(@RequestParam(defaultValue = "/") String returnTo,
            HttpServletRequest request, HttpServletResponse response) {
        SessionAccess.noStore(response);
        if (!returnTo.matches("/(employees|locations|templates|journals(/[0-9a-f-]{36})?)?")) returnTo = "/";
        var attempt = client.begin(returnTo);
        var target = client.authorization(attempt);
        var session = request.getSession();
        synchronized (WebUtils.getSessionMutex(session)) {
            var pending = pending(session);
            pending.values().removeIf(item -> !item.deadline().isAfter(Instant.now()));
            if (pending.size() >= 8) pending.remove(pending.keySet().iterator().next());
            pending.put(attempt.state().getValue(), attempt);
            if (session.getAttribute(SessionAccess.LOGIN) == null) session.setMaxInactiveInterval(300);
        }
        return redirect(target);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, ClearBarnClient.Attempt> pending(HttpSession session) {
        if (session.getAttribute(PENDING) == null) {
            session.setAttribute(PENDING, new LinkedHashMap<String, ClearBarnClient.Attempt>());
        }
        return (Map<String, ClearBarnClient.Attempt>) session.getAttribute(PENDING);
    }

    @GetMapping(OidcSettings.CALLBACK)
    ResponseEntity<Void> callback(HttpServletRequest request, HttpServletResponse response) {
        SessionAccess.noStore(response);
        var session = request.getSession(false);
        if (session == null) throw unauthorized();
        ClearBarnClient.Attempt attempt;
        synchronized (WebUtils.getSessionMutex(session)) {
            attempt = pending(session).remove(single(request, "state"));
        }
        if (attempt == null || !attempt.deadline().isAfter(Instant.now())) throw unauthorized();
        if (request.getParameter("error") != null) throw forbidden();
        var login = client.exchange(attempt, single(request, "code"));
        SessionAccess.checkTenant(sql, login);
        synchronized (WebUtils.getSessionMutex(session)) {
            long remaining = login.expiresAt().getEpochSecond() - Instant.now().getEpochSecond();
            if (remaining < 1) throw unauthorized();
            request.changeSessionId();
            session.setAttribute(SessionAccess.LOGIN, login);
            session.setMaxInactiveInterval((int) remaining);
        }
        return redirect(URI.create(attempt.returnTo()));
    }

    private static String single(HttpServletRequest request, String name) {
        String[] values = request.getParameterValues(name);
        if (values == null || values.length != 1 || values[0].isBlank()) throw unauthorized();
        return values[0];
    }

    record SessionView(long organizationId, UUID memberUid, String role, Set<Long> allowedLocationIds,
                       Instant expiresAt, long expiresInSeconds, String csrfToken) { }

    @GetMapping("/api/v1/session")
    SessionView session(HttpServletRequest request) {
        var verified = (ClearBarnClient.Verified) request.getAttribute(SessionAccess.VERIFIED);
        var access = verified.access();
        return new SessionView(access.organizationId(), access.memberUid(), access.role().name().toLowerCase(Locale.ROOT),
            access.allowedLocationIds(), verified.expiresAt(),
            Math.max(0, Duration.between(Instant.now(), verified.expiresAt()).toSeconds()),
            (String) request.getAttribute(SessionAccess.CSRF));
    }

    @PostMapping("/auth/logout")
    ResponseEntity<?> logout(@RequestParam(defaultValue = "false") boolean global,
            HttpServletRequest request, HttpServletResponse response) {
        SessionAccess.noStore(response);
        // Local logout must work even when the provider is unreachable.
        SessionAccess.requireCsrf(request, SessionAccess.current(request, response));
        SessionAccess.clear(request, response);
        if (global) return ResponseEntity.ok(Map.of("logoutUrl", settings.getIssuer() + "/oidc/logout"));
        return ResponseEntity.noContent().build();
    }

    private static ResponseEntity<Void> redirect(URI target) {
        return ResponseEntity.status(HttpStatus.SEE_OTHER).location(target).build();
    }
}
