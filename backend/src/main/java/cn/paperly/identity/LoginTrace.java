package cn.paperly.identity;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class LoginTrace {
    private static final Logger log = LoggerFactory.getLogger(LoginTrace.class);
    private static final String CONFIRMED = LoginTrace.class.getName() + ".confirmed";
    private static final String SESSION_PENDING = LoginTrace.class.getName() + ".sessionPending";
    private static final String SESSION_FAILED = LoginTrace.class.getName() + ".sessionFailed";
    private static final String SESSION_LOGIN_TRACE = LoginTrace.class.getName() + ".loginTraceId";

    private LoginTrace() {}

    static void credentialsConfirmed(HttpServletRequest request) {
        request.setAttribute(CONFIRMED, true);
        log.atInfo().addKeyValue("loginStage", "CREDENTIALS_CONFIRMED").log("Login progress");
    }

    static void sessionPrepared(HttpServletRequest request) {
        request.getSession(false).setAttribute(SESSION_LOGIN_TRACE, request.getAttribute("traceId"));
        request.setAttribute(SESSION_PENDING, true);
    }

    public static void persistenceFailed(HttpServletRequest request) {
        if (Boolean.TRUE.equals(request.getAttribute(SESSION_PENDING))) {
            request.setAttribute(SESSION_FAILED, true);
        }
    }

    public static void responseFinished(HttpServletRequest request, HttpServletResponse response, String cookieName) {
        if (!Boolean.TRUE.equals(request.getAttribute(CONFIRMED))) return;
        // Spring Session writes the rotated cookie only after its repository has saved the session.
        boolean cookiePrepared = response.getHeaders("Set-Cookie").stream().anyMatch(value -> value.startsWith(cookieName + "="));
        String stage = "LOGIN_RESPONSE_INCOMPLETE";
        if (Boolean.TRUE.equals(request.getAttribute(SESSION_FAILED))) {
            stage = "SESSION_SAVE_FAILED";
        } else if (response.getStatus() == 200 && cookiePrepared) {
            stage = "SESSION_RESPONSE_PREPARED";
        }
        log.atInfo().addKeyValue("loginStage", stage).addKeyValue("status", response.getStatus()).log("Login progress");
    }

    static void sessionUsed(HttpServletRequest request) {
        var session = request.getSession(false);
        if (session == null || !(session.getAttribute(SESSION_LOGIN_TRACE) instanceof String loginTraceId)) return;
        session.removeAttribute(SESSION_LOGIN_TRACE);
        log.atInfo().addKeyValue("loginStage", "SESSION_USED").addKeyValue("loginTraceId", loginTraceId).log("Login progress");
    }
}
