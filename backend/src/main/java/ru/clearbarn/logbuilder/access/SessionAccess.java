package ru.clearbarn.logbuilder.access;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.Set;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseCookie;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.servlet.HandlerInterceptor;

import static ru.clearbarn.logbuilder.access.SignInFailure.*;

final class SessionAccess implements HandlerInterceptor {
    static final String LOGIN = ClearBarnClient.Login.class.getName();
    static final String CSRF = LOGIN + ".csrf";
    static final String VERIFIED = ClearBarnClient.Verified.class.getName();
    private static final Set<String> SAFE_METHODS = Set.of("GET", "HEAD", "OPTIONS");
    private final ClearBarnClient client;
    private final JdbcTemplate sql;

    SessionAccess(ClearBarnClient client, JdbcTemplate sql) {
        this.client = client;
        this.sql = sql;
    }

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) {
        noStore(response);
        request.removeAttribute(JournalAccess.REQUEST_ATTRIBUTE);
        var login = current(request, response);
        ClearBarnClient.Verified verified;
        try {
            verified = client.verify(login);
        } catch (SignInFailure failure) {
            if (failure.status.value() == 401) clear(request, response);
            throw failure;
        }
        if (!SAFE_METHODS.contains(request.getMethod())) requireCsrf(request, login);
        checkTenant(sql, login);
        var session = request.getSession(false);
        if (session == null || session.getAttribute(LOGIN) != login) throw unauthorized();
        request.setAttribute(VERIFIED, verified);
        request.setAttribute(JournalAccess.REQUEST_ATTRIBUTE, verified.access());
        request.setAttribute(CSRF, login.csrf());
        return true;
    }

    static void checkTenant(JdbcTemplate sql, ClearBarnClient.Login login) {
        // The same numeric tenant ID at another issuer must not grant access to this database.
        if (!Boolean.TRUE.equals(sql.queryForObject(
                "select exists(select 1 from organization where id=? and issuer=?)",
                Boolean.class, login.organization(), login.issuer()))) throw forbidden();
    }

    static ClearBarnClient.Login current(HttpServletRequest request, HttpServletResponse response) {
        HttpSession session = request.getSession(false);
        if (session == null || !(session.getAttribute(LOGIN) instanceof ClearBarnClient.Login login)) {
            if (session == null && request.getRequestedSessionId() != null) clear(request, response);
            throw unauthorized();
        }
        if (!login.expiresAt().isAfter(Instant.now())) {
            clear(request, response);
            throw unauthorized();
        }
        return login;
    }

    static void requireCsrf(HttpServletRequest request, ClearBarnClient.Login login) {
        String value = request.getHeader("X-CSRF-Token");
        if (value == null || !MessageDigest.isEqual(login.csrf().getBytes(StandardCharsets.UTF_8),
                value.getBytes(StandardCharsets.UTF_8))) throw forbidden();
    }

    static void clear(HttpServletRequest request, HttpServletResponse response) {
        var session = request.getSession(false);
        if (session != null) session.invalidate();
        response.addHeader(HttpHeaders.SET_COOKIE, ResponseCookie.from("__Host-LogBuilder", "")
            .path("/").secure(true).httpOnly(true).sameSite("Lax").maxAge(0).build().toString());
    }

    static void noStore(HttpServletResponse response) {
        response.setHeader(HttpHeaders.CACHE_CONTROL, "no-store");
        response.setHeader("Referrer-Policy", "no-referrer");
    }
}
