package platform.identity.auth;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpSession;
import java.lang.reflect.Method;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import org.springframework.session.Session;
import org.springframework.session.SessionRepository;
import org.springframework.stereotype.Service;

// 负责会话的“轮换、写入、读取期限”这些操作。
@Service
public class SessionService {

    // 固定会话期限：12 小时，任何请求都不延长。
    static final Duration SESSION_DURATION = Duration.ofHours(12);

    // 会话里保存的三样东西对应的 key。
    private static final String ATTR_AUTHENTICATED_AT = "authenticatedAt"; // 登录时刻
    private static final String ATTR_EXPIRES_AT = "expiresAt";             // 固定到期时刻
    private static final String ATTR_PRINCIPAL = "principal";              // 精简身份

    private final SessionRepository sessionRepository;
    private final Clock clock;

    // 接收会话仓库和时钟，分别负责保存会话和取当前时间。
    public SessionService(SessionRepository sessionRepository, Clock clock) {
        this.sessionRepository = sessionRepository;
        this.clock = clock;
    }

    // 登录成功后调用：轮换会话 ID，写入身份和固定期限，并保证已保存成功。
    // 返回登录时刻加 12 小时的截止时间。
    public Instant startAuthenticatedSession(HttpServletRequest request, SessionPrincipal principal) {
        Session session = currentSession(request);
        session.changeSessionId();
        Instant authenticatedAt = clock.instant();
        Instant expiresAt = authenticatedAt.plus(SESSION_DURATION);
        session.setAttribute(ATTR_AUTHENTICATED_AT, authenticatedAt);
        session.setAttribute(ATTR_EXPIRES_AT, expiresAt);
        session.setAttribute(ATTR_PRINCIPAL, principal);
        try {
            sessionRepository.save(session);
        } catch (RuntimeException ex) {
            // 丢弃当前请求中的会话，避免 Spring Session 写出响应时重试并保存认证身份。
            try {
                request.getSession(false).invalidate();
            } catch (RuntimeException cleanupFailure) {
                ex.addSuppressed(cleanupFailure);
            }
            throw new SessionSaveException(ex);
        }
        return expiresAt;
    }

    // 读取当前会话的固定截止时间；缺失或类型不对时返回 null。
    public static Instant currentExpiresAt(HttpServletRequest request) {
        HttpSession httpSession = request.getSession(false);
        if (httpSession == null) {
            return null;
        }
        Object value = httpSession.getAttribute(ATTR_EXPIRES_AT);
        return value instanceof Instant instant ? instant : null;
    }

    // 取当前请求对应的 Spring Session 对象；没有会话时直接报错。
    private Session currentSession(HttpServletRequest request) {
        HttpSession httpSession = request.getSession(false);
        if (httpSession == null) {
            throw new IllegalStateException("当前请求没有 Spring Session");
        }
        // shortcut: Spring Session 没有公开 API 强制保存当前会话，
        // 这里沿 HttpSession 实现类的父类链查找内部的 getSession() 方法，
        // 拿到底层 Session 以便在返回登录成功前立即保存。
        // 限制：依赖 Spring Session 内部方法名，升级版本时若登录测试失败需在此调整。
        for (Class<?> type = httpSession.getClass(); type != null; type = type.getSuperclass()) {
            try {
                Method getSession = type.getDeclaredMethod("getSession");
                getSession.setAccessible(true);
                Object value = getSession.invoke(httpSession);
                if (value instanceof Session session) {
                    return session;
                }
            } catch (NoSuchMethodException ignored) {
                // 当前类没有 getSession()，继续向父类查找。
            } catch (ReflectiveOperationException ex) {
                throw new IllegalStateException("无法访问当前会话", ex);
            }
        }
        throw new IllegalStateException("当前请求没有可访问的 Spring Session");
    }
}
